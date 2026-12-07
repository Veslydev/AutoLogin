package dev.vesly.autologin;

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
                assertFalse(proxy.contains(password), "Synthetic secret must not appear in Zenith output");
                System.out.println("PASS: Zenith " + RELEASE_MC + " loaded AutoLogin; CONFIGURATION registration and GAME login verified over loopback.");
            }
        }
    }

    @Test void paperAuthMeRegistersAndLogsInWithTheSameSyntheticAccountName() throws Exception {
        assumeTrue(RUNTIME != null && PLUGIN != null && PAPER_PORT != null,
            "Supply the runtime JAR and matching loopback Paper port for this test");
        int paperPort = Integer.parseInt(PAPER_PORT);
        String username = "AL" + UUID.randomUUID().toString().substring(0, 8);
        Vault.Secret registered = paperJourney(paperPort, username, null, temporary.resolve("register"));
        assertNotNull(registered);
        assertTrue(registered.password().length() == 24);
        assertEquals(registered, paperJourney(paperPort, username, registered, temporary.resolve("login")));
        System.out.println("PASS: disposable Paper " + MC + "/AuthMe accepted synthetic registration and a separate headless login in " + PAPER_PHASE + ".");
    }

    private static Vault.Secret paperJourney(int paperPort, String username, Vault.Secret credential, Path dir) throws Exception {
        try (var listener = listener(); var proxy = new ProxyProcess(dir, listener.getLocalPort(), username);
             var socket = listener.accept(); var wire = new Wire(socket); var paper = new Socket()) {
            var hello = wire.hello();
            var key = proxy.provision(hello, credential);
            paper.connect(new InetSocketAddress(LOOPBACK, paperPort), 5000);
            var toPaper = paper.getOutputStream();
            for (byte[] frame : wire.initial) toPaper.write(frame);
            toPaper.flush();
            Thread upstream = Thread.startVirtualThread(() -> transfer(socket, paper));
            Thread downstream = Thread.startVirtualThread(() -> transfer(paper, socket));
            try {
                proxy.await(credential == null ? "Successfully registered!" : "Successful login!");
                awaitCondition(() -> {
                    try { return proxy.vault.get(key).active() != null && proxy.vault.get(key).pending() == null; }
                    catch (IOException failure) { return false; }
                }, "Paper auth result did not reach vault");
                proxy.command("autologin status");
                proxy.await("session: VERIFIED");
                proxy.await("Last submission phase: " + PAPER_PHASE);
                var secret = proxy.vault.get(key).active();
                assertFalse(proxy.contains(secret.password()), "Synthetic secret must not appear in Zenith output");
                return secret;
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

    private static void awaitCondition(BooleanSupplier condition, String failure) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline >= 0) fail(failure);
            Thread.sleep(30);
        }
    }

    private static final class ProxyProcess implements AutoCloseable {
        final List<String> log = new ArrayList<>();
        final PrivateFiles files;
        final Vault vault;
        final int port;
        final Process process;
        final Thread reader;

        ProxyProcess(Path dir, int port, String username) throws IOException {
            this.port = port;
            Files.createDirectories(dir.resolve("plugins"));
            files = new PrivateFiles(dir.resolve(PrivateFiles.DIRECTORY));
            vault = new Vault(files);
            Files.copy(Path.of(PLUGIN), dir.resolve("plugins").resolve(Path.of(PLUGIN).getFileName()));
            Files.writeString(dir.resolve("config.json"), """
                {"authentication":{"accountType":"offline","username":"%s","offlineUUID":"%s"},
                "client":{"autoConnect":true,"bindAddress":"127.0.0.1","server":{"address":"127.0.0.1","port":%d},
                  "viaversion":{"enabled":false},"extra":{"logChatMessages":true}},
                "server":{"enabled":false,"bind":{"address":"127.0.0.1","port":0},"healthCheck":false,
                  "connectionTestOnStart":false,"queueStatusRefreshWhileNotOn2b2t":false,"viaversion":{"enabled":false}},
                "discord":{"enable":false},"database":{"enabled":false},"plugins":{"enabled":true}}
                """.formatted(username, OFFLINE_ID, port));
            Files.writeString(dir.resolve("launch_config.json"), """
                {"auto_update":false,"auto_update_launcher":false,"release_channel":"java.%s"}
                """.formatted(RELEASE_MC));
            process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:ActiveProcessorCount=2", "-Xmx512m", "-jar", RUNTIME).directory(dir.toFile()).redirectErrorStream(true).start();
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
            await("Loading Plugin: autologin");
            var endpoint = new ProfileKey.Endpoint("127.0.0.1", port);
            var key = new ProfileKey(hello.getProfileId(), endpoint);
            if (active != null) vault.update(key, ignored -> new Vault.Entry(active, null, null));
            files.locked(() -> {
                files.write("config.json", """
                    {"enabled":true,"profiles":[{"account":"%s","server":"%s","login":true,"register":true,
                      "authmeDialogs":true,"delayMs":30,"triggers":[
                        {"signal":"REGISTER_SUCCESS","text":"Successfully registered!"},
                        {"signal":"LOGIN_SUCCESS","text":"Successful login!"}]}]}
                    """.formatted(key.account(), key.server()).getBytes(StandardCharsets.UTF_8));
                return null;
            });
            command("autologin config reload");
            await("Configuration reloaded.");
            return key;
        }

        void command(String input) throws IOException {
            var console = process.getOutputStream();
            console.write((input + "\n").getBytes(StandardCharsets.UTF_8));
            console.flush();
        }

        boolean contains(String value) {
            synchronized (log) { return log.stream().anyMatch(line -> line.contains(value)); }
        }

        void await(String expected) throws InterruptedException {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
            synchronized (log) {
                while (!contains(expected)) {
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
