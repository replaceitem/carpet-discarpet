package net.replaceitem.discarpet.script.events;

import net.replaceitem.discarpet.Discarpet;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Prevents infinite feedback loops where handling {@code __on_system_message}
 * emits another system message (for example, an uncaught Scarpet/Discarpet error
 * inside {@code __on_system_message} or an async {@code task(...)} / {@code schedule(...)}
 * it spawns) that would otherwise trigger {@code __on_system_message} endlessly.
 *
 * <p>Two complementary layers are used:
 * <ol>
 *     <li><b>Causal re-entrancy tracking</b>: tracks dispatch depth across same-thread
 *     calls as well as async Scarpet {@code task(...)} / {@code task_thread(...)} workers
 *     and {@code schedule(...)} callbacks spawned during {@code __on_system_message}.
 *     Any system message emitted from inside that causal chain is still logged normally
 *     by Minecraft, but will not re-enter {@code __on_system_message}.</li>
 *     <li><b>Scarpet error-report circuit breaker</b>: tracks only system messages emitted
 *     during Scarpet error reporting ({@code handleExpressionException} /
 *     {@code handleErrorWithStack} / {@code ErrorSnooper}). If an indirect/decoupled loop
 *     (e.g. a queue consumed on {@code __on_tick}) triggers too many Scarpet error reports
 *     in a short window, Scarpet error dispatches to {@code __on_system_message} are
 *     temporarily suppressed until the cooldown elapses. Normal non-error system messages
 *     and normal first-time script errors are unaffected.</li>
 * </ol>
 */
public final class SystemMessageLoopGuard {
    public static final int DEFAULT_MAX_ERROR_REPORTS_IN_WINDOW = 5;
    public static final long DEFAULT_ERROR_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(2);
    public static final long DEFAULT_ERROR_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final int MAX_TRACKED_REPORT_DECISIONS = 64;

    public static final SystemMessageLoopGuard INSTANCE = new SystemMessageLoopGuard();

    private final int maxErrorReportsInWindow;
    private final long errorWindowNanos;
    private final long errorCooldownNanos;
    private final LongSupplier nanoClock;
    private final Consumer<String> warningLogger;

    private final ThreadLocal<Integer> dispatchDepth = ThreadLocal.withInitial(() -> 0);
    private final ThreadLocal<ErrorReportScope> errorReportScope = new ThreadLocal<>();
    private final AtomicLong nextErrorReportId = new AtomicLong(0L);

    private final Object circuitBreakerLock = new Object();
    private final Deque<Long> recentErrorReportTimestamps = new ArrayDeque<>();
    private final Map<Long, Boolean> reportDecisions = new LinkedHashMap<>(MAX_TRACKED_REPORT_DECISIONS, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Boolean> eldest) {
            return size() > MAX_TRACKED_REPORT_DECISIONS;
        }
    };
    private boolean circuitOpen;
    private long circuitOpenedAtNanos;
    private boolean hasWarnedNonErrorRecursion;
    private long lastNonErrorRecursionWarnNanos;

    public SystemMessageLoopGuard() {
        this(
                DEFAULT_MAX_ERROR_REPORTS_IN_WINDOW,
                DEFAULT_ERROR_WINDOW_NANOS,
                DEFAULT_ERROR_COOLDOWN_NANOS,
                System::nanoTime,
                Discarpet.LOGGER::warn
        );
    }

    public SystemMessageLoopGuard(
            int maxErrorReportsInWindow,
            long errorWindowNanos,
            long errorCooldownNanos,
            LongSupplier nanoClock,
            Consumer<String> warningLogger
    ) {
        if (maxErrorReportsInWindow < 1) {
            throw new IllegalArgumentException("maxErrorReportsInWindow must be >= 1");
        }
        if (errorWindowNanos <= 0L) {
            throw new IllegalArgumentException("errorWindowNanos must be > 0");
        }
        if (errorCooldownNanos <= 0L) {
            throw new IllegalArgumentException("errorCooldownNanos must be > 0");
        }
        this.maxErrorReportsInWindow = maxErrorReportsInWindow;
        this.errorWindowNanos = errorWindowNanos;
        this.errorCooldownNanos = errorCooldownNanos;
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.warningLogger = Objects.requireNonNull(warningLogger, "warningLogger");
    }

    public int currentDispatchDepth() {
        return dispatchDepth.get();
    }

    public boolean isInSystemMessageDispatch() {
        return dispatchDepth.get() > 0;
    }

    public boolean isInErrorReport() {
        return errorReportScope.get() != null;
    }

    public <T> T runWithDispatchDepth(int depth, Supplier<T> action) {
        if (depth <= 0) {
            return action.get();
        }
        int previous = dispatchDepth.get();
        dispatchDepth.set(Math.max(previous, depth));
        try {
            return action.get();
        } finally {
            restoreDispatchDepth(previous);
        }
    }

    public void runWithDispatchDepth(int depth, Runnable action) {
        runWithDispatchDepth(depth, () -> {
            action.run();
            return null;
        });
    }

    public <T> Supplier<T> wrapAsyncSupplier(Supplier<T> supplier) {
        int capturedDepth = dispatchDepth.get();
        if (capturedDepth <= 0) {
            return supplier;
        }
        return () -> runWithDispatchDepth(capturedDepth, supplier);
    }

    public <T> T runInErrorReport(Supplier<T> action) {
        ErrorReportScope existing = errorReportScope.get();
        if (existing == null) {
            errorReportScope.set(new ErrorReportScope(nextErrorReportId.incrementAndGet()));
        } else {
            existing.nestingDepth++;
        }
        try {
            return action.get();
        } finally {
            ErrorReportScope current = errorReportScope.get();
            if (current != null) {
                current.nestingDepth--;
                if (current.nestingDepth <= 0) {
                    errorReportScope.remove();
                }
            }
        }
    }

    public void runInErrorReport(Runnable action) {
        runInErrorReport(() -> {
            action.run();
            return null;
        });
    }

    /**
     * Dispatches a {@code __on_system_message} handler invocation if doing so is safe.
     *
     * @return {@code true} if {@code action} was executed, {@code false} if it was
     * suppressed to break a recursive or rapid error feedback loop.
     */
    public boolean dispatch(Runnable action) {
        int currentDepth = dispatchDepth.get();
        ErrorReportScope currentErrorReport = errorReportScope.get();

        if (currentDepth > 0) {
            logRecursionWarning(currentErrorReport);
            return false;
        }

        if (currentErrorReport != null && !allowErrorReportDispatch(currentErrorReport.reportId)) {
            return false;
        }

        dispatchDepth.set(currentDepth + 1);
        try {
            action.run();
        } finally {
            restoreDispatchDepth(currentDepth);
        }
        return true;
    }

    public void reset() {
        synchronized (circuitBreakerLock) {
            recentErrorReportTimestamps.clear();
            reportDecisions.clear();
            circuitOpen = false;
            circuitOpenedAtNanos = 0L;
            hasWarnedNonErrorRecursion = false;
            lastNonErrorRecursionWarnNanos = 0L;
        }
    }

    private void restoreDispatchDepth(int previous) {
        if (previous <= 0) {
            dispatchDepth.remove();
        } else {
            dispatchDepth.set(previous);
        }
    }

    private void logRecursionWarning(@Nullable ErrorReportScope currentErrorReport) {
        if (currentErrorReport != null) {
            if (!currentErrorReport.recursionWarningLogged) {
                currentErrorReport.recursionWarningLogged = true;
                warningLogger.accept(
                        "Prevented recursive __on_system_message dispatch for a Scarpet error originating from __on_system_message"
                );
            }
            return;
        }

        boolean shouldWarn;
        long now = nanoClock.getAsLong();
        synchronized (circuitBreakerLock) {
            shouldWarn = !hasWarnedNonErrorRecursion || (now - lastNonErrorRecursionWarnNanos) >= errorCooldownNanos;
            if (shouldWarn) {
                hasWarnedNonErrorRecursion = true;
                lastNonErrorRecursionWarnNanos = now;
            }
        }
        if (shouldWarn) {
            warningLogger.accept(
                    "Prevented recursive __on_system_message dispatch originating from __on_system_message"
            );
        }
    }

    private boolean allowErrorReportDispatch(long reportId) {
        boolean trippedNow = false;
        boolean allowed;
        long now = nanoClock.getAsLong();
        synchronized (circuitBreakerLock) {
            Boolean previousDecision = reportDecisions.get(reportId);
            if (previousDecision != null) {
                return previousDecision;
            }
            if (circuitOpen) {
                if ((now - circuitOpenedAtNanos) < errorCooldownNanos) {
                    reportDecisions.put(reportId, Boolean.FALSE);
                    return false;
                }
                circuitOpen = false;
                recentErrorReportTimestamps.clear();
            }
            while (!recentErrorReportTimestamps.isEmpty() && (now - recentErrorReportTimestamps.peekFirst()) > errorWindowNanos) {
                recentErrorReportTimestamps.removeFirst();
            }
            if (recentErrorReportTimestamps.size() >= maxErrorReportsInWindow) {
                circuitOpen = true;
                circuitOpenedAtNanos = now;
                recentErrorReportTimestamps.clear();
                allowed = false;
                trippedNow = true;
            } else {
                recentErrorReportTimestamps.addLast(now);
                allowed = true;
            }
            reportDecisions.put(reportId, allowed);
        }
        if (trippedNow) {
            warningLogger.accept(
                    "Detected rapid Scarpet error loop in __on_system_message ("
                            + maxErrorReportsInWindow + " error reports within "
                            + TimeUnit.NANOSECONDS.toMillis(errorWindowNanos) + "ms); suppressing Scarpet error dispatches to __on_system_message for "
                            + TimeUnit.NANOSECONDS.toMillis(errorCooldownNanos) + "ms"
            );
        }
        return allowed;
    }

    private static final class ErrorReportScope {
        final long reportId;
        int nestingDepth = 1;
        boolean recursionWarningLogged;

        ErrorReportScope(long reportId) {
            this.reportId = reportId;
        }
    }
}
