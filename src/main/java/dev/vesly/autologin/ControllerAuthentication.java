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
import java.util.function.BiPredicate;
import java.util.function.Consumer;

import static com.zenith.Globals.CONFIG;

/** Observes the keyed login path in both pinned Zenith builds without trusting the Hello UUID. */
final class ControllerAuthentication {
    private static final String GATE = "autologin-controller-gate";
    private enum Login { HELLO, CHALLENGE, KEY, FINISHED, DENIED }
    private static final AttributeKey<Login> LOGIN = AttributeKey.valueOf("autologin-controller-login");
    private static final AttributeKey<UUID> VERIFIED = AttributeKey.valueOf("autologin-controller-uuid");

    static PacketHandlerCodec codec(BiPredicate<ServerSession, String> command, Consumer<ServerSession> gameReady) {
        return PacketHandlerCodec.serverBuilder().setId("autologin-controller").setPriority(100)
            .state(ProtocolState.LOGIN, PacketHandlerStateCodec.serverBuilder()
                .inbound(ServerboundHelloPacket.class, (packet, session) -> {
                    advance(session, null, Login.HELLO);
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
        if (!advance(session, Login.KEY, Login.FINISHED)) return;
        var pipeline = session.getChannel().pipeline();
        var manager = pipeline.context(session);
        var profile = session.getProfileCache().getProfile();
        if (profile == null || profile.getId() == null || !encrypted(session) || manager == null) {
            deny(session);
            return;
        }
        pipeline.addBefore(manager.name(), GATE, new ChannelInboundHandlerAdapter() {
            @Override public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                if (authorized(session) != null && !CONFIG.debug.packetLog.enabled) {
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
        session.getChannel().attr(VERIFIED).set(profile.getId());
    }

    static UUID authorized(ServerSession session) {
        if (session == null || !CONFIG.server.verifyUsers || session.isTransferring() || session.isSpectator()
            || !session.isLoggedIn() || !session.isConfigured() || Proxy.getInstance().getCurrentPlayer().get() != session
            || session.getChannel() == null || !session.getChannel().isActive() || !encrypted(session)
            || session.getPacketProtocol().getInboundState() != ProtocolState.GAME
            || session.getPacketProtocol().getOutboundState() != ProtocolState.GAME) return null;
        UUID verified = session.getChannel().attr(VERIFIED).get();
        var profile = session.getProfileCache().getProfile();
        return verified != null && profile != null && verified.equals(profile.getId()) ? verified : null;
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
