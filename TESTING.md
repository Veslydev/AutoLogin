# Verification

Verification: 2026-12-07 and 2026-12-08, Linux, Eclipse Temurin 25.0.5+8, Gradle 9.7.0. Minecraft connections used IPv4 loopback and synthetic identities and credentials. Each Zenith process ran in a temporary working directory. The real backends used disposable offline-mode worlds and databases. No production instance was modified or contacted.

## JVM results

| Run | Result |
| --- | --- |
| [Private CI 47944847014](https://github.com/Veslydev/AutoLogin/actions/runs/47944847014), CI pin fix | Both matrix jobs succeeded and uploaded their artifacts. The prior run, [47919873287](https://github.com/Veslydev/AutoLogin/actions/runs/47919873287), failed before Gradle because Temurin published the build as `25.0.5+8.0.LTS`, not `25.0.5+8`. |
| [Private CI 47948096361](https://github.com/Veslydev/AutoLogin/actions/runs/47948096361), follow-up code | Both matrix jobs succeeded; `upload-artifact` succeeded for both and both artifacts were downloaded and inspected. Each matrix job passed 32 tests and skipped the optional external backend test. |
| [Private CI 47956430277](https://github.com/Veslydev/AutoLogin/actions/runs/47956430277), nLogin and native verification changes | Both JVM jobs succeeded and both artifacts downloaded. Each ran **34 passing tests and one optional backend skip**. |
| Local Zenith 3.8.2 / Minecraft 26.3.0 JVM and standalone editor | **32 passed, 0 failed, 1 skipped** (optional external backend). A pseudo-TTY check also verified hidden entry, refusal of redirected secret input and absence of plaintext in the vault file. |
| Local Zenith 3.4.7 / Minecraft 1.21.11, Folia 1.21.11 build 14, AuthMe 6.0.1-b2770 Folia | **33 passed, 0 failed, 0 skipped.** GAME registration with `EMAIL_MANDATORY` and a fresh GAME login succeeded. The original upstream UUID changed, and both connections used the same explicit offline vault profile. |
| Local Zenith 3.4.7 / same Folia AuthMe fixture, prejoin enabled | **1 targeted pass.** Password-confirmation CONFIGURATION registration and a new CONFIGURATION login succeeded. |
| Local Zenith 3.4.7 / Minecraft 1.21.11, Paper 1.21.11 build 132, OpeNLogin 2.0.0-alpha.0 | **33 passed, 0 failed, 0 skipped.** The default English chat preset registered and logged in through a separate connection on a configured fixture. The first run exposed onboarding, and the next run exposed the default exclusive password limit of 15; the final preset generates a 14-character password. |
| Local Zenith 3.8.2 / Paper 26.3 build 273 / AuthMe 6.0.1-b2770 | **34 passed on each run.** Real registration and reconnect login in CONFIGURATION, then a separate run with GAME dialogs. |
| Local Zenith 3.8.2 / same Paper AuthMe fixture, wrong password | **1 targeted pass.** A third connection used a synthetic wrong password and received one `Wrong password!` disconnect; its vault entry was unchanged. The non-disconnect and reconnect retry-suppression cases are covered by the state-machine tests. |
| Local Zenith 3.4.7 / Paper 1.21.11 build 132 / AuthMe 6.0.1-b2770 Paper, email-only | **1 targeted pass.** CONFIGURATION email and confirmation accepted. A loopback SMTP sink accepted and discarded the synthetic message; AutoLogin created no password and activated none. |
| Local Zenith 3.4.7 / Paper 1.21.4 build 232 / LibreLogin 0.24.0 | **1 targeted pass.** Actual registration and login through Zenith's ViaVersion translation to protocol 769. The same LibreLogin version on Paper 1.21.11 disconnected with `IllegalStateException: void future`. |
| Local Zenith 3.4.7 / Velocity 3.4.0-SNAPSHOT b438 / LimboAPI 1.1.26 / LimboAuth 1.1.14 / Paper 1.21.1 b133 lobby | **1 targeted pass.** Registration and reconnect login through translated protocol 767, with a short LimboAuth session cache to force a new login. Velocity 4.3.1 could load LimboAPI 1.2.0 and present the prompt, but old LimboAuth errored `NoSuchMethodError: Ratelimiter.attempt(InetAddress)` on submission; no compatibility claim for that combination. |
| Local Zenith 3.4.7 / Paper 1.21.11 build 132 / nLogin 2.0.25 | **1 targeted pass.** Completed the vendor's first-run onboarding, declined automatic updates and extra integrations, disabled dialogs, and verified English GAME registration and login. The exact clickable suggestion was visible in a no-credential protocol capture; only the locally configured auth command was sent. |

The full JVM tests booted the official Zenith release and loaded AutoLogin. The loopback mock checked CONFIGURATION registration and GAME login with an upstream-supplied UUID that differed from the local account UUID. A separate mock test submitted a terminal-authorized draft through the GAME chat command and CONFIGURATION dialog paths; both left the active slot empty until success. The test checked the actual wire format and verified the synthetic password did not appear in Zenith output. Real tests checked exact outcome literals, active vault promotion, reported submission phase, and reconnect behavior. The previous [baseline verification](https://github.com/Veslydev/AutoLogin/blob/84ccb960fb1136ee86a4c5005d3ff7cd09a0bacd/TESTING.md) records real Paper/AuthMe runs on both wire phases of 26.3.0 and CONFIGURATION of 1.21.11.

## Commands

Download the [26.3.0 official Zenith release](https://github.com/rfresh2/ZenithProxy/releases/tag/3.8.2%2Bjava.26.3.0) as `ZenithProxy.jar` and the [1.21.11 release](https://github.com/rfresh2/ZenithProxy/releases/tag/3.4.7%2Bjava.1.21.11) as `ZenithProxy-1.21.11.jar`. See [jvm.yml](.github/workflows/jvm.yml) for their pinned SHA-256 values.

```sh
export JAVA_HOME=/tmp/opencode/pearlplus-temurin25
D=/tmp/opencode/autologin-verification/downloads

./gradlew --offline --max-workers=1 -PzenithRuntimeJar="$D/ZenithProxy.jar" build --console=plain
./gradlew --offline -Pmc=1.21.11 -PzenithRuntimeJar="$D/ZenithProxy-1.21.11.jar" \
  -PpaperPort=46635 -PpaperPhase=GAME -PpaperBackend=Folia/AuthMe -PpaperEmail=true build --console=plain
./gradlew --offline -Pmc=1.21.11 -PzenithRuntimeJar="$D/ZenithProxy-1.21.11.jar" \
  -PpaperPort=46636 -PpaperPhase=GAME -PpaperBackend=Paper/OpeNLogin build --console=plain
```

```text
PASS: terminal-authorized draft verified for chat and CONFIGURATION dialog; no credential in output.
PASS: disposable Folia/AuthMe 1.21.11 accepted registration with required email and a second login with the same opt-in offline profile in GAME.
PASS: disposable Paper/OpeNLogin 1.21.11 accepted registration and a second login with the same opt-in offline profile in GAME.
PASS: Zenith JVM 1.21.11 loaded AutoLogin; CONFIGURATION registration and GAME login verified over loopback.
PASS: Zenith JVM 26.3.0 loaded AutoLogin; CONFIGURATION registration and GAME login verified over loopback.
BUILD SUCCESSFUL
```

Additional exact invocations use the same `D` and Java above. The `--tests` filter runs just the real backend test.

```sh
./gradlew --offline --max-workers=1 -PzenithRuntimeJar="$D/ZenithProxy.jar" -PpaperPort=46633 -PpaperPhase=CONFIGURATION build
./gradlew --offline --max-workers=1 -PzenithRuntimeJar="$D/ZenithProxy.jar" -PpaperPort=46634 -PpaperPhase=GAME build
./gradlew --offline --max-workers=1 -PzenithRuntimeJar="$D/ZenithProxy.jar" \
  -PpaperPort=46634 -PpaperPhase=GAME -PpaperWrongPassword=true test --tests '*pinnedBackendRegisters*'
./gradlew --offline --max-workers=1 -Pmc=1.21.11 -PzenithRuntimeJar="$D/ZenithProxy-1.21.11.jar" \
  -PpaperPort=46635 -PpaperPhase=CONFIGURATION -PpaperBackend=Folia/AuthMe test --tests '*pinnedBackendRegisters*'
./gradlew --offline --max-workers=1 -Pmc=1.21.11 -PzenithRuntimeJar="$D/ZenithProxy-1.21.11.jar" \
  -PpaperPort=46640 -PpaperPhase=CONFIGURATION -PpaperBackend=Paper/AuthMe -PpaperEmailOnly=true test --tests '*pinnedBackendRegisters*'
./gradlew --offline --max-workers=1 -Pmc=1.21.11 -PzenithRuntimeJar="$D/ZenithProxy-1.21.11.jar" \
  -PpaperPort=46638 -PpaperPhase=GAME -PpaperBackend=Paper/LibreLogin -PbackendProtocol=769 test --tests '*pinnedBackendRegisters*'
./gradlew --offline --max-workers=1 -Pmc=1.21.11 -PzenithRuntimeJar="$D/ZenithProxy-1.21.11.jar" \
  -PpaperPort=46641 -PpaperPhase=GAME -PpaperBackend=Velocity/LimboAuth -PbackendProtocol=767 test --tests '*pinnedBackendRegisters*'
./gradlew --offline --max-workers=1 -Pmc=1.21.11 -PzenithRuntimeJar="$D/ZenithProxy-1.21.11.jar" \
  -PpaperPort=46637 -PpaperPhase=GAME -PpaperBackend=Paper/nLogin test --tests '*pinnedBackendRegisters*'
```

Omit `--offline` on a fresh Gradle cache. Omit `paperPort` to run without a disposable backend, as CI does. Omit `zenithRuntimeJar` to compile against the published Maven coordinates without the full-JVM integration test.

For a disposable backend set `server-ip=127.0.0.1`, the selected port, `online-mode=false`, `enforce-secure-profile=false`, and leave RCON and query off. For Folia/AuthMe use `settings.registration.type: PASSWORD`, `settings.registration.secondArg: EMAIL_MANDATORY`, and set `settings.registration.dialog.preJoin.enable: false` and `postJoin.enable: true`. For OpeNLogin finish its first-run setup or provision an initialized default English configuration, then use its default password length settings. Stop the backend after the tests. Asset hashes:

| Fixture | SHA-256 |
| --- | --- |
| `folia-1.21.11-14.jar` | `f52c408490a0225611e67907a3ca19f7e6da2c6bc899e715d5f46844e7103c39` |
| `AuthMe-6.0.1-Folia.jar` | `7c5f57fc0ae0f8a522a4d6695c6a54618761c94c859758b7375e5b2ea49eec65` |
| `paper-1.21.11-132.jar` | `5ffef465eeeb5f2a3c23a24419d97c51afd7dbb4923ff42df9a3f58bba1ccfba` |
| `OpenLogin.jar` v2.0.0-alpha.0 | `535c8f37d0f3216acac2fb5551f3b53b1bbf531a080b19aaa4e28867f0c8299c` |
| `paper-26.3-273.jar` | `2279e4e07120679c8847eee24565b37494b8189b7fd9f33767a3757f2f041364` |
| `paper-1.21.4-232.jar` | `5ee4f542f628a14c644410b08c94ea42e772ef4d29fe92973636b6813d4eaffc` |
| `AuthMe-6.0.1-Paper.jar` | `7704335e9e73a634d9d926344f77897f4c74f78f82453a59f5aa0f8d2722450a` |
| `LibreLogin.jar` 0.24.0 | `3df848d4058e63f37cf9fe997542fd49c84374440d116a34ac4052278aa77e4f` |
| nLogin 2.0.25 vendor JAR | `aef8dee2671ed3c3cc115fbe13db5b28fc5021e21fbbe3b049433ca13434b412` |
| Velocity 3.4.0-SNAPSHOT b438 | `ea84f4997f2cb57a06dec1ad360c96d487ee5b6fe1bbf341581ea14696ea2e30` |
| `limboauth-1.1.14.jar` | `2502680c0c4cdfc51881e12c19cab2d2b666ab554f6056fa35458bb0f273480e` |
| `limboapi-1.1.26.jar` | `8bcf9b76608875f0cf7008a76098d6941e86b4b72e61fdb72dc37da94eabe43b` |
| Paper 1.21.1 build 133 lobby | `39bd8c00b9e18de91dcabd3cc3dcfa5328685a53b7187a2f63280c22e2d287b9` |

For the AuthMe email-only fixture, configure registration `type: EMAIL` and confirmation, enable prejoin, and set the SMTP host to `127.0.0.1` with a fixture sender and recipient under `example.invalid`. The isolated sink accepted only the specified envelope and discarded the generated body. For LibreLogin use separate, existing worlds in `limbo` and `lobby.root`, with SQLite; the test used `world` and `world_nether`. For nLogin complete the normal admin-only setup in the local fixture and turn off its dialogs. None of these adjustments change AutoLogin's strict matching rules.

For the LimboAuth fixture use offline-mode loopback Velocity and a loopback Paper lobby with no forwarding. The fixture kept English prompts, password confirmation and three attempts; `force-offline-mode: true` avoided online session lookup, `purge-cache-millis: 500` forced the reconnect prompt, and the test-instance registration limit was 40 for repeated fixture runs. All servers were stopped after verification.

## Bundled native build

The [isolated native matrix](https://github.com/Veslydev/AutoLogin/actions/runs/47956421536) built both full cores with GraalVM Community 25.6.5.1+2.1 (archive SHA-256 `d792848db26f1602f0a5cf2cd9279d9a652d32ab450d891ce616c9ca67e359d0`). Both jobs passed their native loopback harness, including the old custom-click serializer path, GAME commands, the terminal draft and cross-process vault compatibility. Each job ran **34 passing tests and one optional backend skip**. The jobs measured 7,931–7,932 MiB total RAM, 6,846–6,890 MiB available before Gradle, two CPUs, 12 GiB free disk, and 3,071 MiB runner-provided swap. There were no memory or CPU cap files at the probed cgroup paths. Both built with a 5 GiB heap; peak RSS was 6,112,756 KiB for 26.3.0 and 6,122,132 KiB for 1.21.11. No shared-host limits were raised.

The task accepts only the checksum-pinned official Zenith release JARs. It compiles the core and plugin into one binary. `testNative` switches the harness to the binary and leaves the runtime `plugins/` directory without a plugin JAR. The Java editor still runs from the separate JVM JAR and shares the same encrypted vault. The workflow requires the bundled runtime PASS markers before it uploads the executable. All artifacts stay in the private repository.

Both final binaries also passed the three applicable native runtime tests when downloaded and retested locally with `-PnativeTestBinary` and `--tests '*RuntimeIntegrationTest'`. The external backend test was skipped in those specific runs because no Paper/Folia port was supplied.

```sh
G=/tmp/opencode/autologin-release-hardening/graalvm/graalvm-community-25.6.5.1+2.1
timeout --kill-after=20s 27m ./gradlew --no-daemon --max-workers=1 -PgraalVmHome="$G" -PnativeBuilderHeapGiB=5 \
  -PzenithRuntimeJar="$D/ZenithProxy.jar" -PtestNative=true build --console=plain
timeout --kill-after=20s 27m ./gradlew --no-daemon --max-workers=1 -PgraalVmHome="$G" -PnativeBuilderHeapGiB=5 \
  -Pmc=1.21.11 -PzenithRuntimeJar="$D/ZenithProxy-1.21.11.jar" -PtestNative=true build --console=plain
```

Output is `build/native/AutoLogin-0.1.0+<mc>`. Ordinary JVM builds do not invoke GraalVM. Use `-PnativeTestBinary=/absolute/path/to/binary` instead of `-PtestNative=true` to run loopback tests against a downloaded executable without compiling it. Restore the executable permission after extracting the CI artifact. Verified native coverage is restricted to the tested Linux x86-64 binaries and native protocol for each Zenith runtime; no Windows, macOS, ARM, native ViaVersion translation or live Microsoft signing claim. The old shared-host 5 GiB attempt timed out in analysis, and a fixed-protocol optimization experiment was canceled after the full metadata path passed in CI.

## Security review

- The local submission command now checks the requested profile, primary endpoint, action, current session and protocol phase. It reserves the exact vault snapshot once. A draft edit or competing auth submission cancels authorization. The last vault equality check and dispatch share the file lock; a stale edit cannot substitute another credential. Failed, ambiguous or expired outcomes never promote a draft. Tests cover controller, spectator and Discord command rejection without inspecting their credentials.
- A competing registration command now invalidates the registration flight even if a login prompt has already arrived. Otherwise, an unrelated success could have promoted the pending registration. The result write rechecks session identity, timeout, selected profile and the prior vault values. Known login rejection continues to suppress automatic retries on reconnection during the current process.
- UUID and explicit offline accounts have separate vault keys. Header version 2 authenticates and stores the account namespace. Existing version 1 files still decrypt with the original associated data. Tests cover v1 reads, atomic migration, case and namespace collision checks, disabled or wrong identities, authenticated encryption, permissions, tamper detection and concurrent writes.
- Credential packets bypass outbound logging and chat events. Direct echoes in covered chat/title/disconnect packets are suppressed while the connection is tracked. Zenith's packet logger can run before the plugin on inbound packets, and a server controls its responses. Keep packet-body logging and other capture software disabled while authenticating. A matching success literal requires a trusted server setup; it is not an authenticated success signal from a hostile server.

## JVM artifacts and remaining limits

The [JVM CI artifacts](https://github.com/Veslydev/AutoLogin/actions/runs/47956430277) contain the two separate version-specific JARs. Both carry ID `autologin`, entrypoint `dev.vesly.autologin.AutoLogin` and Java class file major version 69. SHA-256 of the downloaded JAR files (rather than the Actions ZIP containers):

| JAR | SHA-256 |
| --- | --- |
| `AutoLogin-0.1.0+26.3.0.jar` | `11965b1f4ec767560f1bac3bd3d3f642a98a51f4b410d9b2f32a27788f657045` |
| `AutoLogin-0.1.0+1.21.11.jar` | `3625d2c3cee18fa25b30cf47504e0a7871e3874996941344bb113bf15294a0a0` |

The native ZIPs contain Linux x86-64 executables with a highest referenced glibc symbol version of 2.34 in the verified matrix. The binary-file hashes below exclude the ZIP packaging:

| Executable | Native run | SHA-256 |
| --- | --- | --- |
| `AutoLogin-0.1.0+26.3.0` | [47956421536](https://github.com/Veslydev/AutoLogin/actions/runs/47956421536) | `5568124e726a5a0b5205e9da50018936350614a37a3fed5fb70dcfac2612cfd8` |
| `AutoLogin-0.1.0+1.21.11` | [47956421536](https://github.com/Veslydev/AutoLogin/actions/runs/47956421536) | `b67c1ba8c331254c9eca5fe82335cce17524f5562afc412d8a5770462ee2f827` |

The published core can drop an unhandled CONFIGURATION form before it reaches a downstream client, so manual fallback may require a direct connection. The verified chat presets do not cover different backends or message channels by implication. No tests used a live Microsoft account, delivered mail to an external mailbox, or captured controller credentials. No public release or deployment is part of this work.

## Controller AutoSave regression (2026-12-08)

Independently rerun from `fc5e3f37583b4d9529a336408ca94d44aeb5d53a` plus the three final test-only changes, in a separate temporary source tree with fresh loopback-only Paper/AuthMe worlds and SQLite databases. No production credentials, servers or Microsoft accounts were used. The controller uses the encrypted downstream login path and a local session-authority fixture.

- JVM 26.3.0: **39/39 passed**, real Paper 26.3-273/AuthMe 6.0.1-b2770 GAME dialogs, generic headless registration and the six-stage manual controller journey.
- JVM 1.21.11: **38/39 passed** in the chat fixture, including the complete six-stage controller journey with `/reg` and `/l`. The generic headless dialog test timed out because this fixture intentionally disabled GAME dialogs and that test only supplies dialog prompts. After enabling GAME dialogs on the isolated fixture, the exact failing test passed independently (**1/1**). Across the two appropriate fixture configurations all 39 tests passed; not a single all-green invocation.
- Both real controller journeys verified manual registration, a different verified controller, enabled packet logging, an unverified claimed UUID, authorized manual login, and subsequent headless login. Unauthorized flows did not populate the vault. The spectator attempt did not populate it either. Synthetic passwords were checked against Zenith output.
- [JVM CI](https://github.com/Veslydev/AutoLogin/actions/runs/47964907806) and [native CI](https://github.com/Veslydev/AutoLogin/actions/runs/47964906226) succeeded for the implementation commit; these CI jobs do not supply the optional real Paper controller fixture.
- Partial prompt matching is literal whole-word/phrase matching on system messages, not regex. Manual CONFIGURATION-phase controller AutoSave remains unsupported by the pinned core's forwarding path; stored-credential headless CONFIGURATION authentication is separate.

The independent runner used the pinned release JARs, Temurin 25, `--offline --no-daemon --max-workers=1`, `-PcontrollerPaperPort=46710 -PcontrollerPaperChat=false -PpaperPort=46710 -PpaperPhase=GAME` for 26.3.0, and the same parameters with port 46711 and `-PcontrollerPaperChat=true -Pmc=1.21.11` for 1.21.11. The targeted 1.21.11 rerun used `-PpaperPort=46711 -PpaperPhase=GAME test --tests '*pinnedBackendRegisters*'` after enabling GAME dialogs. Both isolated backends were stopped.

## Terminal and trusted local/offline AutoSave (2026-12-08)

The new tests used Paper 26.3 build 273 and Paper 1.21.11 build 132 with AuthMe 6.0.1-b2770. The former presented GAME dialogs; the latter used GAME system-chat prompts and AuthMe's `/l` and `/reg` aliases. Both upstream Zenith logins and both backend servers were offline-mode. All usernames, passwords, session-authority credentials and vaults were isolated fixtures.

| Mode | Coverage |
| --- | --- |
| JVM 26.3.0 | Both real tests passed: terminal auth and trusted loopback offline controller with Zenith whitelist disabled. |
| JVM 1.21.11 | Both real tests passed with custom aliases and partial prompts; the same trusted loopback access rule applied. |
| Terminal checks | Actual `say /register`, `m /login` and `sendMessage` (plus short auth aliases) used stock terminal input. Successful submissions saved; headless reconnect used the vault. One wrong-password attempt and one packet-body logging refusal left the existing credential unchanged. Zenith output had neither synthetic password. A command-dispatch test checked that the local context became sensitive and a Discord context calling the same alias did not enter the AutoSave path. No Discord account or bot was used. |
| Trusted local checks | The downstream Minecraft client used the real unencrypted Zenith login with `verifyUsers` and the whitelist off. The controller saved after success, a spectator did not, and packet logging prevented saving. Socket-boundary tests reject a wildcard bind, a different configured and actual trust boundary, and a non-loopback peer. The live fixture never opened a public bind. |
| Verified controller regression | Both JVM variants passed the actual keyed downstream login fixture and controller workflow again. The negative test submits only after the claimed offline UUID connection has joined GAME; a claimed offline UUID is not equivalent to the authorized controller UUID. |

Both stock terminals add entered lines to an in-memory JLine history before dispatch. Neither pinned terminal manager installs a disk history file; the real tests also found no history file in their working directories. The wrapper marks recognized terminal auth input sensitive before execution output and does not log the arguments. Ordinary chat continues through the original `SendMessageCommand`. A startup duplicate-root warning is expected because Zenith publicly registers the wrapper into the existing Brigadier tree. Stock completions can log the line before dispatch if they time out; the tests and supported setup use `interactiveTerminal.alwaysOnCompletions: false`. Do not use tab completion on a password line. The wrapper cannot undo console echo or external transcripts.

Reproduction uses the bundled JDK 25 toolchain and the checksum-pinned official Zenith JARs in `D` above. Start the disposable Paper servers bound to `127.0.0.1`, with AuthMe postjoin enabled on port 46710 and disabled (chat prompts) on port 46711. Change only fixture configuration: disable AuthMe prejoin for these manual GAME tests. The harness starts a loopback proxy, sets explicit AutoSave opt-ins, and uses synthetic inputs. Shut down the fixtures when done.

```sh
./gradlew --offline --max-workers=1 -PzenithRuntimeJar="$D/ZenithProxy.jar" \
  -PterminalPaperPort=46710 -PcontrollerPaperPort=46710 -PcontrollerTrustedLocal=true \
  test --tests '*normalTerminalSay*' --tests '*authenticatedMinecraftController*'
./gradlew --offline --max-workers=1 -Pmc=1.21.11 -PzenithRuntimeJar="$D/ZenithProxy-1.21.11.jar" \
  -PterminalPaperPort=46711 -PterminalPaperChat=true -PcontrollerPaperPort=46711 -PcontrollerPaperChat=true \
  -PcontrollerTrustedLocal=true test --tests '*normalTerminalSay*' --tests '*authenticatedMinecraftController*'
```

The [JVM build matrix](https://github.com/Veslydev/AutoLogin/actions/runs/48032329890) passed **39 tests per runtime** with three optional real-backend tests skipped. Both README flowcharts parsed as Mermaid `flowchart-v2` with Mermaid 11.12.2. Packaging includes AutoLogin classes and metadata only in the JVM JARs. The native release archive remains a private CI artifact while licensing and corresponding-source/notice obligations for the combined image are unresolved.

Both jobs in the [private native build](https://github.com/Veslydev/AutoLogin/actions/runs/48032328797) passed the bundled loopback harness at code commit `0608c1082a0dcfb07f498983e1e12a8d67dba63c`. Each had 39 passes and three optional real-backend skips. The isolated runners used two CPUs and a 5 GiB builder heap with 6,787–6,822 MiB available before Gradle. Peak RSS was 6,036,724 KiB for 1.21.11 and 5,801,264 KiB for 26.3.0. There was no native compilation on the shared host.

Both native executables were downloaded, checksummed, and tested again against Paper by adding `-PnativeTestBinary=<downloaded executable>` to each real-backend command above. Each executable passed both the terminal and trusted loopback journeys (2/2 on each version). The actual outputs were:

```text
PASS: real terminal say registered and logged in, headless reconnect used the saved vault, rejection and logging did not overwrite it, and output contained neither synthetic password.
PASS: trusted loopback offline controller with whitelist off registered and logged in manually; logging and spectator did not save; headless reconnect used the vault.
BUILD SUCCESSFUL
```

| Artifact | SHA-256 of the file, excluding the CI ZIP |
| --- | --- |
| `AutoLogin-0.1.0+26.3.0.jar` | `622a495715e852c426e8d3a998e7adf7adccf4ad5c31cbbb1cacad2ecf2ae0bd` |
| `AutoLogin-0.1.0+1.21.11.jar` | `1f32a3b02896ec793af5644fa648ec0924cc4b4b4c39f524a60b8af5ddea93c7` |
| Private native executable, 26.3.0 | `e0b07dffe7eb9d1404db0c0f37df098dc51e0f5a85ac12c1853eedb488f716a8` |
| Private native executable, 1.21.11 | `bc1db4417b65c028002e14d0b1e720ce70c8745139c65f561f9b0799cc7f9b09` |

## Automated releases

Run `bash .github/scripts/test-release.sh` to exercise tag syntax, annotated and lightweight tag resolution, main ancestry, JAR metadata and checksums, and simulated draft publishing for both release types. The mock verifies that reruns preserve existing assets. Validate workflow syntax with official actionlint **1.7.7** (Linux amd64 archive SHA-256 `023070a287cd8cccd71515fedc843f1985bf96c436b7effaecce67290e7e0757`). The `release.yml` dispatch on `main` runs the JVM matrix and stages a package without creating a tag or release.

## Same-connection AuthMe logout (0.1.1)

The English `LOGOUT_SUCCESS` literal is `Logged out successfully!`; the Turkish literal is `Basariyla cikis yaptin!`. The AuthMe 6.0.1-b2770 fixture JAR bundles both and the corresponding `session.valid_session` messages. The state-machine tests cover the bounded re-login window, duplicate and replayed messages, custom signals, the current GAME/account/endpoint gates, wrong-password suppression across reconnect, stale timers, and competing manual auth. A restored server session is covered synthetically; the test checks that the signal leaves the vault untouched and authorizes no submission before logout and a fresh prompt.

For the real chat test, start disposable loopback Paper 26.3 build 273 and Paper 1.21.11 build 132 servers with AuthMe 6.0.1-b2770. Set `white-list=false` in these isolated fixtures. Use English, password confirmation, no session cache, and disable both prejoin and postjoin dialogs. `settings.registration.messageInterval: 2` reproduces the delayed prompt. Run this with `mc`, `runtime`, and `port` set for each fixture:

```sh
./gradlew --offline --no-daemon --max-workers=1 -Pmc="$mc" -PzenithRuntimeJar="$runtime" \
  -PpaperPort="$port" -PpaperPhase=GAME '-PpaperBackend=Paper/AuthMe chat' \
  -PterminalPaperPort="$port" -PterminalPaperChat=true build
```

The test registers a synthetic account, reconnects using its saved password, and issues two real `say /logout` commands on that same connection. It waits for a fresh server logout confirmation and `Successful login!` each time, then checks `VERIFIED`, the unchanged vault entry, and absence of the synthetic password from Zenith output. The companion terminal test covers authorized capture, wrong-password rejection, and headless reconnect.
