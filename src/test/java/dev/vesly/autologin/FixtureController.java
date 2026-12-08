package dev.vesly.autologin;

import com.zenith.feature.api.sessionserver.SessionServerApi;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.ints.IntSets;
import org.geysermc.mcprotocollib.auth.GameProfile;
import org.geysermc.mcprotocollib.network.Session;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.network.tcp.TcpClientSession;
import org.geysermc.mcprotocollib.network.tcp.TcpConnectionManager;
import org.geysermc.mcprotocollib.protocol.ClientListener;
import org.geysermc.mcprotocollib.protocol.MinecraftProtocol;
import org.geysermc.mcprotocollib.protocol.data.ProtocolState;
import org.geysermc.mcprotocollib.protocol.data.game.chunk.PalettedWorldState;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundLoginPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundShowDialogGamePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatCommandPacket;
import org.geysermc.mcprotocollib.protocol.packet.login.clientbound.ClientboundHelloPacket;
import org.geysermc.mcprotocollib.protocol.packet.login.clientbound.ClientboundLoginCompressionPacket;
import org.geysermc.mcprotocollib.protocol.packet.login.serverbound.ServerboundKeyPacket;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import java.security.GeneralSecurityException;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

final class FixtureController implements AutoCloseable {
    private final TcpConnectionManager manager = new TcpConnectionManager(1);
    private final TcpClientSession session;
    final CountDownLatch ready = new CountDownLatch(1);
    final CountDownLatch dialog = new CountDownLatch(1);
    final CopyOnWriteArrayList<String> loginTrace = new CopyOnWriteArrayList<>();

    FixtureController(int port, String name, UUID authenticatedId, FixtureSessionAuthority authority) throws GeneralSecurityException {
        this(port, name, authenticatedId, authority, null);
    }

    FixtureController(int port, String name, UUID authenticatedId, FixtureSessionAuthority authority, UUID claimedId)
            throws GeneralSecurityException {
        var generator = KeyGenerator.getInstance("AES");
        generator.init(128);
        SecretKey key = generator.generateKey();
        var world = fixtureWorld();
        var protocol = new MinecraftProtocol(new GameProfile(claimedId == null ? UUID.randomUUID() : claimedId, name), null);
        session = new TcpClientSession("127.0.0.1", port, "127.0.0.1", 0, protocol, manager) {
            @Override public PalettedWorldState getPalettedWorldState() { return world; }
        };
        session.addListener(new ClientListener(ProtocolState.LOGIN, false) {
            @Override public void packetReceived(Session s, Packet packet) {
                if (loginTrace.size() < 16) loginTrace.add(packet.getClass().getSimpleName());
                if (packet instanceof ClientboundHelloPacket hello) {
                    authority.authorize(name, SessionServerApi.INSTANCE.getSharedSecret(hello.getServerId(), hello.getPublicKey(), key), authenticatedId);
                    s.send(new ServerboundKeyPacket(hello.getPublicKey(), key, hello.getChallenge()), write -> {
                        if (write.isSuccess()) s.enableEncryption(key);
                    });
                    return;
                }
                if (packet instanceof ClientboundLoginCompressionPacket compression) {
                    s.setCompressionThreshold(compression.getThreshold(), -1, false);
                    return;
                }
                super.packetReceived(s, packet);
                if (packet instanceof ClientboundLoginPacket) ready.countDown();
                if (packet instanceof ClientboundShowDialogGamePacket) dialog.countDown();
            }

            @Override public void disconnected(Session s, net.kyori.adventure.text.Component reason, Throwable cause) {
                loginTrace.add(com.zenith.util.ComponentSerializer.serializePlain(reason));
            }
        });
        session.connect(true, false);
    }

    private static PalettedWorldState fixtureWorld() {
        try {
            var type = PalettedWorldState.class;
            if (org.geysermc.mcprotocollib.protocol.codec.MinecraftCodec.CODEC.getMinecraftVersion().equals("1.21.11")) {
                return type.getConstructor(int.class, int.class, int.class, int.class, int.class).newInstance(24, 32768, 0, 64, 1);
            }
            return type.getConstructor(int.class, int.class, int.class, int.class, int.class, IntSet.class)
                .newInstance(24, 32768, 0, 64, 1, IntSets.EMPTY_SET);
        } catch (ReflectiveOperationException incompatible) {
            throw new IllegalStateException("Unexpected protocol fixture API", incompatible);
        }
    }

    void command(String command) {
        session.getChannel().eventLoop().execute(() -> session.send(new ServerboundChatCommandPacket(command)));
    }

    @Override public void close() throws InterruptedException {
        if (session.getChannel() != null) session.getChannel().close().await(3, TimeUnit.SECONDS);
        manager.close();
    }
}
