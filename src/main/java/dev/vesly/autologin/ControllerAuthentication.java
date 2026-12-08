package dev.vesly.autologin;

import com.zenith.Proxy;
import com.zenith.network.codec.PacketHandlerCodec;
import com.zenith.network.codec.PacketHandlerStateCodec;
import com.zenith.network.codec.PostOutgoingPacketHandler;
import com.zenith.network.server.ServerSession;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.AttributeKey;
import org.geysermc.mcprotocollib.network.tcp.TcpPacketEncryptionDecoder;
import org.geysermc.mcprotocollib.network.tcp.TcpPacketEncryptionEncoder;
import org.geysermc.mcprotocollib.protocol.data.ProtocolState;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundLoginPacket;
import org.geysermc.mcprotocollib.protocol.packet.login.clientbound.ClientboundHelloPacket;
import org.geysermc.mcprotocollib.protocol.packet.login.clientbound.ClientboundLoginFinishedPacket;
import org.geysermc.mcprotocollib.protocol.packet.login.serverbound.ServerboundHelloPacket;
import org.geysermc.mcprotocollib.protocol.packet.login.serverbound.ServerboundKeyPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatCommandPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatCommandSignedPacket;

import java.util.UUID;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.function.BiPredicate;
import java.util.function.Consumer;

import static com.zenith.Globals.CONFIG;

/** Observes the keyed login path in both pinned Zenith builds without trusting the Hello UUID. */
final class ControllerAuthentication {
    private static final String GATE = "autologin-controller-gate";
    private enum Login { HELLO, CHALLENGE, KEY, FINISHED, LOCAL_HELLO, LOCAL_FINISHED, DENIED }
    private static final AttributeKey<Login> LOGIN = AttributeKey.valueOf("autologin-controller-login");
    private static final AttributeKey<UUID> VERIFIED = AttributeKey.valueOf("autologin-controller-uuid");

    static PacketHandlerCodec codec(BiPredicate<ServerSession, String> command, Consumer<ServerSession> gameReady) {
        return PacketHandlerCodec.serverBuilder().setId("autologin-controller").setPriority(100)
            .state(ProtocolState.LOGIN, PacketHandlerStateCodec.serverBuilder()
                .inbound(ServerboundHelloPacket.class, (packet, session) -> {
                    if (CONFIG.server.verifyUsers) advance(session, null, Login.HELLO);
                    else if (!session.isTransferring() && localBoundary(session)
                        && session.getChannel().attr(LOGIN).compareAndSet(null, Login.LOCAL_HELLO)) {
                        // The unencrypted login is remembered as local access, never as authenticated identity.
                    } else deny(session);
                    return packet;
                })
                .outbound(ClientboundHelloPacket.class, (packet, session) -> {
                    if (packet.isShouldAuthenticate()) advance(session, Login.HELLO, Login.CHALLENGE);
                    else deny(session);
                    return packet;
                })
                .inbound(ServerboundKeyPacket.class, (packet, session) -> {
                    advance(session, Login.CHALLENGE, Login.KEY);
                    return packet;
                })
                .outbound(ClientboundLoginFinishedPacket.class, (packet, session) -> {
                    finish(session, command);
                    return packet;
                }).build())
            .state(ProtocolState.GAME, PacketHandlerStateCodec.serverBuilder()
                .postOutbound(ClientboundLoginPacket.class, (PostOutgoingPacketHandler<ClientboundLoginPacket, ServerSession>)
                    (packet, session) -> gameReady.accept(session)).build())
            .build();
    }

    private static boolean advance(ServerSession session, Login expected, Login next) {
        var state = session.getChannel().attr(LOGIN);
        if (CONFIG.server.verifyUsers && !session.isTransferring() && state.compareAndSet(expected, next)) return true;
        deny(session);
        return false;
    }

    private static void deny(ServerSession session) {
        session.getChannel().attr(LOGIN).set(Login.DENIED);
        session.getChannel().attr(VERIFIED).set(null);
    }

    private static void finish(ServerSession session, BiPredicate<ServerSession, String> command) {
        // The only direct login path sending an authentication challenge is the keyed UserAuthTask.
        // Reaching LoginFinished after that exchange means Zenith obtained hasJoined's GameProfile.
        var login = session.getChannel().attr(LOGIN);
        boolean local = !CONFIG.server.verifyUsers && !session.isTransferring() && localBoundary(session) && !encrypted(session)
            && login.compareAndSet(Login.LOCAL_HELLO, Login.LOCAL_FINISHED);
        if (!local && !advance(session, Login.KEY, Login.FINISHED)) return;
        var pipeline = session.getChannel().pipeline();
        var manager = pipeline.context(session);
        var profile = session.getProfileCache().getProfile();
        if (manager == null || !local && (profile == null || profile.getId() == null || !encrypted(session))) {
            deny(session);
            return;
        }
        pipeline.addBefore(manager.name(), GATE, new ChannelInboundHandlerAdapter() {
            @Override public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                if (!CONFIG.debug.packetLog.enabled && (authorized(session) != null || trustedLocal(session))) {
                    String text = switch (msg) {
                        case ServerboundChatCommandPacket plain -> plain.getCommand();
                        case ServerboundChatCommandSignedPacket signed -> signed.getCommand();
                        default -> null;
                    };
                    // Consume only an eligible configured auth submission, before packet logs and command routing.
                    if (text != null && command.test(session, text)) return;
                }
                super.channelRead(ctx, msg);
            }
        });
        if (!local) session.getChannel().attr(VERIFIED).set(profile.getId());
    }

    static UUID authorized(ServerSession session) {
        if (!CONFIG.server.verifyUsers || !currentGameController(session) || !encrypted(session)) return null;
        UUID verified = session.getChannel().attr(VERIFIED).get();
        var profile = session.getProfileCache().getProfile();
        return verified != null && profile != null && verified.equals(profile.getId()) ? verified : null;
    }

    static boolean trustedLocal(ServerSession session) {
        return !CONFIG.server.verifyUsers && currentGameController(session) && localBoundary(session) && !encrypted(session)
            && session.getChannel().attr(LOGIN).get() == Login.LOCAL_FINISHED
            && session.getChannel().pipeline().get(GATE) != null;
    }

    private static boolean currentGameController(ServerSession session) {
        return session != null && !session.isTransferring() && !session.isSpectator() && session.isLoggedIn() && session.isConfigured()
            && Proxy.getInstance().getCurrentPlayer().get() == session && session.getChannel() != null && session.getChannel().isActive()
            && session.getPacketProtocol().getInboundState() == ProtocolState.GAME
            && session.getPacketProtocol().getOutboundState() == ProtocolState.GAME;
    }

    private static boolean localBoundary(ServerSession session) {
        var server = Proxy.getInstance().getServer();
        var channel = session.getChannel();
        return server != null && channel != null
            && loopbackOnly(CONFIG.server.bind.address, server.getHost(), channel.localAddress(), channel.remoteAddress());
    }

    static boolean loopbackOnly(String configured, String bound, java.net.SocketAddress localAddress, java.net.SocketAddress remoteAddress) {
        return loopbackLiteral(configured) && loopbackLiteral(bound)
            && localAddress instanceof InetSocketAddress local && local.getAddress() != null && local.getAddress().isLoopbackAddress()
            && remoteAddress instanceof InetSocketAddress remote && remote.getAddress() != null && remote.getAddress().isLoopbackAddress();
    }

    private static boolean loopbackLiteral(String address) {
        try {
            return InetAddress.ofLiteral(address).isLoopbackAddress();
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean encrypted(ServerSession session) {
        var pipeline = session.getChannel().pipeline();
        return pipeline.get(TcpPacketEncryptionDecoder.class) != null && pipeline.get(TcpPacketEncryptionEncoder.class) != null;
    }

    static String status(ServerSession session) {
        if (session == null || session.getChannel() == null) return "no downstream session";
        if (!CONFIG.server.verifyUsers) return "Zenith downstream verification is disabled";
        if (session.getChannel().attr(VERIFIED).get() == null) return "no verified direct-login evidence (" + session.getChannel().attr(LOGIN).get() + ")";
        return "controller is not active in GAME";
    }

    private ControllerAuthentication() {}
}
