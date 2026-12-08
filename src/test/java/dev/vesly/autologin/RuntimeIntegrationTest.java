package dev.vesly.autologin;

import dev.vesly.autologin.Rules.Action;

import com.viaversion.nbt.io.MNBTIO;
import com.viaversion.nbt.tag.CompoundTag;
import io.netty.buffer.Unpooled;
import net.kyori.adventure.text.Component;
import org.geysermc.mcprotocollib.auth.GameProfile;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftCodec;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftPacket;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftTypes;
import org.geysermc.mcprotocollib.protocol.data.ProtocolState;
import org.geysermc.mcprotocollib.protocol.data.game.Holder;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundCustomClickActionPacket;
import org.geysermc.mcprotocollib.protocol.packet.configuration.clientbound.ClientboundFinishConfigurationPacket;
import org.geysermc.mcprotocollib.protocol.packet.configuration.clientbound.ClientboundShowDialogConfigurationPacket;
import org.geysermc.mcprotocollib.protocol.packet.configuration.serverbound.ServerboundFinishConfigurationPacket;
import org.geysermc.mcprotocollib.protocol.packet.handshake.serverbound.ClientIntentionPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundShowDialogGamePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundSystemChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatCommandPacket;
import org.geysermc.mcprotocollib.protocol.packet.login.clientbound.ClientboundLoginFinishedPacket;
import org.geysermc.mcprotocollib.protocol.packet.login.serverbound.ServerboundHelloPacket;
import org.geysermc.mcprotocollib.protocol.packet.login.serverbound.ServerboundLoginAcknowledgedPacket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static dev.vesly.autologin.DialogFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class RuntimeIntegrationTest {
    private static final String MC = MinecraftCodec.CODEC.getMinecraftVersion();
    private static final String RELEASE_MC = MC.equals("26.3") ? "26.3.0" : MC;
    private static final String RUNTIME = System.getProperty("autologin.runtimeJar");
    private static final String PLUGIN = System.getProperty("autologin.pluginJar");
    private static final String PAPER_PORT = System.getProperty("autologin.paperPort");
    private static final String PAPER_PHASE = System.getProperty("autologin.paperPhase", "CONFIGURATION");
    private static final String PAPER_BACKEND = System.getProperty("autologin.paperBackend", "Paper/AuthMe");
    private static final boolean PAPER_REAUTH = PAPER_BACKEND.equals("Paper/AuthMe chat");
    private static final boolean PAPER_EMAIL = Boolean.getBoolean("autologin.paperEmail");
    private static final boolean PAPER_EMAIL_ONLY = Boolean.getBoolean("autologin.paperEmailOnly");
    private static final boolean PAPER_WRONG_PASSWORD = Boolean.getBoolean("autologin.paperWrongPassword");
    private static final Integer CONTROLLER_PORT = Integer.getInteger("autologin.controllerPaperPort");
    private static final boolean CONTROLLER_CHAT = Boolean.getBoolean("autologin.controllerPaperChat");
    private static final boolean TRUSTED_LOCAL = Boolean.getBoolean("autologin.controllerTrustedLocal");
    private static final Integer TERMINAL_PORT = Integer.getInteger("autologin.terminalPaperPort");
    private static final boolean TERMINAL_CHAT = Boolean.getBoolean("autologin.terminalPaperChat");
    private static final int BACKEND_PROTOCOL = Integer.getInteger("autologin.backendProtocol", 0);
    private static final String NATIVE = System.getProperty("autologin.nativeBinary");
    private static final String FIXTURE_EMAIL = "al-fixture@example.invalid";
    private static final InetAddress LOOPBACK = InetAddress.ofLiteral("127.0.0.1");
    private static final UUID OFFLINE_ID = UUID.fromString("12345678-1234-4321-8234-123456789abc");

    @TempDir Path temporary;

    @Test void fullZenithUsesOriginalUuidAndAuthenticatesInBothWirePhases() throws Exception {
        assumeTrue(RUNTIME != null && PLUGIN != null, "Supply the official Zenith runtime JAR for this test");
        try (var listener = listener(); var proxy = new ProxyProcess(temporary.resolve("mock"), listener.getLocalPort(), "ALMock")) {
            try (var socket = listener.accept(); var wire = new Wire(socket)) {
                var hello = wire.hello();
                ProfileKey profile = proxy.provision(hello, null);
                // The server's log-in profile has a different UUID; the proxy's original login profile owns the vault entry.
                var upstream = new GameProfile(UUID.randomUUID(), hello.getUsername());
                wire.send(ProtocolState.LOGIN, loginFinished(upstream));
                assertInstanceOf(ServerboundLoginAcknowledgedPacket.class, wire.read(ProtocolState.LOGIN));

                var dialog = new ClientboundShowDialogConfigurationPacket(wire(config(Dialogs.REGISTER_ID, "password", "confirm")));
                wire.send(ProtocolState.CONFIGURATION, dialog);
                wire.send(ProtocolState.CONFIGURATION, dialog);
                var reply = wire.waitFor(ProtocolState.CONFIGURATION, ServerboundCustomClickActionPacket.class);
                assertEquals(Dialogs.REGISTER_ID, reply.getId().asString());
                var payload = (CompoundTag) MNBTIO.read(reply.getPayload());
                String password = payload.getString("password", "");
                assertTrue(password.length() == 24 && password.equals(payload.getString("confirm")));
                assertNull(proxy.vault.get(profile).active());
                assertNotNull(proxy.vault.get(profile).pending());
                wire.send(ProtocolState.CONFIGURATION, new ClientboundFinishConfigurationPacket());
                while (!(wire.read(ProtocolState.CONFIGURATION) instanceof ServerboundFinishConfigurationPacket)) {
                    assertFalse(wire.last instanceof ServerboundCustomClickActionPacket, "Duplicate CONFIGURATION auth response");
                }
                assertNull(proxy.vault.get(profile).active(), "Finishing CONFIGURATION is not auth success");
                wire.send(ProtocolState.GAME, new ClientboundSystemChatPacket(Component.text("Successfully registered!"), false));
                wire.send(ProtocolState.GAME, new ClientboundShowDialogGamePacket(Holder.ofId(1)));
                wire.send(ProtocolState.GAME, new ClientboundShowDialogGamePacket(Holder.ofCustom(wire(game("login $(password)", "password")))));
                var login = wire.waitFor(ProtocolState.GAME, ServerboundChatCommandPacket.class);
                assertTrue(("login " + password).equals(login.getCommand()));
                wire.send(ProtocolState.GAME, new ClientboundSystemChatPacket(Component.text("Sensitive fixture echo: " + password), false));
                wire.send(ProtocolState.GAME, new ClientboundSystemChatPacket(Component.text("Successful login!"), false));
                proxy.await("Successful login!");
                assertTrue(password.equals(proxy.vault.get(profile).active().password()));
                assertNull(proxy.vault.get(profile).pending());
                assertEquals(Vault.Entry.EMPTY, proxy.vault.get(new ProfileKey(upstream.getId(), profile.server())));
                wire.send(ProtocolState.GAME, new ClientboundSystemChatPacket(Component.text("Logged out successfully!"), false));
                wire.send(ProtocolState.GAME, new ClientboundSystemChatPacket(Component.text("Local fixture login prompt"), false));
                var reauth = wire.waitFor(ProtocolState.GAME, ServerboundChatCommandPacket.class);
                assertTrue(("login " + password).equals(reauth.getCommand()));
                wire.send(ProtocolState.GAME, new ClientboundSystemChatPacket(Component.text("Successful login!"), false));
                proxy.await("Successful login!", 2);
                assertFalse(proxy.contains(password), "Synthetic secret must not appear in Zenith output");
                System.out.println("PASS: " + (NATIVE == null ? "Zenith JVM " : "Bundled Zenith native ") + RELEASE_MC
                    + " loaded AutoLogin; CONFIGURATION registration, GAME login and same-connection reauth verified over loopback.");
            }
        }
    }

    @Test void localDraftIsSubmittedThroughActualChatAndDialogWirePaths() throws Exception {
        assumeTrue(RUNTIME != null && PLUGIN != null);
        for (ProtocolState phase : List.of(ProtocolState.CONFIGURATION, ProtocolState.GAME)) {
            Path dir = temporary.resolve(phase.name());
            try (var listener = listener(); var proxy = new ProxyProcess(dir, listener.getLocalPort(), "ALDraft");
                 var socket = listener.accept(); var wire = new Wire(socket)) {
                var hello = wire.hello();
                var profile = proxy.provision(hello, null);
                var draft = new Vault.Secret("LoopbackDraft735", null);
                proxy.vault.update(profile, ignored -> new Vault.Entry(null, null, draft));
                wire.send(ProtocolState.LOGIN, loginFinished(new GameProfile(UUID.randomUUID(), hello.getUsername())));
                assertInstanceOf(ServerboundLoginAcknowledgedPacket.class, wire.read(ProtocolState.LOGIN));
                if (phase == ProtocolState.CONFIGURATION) {
                    wire.send(phase, new ClientboundShowDialogConfigurationPacket(wire(config(Dialogs.LOGIN_ID, "password"))));
                } else {
                    wire.finishConfiguration();
                    wire.send(phase, new ClientboundSystemChatPacket(Component.text("Local fixture login prompt"), false));
                }
                proxy.awaitExpected(profile, phase);
                proxy.command("autologin submit draft login " + profile.account() + " " + profile.server());
                proxy.await("Authorized one local submission");
                if (phase == ProtocolState.CONFIGURATION) {
                    var result = wire.waitFor(phase, ServerboundCustomClickActionPacket.class);
                    assertEquals(Dialogs.LOGIN_ID, result.getId().asString());
                    assertTrue(draft.password().equals(((CompoundTag) MNBTIO.read(result.getPayload())).getString("password")));
                    wire.finishConfiguration();
                } else {
                    var result = wire.waitFor(phase, ServerboundChatCommandPacket.class);
                    assertTrue(("login " + draft.password()).equals(result.getCommand()));
                }
                assertNull(proxy.vault.get(profile).active());
                assertNull(proxy.vault.get(profile).draft());
                wire.send(ProtocolState.GAME, new ClientboundSystemChatPacket(Component.text("Successful login!"), false));
                proxy.await("Successful login!");
                assertTrue(draft.equals(proxy.vault.get(profile).active()));
                assertFalse(proxy.contains(draft.password()));
            }
        }
        System.out.println("PASS: terminal-authorized draft verified for chat and CONFIGURATION dialog; no credential in output.");
    }

    @Test void bundledOrJvmRuntimeReusesAnOfflineVaultViaTheStandaloneEditor() throws Exception {
        assumeTrue(RUNTIME != null && PLUGIN != null);
        String name = "ALVault";
        Path dir = temporary.resolve("editor-vault");
        try (var listener = listener()) {
            var key = new ProfileKey("offline:" + name, new ProfileKey.Endpoint("127.0.0.1", listener.getLocalPort()));
            Vault.Secret credential = new Vault.Secret("EditorFixtureOnly735", null);
            for (boolean first : List.of(true, false)) {
                try (var proxy = new ProxyProcess(dir, listener.getLocalPort(), name);
                     var socket = listener.accept(); var wire = new Wire(socket)) {
                    var hello = wire.hello();
                    proxy.provision(key, Rules.Preset.NONE);
                    if (first) {
                        proxy.vault.update(key, ignored -> new Vault.Entry(credential, null,
                            new Vault.Secret("UnusedEditorDraft013", null)));
                        Process editor = new ProcessBuilder(javaPath(), "-jar", PLUGIN, "clear-draft", key.account(), key.server().toString())
                            .directory(dir.toFile()).redirectErrorStream(true).start();
                        try {
                            assertTrue(editor.waitFor(10, TimeUnit.SECONDS));
                            assertEquals(0, editor.exitValue());
                            String output = new String(editor.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                            assertTrue(output.contains("Local vault updated"));
                            assertFalse(output.contains(credential.password()));
                        } finally {
                            if (editor.isAlive()) editor.destroyForcibly();
                        }
                        assertNull(proxy.vault.get(key).draft());
                    }
                    wire.send(ProtocolState.LOGIN, loginFinished(new GameProfile(UUID.randomUUID(), hello.getUsername())));
                    assertInstanceOf(ServerboundLoginAcknowledgedPacket.class, wire.read(ProtocolState.LOGIN));
                    wire.finishConfiguration();
                    wire.send(ProtocolState.GAME, new ClientboundSystemChatPacket(Component.text("Local fixture login prompt"), false));
                    var submit = wire.waitFor(ProtocolState.GAME, ServerboundChatCommandPacket.class);
                    assertTrue(("login " + credential.password()).equals(submit.getCommand()));
                    wire.send(ProtocolState.GAME, new ClientboundSystemChatPacket(Component.text("Successful login!"), false));
                    proxy.await("Successful login!");
                    assertTrue(credential.equals(proxy.vault.get(key).active()));
                    assertFalse(proxy.contains(credential.password()));
                }
            }
            if (NATIVE != null) {
                try (var contents = Files.list(dir.resolve("plugins"))) {
                    assertFalse(contents.anyMatch(path -> path.toString().endsWith(".jar")));
                }
            }
        }
        System.out.println("PASS: standalone editor and proxy shared the encrypted offline vault across fresh connections.");
    }

    @Test void authenticatedMinecraftControllerSavesRealAuthMeCredentialsAndHeadlessReconnectUsesThem() throws Exception {
        assumeTrue(RUNTIME != null && PLUGIN != null && CONTROLLER_PORT != null,
            "Supply a loopback Paper/AuthMe GAME backend with controllerPaperPort");
        UUID owner = UUID.fromString("26ebabd9-afb6-4d59-8757-d8202e42c906");
        UUID spectator = UUID.fromString("41a4b866-ef08-4e10-9d30-6ca51e0c4355");
        String name = "ALC" + UUID.randomUUID().toString().substring(0, 8);
        var secret = new Vault.Secret("LocalControllerFixture935", null);
        try (var authority = new FixtureSessionAuthority(temporary); var listener = listener()) {
            var local = new ProfileKey("offline:" + name, new ProfileKey.Endpoint("127.0.0.1", listener.getLocalPort()));
            Path dir = temporary.resolve("controller-runtime");
            for (int stage : TRUSTED_LOCAL ? List.of(0, 2, 4, 5) : List.of(0, 1, 2, 3, 4, 5)) {
                boolean register = stage == 0;
                boolean wrongController = stage == 1;
                boolean packetLogging = stage == 2;
                boolean unverified = stage == 3;
                boolean headless = stage == 5;
                boolean saves = !wrongController && !packetLogging && !unverified;
                int port;
                try (var reserve = listener()) { port = reserve.getLocalPort(); }
                try (var proxy = new ProxyProcess(dir, listener.getLocalPort(), name, 0,
                         new Downstream(port, authority.javaOptions(), !unverified && !TRUSTED_LOCAL, packetLogging));
                     var socket = listener.accept(); var wire = new Wire(socket);
                     var paper = new Socket(LOOPBACK, CONTROLLER_PORT)) {
                    wire.hello();
                    proxy.controllerProfile(local, owner, headless);
                    if (stage == (TRUSTED_LOCAL ? 2 : 1)) proxy.vault.update(local, ignored -> Vault.Entry.EMPTY);
                    for (byte[] frame : wire.initial) paper.getOutputStream().write(frame);
                    paper.getOutputStream().flush();
                    Thread toPaper = Thread.startVirtualThread(() -> transfer(socket, paper));
                    Thread toProxy = Thread.startVirtualThread(() -> transfer(paper, socket));
                    try {
                        if (headless) {
                            proxy.await("Successful login!");
                        } else {
                            proxy.await("Server started.");
                            Action expected = register ? Action.REGISTER : Action.LOGIN;
                            proxy.awaitExpected(local, ProtocolState.GAME, expected);
                            UUID connectedController = wrongController ? spectator : owner;
                            try (var actor = new FixtureController(port, wrongController ? "ALFixtureOther" : "ALFixtureOwner",
                                    connectedController, authority, unverified ? owner : null)) {
                                assertTrue(actor.ready.await(25, TimeUnit.SECONDS), () -> "Owner did not reach GAME: " + actor.loginTrace
                                    + "; auth fixture: " + proxy.connectionDiagnostics());
                                if (TRUSTED_LOCAL) proxy.awaitStatus("Trusted local/offline GAME controller: active (not verified)",
                                    "Expected the trusted local access boundary");
                                else if (!unverified) proxy.awaitController(connectedController);
                                else {
                                    proxy.awaitStatus("Verified GAME controller: none (Zenith downstream verification is disabled)",
                                        "An offline claim must not be accepted as the controller UUID");
                                    // This is a readiness report for the socket, not an AutoSave grant for this profile.
                                    proxy.awaitStatus("Trusted local/offline GAME controller: active (not verified)",
                                        "The negative control must finish the downstream login before it submits");
                                }
                                proxy.awaitExpected(local, ProtocolState.GAME, expected);
                                if (!CONTROLLER_CHAT && saves) {
                                    assertTrue(actor.dialog.await(5, TimeUnit.SECONDS), "AuthMe GAME dialog did not reach the controller");
                                }
                                String command = CONTROLLER_CHAT ? (register ? "reg" : "l") : (register ? "register" : "login");
                                if (register) {
                                    try (var viewer = new FixtureController(port, "ALFixtureViewer", spectator, authority)) {
                                        assertTrue(viewer.ready.await(15, TimeUnit.SECONDS), () -> "Spectator did not reach GAME: " + viewer.loginTrace);
                                        viewer.command(command + " SpectatorOnlyFixture735 SpectatorOnlyFixture735");
                                        assertEquals(Vault.Entry.EMPTY, proxy.vault.get(local));
                                    }
                                }
                                assertEquals(Vault.Entry.EMPTY, proxy.vault.get(local));
                                actor.command(command + " " + secret.password() + (register ? " " + secret.password() : ""));
                                proxy.await(register ? "Successfully registered!" : "Successful login!");
                                if (!saves) assertEquals(Vault.Entry.EMPTY, proxy.vault.get(local));
                                else assertTrue(secret.equals(proxy.vault.get(local).active()), "Authorized controller submission was not saved");
                            }
                        }
                        assertFalse(proxy.contains(secret.password()));
                        assertFalse(proxy.contains("SpectatorOnlyFixture735"));
                    } finally {
                        paper.close();
                        socket.close();
                        toPaper.join(1000);
                        toProxy.join(1000);
                    }
                }
            }
        }
        System.out.println(TRUSTED_LOCAL
            ? "PASS: trusted loopback offline controller with whitelist off registered and logged in manually; logging and spectator did not save; headless reconnect used the vault."
            : "PASS: authenticated downstream controller registered and logged in manually; logging, a claimed offline UUID, another verified controller and a spectator did not save; headless reconnect used the saved vault.");
    }

    @Test void normalTerminalSaySavesOnlyAfterRealAuthMeSuccess() throws Exception {
        assumeTrue(RUNTIME != null && PLUGIN != null && TERMINAL_PORT != null,
            "Supply a loopback Paper/AuthMe GAME backend with terminalPaperPort");
        String name = "ALT" + UUID.randomUUID().toString().substring(0, 8);
        var secret = new Vault.Secret("LocalTerminalFixture975", null);
        String rejected = "LocalTerminalWrong246";
        try (var listener = listener()) {
            var local = new ProfileKey("offline:" + name, new ProfileKey.Endpoint("127.0.0.1", listener.getLocalPort()));
            for (int stage = 0; stage < 5; stage++) {
                boolean register = stage == 0;
                boolean packetLogging = stage == 1;
                boolean wrong = stage == 2;
                boolean headless = stage == 4;
                Path dir = temporary.resolve("terminal-runtime");
                try (var proxy = new ProxyProcess(dir, listener.getLocalPort(), name, 0,
                         new Downstream(0, List.of(), true, packetLogging));
                     var socket = listener.accept(); var wire = new Wire(socket);
                     var paper = new Socket(LOOPBACK, TERMINAL_PORT)) {
                    wire.hello();
                    proxy.terminalProfile(local, headless);
                    for (byte[] frame : wire.initial) paper.getOutputStream().write(frame);
                    paper.getOutputStream().flush();
                    Thread toPaper = Thread.startVirtualThread(() -> transfer(socket, paper));
                    Thread toProxy = Thread.startVirtualThread(() -> transfer(paper, socket));
                    try {
                        if (headless) {
                            proxy.await("Successful login!");
                        } else {
                            if (TERMINAL_CHAT) proxy.await(register ? "register to the server" : "login with the command");
                            proxy.awaitExpected(local, ProtocolState.GAME, register ? Action.REGISTER : Action.LOGIN);
                            var savedBefore = proxy.vault.get(local);
                            String command = TERMINAL_CHAT ? (register ? "reg" : "l") : (register ? "register" : "login");
                            String word = wrong ? rejected : secret.password();
                            String say = register ? "say" : (wrong ? "sendMessage" : (stage == 3 ? "m" : "say"));
                            proxy.command(say + " /" + command + " " + word + (register ? " " + word : ""));
                            if (packetLogging) {
                                proxy.await("Zenith packet logging is enabled.");
                                assertEquals(savedBefore, proxy.vault.get(local));
                                assertFalse(proxy.contains("Successful login!"));
                            } else if (wrong) {
                                proxy.await("Wrong password!");
                                assertEquals(savedBefore, proxy.vault.get(local));
                            } else {
                                proxy.await("AutoLogin: terminal auth queued");
                                proxy.await(register ? "Successfully registered!" : "Successful login!");
                                assertTrue(secret.equals(proxy.vault.get(local).active()));
                            }
                        }
                        assertFalse(proxy.contains(secret.password()));
                        assertFalse(proxy.contains(rejected));
                        try (var paths = Files.walk(dir)) {
                            assertFalse(paths.anyMatch(path -> path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith("history")));
                        }
                    } finally {
                        paper.close();
                        socket.close();
                        toPaper.join(1000);
                        toProxy.join(1000);
                    }
                }
            }
        }
        System.out.println("PASS: real terminal say registered and logged in, headless reconnect used the saved vault, rejection and logging did not overwrite it, and output contained neither synthetic password.");
    }

    @Test void pinnedBackendRegistersAndReusesTheExplicitOfflineProfileAfterReconnect() throws Exception {
        assumeTrue(RUNTIME != null && PLUGIN != null && PAPER_PORT != null,
            "Supply the runtime JAR and matching loopback Paper port for this test");
        int paperPort = Integer.parseInt(PAPER_PORT);
        String username = "AL" + UUID.randomUUID().toString().substring(0, 8);
        try (var listener = listener()) {
            var registered = paperJourney(listener, paperPort, username, true, false, temporary.resolve("offline"));
            if (PAPER_EMAIL_ONLY) {
                assertNull(registered.secret().password());
                assertEquals(FIXTURE_EMAIL, registered.secret().email());
                System.out.println("PASS: disposable AuthMe accepted email-only registration; no password was fabricated or activated.");
                return;
            }
            assertEquals(PAPER_BACKEND.equals("Paper/OpeNLogin") ? 14 : 24, registered.secret().password().length());
            if (PAPER_EMAIL) assertTrue(FIXTURE_EMAIL.equals(registered.secret().email()));
            var login = paperJourney(listener, paperPort, username, false, false, temporary.resolve("offline"));
            if (MC.equals("1.21.11")) assertNotEquals(registered.originalUuid(), login.originalUuid());
            assertTrue(registered.secret().equals(login.secret()));
            if (PAPER_WRONG_PASSWORD) {
                assertEquals("GAME", PAPER_PHASE, "The wrong-password fixture uses the postjoin dialog with a prompt retry");
                paperJourney(listener, paperPort, username, false, true, temporary.resolve("wrong"));
            }
        }
        System.out.println("PASS: disposable " + PAPER_BACKEND + " accepted registration" + (PAPER_EMAIL ? " with required email" : "")
            + " and a second login with the same opt-in offline profile in " + PAPER_PHASE + " via Zenith " + RELEASE_MC
            + (BACKEND_PROTOCOL == 0 ? "." : " (translated backend protocol " + BACKEND_PROTOCOL + ")."));
    }

    private record PaperJourney(UUID originalUuid, Vault.Secret secret) {}

    private static PaperJourney paperJourney(ServerSocket listener, int paperPort, String username, boolean register, boolean wrong,
                                             Path dir) throws Exception {
        Rules.Preset preset = switch (PAPER_BACKEND) {
            case "Paper/AuthMe chat" -> Rules.Preset.AUTHME_EN;
            case "Paper/OpeNLogin" -> Rules.Preset.OPENLOGIN_EN;
            case "Paper/nLogin" -> Rules.Preset.NLOGIN_EN;
            case "Paper/LibreLogin" -> Rules.Preset.LIBRELOGIN_EN;
            case "Velocity/LimboAuth" -> Rules.Preset.LIMBOAUTH_EN;
            default -> Rules.Preset.NONE;
        };
        try (var proxy = new ProxyProcess(dir, listener.getLocalPort(), username, BACKEND_PROTOCOL);
             var socket = listener.accept(); var wire = new Wire(socket); var paper = new Socket()) {
            var hello = wire.hello();
            var key = new ProfileKey("offline:" + username, new ProfileKey.Endpoint("127.0.0.1", listener.getLocalPort()));
            var wrongCredential = new Vault.Secret("SyntheticWrongOnly739", null);
            if (wrong) proxy.vault.update(key, ignored -> new Vault.Entry(wrongCredential, null, null));
            if (register && (PAPER_EMAIL || PAPER_EMAIL_ONLY)) {
                proxy.vault.update(key, ignored -> new Vault.Entry(new Vault.Secret(null, FIXTURE_EMAIL), null, null));
            }
            proxy.provision(key, preset);
            paper.connect(new InetSocketAddress(LOOPBACK, paperPort), 5000);
            var toPaper = paper.getOutputStream();
            for (byte[] frame : wire.initial) toPaper.write(frame);
            toPaper.flush();
            Thread upstream = Thread.startVirtualThread(() -> transfer(socket, paper));
            Thread downstream = Thread.startVirtualThread(() -> transfer(paper, socket));
            try {
                if (wrong) {
                    proxy.await("Wrong password!");
                    // This AuthMe fixture disconnects on a bad password. Preserve the original vault and observe the final result.
                    proxy.await("Disconnected:");
                    assertEquals(1, proxy.count("Wrong password!"));
                    assertTrue(wrongCredential.equals(proxy.vault.get(key).active()));
                    assertFalse(proxy.contains(wrongCredential.password()));
                    System.out.println("PASS: real AuthMe disconnected on the synthetic wrong password; the vault was unchanged.");
                    return null;
                }
                if (PAPER_EMAIL_ONLY) {
                    proxy.await("Your account isn't activated yet, please check your emails!");
                    var entry = proxy.vault.get(key);
                    assertNotNull(entry.pending());
                    assertEquals(new Vault.Secret(null, FIXTURE_EMAIL), entry.active());
                    assertFalse(proxy.contains(FIXTURE_EMAIL));
                    proxy.command("autologin status");
                    proxy.await("Last submission phase: " + PAPER_PHASE);
                    return new PaperJourney(hello.getProfileId(), entry.pending());
                }
                if (preset != Rules.Preset.NONE) {
                    Rules.Signal prompt = register ? Rules.Signal.REGISTER_PROMPT : Rules.Signal.LOGIN_PROMPT;
                    proxy.await(Rules.preset(preset).stream().filter(trigger -> trigger.signal() == prompt).findFirst().orElseThrow().text());
                    proxy.command("autologin status");
                    proxy.await("Enabled: true; profiles: 1; session:");
                }
                var signal = register ? Rules.Signal.REGISTER_SUCCESS : Rules.Signal.LOGIN_SUCCESS;
                String success = preset == Rules.Preset.NONE ? (register ? "Successfully registered!" : "Successful login!")
                    : Rules.preset(preset).stream().filter(trigger -> trigger.signal() == signal).findFirst().orElseThrow().text();
                proxy.await(success);
                awaitCondition(() -> {
                    try {
                        var entry = proxy.vault.get(key);
                        return entry.active() != null && entry.active().password() != null && entry.pending() == null;
                    }
                    catch (IOException failure) { return false; }
                }, "Paper auth result did not reach vault");
                if (preset != Rules.Preset.LIMBOAUTH_EN) {
                    proxy.command("autologin status");
                    proxy.await("session: VERIFIED");
                    proxy.await("Last submission phase: " + PAPER_PHASE);
                }
                var secret = proxy.vault.get(key).active();
                if (PAPER_REAUTH && !register) {
                    assertEquals("GAME", PAPER_PHASE);
                    for (int cycle = 1; cycle <= 2; cycle++) {
                        long verified = proxy.count("session: VERIFIED");
                        proxy.command("say /logout");
                        proxy.await("Logged out successfully!", cycle);
                        proxy.await("Successful login!", cycle + 1);
                        proxy.command("autologin status");
                        proxy.await("session: VERIFIED", verified + 1);
                        if (cycle == 1) Thread.sleep(AuthEngine.REAUTH_COOLDOWN_MS);
                    }
                    assertTrue(secret.equals(proxy.vault.get(key).active()));
                    System.out.println("PASS: real Paper/AuthMe accepted two /logout and automatic GAME re-login cycles on one connection.");
                }
                assertFalse(proxy.contains(secret.password()), "Synthetic secret must not appear in Zenith output");
                if (PAPER_EMAIL) assertFalse(proxy.contains(FIXTURE_EMAIL));
                assertEquals(Vault.Entry.EMPTY, proxy.vault.get(new ProfileKey(hello.getProfileId(), key.server())));
                return new PaperJourney(hello.getProfileId(), secret);
            } finally {
                paper.close();
                socket.close();
                upstream.join(1000);
                downstream.join(1000);
            }
        }
    }

    private static void transfer(Socket from, Socket to) {
        try {
            from.getInputStream().transferTo(to.getOutputStream());
            to.shutdownOutput();
        } catch (IOException closing) {
            // Both ends are closed by the test after the check.
        }
    }

    private static ClientboundLoginFinishedPacket loginFinished(GameProfile profile) throws Exception {
        if (MC.equals("1.21.11")) return ClientboundLoginFinishedPacket.class.getConstructor(GameProfile.class).newInstance(profile);
        return ClientboundLoginFinishedPacket.class.getConstructor(GameProfile.class, UUID.class).newInstance(profile, UUID.randomUUID());
    }

    private static ServerSocket listener() throws IOException {
        var listener = new ServerSocket(0, 4, LOOPBACK);
        listener.setSoTimeout(25_000);
        return listener;
    }

    private static String javaPath() { return Path.of(System.getProperty("java.home"), "bin", "java").toString(); }

    private static void awaitCondition(BooleanSupplier condition, String failure) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline >= 0) fail(failure);
            Thread.sleep(30);
        }
    }

    private record Downstream(int port, List<String> options, boolean verify, boolean packetLogging) {}

    private static final class ProxyProcess implements AutoCloseable {
        final List<String> log = new ArrayList<>();
        final PrivateFiles files;
        final Vault vault;
        final int port;
        final Process process;
        final Thread reader;

        ProxyProcess(Path dir, int port, String username) throws IOException {
            this(dir, port, username, 0);
        }

        ProxyProcess(Path dir, int port, String username, int backendProtocol) throws IOException {
            this(dir, port, username, backendProtocol, null);
        }

        ProxyProcess(Path dir, int port, String username, int backendProtocol, Downstream downstream) throws IOException {
            this.port = port;
            Files.createDirectories(dir.resolve("plugins"));
            files = new PrivateFiles(dir.resolve(PrivateFiles.DIRECTORY));
            vault = new Vault(files);
            if (NATIVE == null) Files.copy(Path.of(PLUGIN), dir.resolve("plugins").resolve(Path.of(PLUGIN).getFileName()), StandardCopyOption.REPLACE_EXISTING);
            Files.writeString(dir.resolve("config.json"), """
                {"authentication":{"accountType":"offline","username":"%s","offlineUUID":"%s"},
                "client":{"autoConnect":true,"bindAddress":"127.0.0.1","server":{"address":"127.0.0.1","port":%d},
                  "viaversion":{"enabled":%s,"autoProtocolVersion":false,"protocolVersion":%d},"extra":{"logChatMessages":true}},
                "server":{"enabled":%s,"bind":{"address":"127.0.0.1","port":%d},"healthCheck":false,"verifyUsers":%s,
                  "connectionTestOnStart":false,"queueStatusRefreshWhileNotOn2b2t":false,"viaversion":{"enabled":false},
                  "extra":{"whitelist":{"enable":false,"autoAddClient":false}},"spectator":{"whitelistEnabled":false},
                  "ping":{"lanBroadcast":false},"loginRateLimiter":{"enabled":false}},
                "inGameCommands":{"enable":false},"interactiveTerminal":{"alwaysOnCompletions":false,"logToDiscord":true},
                 "debug":{"packetLog":{"enabled":%s,
                  "packetFilterList":["clientintentionpacket"],"serverPacketLog":{"received":true,"receivedBody":true},
                  "clientPacketLog":{"preSent":true,"preSentBody":true}}},
                "discord":{"enable":false},"database":{"enabled":false},"plugins":{"enabled":true}}
                """.formatted(username, OFFLINE_ID, port, backendProtocol != 0, backendProtocol,
                    downstream != null && downstream.port != 0, downstream == null ? 0 : downstream.port, downstream == null || downstream.verify,
                    downstream != null && downstream.packetLogging));
            Files.writeString(dir.resolve("launch_config.json"), """
                {"auto_update":false,"auto_update_launcher":false,"release_channel":"%s.%s"}
                """.formatted(NATIVE == null ? "java" : "linux", RELEASE_MC));
            var args = new ArrayList<>(List.of(NATIVE == null ? javaPath() : NATIVE, "-XX:ActiveProcessorCount=2", "-Xmx512m"));
            if (downstream != null) args.addAll(downstream.options);
            if (NATIVE == null) args.addAll(List.of("-jar", RUNTIME));
            ProcessBuilder start = new ProcessBuilder(args);
            process = start.directory(dir.toFile()).redirectErrorStream(true).start();
            reader = Thread.startVirtualThread(() -> {
                try (var input = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    for (String line; (line = input.readLine()) != null;) {
                        synchronized (log) {
                            log.add(line.replaceAll("\\u001B\\[[;\\d]*m", ""));
                            log.notifyAll();
                        }
                    }
                } catch (IOException closing) {
                    // Closing the process also closes the stream.
                }
            });
        }

        ProfileKey provision(ServerboundHelloPacket hello, Vault.Secret active) throws Exception {
            var endpoint = new ProfileKey.Endpoint("127.0.0.1", port);
            var key = new ProfileKey(hello.getProfileId(), endpoint);
            if (active != null) vault.update(key, ignored -> new Vault.Entry(active, null, null));
            provision(key, Rules.Preset.NONE);
            return key;
        }

        void provision(ProfileKey key, Rules.Preset preset) throws Exception {
            await("Loading Plugin: autologin");
            String triggers = preset != Rules.Preset.NONE ? "\"preset\":\"" + preset.name() + "\"" : """
                "triggers":[{"signal":"REGISTER_SUCCESS","text":"Successfully registered!"},
                  {"signal":"LOGIN_SUCCESS","text":"Successful login!"},
                  {"signal":"LOGOUT_SUCCESS","text":"Logged out successfully!"},
                  {"signal":"FAILURE","text":"Wrong password!"},
                  {"signal":"LOGIN_PROMPT","text":"Local fixture login prompt"}]""";
            files.locked(() -> {
                files.write("config.json", """
                    {"enabled":true,"profiles":[{"account":"%s","server":"%s","login":true,"register":true,
                      "authmeDialogs":true,"autosave":true,"delayMs":30,%s}]}
                    """.formatted(key.account(), key.server(), triggers).getBytes(StandardCharsets.UTF_8));
                return null;
            });
            command("autologin config reload");
            await("Configuration reloaded.");
        }

        void awaitExpected(ProfileKey profile, ProtocolState phase) throws Exception {
            awaitExpected(profile, phase, Action.LOGIN);
        }

        void awaitExpected(ProfileKey profile, ProtocolState phase, Action action) throws Exception {
            String expected = "Expected: " + action + " in " + phase + " for " + profile;
            awaitStatus(expected, "No eligible local prompt appeared");
        }

        void awaitController(UUID controller) throws Exception {
            awaitStatus("Verified GAME controller: " + controller, "Controller proof unavailable");
        }

        private void awaitStatus(String expected, String failure) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!contains(expected) && System.nanoTime() - deadline < 0) {
                command("autologin status");
                Thread.sleep(80);
            }
            assertTrue(contains(expected), () -> failure + ": " + connectionDiagnostics());
        }

        void controllerProfile(ProfileKey key, UUID owner, boolean headless) throws Exception {
            await("Loading Plugin: autologin");
            files.locked(() -> {
                files.write("config.json", """
                    {"enabled":true,"profiles":[{"account":"%s","server":"%s","login":%s,"register":false,
                      "authmeDialogs":true,"autosaveController":"%s","trustedLocalAutosave":%s,"delayMs":50,"loginCommand":"%s","registerCommand":"%s",
                      "triggers":[{"signal":"REGISTER_SUCCESS","text":"Successfully registered!"},
                        {"signal":"LOGIN_SUCCESS","text":"Successful login!"},{"signal":"FAILURE","text":"Wrong password!"}],
                      "partialPrompts":[{"signal":"REGISTER_PROMPT","text":"register to the server"},
                        {"signal":"LOGIN_PROMPT","text":"login with the command"}]}]}
                    """.formatted(key.account(), key.server(), headless, owner, TRUSTED_LOCAL, CONTROLLER_CHAT ? "l" : "login", CONTROLLER_CHAT ? "reg" : "register")
                    .getBytes(StandardCharsets.UTF_8));
                return null;
            });
            command("autologin config reload");
            await("Configuration reloaded.");
        }

        void terminalProfile(ProfileKey key, boolean headless) throws Exception {
            await("Loading Plugin: autologin");
            files.locked(() -> {
                files.write("config.json", """
                    {"enabled":true,"profiles":[{"account":"%s","server":"%s","login":%s,"register":false,
                      "authmeDialogs":true,"terminalAutosave":true,"delayMs":50,"loginCommand":"%s","registerCommand":"%s",
                      "triggers":[{"signal":"REGISTER_SUCCESS","text":"Successfully registered!"},
                        {"signal":"LOGIN_SUCCESS","text":"Successful login!"},{"signal":"FAILURE","text":"Wrong password!"}],
                      "partialPrompts":[{"signal":"REGISTER_PROMPT","text":"register to the server"},
                        {"signal":"LOGIN_PROMPT","text":"login with the command"}]}]}
                    """.formatted(key.account(), key.server(), headless, TERMINAL_CHAT ? "l" : "login", TERMINAL_CHAT ? "reg" : "register")
                    .getBytes(StandardCharsets.UTF_8));
                return null;
            });
            command("autologin config reload");
            await("Configuration reloaded.");
        }

        void command(String input) throws IOException {
            var console = process.getOutputStream();
            console.write((input + "\n").getBytes(StandardCharsets.UTF_8));
            console.flush();
        }

        boolean contains(String value) {
            return count(value) != 0;
        }

        long count(String value) { synchronized (log) { return log.stream().filter(line -> line.contains(value)).count(); } }

        String connectionDiagnostics() {
            synchronized (log) {
                return log.stream().filter(line -> line.contains("FixtureOwner") || line.contains("Exception")
                    || line.contains("hasJoined") || line.contains("[Server]") || line.contains("Verified GAME controller:"))
                    .distinct().limit(20).toList().toString();
            }
        }

        void await(String expected) throws InterruptedException {
            await(expected, 1);
        }

        void await(String expected, long occurrences) throws InterruptedException {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
            synchronized (log) {
                while (count(expected) < occurrences) {
                    long remaining = until - System.nanoTime();
                    if (remaining <= 0 || !process.isAlive()) {
                        String status = log.stream().filter(line -> line.matches("Enabled: (true|false); profiles: \\d+; session: [A-Z_]+"))
                            .reduce((first, last) -> last).orElse("status unavailable");
                        fail("Zenith output missing: " + expected + " (" + status + ")");
                    }
                    TimeUnit.NANOSECONDS.timedWait(log, remaining);
                }
            }
        }

        @Override public void close() throws InterruptedException {
            process.destroy();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
            reader.join(1000);
        }
    }

    private static final class Wire implements AutoCloseable {
        final Socket socket;
        final DataInputStream input;
        final List<byte[]> initial = new ArrayList<>(2);
        Packet last;

        Wire(Socket socket) throws IOException {
            this.socket = socket;
            socket.setSoTimeout(15_000);
            input = new DataInputStream(socket.getInputStream());
        }

        ServerboundHelloPacket hello() throws IOException {
            assertInstanceOf(ClientIntentionPacket.class, capture(ProtocolState.HANDSHAKE));
            return assertInstanceOf(ServerboundHelloPacket.class, capture(ProtocolState.LOGIN));
        }

        void finishConfiguration() throws IOException {
            send(ProtocolState.CONFIGURATION, new ClientboundFinishConfigurationPacket());
            waitFor(ProtocolState.CONFIGURATION, ServerboundFinishConfigurationPacket.class);
        }

        private Packet capture(ProtocolState state) throws IOException {
            byte[] frame = frame();
            byte[] full = framed(frame);
            initial.add(full);
            return decode(frame, state);
        }

        Packet read(ProtocolState state) throws IOException { return last = decode(frame(), state); }

        private static Packet decode(byte[] frame, ProtocolState state) {
            var buf = Unpooled.wrappedBuffer(frame);
            try {
                var registry = MinecraftCodec.CODEC.getCodec(state);
                Packet result = registry.createServerboundPacket(MinecraftTypes.readVarInt(buf), buf, null);
                assertFalse(buf.isReadable(), "Fixture packet must be consumed completely");
                return result;
            } finally {
                buf.release();
            }
        }

        private byte[] frame() throws IOException {
            int length = 0;
            for (int shift = 0; shift < 28; shift += 7) {
                int value = input.readUnsignedByte();
                length |= (value & 127) << shift;
                if (value < 128) {
                    if (length < 1 || length > 65_536) throw new IOException("Unexpected frame size in fixture");
                    byte[] data = input.readNBytes(length);
                    if (data.length != length) throw new EOFException();
                    return data;
                }
            }
            throw new IOException("Invalid fixture frame");
        }

        <T extends Packet> T waitFor(ProtocolState state, Class<T> type) throws IOException {
            for (int i = 0; i < 30; i++) {
                Packet packet = read(state);
                if (type.isInstance(packet)) return type.cast(packet);
            }
            throw new IOException("Expected wire response was absent");
        }

        void send(ProtocolState state, MinecraftPacket packet) throws IOException {
            var buf = Unpooled.buffer();
            try {
                MinecraftTypes.writeVarInt(buf, MinecraftCodec.CODEC.getCodec(state).getClientboundId(packet));
                packet.serialize(buf);
                byte[] bytes = new byte[buf.readableBytes()];
                buf.readBytes(bytes);
                socket.getOutputStream().write(framed(bytes));
            } finally {
                buf.release();
            }
        }

        private static byte[] framed(byte[] content) {
            var buf = Unpooled.buffer();
            try {
                MinecraftTypes.writeVarInt(buf, content.length);
                buf.writeBytes(content);
                byte[] result = new byte[buf.readableBytes()];
                buf.readBytes(result);
                return result;
            } finally {
                buf.release();
            }
        }

        @Override public void close() throws IOException { socket.close(); }
    }
}
