### `__on_system_message(text, type)`

Executes when a system message is sent, such as server chat and operator messages.


### {event inputs:}

|  Value | Type           | Description                                                                          |
|-------:|:---------------|:-------------------------------------------------------------------------------------|
| `text` | Formatted text | The text of the system message.                                                      |
| `type` | String, Null   | The type of the translation text key.<br>Returns `null` if `text` is a literal text. |

To extract components from `text` for further processing, you can get them by using `decode_json(encode_json(text))`

You can look up the types you can get from `type` with any lang file (e.g. `en_us.json`) from Minecraft's assets,
or by just printing it out and testing various chat message types.

Here are some example types:

|                      Type | Description            |
|--------------------------:|:-----------------------|
|          `chat.type.text` | Normal chat message    |
| `multiplayer.player.left` | Player left the game   |
|         `chat.type.admin` | Admin command executed |

!!! warning "Message length and error handling"
    System messages can be blank or exceed Discord's 2000-character message limit (for example, long command output or script error messages).
    Before passing `text` to [`dc_send_message`](/functions/send-message.md), truncate or split strings longer than 2000 characters, skip blank messages, and handle `discord_exception` with `try(...)` and `logger(...)` instead of `print(...)`.
    Discarpet guards against infinite recursion when `__on_system_message` (or a `task`/`schedule` it starts) emits system messages or errors, while still delivering normal script errors for debugging.