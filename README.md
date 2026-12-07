# AutoLogin

AutoLogin is a headless ZenithProxy plugin for opt-in Minecraft server password authentication. It handles supported AuthMe dialogs and exact system messages, and can generate a unique password when an opted-in server presents a supported registration prompt.

| Minecraft | ZenithProxy Java release | Plugin JAR |
| --- | --- | --- |
| 26.3.0 | 3.8.2 | `AutoLogin-0.1.0+26.3.0.jar` |
| 1.21.11 | 3.4.7 | `AutoLogin-0.1.0+1.21.11.jar` |

Use Java 25 and a filesystem that supports POSIX permissions. Match the JAR to your ZenithProxy runtime. The native Zenith release channel does not load plugin JARs; AutoLogin has no native build.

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

The editor also supports `password` or `email` to change one field (leave it empty to clear it), and `clear-active`, `clear-draft`, or `clear-pending` to remove those slots. It requires a local TTY for secret entry. Give profile identifiers as arguments; enter secrets only at the hidden prompts. When using a destination alias, use the **primary** endpoint in the editor.

## Registration and manual save

- Set `server register <account> <host:port> true` to opt in to registration. AutoLogin generates a password for a presented password-registration form if the profile has no active password or pending registration. It seals the generated credential as **pending** before sending it. An exact configured registration-success message promotes it. Finishing CONFIGURATION, joining the world, timing out, or disconnecting does not prove registration. If the server reports registration success and then asks for a login, AutoLogin may use the promoted password once.
- For explicit local submission, enable `server autosave <account> <host:port> true` and opt in to the corresponding login or registration action. Prepare a candidate with the hidden `draft` editor operation. In the Zenith terminal, use `autologin submit draft` while the expected prompt is active (30 seconds). This queues a one-time submission and consumes the draft on dispatch. AutoLogin stages it in memory and updates the active slot only after a matching success message; failure, timeout, or disconnect leaves the old active credential intact. A prepared draft holds automatic dispatch for that profile until consumed or cleared.
- If a generated registration remains pending and the server later shows a login prompt, you can authorize exactly one check with `autologin submit pending`. This requires login and autosave opt-in. AutoLogin activates the pending password only after a matching login-success message. It will not keep trying the pending password, and will not generate a replacement while that slot exists.
- AutoLogin never reads passwords or email from a controller, spectator, Discord, or ordinary chat. It can notice a competing auth command name or custom action ID during a prompt and cancel its own attempt. Submitting from another client does not enable autosave.
- An exact rejection prevents another automatic attempt with the same password on that profile for the life of the current Zenith process, including reconnects. Update the local credential, then wait for a fresh prompt on a new connection. There is no timed retry.

## Prompts and profiles

`authme-en` and `authme-tr` use exact English and Turkish literals from AuthMe source. Use `none` and per-server triggers for customized messages. Trigger signals are `login-prompt`, `register-prompt`, `login-success`, `register-success`, and `failure`; matching is case- and whitespace-sensitive. AutoLogin uses the raw non-overlay system chat packet. It ignores player chat, disguised chat, titles, action bars, clickable text, and text with player-name or other prefixes unless your exact local trigger is the actual literal system message. Use distinct prompts and results that a player cannot cause the server to echo as system text.

Chat commands use `loginCommand`, `registerCommand`, and `registerLayout`. Layouts are `PASSWORD`, `PASSWORD_CONFIRM`, `PASSWORD_EMAIL`, `EMAIL_PASSWORD`, `EMAIL`, and `EMAIL_CONFIRM`. Use an exact custom registration prompt for a layout other than the AuthMe preset's password/confirmation form. Command aliases do not change the dialog action allowlist or the order in a server-presented AuthMe dialog.

With `authmeDialogs` enabled, AutoLogin reads inline AuthMe CONFIGURATION and GAME forms. It checks the phase, exact action or template, and text field keys before submitting. If the schema calls for email, configure one you control. AutoLogin treats a presented email field as required because the form may not distinguish optional from mandatory. For email-only registration, AuthMe may send the password to the configured address. Enter it locally after receiving it. AutoLogin has no mailbox or verification, recovery, CAPTCHA, or 2FA support. Registry-backed and unrecognized dialogs require manual handling. The referenced Zenith cores drop unhandled CONFIGURATION dialog packets, so a downstream client may never see a form; use a direct Minecraft client for that fallback.

`autologin help` shows the terminal command tree. `accounts`, `list`, `server show`, `alias list`, and `trigger list` show configuration data without vault contents. `alias add` grants credential use to another exact destination for one account; aliases are empty by default. Different ports and subdomains have separate profiles unless you explicitly alias them. `server delay` accepts 0–3000 ms (default 300). `config validate` checks the local file; `config reload` replaces the running configuration and cancels current prompt work. `disable` also takes effect in memory if saving the setting fails. `server remove` removes the opt-in; clear the vault slots with the editor if the credential should also be removed.

You can use [config.example.json](config.example.json) instead of the commands. Copy it to `plugins/autologin/config.json` with mode `0600`, leave the directory at `0700`, and reload. The sample has no active profile or secrets.

## Security and compatibility

- AutoLogin stores fields in `plugins/autologin/vault.bin` using AES-256-GCM with a fresh random nonce on every write. `vault.key` and the vault use mode `0600`. File locks serialize editor and plugin writes, and replacements use atomic rename. Keep the key and vault private under the Zenith OS account. Encryption with a same-host key does not protect against root, another process under that OS account, or theft of both files.
- The configured server receives the credential. Offline-mode Minecraft can send it in plaintext over the network; hostname matching does not authenticate an offline server or pin its IP. Use a unique password and a trusted server and network route. Explicit aliases share the same credential across those destinations.
- The plugin refuses auth while Zenith packet logging is enabled. It uses upstream protocol packets and Zenith's signer for signable GAME commands, without passing credential packets through chat relay or outbound debug hooks. It suppresses direct echoes in the observed chat/title channels and disconnect reasons. A server or other local software with plaintext access can record or transform that data; AutoLogin cannot enforce their logging behavior. Keep packet capture, packet-body debugging, and other capture plugins off during authentication.
- Zenith 3.4.7 creates a new offline UUID on each connection. AutoLogin scopes that build by the actual UUID too, so a saved profile will not follow an offline username across reconnects. On the target 26.3.0 release, Zenith supports configuring a stable offline UUID. No automatic name-based sharing.
- LibreLogin, LimboAuth, nLogin and OpeNLogin have no built-in presets. Their prompts, channels and registration layouts vary. Custom exact literals work only if your server emits supported system chat packets and accepts the selected command and argument order. See [SOURCES.md](SOURCES.md) and [TESTING.md](TESTING.md) for source and verification details.
