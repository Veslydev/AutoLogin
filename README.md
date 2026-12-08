# AutoLogin

Log in once through ZenithProxy. AutoLogin can save the password for that account and server, then authenticate on reconnect without a Minecraft client attached.

```mermaid
flowchart TD
    P[Known server prompts for authentication] --> M[Manual login or register]
    M --> E{Authorized controller or opted-in local terminal?}
    E -- No --> N[No save]
    E -- Yes --> S{Server confirms success?}
    S -- No --> N
    S -- Yes --> V[Encrypted vault for this account and server]
    V --> R[Automatic login on the next matching reconnect]
```

## Quick start

1. Run Java 25 on a POSIX filesystem. Put the matching JAR in Zenith's `plugins/` folder and restart: **26.3.0** for Zenith **3.8.2**, or **1.21.11** for Zenith **3.4.7**. The optional Linux native executable bundles the plugin; it does not load JARs dynamically.
2. Connect to your server and run `autologin status` in the **local Zenith terminal**. Copy the original upstream UUID or the displayed `offline:Name` and the exact `host:port`.
3. Use the terminal commands below, substituting those values. Or edit [config.example.json](config.example.json) and install it as `plugins/autologin/config.json` (mode `0600`, directory mode `0700`), then run `autologin config reload`.

```text
autologin server add <account> <host:port>
autologin server preset <account> <host:port> authme-en
autologin server dialogs <account> <host:port> true
autologin server login <account> <host:port> true
autologin enable
```

4. Choose **one** AutoSave mode below. Wait for the server prompt, then log in or register once. Keep `register` off if you want to choose the password yourself; that switch controls automatic registration.

## Who can save?

```mermaid
flowchart LR
    C[Active Minecraft controller] --> A{Verified UUID or trusted loopback mode?}
    A -- Granted for this profile --> V[May save after success]
    A -- Otherwise --> N[No save]
    O[Other controller or spectator] --> N
```

| Input | Eligible to save? |
| --- | --- |
| Verified active controller with its UUID authorized | Yes, on the profile's exact destination |
| Explicitly opted-in trusted local/offline controller | Yes, on the exact destination with a loopback-only Zenith listener |
| Opted-in local Zenith terminal `say` | Yes, for the expected auth command |
| Other controller, spectator, Discord, or ordinary chat | No |
| Unknown, untrusted, or aliased destination | No |

### Verified controller

Keep Zenith `server.verifyUsers: true`. Authorize the UUID shown under **Verified GAME controller** in `autologin status`. Add to the profile:

```json
{"autosaveController":"26ebabd9-afb6-4d59-8757-d8202e42c906"}
```

Terminal equivalent: `autologin server controller-autosave <account> <host:port> <verified-uuid>`. Replace the fixture UUID with your own. Type the normal Minecraft command or use a supported AuthMe GAME dialog.

### Trusted local/offline controller

An **upstream offline account** means Zenith uses an offline identity when it connects to the Minecraft server. **Downstream `server.verifyUsers: false`** means Zenith does not verify the identity of the Minecraft client connecting to Zenith; neither the claimed name, UUID, nor whitelist proves who it is.

For your own offline controller on the same trusted machine, bind Zenith's downstream listener to `127.0.0.1` or `::1` and connect over loopback. This mode requires an offline upstream account and the explicit profile setting below; it works with the whitelist off. Do not expose that listener through a public forwarder or use it on a shared machine where other local users can connect. AutoLogin checks the actual bind and socket addresses. It does not change Zenith's settings or treat this controller as verified.

```json
{"trustedLocalAutosave":true}
```

Terminal equivalent: `autologin server trusted-local-autosave <account> <host:port> true`.

### Local Zenith terminal

Set `interactiveTerminal.alwaysOnCompletions: false` in Zenith and restart. Add to the AutoLogin profile:

```json
{"terminalAutosave":true}
```

Terminal equivalent: `autologin server terminal-autosave <account> <host:port> true`. Once `autologin status` works and shows an expected prompt, use `say /login <password>` or `say /register <password> <confirm>`. The built-in `m` and `sendMessage` aliases also work. AutoLogin marks recognized auth input sensitive so Zenith does not relay it to Discord, and refuses it outside an eligible flow instead of echoing it. The stock terminal keeps a session history in memory; do not use terminal completion on a credential line. The typed text can still be visible on-screen or recorded by an external console. The hidden local editor is safer.

## Prompts and limits

- Exact system-chat prompts and success messages are the default. For an alternate server command, set `loginCommand` and `registerCommand` (for example `l` and `reg`) and add matching custom prompts. `trigger contains-add` or `partialPrompts` opt in to bounded whole-word or phrase matching for prompts only, such as `введите пароль` or `parolanızı girin`. Success and failure still use exact text.
- **Manual CONFIGURATION controller capture is unsupported.** Both pinned Zenith cores drop AuthMe's upstream show-dialog packet before downstream forwarding in this phase. Supported AuthMe **GAME** dialogs work; stored credentials still work for headless CONFIGURATION auth.
- No AutoSave on failure, expiry, disconnect before success, controller change, or reconfiguration. AutoSave refuses while Zenith packet logging is enabled. To change a saved password manually, disable automatic login for that profile first so the existing credential is not sent before you can type.
- Use `autologin help` for settings and commands. The hidden editor remains available: `java -jar plugins/AutoLogin-0.1.1+26.3.0.jar put <account> <host:port>`. For the optional local draft workflow, use the editor's `draft` operation, enable the profile's `autosave` switch, and run `autologin submit draft login <account> <host:port>` at a prompt. See [TESTING.md](TESTING.md) for tested versions, commands, and checksums, and [SOURCES.md](SOURCES.md) for source and packaging details.

### Same-connection login after logout

For `authme-en`, the exact GAME system message `Logged out successfully!` reopens the login window after a verified login on the profile's exact `host:port`. AutoLogin waits for the next configured login prompt and uses the saved password if `login` is enabled. The server can log you out without a local `/logout` command. Player chat, action bars, repeated prompts, and aliases cannot rearm login.

On a customized backend, add the exact message to the profile's `triggers`:

```json
{"signal":"LOGOUT_SUCCESS","text":"Logged out successfully!"}
```

AuthMe's exact session-restoration message (`Logged-in due Session Reconnection.` in English) can also establish that the server has authenticated the account before AutoLogin has sent a password. It does not save or validate a password. Other backends need an exact `SESSION_RESTORED` trigger for this path; silent authentication cannot establish it.

Each logout gives one login attempt within 30 seconds. The connection allows up to three re-logins, with a five-second cooldown after each successful re-login. Wrong passwords and competing manual submissions stop the automated flow. Reconnect if the window, cooldown, or cap prevents a re-login. Registration and CONFIGURATION keep their existing limits.

## Password safety

The vault uses AES-256-GCM with atomic writes. The same-host key and vault use mode `0600`; someone who can read both files can recover the credentials. The destination receives the password and can log it. Offline-mode Minecraft can send it in plaintext over the network. Use a unique password and a trusted route. Keep packet dumps and console transcript recording off when entering credentials.

## Release

Branch pushes and pull requests run CI and never publish a release. For a new release, open a PR with the version bump:

```sh
version=1.2.3  # Use 1.2.3-rc.1 for a prerelease.
sed -i "s/^plugin_version=.*/plugin_version=$version/" gradle.properties
git add gradle.properties
git commit -m "Bump AutoLogin to $version"
```

After merging the bump, tag the `main` commit that contains it. The tag must match `plugin_version` exactly with a `v` prefix:

```sh
git switch main
git pull --ff-only origin main
version=$(sed -n 's/^plugin_version=//p' gradle.properties)
git tag -a "v$version" -m "AutoLogin $version"
git push origin "refs/tags/v$version"
```

`vX.Y.Z` creates a normal release; `vX.Y.Z-<prerelease>` creates a prerelease. Zenith reads the numeric version from the plugin descriptor; the JAR also records the full release version and source commit. The workflow verifies both JVM JARs and `SHA256SUMS` before publishing the draft. A matching published release needs no action. For a failed run, rerun **all jobs**; investigate any existing draft or conflicting assets before retrying.

Verify a release in an empty directory:

```sh
gh release download "v$version" -R Veslydev/AutoLogin
sha256sum -c --strict SHA256SUMS
```

Run `gh workflow run release.yml --ref main` to build and stage the package without publishing. Download `AutoLogin-release-package-<attempt>` from that run and check `SHA256SUMS` the same way. Native executables remain private CI artifacts pending redistribution review.
