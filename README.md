# AutoLogin

AutoLogin is a headless ZenithProxy plugin for opt-in Minecraft server password authentication. It handles supported AuthMe dialogs and exact system messages, and can generate a unique password when an opted-in server presents a supported registration prompt.

| Minecraft | ZenithProxy Java release | Plugin JAR |
| --- | --- | --- |
| 26.3.0 | 3.8.2 | `AutoLogin-0.1.0+26.3.0.jar` |
| 1.21.11 | 3.4.7 | `AutoLogin-0.1.0+1.21.11.jar` |

Use Java 25 and a filesystem that supports POSIX permissions. Match the JAR to your ZenithProxy runtime. The native Zenith release channel does not load plugin JARs. The experimental native build creates a separate Linux x86-64 executable with AutoLogin bundled into the matching Zenith core. The standalone editor still uses the JVM JAR. See [TESTING.md](TESTING.md) for the tested images and build inputs.

## Setup

1. Stop the Zenith JVM, put one matching JAR in its `plugins/` directory, and restart it. Confirm Zenith logs `Loading Plugin: autologin`.
2. Use the **local Zenith terminal**. `autologin status` displays the upstream login UUID and requested `host:port` while connected. The account key comes from Zenith's original upstream login profile. A controller, spectator, or a UUID sent back by the server does not change that key.
3. Add and opt in a profile. The following values are placeholders:

   ```text
   autologin server add 00000000-0000-0000-0000-000000000000 minecraft.example.invalid:25565
   autologin server preset 00000000-0000-0000-0000-000000000000 minecraft.example.invalid:25565 authme-en
   autologin server dialogs 00000000-0000-0000-0000-000000000000 minecraft.example.invalid:25565 true
   autologin server login 00000000-0000-0000-0000-000000000000 minecraft.example.invalid:25565 true
   autologin enable
   ```

4. From the Zenith working directory, run the local editor as the user that runs Zenith. It asks for the password and optional email with echo off:

   ```sh
   java -jar plugins/AutoLogin-0.1.0+26.3.0.jar put 00000000-0000-0000-0000-000000000000 minecraft.example.invalid:25565
   ```

The editor also supports `password` or `email` to change one field (leave it empty to clear it), and `clear-active`, `clear-draft`, or `clear-pending` to remove those slots. It requires a local TTY for secret entry. Give profile identifiers as arguments; enter secrets only at the hidden prompts. Use the **primary** endpoint in the editor and in explicit terminal authorizations, even when connected through an alias.

## Registration and manual save

- Set `server register <account> <host:port> true` to opt in to registration. AutoLogin generates a password for a presented password-registration form if the profile has no active password or pending registration. It seals the generated credential as **pending** before sending it. An exact configured registration-success message promotes it. Finishing CONFIGURATION, joining the world, timing out, or disconnecting does not prove registration. If the server reports registration success and then asks for a login, AutoLogin may use the promoted password once.
- For explicit local submission, enable `server autosave <account> <host:port> true` and opt in to the corresponding login or registration action. Prepare a candidate with the hidden `draft` editor operation. `autologin status` shows the active prompt, account, primary endpoint, and the exact command, for example `autologin submit draft login <account> <host:port>`. Use it during the 30-second prompt. It authorizes one submission of the current draft for that action, profile, and connection. A draft edit, prompt replacement, reconfiguration, or disconnect invalidates that authorization. An encrypted draft holds automatic dispatch until it is consumed or cleared.
- AutoLogin consumes the draft when preparing dispatch and stages the candidate in memory. A matching success message can update the active slot. Failure, timeout, or disconnect leaves the old active credential intact. If dispatch is canceled after draft consumption, enter a new draft before trying again.
- If a generated registration remains pending and the server later shows a login prompt, use `autologin submit pending login <account> <host:port>` to authorize one check. This requires login and autosave opt-in. Only a matching login-success message activates the pending password. AutoLogin will not generate a replacement while the pending slot exists.
- Controller and spectator sessions can represent a different player from the active upstream account. Zenith's packet-body logger can also see downstream credentials before a normal plugin packet handler. AutoLogin therefore saves only locally authorized input. It notices a competing command name or custom action ID during an auth attempt so it can cancel its own work, without reading the command arguments or the dialog payload.
- An exact rejection prevents another automatic attempt with the same password on that profile for the life of the current Zenith process, including reconnects. Update the local credential, then wait for a fresh prompt on a new connection. There is no timed retry.

## Prompts and profiles

`authme-en` and `authme-tr` use exact English and Turkish literals from AuthMe source. The `openlogin-en`, `librelogin-en`, `limboauth-en` and `nlogin-en` presets use the English literals from the versions in [SOURCES.md](SOURCES.md). Use them only on known servers with those messages, commands, and the password/confirmation layout. For nLogin 2.0.25, finish its setup and configure its chat flow (`ui.show-dialogs: NONE`); AutoLogin does not handle nLogin dialogs. Use `none` and per-server triggers for customized messages. Trigger signals are `login-prompt`, `register-prompt`, `login-success`, `register-success`, and `failure`; matching is case- and whitespace-sensitive. AutoLogin uses non-overlay system chat and ignores player chat, disguised chat, titles and action bars. The nLogin preset can recognize its two exact prompt lines when they carry a fixed `/login ` or `/register ` suggestion. AutoLogin never runs that suggestion, and rejects arbitrary click actions. Use server messages that players cannot echo as system text.

Chat commands use `loginCommand`, `registerCommand`, and `registerLayout`. Layouts are `PASSWORD`, `PASSWORD_CONFIRM`, `PASSWORD_EMAIL`, `EMAIL_PASSWORD`, `EMAIL`, and `EMAIL_CONFIRM`. The shipped prompt literals require `login`, `register`, and the advertised password/confirmation registration layout. Use an exact custom prompt for other aliases or layouts. Command aliases do not change the dialog action allowlist or argument order.

With `authmeDialogs` enabled, AutoLogin reads inline AuthMe CONFIGURATION and GAME forms. It checks the phase, exact action or template, and text field keys before submitting. If the schema calls for email, configure one you control. AutoLogin treats a presented email field as required because the form may not distinguish optional from mandatory. For email-only registration, AuthMe may send the password to the configured address. Enter it locally after receiving it. AutoLogin has no mailbox or verification, recovery, CAPTCHA, or 2FA support. Registry-backed and unrecognized dialogs require manual handling. The referenced Zenith cores drop unhandled CONFIGURATION dialog packets, so a downstream client may never see a form; use a direct Minecraft client for that fallback.

`autologin help` shows the terminal command tree. `accounts`, `list`, `server show`, `alias list`, and `trigger list` show configuration data without vault contents. `alias add` grants credential use to another exact destination for one account; aliases are empty by default. Different ports and subdomains have separate profiles unless you explicitly alias them. `server delay` accepts 0–3000 ms (default 300). `config validate` checks the local file; `config reload` replaces the running configuration and cancels current prompt work. `disable` also takes effect in memory if saving the setting fails. `server remove` removes the opt-in; clear the vault slots with the editor if the credential should also be removed.

You can use [config.example.json](config.example.json) instead of the commands. Copy it to `plugins/autologin/config.json` with mode `0600`, leave the directory at `0700`, and reload. The sample has no active profile or secrets.

### Stable offline profiles

Zenith 3.4.7 generates a new UUID on each offline login. To keep a profile across reconnects, opt in to a separate account key such as `offline:ExactZenithName`. AutoLogin selects it only from the original session's locally authenticated offline identity, for the configured endpoint. Names are case-sensitive; a configuration cannot contain two offline spellings that differ only by case. Online authentication still uses its original UUID. If an offline key and a UUID key both match the same session, automation pauses until you remove the duplicate opt-in.

For an existing UUID credential, add the destination offline profile, then run `autologin offline migrate offline:ExactZenithName <host:port>` while the original offline session is connected to that primary endpoint. The terminal command moves only an active credential from that live UUID; it refuses pending/draft sources and occupied destinations. Remove the old UUID profile after the move. If the old random UUID session has already ended, enter the credential locally under the new key instead. Zenith 3.8.2 also supports setting a stable `offlineUUID` in its own configuration.

AutoLogin reads the original vault format and writes the namespaced format on its next vault update. Older builds cannot read the updated format.

## Security and compatibility

- AutoLogin stores fields in `plugins/autologin/vault.bin` using AES-256-GCM with a fresh random nonce on every write. `vault.key` and the vault use mode `0600`. File locks serialize editor and plugin writes, and replacements use atomic rename. Keep the key and vault private under the Zenith OS account. Encryption with a same-host key does not protect against root, another process under that OS account, or theft of both files.
- The configured server receives the credential. Offline-mode Minecraft can send it in plaintext over the network; hostname matching does not authenticate an offline server or pin its IP. Use a unique password and a trusted server and network route. Explicit aliases share the same credential across those destinations.
- The plugin refuses auth while Zenith packet logging is enabled. It uses upstream protocol packets and Zenith's signer for signable GAME commands, without passing credential packets through chat relay or outbound debug hooks. It suppresses direct echoes in the observed chat/title channels and disconnect reasons. A server or other local software with plaintext access can record or transform that data; AutoLogin cannot enforce their logging behavior. Keep packet capture, packet-body debugging, and other capture plugins off during authentication.
- Proxy versions, limbo transitions, TOTP, and customized channels can change what the client receives. See [TESTING.md](TESTING.md) for the exact combinations exercised at runtime, including where Zenith translated an older backend protocol.
