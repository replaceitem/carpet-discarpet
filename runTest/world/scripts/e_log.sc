import('env','env');

__config() -> {
    'scope' -> 'global',
    'bot' -> 'mybot'
};

global_log = dc_channel_from_id(env('channelId'));

send_log(text) -> (
    message = str(text);
    // ignore blank messages (Discord rejects empty content)
    if (!message || message ~ '^\\s*$', return());
    // Discord messages are limited to 2000 characters
    if (length(message) > 2000, message = slice(message, 0, 1997) + '...');
    task(_(outer(message)) -> (
        try(
            dc_send_message(global_log, message),
            'discord_exception',
            logger('error', str('Failed to send log message to Discord: %s', _))
        );
    ));
);

// listens for system messages, and logs it
__on_system_message(text, type) -> (
    send_log(text);
);

// listens for triggered commands, and logs it
__on_player_command(player, command) -> (
    send_log(str('%s ran `%s`', player, command));
);