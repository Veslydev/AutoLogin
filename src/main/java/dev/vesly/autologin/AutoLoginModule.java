package dev.vesly.autologin;

import com.github.rfresh2.EventConsumer;
import com.zenith.Proxy;
import com.zenith.event.client.ClientDisconnectEvent;
import com.zenith.module.api.Module;
import com.zenith.network.client.ClientSession;
import com.zenith.network.client.handler.outgoing.OutgoingChatCommandSignedHandler;
import com.zenith.network.server.ServerSession;
import com.zenith.network.codec.PacketHandlerCodec;
import com.zenith.network.codec.PacketHandlerStateCodec;
import io.netty.channel.ChannelFuture;
import java.io.IOException;
import net.kyori.adventure.text.Component;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.protocol.data.ProtocolState;
import org.geysermc.mcprotocollib.protocol.packet.common.clientbound.ClientboundClearDialogPacket;
import org.geysermc.mcprotocollib.protocol.packet.common.clientbound.ClientboundDisconnectPacket;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundCustomClickActionPacket;
import org.geysermc.mcprotocollib.protocol.packet.configuration.clientbound.ClientboundFinishConfigurationPacket;
import org.geysermc.mcprotocollib.protocol.packet.configuration.clientbound.ClientboundShowDialogConfigurationPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundDisguisedChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundPlayerChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundShowDialogGamePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundStartConfigurationPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundSystemChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.title.ClientboundSetActionBarTextPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.title.ClientboundSetSubtitleTextPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.title.ClientboundSetTitleTextPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatCommandPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatCommandSignedPacket;

import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static com.github.rfresh2.EventConsumer.of;
import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.CONFIG;
import static dev.vesly.autologin.Rules.Phase.CONFIGURATION;
import static dev.vesly.autologin.Rules.Phase.GAME;

final class AutoLoginModule extends Module {
    private final AuthEngine engine;
    private volatile Upstream upstream;

    AutoLoginModule(AuthEngine engine) { this.engine = engine; }

    @Override public boolean enabledSetting() { return true; }

    @Override public PacketHandlerCodec registerServerPacketHandlerCodec() {
        return ControllerAuthentication.codec(this::controllerCommand, this::showHeldGameDialog);
    }

    private boolean controllerCommand(ServerSession session, String text) {
        var controller = ControllerAuthentication.authorized(session);
        var connection = upstream;
        if (connection == null) return false;
        if (controller != null) return engine.controllerCommand(connection, controller,
            () -> controller.equals(ControllerAuthentication.authorized(session)), text);
        return ControllerAuthentication.trustedLocal(session) && engine.controllerCommand(connection, null,
            () -> ControllerAuthentication.trustedLocal(session), text);
    }

    boolean terminalCommand(String text) { return engine.terminalCommand(upstream, text); }

    private void showHeldGameDialog(ServerSession session) {
        var controller = ControllerAuthentication.authorized(session);
        Upstream connection = upstream;
        HeldGameDialog held = connection == null ? null : connection.heldGameDialog;
        if (held != null && (controller != null || ControllerAuthentication.trustedLocal(session))
            && engine.showHeldGameDialog(connection, controller, held.prompt)) {
            session.send(held.packet);
        }
    }

    @Override public List<EventConsumer<?>> registerEvents() {
        return List.of(of(ClientDisconnectEvent.class, event -> {
            engine.disconnect();
            Upstream previous = upstream;
            if (previous != null && !previous.current()) forget(previous);
        }));
    }

    @Override public void onDisable() {
        upstream = null;
        engine.replace(Settings.OFF);
        engine.disconnect();
    }

    @Override public PacketHandlerCodec registerClientPacketHandlerCodec() {
        return PacketHandlerCodec.clientBuilder().setId("autologin").setPriority(100)
            .state(ProtocolState.CONFIGURATION, PacketHandlerStateCodec.clientBuilder()
                .inbound(ClientboundShowDialogConfigurationPacket.class, this::configurationDialog)
                .inbound(ClientboundClearDialogPacket.class, (packet, session) -> clear(packet, session, CONFIGURATION))
                .inbound(ClientboundFinishConfigurationPacket.class, (packet, session) -> advance(packet, session, GAME))
                .inbound(ClientboundDisconnectPacket.class, this::disconnect)
                .outbound(ServerboundCustomClickActionPacket.class, (packet, session) -> {
                    observe(session, CONFIGURATION, packet.getId().asString(), true);
                    return packet;
                }).build())
            .state(ProtocolState.GAME, PacketHandlerStateCodec.clientBuilder()
                .inbound(ClientboundShowDialogGamePacket.class, this::gameDialog)
                .inbound(ClientboundClearDialogPacket.class, (packet, session) -> clear(packet, session, GAME))
                .inbound(ClientboundStartConfigurationPacket.class, (packet, session) -> advance(packet, session, CONFIGURATION))
                .inbound(ClientboundDisconnectPacket.class, this::disconnect)
                .inbound(ClientboundSystemChatPacket.class, this::system)
                .inbound(ClientboundPlayerChatPacket.class, (packet, session) ->
                    echo(session, packet.getContent()) || echo(session, packet.getUnsignedContent()) ? null : packet)
                .inbound(ClientboundDisguisedChatPacket.class, (packet, session) -> suppressEcho(session, packet, packet.getMessage()))
                .inbound(ClientboundSetActionBarTextPacket.class, (packet, session) -> suppressEcho(session, packet, packet.getText()))
                .inbound(ClientboundSetTitleTextPacket.class, (packet, session) -> suppressEcho(session, packet, packet.getText()))
                .inbound(ClientboundSetSubtitleTextPacket.class, (packet, session) -> suppressEcho(session, packet, packet.getText()))
                .outbound(ServerboundChatCommandPacket.class, (packet, session) -> {
                    observeCommand(session, packet.getCommand());
                    return packet;
                }).outbound(ServerboundChatCommandSignedPacket.class, (packet, session) -> {
                    observeCommand(session, packet.getCommand());
                    return packet;
                }).build()).build();
    }

    private ClientboundShowDialogConfigurationPacket configurationDialog(ClientboundShowDialogConfigurationPacket packet, ClientSession session) {
        var connection = configured(session);
        if (connection != null) engine.dialog(connection, CONFIGURATION, Dialogs.parse(CONFIGURATION, packet.getDialog()));
        return packet;
    }

    private ClientboundShowDialogGamePacket gameDialog(ClientboundShowDialogGamePacket packet, ClientSession session) {
        var connection = configured(session);
        if (connection != null) {
            var holder = packet.getDialog();
            Prompt prompt = holder.isCustom() ? Dialogs.parse(GAME, holder.custom()) : null;
            var controller = Proxy.getInstance().getCurrentPlayer().get();
            connection.heldGameDialog = prompt == null || ControllerAuthentication.authorized(controller) != null
                || ControllerAuthentication.trustedLocal(controller) ? null : new HeldGameDialog(prompt, packet);
            engine.dialog(connection, GAME, prompt);
        }
        return packet;
    }

    private ClientboundSystemChatPacket system(ClientboundSystemChatPacket packet, ClientSession session) {
        if (echo(session, packet.getContent())) return null;
        var connection = configured(session);
        if (connection != null) {
            String text = RawMessages.trigger(packet);
            if (text != null) engine.systemMessage(connection, text);
            else engine.systemMessage(connection, RawMessages.nLoginPrompt(packet), true);
        }
        return packet;
    }

    private <P extends Packet> P clear(P packet, ClientSession session, Rules.Phase phase) {
        var connection = configured(session);
        if (connection != null) {
            connection.heldGameDialog = null;
            engine.clear(connection, phase);
        }
        return packet;
    }

    private <P extends Packet> P advance(P packet, ClientSession session, Rules.Phase phase) {
        var connection = configured(session);
        if (connection != null) {
            connection.heldGameDialog = null;
            engine.advance(connection, phase);
        }
        return packet;
    }

    private ClientboundDisconnectPacket disconnect(ClientboundDisconnectPacket packet, ClientSession session) {
        boolean containsSecret = echo(session, packet.getReason());
        Upstream connection = upstream;
        if (connection != null && connection.session == session) {
            if (!containsSecret) engine.disconnectedWithMessage(connection, RawMessages.literal(packet.getReason()));
            connection.closing = true;
        }
        engine.disconnect();
        if (containsSecret) {
            session.disconnect(Component.text("Server disconnected during authentication"), null);
            return null;
        }
        return packet;
    }

    private boolean echo(ClientSession session, Component text) {
        Upstream connection = upstream;
        return connection != null && connection.session == session && engine.echo(connection, RawMessages.plain(text));
    }

    private boolean echo(ClientSession session, String text) {
        Upstream connection = upstream;
        return connection != null && connection.session == session && engine.echo(connection, text);
    }

    private <P extends Packet> P suppressEcho(ClientSession session, P packet, Component text) {
        return echo(session, text) ? null : packet;
    }

    private void observeCommand(ClientSession session, String line) {
        int separator = line.indexOf(' ');
        if (separator > 0) observe(session, GAME, line.substring(0, separator), false);
    }

    private void observe(ClientSession session, Rules.Phase phase, String action, boolean custom) {
        Upstream connection = upstream;
        if (connection != null && connection.session == session) engine.external(connection, phase, action, custom);
    }

    private Upstream configured(ClientSession session) {
        if (!engine.settings().enabled() || Proxy.getInstance().getClient() != session) return null;
        Upstream existing = upstream;
        if (existing != null && existing.session == session) {
            return engine.settings().resolve(existing.target(), existing.offlineTarget()) == null ? null : existing;
        }
        return bind(session);
    }

    private synchronized Upstream bind(ClientSession session) {
        if (upstream != null && upstream.session == session) return upstream;
        if (Proxy.getInstance().getClient() != session) return null;
        var identity = identity(session);
        if (identity == null || engine.settings().resolve(identity.original(), identity.offline()) == null) return null;
        upstream = new Upstream(session, identity);
        return upstream;
    }

    static LocalIdentity currentIdentity() {
        var session = Proxy.getInstance().getClient();
        return active(session) ? identity(session) : null;
    }

    static boolean migrateOffline(AuthEngine engine, ProfileKey destination) throws IOException {
        var session = Proxy.getInstance().getClient();
        if (!active(session)) return false;
        LocalIdentity bound = identity(session);
        if (bound == null || !destination.equals(bound.offline())) return false;
        return engine.migrateOffline(bound.original(), destination, () -> active(session));
    }

    private static LocalIdentity identity(ClientSession session) {
        if (session.getProfile() == null || session.getProfile().getId() == null) return null;
        try {
            // In both pinned releases Authenticator captures null only on its OFFLINE branch.
            // ClientSession's original access token and profile are final. Do not consult mutable CONFIG or the server profile cache.
            return LocalIdentity.capture(session.getProfile().getId(), session.getProfile().getName(), session.getAccessToken() == null,
                new ProfileKey.Endpoint(session.getHost(), session.getPort()));
        } catch (IllegalArgumentException invalidEndpoint) {
            return null;
        }
    }

    private static boolean active(ClientSession session) {
        return session != null && Proxy.getInstance().getClient() == session
            && session.getChannel() != null && session.getChannel().isActive() && !session.isDisconnected();
    }

    private synchronized void forget(Upstream previous) {
        if (upstream == previous) upstream = null;
    }

    private record HeldGameDialog(Prompt prompt, ClientboundShowDialogGamePacket packet) {}

    private final class Upstream implements AuthEngine.Connection {
        private final ClientSession session;
        private final LocalIdentity identity;
        private volatile boolean closing;
        private volatile HeldGameDialog heldGameDialog;

        Upstream(ClientSession session, LocalIdentity identity) {
            this.session = session;
            this.identity = identity;
        }

        @Override public ProfileKey target() { return identity.original(); }
        @Override public ProfileKey offlineTarget() { return identity.offline(); }

        @Override public boolean hasController(java.util.UUID uuid) {
            return uuid.equals(ControllerAuthentication.authorized(Proxy.getInstance().getCurrentPlayer().get()));
        }

        @Override public boolean hasTrustedLocalController() {
            return ControllerAuthentication.trustedLocal(Proxy.getInstance().getCurrentPlayer().get());
        }

        @Override public boolean current() {
            return !closing && upstream == this && active(session);
        }

        @Override public boolean ready(Rules.Phase phase) {
            ProtocolState expected = phase == GAME ? ProtocolState.GAME : ProtocolState.CONFIGURATION;
            return session.getPacketProtocol().getInboundState() == expected
                && session.getPacketProtocol().getOutboundState() == expected;
        }

        @Override public boolean packetLogging() { return CONFIG.debug.packetLog.enabled; }

        @Override public void schedule(int delayMs, Runnable task) {
            try {
                session.getChannel().eventLoop().schedule(task, delayMs, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException closed) {
                // The connection is already shutting down.
            }
        }

        @Override public boolean send(Prompt.Submission submission) {
            if (!current() || !ready(submission.phase()) || packetLogging()) return false;
            ChannelFuture write;
            if (submission.route() == Prompt.Route.DIALOG_CUSTOM) {
                write = DialogWire.send(session, Dialogs.packet(submission));
            } else {
                Packet packet;
                if (CONFIG.client.chatSigning.signCommands && CACHE.getChatCache().isSignableCommand(submission.command())) {
                    packet = new OutgoingChatCommandSignedHandler().apply(new ServerboundChatCommandSignedPacket(submission.command()), session);
                } else {
                    packet = new ServerboundChatCommandPacket(submission.command());
                }
                // Use the normal command packet and Zenith signer with no outbound packet-body log or chat event.
                write = session.sendDirect(packet);
            }
            return write != null && (!write.isDone() || write.isSuccess());
        }
    }
}
