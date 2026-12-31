package net.replaceitem.discarpet.script.events;

import carpet.script.Context;
import carpet.script.Expression;
import carpet.script.Module;
import carpet.script.ScriptHost;
import carpet.script.ScriptServer;
import carpet.script.Token;
import carpet.script.exception.ExpressionException;
import carpet.script.value.FunctionValue;
import carpet.script.value.ListValue;
import carpet.script.value.StringValue;
import carpet.script.value.Value;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.replaceitem.discarpet.script.exception.DiscordThrowables;
import net.replaceitem.discarpet.script.functions.Messages;
import net.replaceitem.discarpet.script.values.common.MessageableValue;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.MixinEnvironment;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SystemMessageLoopGuardTest {

    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        assertNotNull(DiscordThrowables.DISCORD_EXCEPTION);
    }

    @BeforeEach
    void resetGlobalGuard() {
        SystemMessageLoopGuard.INSTANCE.reset();
    }

    private static MessageableValue<Object> createTestMessageable(List<String> sentContents) {
        Message mockMessage = (Message) Proxy.newProxyInstance(
                Message.class.getClassLoader(),
                new Class<?>[]{Message.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getContentRaw" -> sentContents.isEmpty() ? "" : sentContents.getLast();
                    case "toString" -> "MockMessage";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                }
        );

        return new MessageableValue<>(new Object()) {
            @Override
            protected String getDiscordTypeString() {
                return "test_channel";
            }

            @Override
            public Optional<MessageConsumer> getMessageConsumer() {
                return Optional.of(data -> {
                    MessageCreateBuilder validator = new MessageCreateBuilder().applyData(data);
                    return (MessageCreateAction) Proxy.newProxyInstance(
                            MessageCreateAction.class.getClassLoader(),
                            new Class<?>[]{MessageCreateAction.class},
                            (proxy, method, args) -> switch (method.getName()) {
                                case "setContent" -> {
                                    // Delegates to real JDA AbstractMessageBuilder.setContent -> Checks.notLonger(..., 2000, "Content")
                                    validator.setContent((String) args[0]);
                                    yield proxy;
                                }
                                case "complete" -> {
                                    sentContents.add(validator.getContent());
                                    yield mockMessage;
                                }
                                case "toString" -> "MockMessageCreateAction";
                                default -> proxy;
                            }
                    );
                });
            }
        };
    }

    @Test
    void allDiscarpetMixinsAuditCleanly() {
        assertDoesNotThrow(() -> MixinEnvironment.getCurrentEnvironment().audit());
    }

    @Test
    void dcSendMessageStillThrowsIllegalArgumentExceptionOver2000CharsAndValidMessagesSucceed() {
        List<String> sent = new ArrayList<>();
        MessageableValue<Object> target = createTestMessageable(sent);
        Messages messagesFn = new Messages();

        String exactLimit = "a".repeat(2000);
        Message result = messagesFn.dc_send_message(null, target, StringValue.of(exactLimit));
        assertNotNull(result);
        assertEquals(List.of(exactLimit), sent);

        String tooLong = "b".repeat(2001);
        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> messagesFn.dc_send_message(null, target, StringValue.of(tooLong))
        );
        assertTrue(ex.getMessage().contains("2000"), "Expected JDA 2000-char error message, got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains(tooLong), "Expected JDA message to echo the >2000-char payload");
        assertEquals(1, sent.size());
    }

    @Test
    void normalRapidSystemMessagesAndFirstTimeScriptErrorsStillDispatchNormally() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        List<String> warnings = Collections.synchronizedList(new ArrayList<>());
        SystemMessageLoopGuard guard = new SystemMessageLoopGuard(5, 2 * SECOND, 5 * SECOND, clock::get, warnings::add);

        List<String> received = new ArrayList<>();
        // 100 rapid normal system messages must never be throttled or dropped
        for (int i = 0; i < 100; i++) {
            String msg = "Player chat " + i;
            assertTrue(guard.dispatch(() -> received.add(msg)));
        }
        assertEquals(100, received.size());
        assertTrue(warnings.isEmpty());

        // First-time script error originating OUTSIDE __on_system_message (multi-line errorSnooper + summary)
        List<String> receivedErrors = new ArrayList<>();
        guard.runInErrorReport(() -> {
            assertTrue(guard.dispatch(() -> receivedErrors.add("Error line 1: java.lang.IllegalArgumentException")));
            assertTrue(guard.dispatch(() -> receivedErrors.add("snippet line 1")));
            assertTrue(guard.dispatch(() -> receivedErrors.add("snippet line 2 HERE>> dc_send_message(...)")));
            assertTrue(guard.dispatch(() -> receivedErrors.add("Callback failed")));
        });
        assertEquals(4, receivedErrors.size());
        assertTrue(warnings.isEmpty());
    }

    @Test
    void synchronousSystemMessageErrorFeedbackLoopTerminatesCleanly() {
        AtomicLong clock = new AtomicLong(0L);
        List<String> warnings = Collections.synchronizedList(new ArrayList<>());
        SystemMessageLoopGuard guard = new SystemMessageLoopGuard(5, 2 * SECOND, 5 * SECOND, clock::get, warnings::add);

        List<String> sentToDiscord = new ArrayList<>();
        MessageableValue<Object> target = createTestMessageable(sentToDiscord);
        Messages messagesFn = new Messages();

        List<String> consoleLog = new ArrayList<>();
        AtomicInteger handlerInvocations = new AtomicInteger();

        // Simulate MinecraftServer.sendSystemMessage -> MiscEvents.SYSTEM_MESSAGE -> synchronous __on_system_message
        class Harness {
            void sendSystemMessage(String message) {
                consoleLog.add(message);
                guard.dispatch(() -> {
                    handlerInvocations.incrementAndGet();
                    try {
                        messagesFn.dc_send_message(null, target, StringValue.of(message));
                    } catch (RuntimeException e) {
                        // Simulate CarpetScriptHost.handleExpressionException printing multi-line error to system chat
                        guard.runInErrorReport(() -> {
                            sendSystemMessage("Internal error while evaluating: " + e);
                            sendSystemMessage("    dc_send_message(global_log, text);");
                            sendSystemMessage("Callback failed");
                        });
                    }
                });
            }
        }

        Harness harness = new Harness();
        String overlong = "x".repeat(2001);
        harness.sendSystemMessage(overlong);

        // Original message + 3 error lines were printed to Minecraft console
        assertEquals(4, consoleLog.size());
        assertTrue(consoleLog.get(1).contains("IllegalArgumentException"));
        // Handler ran ONLY ONCE — no infinite recursion!
        assertEquals(1, handlerInvocations.get());
        // Single deduplicated warning for the entire 3-line error report
        assertEquals(1, warnings.size());
        assertTrue(sentToDiscord.isEmpty());

        // Subsequent normal message still works cleanly
        harness.sendSystemMessage("hello world");
        assertEquals(2, handlerInvocations.get());
        assertEquals(List.of("hello world"), sentToDiscord);
    }

    @Test
    void asyncTaskSystemMessageErrorFeedbackLoopTerminatesCleanlyAndCleansPooledThreads() throws Exception {
        AtomicLong clock = new AtomicLong(0L);
        List<String> warnings = Collections.synchronizedList(new ArrayList<>());
        SystemMessageLoopGuard guard = new SystemMessageLoopGuard(5, 2 * SECOND, 5 * SECOND, clock::get, warnings::add);

        List<String> sentToDiscord = Collections.synchronizedList(new ArrayList<>());
        MessageableValue<Object> target = createTestMessageable(sentToDiscord);
        Messages messagesFn = new Messages();

        List<String> consoleLog = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger handlerInvocations = new AtomicInteger();
        AtomicInteger tasksSpawned = new AtomicInteger();
        List<CompletableFuture<Void>> spawnedTasks = Collections.synchronizedList(new ArrayList<>());

        // Single-threaded pool also verifies pooled worker thread ThreadLocal cleanup!
        ExecutorService scarpetWorkerPool = Executors.newSingleThreadExecutor();
        try {
            class AsyncHarness {
                void sendSystemMessage(String message) {
                    consoleLog.add(message);
                    guard.dispatch(() -> {
                        handlerInvocations.incrementAndGet();
                        tasksSpawned.incrementAndGet();
                        CompletableFuture<Void> future = CompletableFuture.supplyAsync(
                                guard.wrapAsyncSupplier(() -> {
                                    try {
                                        messagesFn.dc_send_message(null, target, StringValue.of(message));
                                    } catch (RuntimeException e) {
                                        guard.runInErrorReport(() -> {
                                            sendSystemMessage("Internal error while evaluating: " + e);
                                            sendSystemMessage("    task(_(outer(text)) -> (");
                                            sendSystemMessage("        HERE>> dc_send_message(global_log, text);");
                                            sendSystemMessage("    ));");
                                            sendSystemMessage("Thread failed\n");
                                        });
                                    }
                                    return null;
                                }),
                                scarpetWorkerPool
                        );
                        spawnedTasks.add(future);
                    });
                }
            }

            AsyncHarness harness = new AsyncHarness();
            harness.sendSystemMessage("y".repeat(2001));

            assertEquals(1, spawnedTasks.size());
            spawnedTasks.getFirst().get(5, TimeUnit.SECONDS);

            // Original message + 5 error lines reached server console
            assertEquals(6, consoleLog.size());
            assertTrue(consoleLog.get(1).contains("IllegalArgumentException"));
            // Handler and task ran ONLY ONCE — async infinite loop stopped immediately!
            assertEquals(1, handlerInvocations.get());
            assertEquals(1, tasksSpawned.get());
            // Only ONE deduplicated warning across all 5 error lines
            assertEquals(1, warnings.size());
            assertFalse(guard.isInSystemMessageDispatch());

            // Verify normal message after the error still succeeds via the same worker pool
            harness.sendSystemMessage("recovery message");
            assertEquals(2, spawnedTasks.size());
            spawnedTasks.get(1).get(5, TimeUnit.SECONDS);
            assertEquals(List.of("recovery message"), sentToDiscord);

            // Verify an UNRELATED task on the SAME pooled worker thread (spawned outside __on_system_message)
            // STILL reports its error to __on_system_message (ThreadLocal was cleanly removed!)
            CompletableFuture<Void> unrelatedTask = CompletableFuture.supplyAsync(
                    guard.wrapAsyncSupplier(() -> {
                        guard.runInErrorReport(() -> harness.sendSystemMessage("Error from unrelated command task"));
                        return null;
                    }),
                    scarpetWorkerPool
            );
            unrelatedTask.get(5, TimeUnit.SECONDS);
            assertEquals(3, spawnedTasks.size());
            spawnedTasks.get(2).get(5, TimeUnit.SECONDS);
            assertEquals(List.of("recovery message", "Error from unrelated command task"), sentToDiscord);
        } finally {
            scarpetWorkerPool.shutdownNow();
        }
    }

    @Test
    void realScarpetAsyncTaskAndErrorSnooperMixinsStopUnguardedLogLoopEndToEnd() throws Exception {
        // Exercises the REAL ThreadValueMixin & ExpressionExceptionMixin transformed by Fabric Loader!
        String unguardedLogScript = """
                __on_system_message(text, type) -> (
                    task(_(outer(text)) -> (
                        dc_send_message(text);
                    ));
                );
                """;

        List<String> sentToDiscord = Collections.synchronizedList(new ArrayList<>());
        List<String> consoleLog = Collections.synchronizedList(new ArrayList<>());
        MessageableValue<Object> target = createTestMessageable(sentToDiscord);
        Messages messagesFn = new Messages();

        AtomicInteger handlerInvocations = new AtomicInteger();
        AtomicBoolean snooperObservedErrorReportFlag = new AtomicBoolean(false);
        AtomicBoolean snooperObservedDispatchDepth = new AtomicBoolean(false);
        CountDownLatch errorReportedLatch = new CountDownLatch(1);
        CountDownLatch recoverySentLatch = new CountDownLatch(1);

        AtomicReference<FunctionValue> onSystemMessageRef = new AtomicReference<>();
        AtomicReference<Context> ctxRef = new AtomicReference<>();
        AtomicReference<Expression> exprRef = new AtomicReference<>();

        ScriptServer scriptServer = new ScriptServer() {
            @Override
            public Path resolveResource(String suffix) {
                return Path.of(suffix);
            }
        };

        class LoopTestHost extends ScriptHost {
            LoopTestHost() {
                super(null, scriptServer, false, null, Expression.LoadOverride.DEFAULT);
            }

            void sendSystemMessage(String message) {
                consoleLog.add(message);
                SystemMessageLoopGuard.INSTANCE.dispatch(() -> {
                    handlerInvocations.incrementAndGet();
                    onSystemMessageRef.get().execute(
                            ctxRef.get(),
                            Context.VOID,
                            exprRef.get(),
                            Token.NONE,
                            List.of(StringValue.of(message), Value.NULL),
                            null
                    );
                });
            }

            @Override
            public synchronized void handleExpressionException(String msg, ExpressionException exc) {
                // Triggers ExpressionException.makeMessage -> ErrorSnooper (wrapped by ExpressionExceptionMixin!)
                String rendered = exc.getMessage();
                sendSystemMessage(msg + rendered);
                errorReportedLatch.countDown();
            }

            @Override
            protected Module getModuleOrLibraryByName(String name) {
                return null;
            }

            @Override
            protected void runModuleCode(Context c, Module module) {
            }

            @Override
            protected ScriptHost duplicate() {
                return this;
            }
        }

        LoopTestHost host = new LoopTestHost();
        host.errorSnooper = (e, tok, c, message) -> {
            snooperObservedErrorReportFlag.set(SystemMessageLoopGuard.INSTANCE.isInErrorReport());
            snooperObservedDispatchDepth.set(SystemMessageLoopGuard.INSTANCE.isInSystemMessageDispatch());
            host.sendSystemMessage(message);
            return List.of();
        };

        try {
            Expression expr = new Expression(unguardedLogScript);
            expr.asATextSource();
            expr.addImpureFunction("dc_send_message", args -> {
                messagesFn.dc_send_message(null, target, args.getFirst());
                recoverySentLatch.countDown();
                return Value.NULL;
            });

            Context ctx = new Context(host);
            expr.executeAndEvaluate(ctx, false, Expression.LoadOverride.DEFAULT, s -> {});
            exprRef.set(expr);
            ctxRef.set(ctx);
            onSystemMessageRef.set(host.getFunction("__on_system_message"));
            assertNotNull(onSystemMessageRef.get());

            // Trigger the EXACT Issue #60 scenario through REAL Scarpet task(...) + ThreadValueMixin!
            host.sendSystemMessage("q".repeat(2001));

            assertTrue(errorReportedLatch.await(5, TimeUnit.SECONDS), "Real Scarpet task should report IllegalArgumentException");
            assertTrue(snooperObservedErrorReportFlag.get(), "ExpressionExceptionMixin must mark ErrorSnooper as inErrorReport");
            assertTrue(snooperObservedDispatchDepth.get(), "ThreadValueMixin must propagate dispatchDepth to Scarpet task worker");

            // Give any hypothetical runaway task a brief window; count must stay strictly 1!
            Thread.sleep(100);
            assertEquals(1, handlerInvocations.get(), "Unguarded async task loop must terminate after 1 invocation");
            assertTrue(consoleLog.stream().anyMatch(line -> line.contains("IllegalArgumentException")));
            assertTrue(sentToDiscord.isEmpty());

            // Subsequent normal message still flows cleanly through the same real Scarpet task(...)
            host.sendSystemMessage("normal after loop");
            assertTrue(recoverySentLatch.await(5, TimeUnit.SECONDS));
            assertEquals(List.of("normal after loop"), sentToDiscord);
        } finally {
            host.onClose();
        }
    }

    @Test
    void concurrentNormalSystemMessageIsNotBlockedWhileAsyncHandlerTaskIsInFlight() throws Exception {
        SystemMessageLoopGuard guard = new SystemMessageLoopGuard(5, 2 * SECOND, 5 * SECOND, System::nanoTime, msg -> {});
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch taskStarted = new CountDownLatch(1);
        CountDownLatch allowTaskFinish = new CountDownLatch(1);
        AtomicInteger dispatchedCount = new AtomicInteger();

        try {
            AtomicReference<CompletableFuture<Void>> inFlight = new AtomicReference<>();
            assertTrue(guard.dispatch(() -> {
                dispatchedCount.incrementAndGet();
                inFlight.set(CompletableFuture.supplyAsync(guard.wrapAsyncSupplier(() -> {
                    taskStarted.countDown();
                    try {
                        assertTrue(allowTaskFinish.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return null;
                }), executor));
            }));

            assertTrue(taskStarted.await(5, TimeUnit.SECONDS));
            // While worker thread is actively inside an async task with depth=1,
            // another unrelated message on the server thread MUST NOT be blocked!
            assertTrue(guard.dispatch(dispatchedCount::incrementAndGet));
            assertEquals(2, dispatchedCount.get());

            allowTaskFinish.countDown();
            inFlight.get().get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void scheduledCallAndNestedTaskPropagateSystemMessageDispatchDepth() throws Exception {
        List<String> warnings = Collections.synchronizedList(new ArrayList<>());
        SystemMessageLoopGuard guard = new SystemMessageLoopGuard(5, 2 * SECOND, 5 * SECOND, System::nanoTime, warnings::add);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        AtomicInteger invocations = new AtomicInteger();

        try {
            AtomicReference<Runnable> scheduledCallback = new AtomicReference<>();
            assertTrue(guard.dispatch(() -> {
                invocations.incrementAndGet();
                int capturedDepth = guard.currentDispatchDepth();
                scheduledCallback.set(() -> guard.runWithDispatchDepth(capturedDepth, () -> {
                    CompletableFuture<Void> nested = CompletableFuture.supplyAsync(guard.wrapAsyncSupplier(() -> {
                        guard.runInErrorReport(() ->
                                assertFalse(guard.dispatch(invocations::incrementAndGet))
                        );
                        return null;
                    }), executor);
                    nested.join();
                }));
            }));

            assertEquals(0, guard.currentDispatchDepth());
            scheduledCallback.get().run();

            assertEquals(1, invocations.get());
            assertEquals(1, warnings.size());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void decoupledQueueErrorLoopTripsCircuitBreakerPreservesNormalMessagesAndRecoversAfterCooldown() {
        AtomicLong clock = new AtomicLong(-1_000_000_000L); // Negative nanoTime tests overflow/sign safety!
        List<String> warnings = Collections.synchronizedList(new ArrayList<>());
        SystemMessageLoopGuard guard = new SystemMessageLoopGuard(5, 2 * SECOND, 5 * SECOND, clock::get, warnings::add);

        List<String> sentToDiscord = new ArrayList<>();
        MessageableValue<Object> target = createTestMessageable(sentToDiscord);
        Messages messagesFn = new Messages();

        Queue<String> queue = new ArrayDeque<>();
        AtomicInteger handlerCalls = new AtomicInteger();
        AtomicInteger errorReportsEmitted = new AtomicInteger();

        // Seed decoupled queue with an overlong message via __on_system_message
        assertTrue(guard.dispatch(() -> {
            handlerCalls.incrementAndGet();
            queue.add("z".repeat(2001));
        }));

        // Simulate __on_tick consuming queue with NO causal link to __on_system_message
        int tickGuard = 0;
        while (!queue.isEmpty() && tickGuard < 50) {
            tickGuard++;
            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(50));
            String next = queue.poll();
            try {
                messagesFn.dc_send_message(null, target, StringValue.of(next));
            } catch (RuntimeException e) {
                errorReportsEmitted.incrementAndGet();
                guard.runInErrorReport(() -> {
                    // Multi-line error report counts as ONE report against the circuit breaker
                    guard.dispatch(() -> {
                        handlerCalls.incrementAndGet();
                        queue.add("Internal error: " + e);
                    });
                    guard.dispatch(handlerCalls::incrementAndGet);
                });
            }
        }

        // Loop MUST terminate well before tickGuard=50:
        // 5 error reports allowed, 6th trips circuit breaker -> queue drains and stops!
        assertTrue(queue.isEmpty(), "Decoupled error feedback loop must terminate cleanly");
        assertEquals(6, errorReportsEmitted.get());
        assertEquals(1, warnings.size());
        assertTrue(warnings.getFirst().contains("Detected rapid Scarpet error loop"));

        // While circuit breaker is open during cooldown, Scarpet errors are suppressed...
        clock.addAndGet(SECOND);
        AtomicInteger suppressedErrorCalls = new AtomicInteger();
        guard.runInErrorReport(() -> assertFalse(guard.dispatch(suppressedErrorCalls::incrementAndGet)));
        assertEquals(0, suppressedErrorCalls.get());

        // ...but normal non-error system messages STILL dispatch without interruption!
        AtomicInteger normalCalls = new AtomicInteger();
        assertTrue(guard.dispatch(normalCalls::incrementAndGet));
        assertEquals(1, normalCalls.get());

        // After cooldown elapses (5s total), Scarpet error reporting recovers automatically
        clock.addAndGet(4 * SECOND);
        AtomicInteger recoveredErrorCalls = new AtomicInteger();
        guard.runInErrorReport(() -> assertTrue(guard.dispatch(recoveredErrorCalls::incrementAndGet)));
        assertEquals(1, recoveredErrorCalls.get());
    }

    @Test
    void bundledExampleScriptsExecuteSafelyForBlankOverlongAndErrorCases() throws Exception {
        verifyExampleScript("e_log.sc");
        verifyExampleScript("e_chat.sc");
    }

    private static void verifyExampleScript(String scriptName) throws Exception {
        Path projectDir = Path.of(System.getProperty("discarpet.projectDir", "."));
        Path scriptPath = projectDir.resolve(Path.of("runTest", "world", "scripts", scriptName));
        String source = Files.readString(scriptPath);

        List<String> sentMessages = Collections.synchronizedList(new ArrayList<>());
        List<String> loggedErrors = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean failNextSendWithDiscordException = new AtomicBoolean(false);
        AtomicReference<CountDownLatch> sendLatch = new AtomicReference<>(new CountDownLatch(0));
        AtomicReference<CountDownLatch> errorLogLatch = new AtomicReference<>(new CountDownLatch(0));
        MessageableValue<Object> channelTarget = createTestMessageable(sentMessages);
        Messages messagesFn = new Messages();

        ScriptServer scriptServer = new ScriptServer() {
            @Override
            public Path resolveResource(String suffix) {
                return Path.of(suffix);
            }
        };
        ScriptHost host = new ScriptHost(null, scriptServer, false, null, Expression.LoadOverride.DEFAULT) {
            @Override
            protected Module getModuleOrLibraryByName(String name) {
                return null;
            }

            @Override
            protected void runModuleCode(Context c, Module module) {
            }

            @Override
            protected ScriptHost duplicate() {
                return this;
            }
        };

        try {
            Expression expr = new Expression(source);
            expr.asATextSource();
            expr.addImpureFunction("import", args -> Value.NULL);
            expr.addImpureFunction("env", args -> StringValue.of("test-channel-id"));
            expr.addImpureFunction("dc_channel_from_id", args -> new StringValue("test-channel") {
                @Override
                public Value in(Value value1) {
                    if ("server".equals(value1.getString())) {
                        return new StringValue("test-server") {
                            @Override
                            public Value in(Value prop) {
                                return "members".equals(prop.getString()) ? ListValue.of() : Value.NULL;
                            }
                        };
                    }
                    return StringValue.of("test-channel-id");
                }
            });
            expr.addImpureFunction("dc_send_message", args -> {
                if (failNextSendWithDiscordException.getAndSet(false)) {
                    throw DiscordThrowables.genericMessage("Simulated Discord API error");
                }
                messagesFn.dc_send_message(null, channelTarget, args.get(1));
                sendLatch.get().countDown();
                return Value.NULL;
            });
            expr.addImpureFunction("logger", args -> {
                loggedErrors.add(args.getLast().getString());
                errorLogLatch.get().countDown();
                return Value.NULL;
            });
            expr.addImpureFunction("print", args -> Value.NULL);
            expr.addImpureFunction("player", args -> ListValue.of());
            expr.addImpureFunction("format", args -> args.isEmpty() ? StringValue.EMPTY : args.getFirst());

            Context ctx = new Context(host);
            expr.executeAndEvaluate(ctx, false, Expression.LoadOverride.DEFAULT, s -> {});

            FunctionValue onSystemMessage = host.getFunction("__on_system_message");
            assertNotNull(onSystemMessage, scriptName + " must define __on_system_message");

            // 1. Blank and whitespace-only system messages must be skipped without calling dc_send_message
            onSystemMessage.execute(ctx, Context.VOID, expr, Token.NONE, List.of(StringValue.of(""), Value.NULL), null);
            onSystemMessage.execute(ctx, Context.VOID, expr, Token.NONE, List.of(StringValue.of("   \t\n  "), Value.NULL), null);
            assertTrue(sentMessages.isEmpty(), scriptName + " must skip blank messages");

            // 2. Normal message is delivered intact
            sendLatch.set(new CountDownLatch(1));
            onSystemMessage.execute(ctx, Context.VOID, expr, Token.NONE, List.of(StringValue.of("Hello server"), Value.NULL), null);
            assertTrue(sendLatch.get().await(5, TimeUnit.SECONDS), scriptName + " should send normal message");
            assertEquals("Hello server", sentMessages.getLast());

            // 3. Overlong >2000-char message is safely truncated to 2000 chars and does NOT throw IllegalArgumentException
            sendLatch.set(new CountDownLatch(1));
            String overlong = "x".repeat(2500);
            onSystemMessage.execute(ctx, Context.VOID, expr, Token.NONE, List.of(StringValue.of(overlong), Value.NULL), null);
            assertTrue(sendLatch.get().await(5, TimeUnit.SECONDS), scriptName + " should send truncated overlong message");
            String truncated = sentMessages.getLast();
            assertEquals(2000, truncated.length(), scriptName + " must cap sent message length at 2000");
            assertEquals("x".repeat(1997) + "...", truncated);

            // 4. Discord API exception is caught by try(..., 'discord_exception', logger(...)) instead of propagating uncaught
            failNextSendWithDiscordException.set(true);
            errorLogLatch.set(new CountDownLatch(1));
            onSystemMessage.execute(ctx, Context.VOID, expr, Token.NONE, List.of(StringValue.of("Trigger error"), Value.NULL), null);
            assertTrue(errorLogLatch.get().await(5, TimeUnit.SECONDS), scriptName + " should catch discord_exception and log via logger()");
            assertFalse(loggedErrors.isEmpty());
            assertTrue(loggedErrors.getLast().contains("Simulated Discord API error"));
        } finally {
            host.onClose();
        }
    }
}
