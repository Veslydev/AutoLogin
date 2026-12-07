# Verification

Local run: 2026-12-07, Linux, Eclipse Temurin 25.0.5+8, Gradle 9.7.0. All Minecraft connections used IPv4 loopback and synthetic identities and credentials. The test harness started a separate Zenith process per scenario in a temporary directory. Paper used separate offline-mode worlds and AuthMe SQLite databases. The tests did not edit or connect to a running deployment.

## Results

| Build and backend | Result |
| --- | --- |
| Zenith 3.8.2 / Minecraft 26.3.0, loopback mock plus Paper 26.3 build 273 / AuthMe 6.0.1-b2770 prejoin | 26 tests passed, 0 failures, 0 skipped. Real registration and a fresh login both submitted in CONFIGURATION. |
| Zenith 3.8.2 / Minecraft 26.3.0, loopback mock plus Paper 26.3 build 273 / AuthMe 6.0.1-b2770 postjoin | 26 tests passed, 0 failures, 0 skipped. Real registration and fresh login both submitted in GAME; AuthMe prejoin was off. |
| Zenith 3.4.7 / Minecraft 1.21.11, loopback mock plus Paper 1.21.11 build 132 / AuthMe 6.0.1-b2770 prejoin | 26 tests passed, 0 failures, 0 skipped. Real registration and fresh login both submitted in CONFIGURATION. |
| Standalone local editor | Pseudo-TTY input did not echo; redirected input was refused. The test found neither synthetic value in the vault ciphertext. |

Both mock runs booted the official Zenith Java JAR, discovered and loaded `autologin`, accepted the terminal reload command, and used two different protocol phases on one connection. The server supplied a different UUID during login. The test checked both vault keys, rejected duplicate auth responses, verified the exact result messages, and confirmed that Zenith output did not contain the synthetic password. The real tests set only outcome literals in AutoLogin, so an AuthMe chat prompt could not replace the dialog under test. They checked AuthMe's actual success messages and AutoLogin's verified status and submission phase.

Unit coverage includes player/system/disguised chat and action bar/title policy, exact Turkish text, phase-aware packet codecs, AuthMe NBT schemas and all supported layouts, malformed NBT, unknown or changed templates, address/port/UUID isolation, explicit aliases, terminal-only commands, rejection without retry across reconnects, required email, transition from registration to login, draft consent, pending-credential promotion, config and reconnect cancellation, packet logging gates, POSIX modes, atomic replacement, encrypted writes, tamper detection, and concurrent vault edits.

The first 1.21.11 Paper run rejected the upstream library's uncorrected CONFIGURATION custom-click wire packet with 76 unread bytes. The final plugin's version-specific encoder passes the fully consumed wire fixture and the real backend. The 26.3.0 GAME test also caught a status regression: AuthMe could clear its dialog after success. AutoLogin now preserves the verified outcome when that clear arrives.

## Commands

Use a local JDK 25. Set `D` to a download directory containing the [26.3.0 official release](https://github.com/rfresh2/ZenithProxy/releases/tag/3.8.2%2Bjava.26.3.0) as `ZenithProxy.jar` and the [1.21.11 official release](https://github.com/rfresh2/ZenithProxy/releases/tag/3.4.7%2Bjava.1.21.11) as `ZenithProxy-1.21.11.jar`. The pinned checksums appear in the [CI workflow](.github/workflows/ci.yml).

```sh
export JAVA_HOME=/tmp/opencode/pearlplus-temurin25
D=/tmp/opencode/autologin-verification/downloads

./gradlew --offline -PzenithRuntimeJar="$D/ZenithProxy.jar" -PpaperPort=46633 -PpaperPhase=CONFIGURATION build --console=plain
./gradlew --offline -PzenithRuntimeJar="$D/ZenithProxy.jar" -PpaperPort=46634 -PpaperPhase=GAME build --console=plain
./gradlew --offline -Pmc=1.21.11 -PzenithRuntimeJar="$D/ZenithProxy-1.21.11.jar" -PpaperPort=46631 -PpaperPhase=CONFIGURATION build --console=plain
```

Excerpt from those commands:

```text
PASS: disposable Paper 26.3/AuthMe accepted synthetic registration and a separate headless login in CONFIGURATION.
PASS: disposable Paper 26.3/AuthMe accepted synthetic registration and a separate headless login in GAME.
PASS: disposable Paper 1.21.11/AuthMe accepted synthetic registration and a separate headless login in CONFIGURATION.
PASS: Zenith 26.3.0 loaded AutoLogin; CONFIGURATION registration and GAME login verified over loopback.
PASS: Zenith 1.21.11 loaded AutoLogin; CONFIGURATION registration and GAME login verified over loopback.
BUILD SUCCESSFUL
```

Omit `--offline` on a fresh Gradle cache. Omit `paperPort` and `paperPhase` to run the unit and full Zenith/mock suite without a Paper process, as CI does. The build defaults to the published Maven coordinates if you omit `zenithRuntimeJar`; the full JVM test requires the runnable release JAR as a test input. The published 1.21.11 coordinate uses Zenith 3.4.7; the queried `3.8.2+1.21.11` coordinate did not exist.

To repeat the real test, start Paper in an empty disposable directory with `server-ip=127.0.0.1`, a selected `server-port`, `online-mode=false`, `enforce-secure-profile=false`, and no RCON or query listener. Install only the [AuthMe 6.0.1 Paper JAR](https://github.com/AuthMe/AuthMeReloaded/releases/tag/6.0.1). Leave password registration with `secondArg: CONFIRMATION`; turn off AuthMe GeoIP and bStats for the disposable run. Under AuthMe's `settings.registration.dialog`, set `preJoin.enable` to `true` for CONFIGURATION or `false` for GAME, and leave `postJoin.enable: true`. Wait for Paper to report `Done` before invoking Gradle, and stop Paper with `stop` or `SIGTERM` after the run. The test connects only to `127.0.0.1:<paperPort>` and uses a fresh synthetic username per run. Paper asset hashes:

| JAR | SHA-256 |
| --- | --- |
| `paper-26.3-273.jar` | `2279e4e07120679c8847eee24565b37494b8189b7fd9f33767a3757f2f041364` |
| `paper-1.21.11-132.jar` | `5ffef465eeeb5f2a3c23a24419d97c51afd7dbb4923ff42df9a3f58bba1ccfba` |
| `AuthMe-6.0.1-Paper.jar` | `7704335e9e73a634d9d926344f77897f4c74f78f82453a59f5aa0f8d2722450a` |

## Artifacts and limits

`build/libs/AutoLogin-0.1.0+26.3.0.jar` and `build/libs/AutoLogin-0.1.0+1.21.11.jar` contain `zenithproxy.plugin.json` with ID `autologin`, version `0.1.0`, entry point `dev.vesly.autologin.AutoLogin`, and a single `mcVersions` value matching the filename. `javap -verbose` reports major version 69 for both. Gradle writes XML results under `build/test-results/test` and the HTML report under `build/reports/tests/test`.

| Verified local artifact | SHA-256 |
| --- | --- |
| `AutoLogin-0.1.0+26.3.0.jar` | `dd5535d7c4c91dd83f80d85f44ae73eda3d84bd9dc3800c87bdb5f9b71ea1d3a` |
| `AutoLogin-0.1.0+1.21.11.jar` | `88dc7f2135a992c8dd2e4179ccc774950294b0a7f61742772f5e392280a8ca95` |

The tests cover the native protocol on each Zenith Java release. They do not cover Folia, ViaVersion-translated protocol paths, real Microsoft accounts and signed-command keys, email delivery, non-AuthMe authentication plugins, or a bundled native image. The published core's prejoin forwarding limitation still applies when you need manual input. No public release or deployment is part of the build.
