# Verification

Follow-up run: 2026-12-07, Linux, Eclipse Temurin 25.0.5+8, Gradle 9.7.0. Minecraft connections used IPv4 loopback and synthetic identities and credentials. Each Zenith process ran in a temporary working directory. The real backends used disposable offline-mode worlds and databases. No production instance was modified or contacted.

## JVM results

| Run | Result |
| --- | --- |
| [Private CI 47944847014](https://github.com/Veslydev/AutoLogin/actions/runs/47944847014), CI pin fix | Both matrix jobs succeeded and uploaded their artifacts. The prior run, [47919873287](https://github.com/Veslydev/AutoLogin/actions/runs/47919873287), failed before Gradle because Temurin published the build as `25.0.5+8.0.LTS`, not `25.0.5+8`. |
| [Private CI 47948096361](https://github.com/Veslydev/AutoLogin/actions/runs/47948096361), follow-up code | Both matrix jobs succeeded; `upload-artifact` succeeded for both and both artifacts were downloaded and inspected. Each matrix job passed 32 tests and skipped the optional external backend test. |
| Local Zenith 3.8.2 / Minecraft 26.3.0 JVM and standalone editor | **32 passed, 0 failed, 1 skipped** (optional external backend). A pseudo-TTY check also verified hidden entry, refusal of redirected secret input and absence of plaintext in the vault file. |
| Local Zenith 3.4.7 / Minecraft 1.21.11, Folia 1.21.11 build 14, AuthMe 6.0.1-b2770 Folia | **33 passed, 0 failed, 0 skipped.** GAME registration with `EMAIL_MANDATORY` and a fresh GAME login succeeded. The original upstream UUID changed, and both connections used the same explicit offline vault profile. |
| Local Zenith 3.4.7 / Minecraft 1.21.11, Paper 1.21.11 build 132, OpeNLogin 2.0.0-alpha.0 | **33 passed, 0 failed, 0 skipped.** The default English chat preset registered and logged in through a separate connection on a configured fixture. The first run exposed onboarding, and the next run exposed the default exclusive password limit of 15; the final preset generates a 14-character password. |

The full JVM tests booted the official Zenith release and loaded AutoLogin. The loopback mock checked CONFIGURATION registration and GAME login with an upstream-supplied UUID that differed from the local account UUID. A separate mock test submitted a terminal-authorized draft through the GAME chat command and CONFIGURATION dialog paths; both left the active slot empty until success. The test checked the actual wire format and verified the synthetic password did not appear in Zenith output. Real tests checked exact outcome literals, active vault promotion, reported submission phase, and reconnect behavior. The previous [baseline verification](https://github.com/Veslydev/AutoLogin/blob/84ccb960fb1136ee86a4c5005d3ff7cd09a0bacd/TESTING.md) records real Paper/AuthMe runs on both wire phases of 26.3.0 and CONFIGURATION of 1.21.11.

## Commands

Download the [26.3.0 official Zenith release](https://github.com/rfresh2/ZenithProxy/releases/tag/3.8.2%2Bjava.26.3.0) as `ZenithProxy.jar` and the [1.21.11 release](https://github.com/rfresh2/ZenithProxy/releases/tag/3.4.7%2Bjava.1.21.11) as `ZenithProxy-1.21.11.jar`. See [ci.yml](.github/workflows/ci.yml) for their pinned SHA-256 values.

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

Omit `--offline` on a fresh Gradle cache. Omit `paperPort` to run without a disposable backend, as CI does. Omit `zenithRuntimeJar` to compile against the published Maven coordinates without the full-JVM integration test.

For a disposable backend set `server-ip=127.0.0.1`, the selected port, `online-mode=false`, `enforce-secure-profile=false`, and leave RCON and query off. For Folia/AuthMe use `settings.registration.type: PASSWORD`, `settings.registration.secondArg: EMAIL_MANDATORY`, and set `settings.registration.dialog.preJoin.enable: false` and `postJoin.enable: true`. For OpeNLogin finish its first-run setup or provision an initialized default English configuration, then use its default password length settings. Stop the backend after the tests. Asset hashes:

| Fixture | SHA-256 |
| --- | --- |
| `folia-1.21.11-14.jar` | `f52c408490a0225611e67907a3ca19f7e6da2c6bc899e715d5f46844e7103c39` |
| `AuthMe-6.0.1-Folia.jar` | `7c5f57fc0ae0f8a522a4d6695c6a54618761c94c859758b7375e5b2ea49eec65` |
| `paper-1.21.11-132.jar` | `5ffef465eeeb5f2a3c23a24419d97c51afd7dbb4923ff42df9a3f58bba1ccfba` |
| `OpenLogin.jar` v2.0.0-alpha.0 | `535c8f37d0f3216acac2fb5551f3b53b1bbf531a080b19aaa4e28867f0c8299c` |

## Bundled native build

GraalVM Community 25.6.5.1+2.1 x86-64 Linux was used for the 26.3.0 native build attempts. The task accepts only the checksum-pinned Zenith 3.8.2 Java release JAR. It compiles the core and plugin into one binary from a single classpath. `testNative` switches the loopback harness to the binary and leaves the runtime `plugins/` directory without a plugin JAR. The Java secret editor is still run from the separate JVM JAR.

```sh
G=/tmp/opencode/autologin-release-hardening/graalvm/graalvm-community-25.6.5.1+2.1
timeout --signal=TERM --kill-after=15s 420s ./gradlew --no-daemon --offline -PgraalVmHome="$G" -PnativeBuilderHeapGiB=5 \
  -PzenithRuntimeJar="$D/ZenithProxy.jar" -PtestNative=true build --console=plain
```

Run `nativeCompile` instead of `build` if you only need to compile. The intended output is `build/native/AutoLogin-0.1.0+26.3.0`; ordinary JVM tasks do not invoke GraalVM. The builder defaults to a 4 GiB heap and two compiler threads. The 3 and 4 GiB attempts saturated the old generation during analysis and were stopped. The final attempt used a 5 GiB heap and two logical processors. `jstat` reported 100% old-generation usage and 13 full collections at 5m37s. The command exited `124` at the seven-minute limit; Native Image had printed `[1/8] Initializing` but did not finish analysis. No executable was produced, and the native loopback tests did not run. This is a build-resource and time limit, not verification of a runtime failure.

## Security review

- The local submission command now checks the requested profile, primary endpoint, action, current session and protocol phase. It reserves the exact vault snapshot once. A draft edit or competing auth submission cancels authorization. The last vault equality check and dispatch share the file lock; a stale edit cannot substitute another credential. Failed, ambiguous or expired outcomes never promote a draft. Tests cover controller, spectator and Discord command rejection without inspecting their credentials.
- A competing registration command now invalidates the registration flight even if a login prompt has already arrived. Otherwise, an unrelated success could have promoted the pending registration. The result write rechecks session identity, timeout, selected profile and the prior vault values. Known login rejection continues to suppress automatic retries on reconnection during the current process.
- UUID and explicit offline accounts have separate vault keys. Header version 2 authenticates and stores the account namespace. Existing version 1 files still decrypt with the original associated data. Tests cover v1 reads, atomic migration, case and namespace collision checks, disabled or wrong identities, authenticated encryption, permissions, tamper detection and concurrent writes.
- Credential packets bypass outbound logging and chat events. Direct echoes in covered chat/title/disconnect packets are suppressed while the connection is tracked. Zenith's packet logger can run before the plugin on inbound packets, and a server controls its responses. Keep packet-body logging and other capture software disabled while authenticating. A matching success literal requires a trusted server setup; it is not an authenticated success signal from a hostile server.

## JVM artifacts and remaining limits

The [CI artifacts](https://github.com/Veslydev/AutoLogin/actions/runs/47948096361) contain the two separate version-specific JARs. Both carry ID `autologin`, entrypoint `dev.vesly.autologin.AutoLogin` and Java class file major version 69. SHA-256 of the downloaded JAR files (rather than the Actions ZIP containers):

| JAR | SHA-256 |
| --- | --- |
| `AutoLogin-0.1.0+26.3.0.jar` | `07075e8388fe80c346c92deae0c3b3f0d6b7c9c8c7035335151c20d146ef7558` |
| `AutoLogin-0.1.0+1.21.11.jar` | `ee10b6b963b8c891d9b1b097f7663f07b1090bbbd9c5676328f434b65fd3582b` |

LibreLogin and LimboAuth have exact source-derived fixture coverage only. nLogin, ViaVersion translation, live Microsoft command signing, actual email delivery and controller credential capture remain outside runtime verification. The published core can drop an unhandled CONFIGURATION form before it reaches a downstream client, so manual fallback may require a direct connection. No public release or deployment is part of this work.
