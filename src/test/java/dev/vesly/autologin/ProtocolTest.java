package dev.vesly.autologin;

import com.viaversion.nbt.io.MNBTIO;
import com.viaversion.nbt.mini.MNBT;
import com.viaversion.nbt.tag.CompoundTag;
import io.netty.buffer.Unpooled;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftCodec;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftPacket;
import org.geysermc.mcprotocollib.protocol.data.ProtocolState;
import org.geysermc.mcprotocollib.protocol.data.game.Holder;
import org.geysermc.mcprotocollib.protocol.data.game.chat.ChatFilterType;
import org.geysermc.mcprotocollib.protocol.packet.common.clientbound.ClientboundClearDialogPacket;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundCustomClickActionPacket;
import org.geysermc.mcprotocollib.protocol.packet.configuration.clientbound.ClientboundShowDialogConfigurationPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundDisguisedChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundPlayerChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundShowDialogGamePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundSystemChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.title.ClientboundSetActionBarTextPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.title.ClientboundSetTitleTextPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatCommandPacket;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static dev.vesly.autologin.DialogFixtures.*;
import static dev.vesly.autologin.Rules.*;
import static org.junit.jupiter.api.Assertions.*;

class ProtocolTest {
    private static final Vault.Secret INPUT = new Vault.Secret("FixturePassword735", "fixture@example.invalid");

    @Test void recognizesOnlyNLoginExactInertSuggestions() {
        var prompt = Component.text(Rules.NLOGIN_REGISTER);
        var decorated = new ClientboundSystemChatPacket(prompt.clickEvent(ClickEvent.suggestCommand("/register ")), false);
        assertNull(RawMessages.trigger(decorated));
        assertEquals(Rules.NLOGIN_REGISTER, RawMessages.nLoginPrompt(decorated));
        assertNull(RawMessages.nLoginPrompt(new ClientboundSystemChatPacket(prompt.clickEvent(ClickEvent.runCommand("/register ")), false)));
        assertNull(RawMessages.nLoginPrompt(new ClientboundSystemChatPacket(prompt.clickEvent(ClickEvent.suggestCommand("/register extra")), false)));
        assertNull(RawMessages.nLoginPrompt(new ClientboundSystemChatPacket(prompt.clickEvent(ClickEvent.suggestCommand("/login ")), false)));
        assertNull(RawMessages.nLoginPrompt(new ClientboundSystemChatPacket(decorated.getContent(), true)));
        assertNull(RawMessages.nLoginPrompt(new ClientboundSystemChatPacket(Component.text("<Player> ").append(decorated.getContent()), false)));
    }

    @Test void usesOnlyLiteralNonOverlaySystemChat() {
        String turkish = "Lutfen giris komutunu kullanin \"/login <sifre>\"";
        var component = Component.text().append(Component.text(turkish, NamedTextColor.RED)).build();
        assertEquals(turkish, RawMessages.trigger(new ClientboundSystemChatPacket(component, false)));
        assertNull(RawMessages.trigger(new ClientboundSystemChatPacket(component, true)));
        assertNull(RawMessages.trigger(new ClientboundSetActionBarTextPacket(component)));
        assertNull(RawMessages.trigger(new ClientboundSetTitleTextPacket(component)));
        var player = new ClientboundPlayerChatPacket(0, UUID.randomUUID(), 0, null, turkish, 0, 0,
            List.of(), component, ChatFilterType.PASS_THROUGH, Holder.ofId(0), Component.text("fixture"), null);
        assertNull(RawMessages.trigger(player));
        assertNull(RawMessages.trigger(new ClientboundDisguisedChatPacket(component, Holder.ofId(0), Component.text("fixture"), null)));
        assertNull(RawMessages.trigger(new ClientboundSystemChatPacket(Component.translatable(turkish), false)));
        assertNull(RawMessages.trigger(new ClientboundSystemChatPacket(component.clickEvent(ClickEvent.runCommand("/help")), false)));
        assertNull(RawMessages.trigger("<player> " + turkish));
    }

    @Test void roundTripsAuthMeConfigDialogAndCustomCompound() {
        var request = new ClientboundShowDialogConfigurationPacket(wire(config(Dialogs.LOGIN_ID, "password")));
        var decoded = (ClientboundShowDialogConfigurationPacket) roundTrip(request, ProtocolState.CONFIGURATION, true);
        Prompt prompt = Dialogs.parse(Phase.CONFIGURATION, decoded.getDialog());
        assertNotNull(prompt);
        var reply = Dialogs.packet(prompt.bind(INPUT));
        var result = (ServerboundCustomClickActionPacket) roundTrip(reply, ProtocolState.CONFIGURATION, false);
        assertEquals(Dialogs.LOGIN_ID, result.getId().asString());
        CompoundTag values = (CompoundTag) MNBTIO.read(result.getPayload());
        assertEquals(1, values.size());
        assertTrue(INPUT.password().equals(values.getString("password")));
        assertFalse(result.toString().contains(INPUT.password()));
        assertInstanceOf(ClientboundClearDialogPacket.class,
            roundTrip(new ClientboundClearDialogPacket(), ProtocolState.CONFIGURATION, true));
    }

    @Test void roundTripsGameDialogAndNormalCommand() {
        var request = new ClientboundShowDialogGamePacket(Holder.ofCustom(wire(game("login $(password)", "password"))));
        var result = (ClientboundShowDialogGamePacket) roundTrip(request, ProtocolState.GAME, true);
        assertTrue(result.getDialog().isCustom());
        var prompt = Dialogs.parse(Phase.GAME, result.getDialog().custom());
        assertNotNull(prompt);
        var reply = new ServerboundChatCommandPacket(prompt.bind(INPUT).command());
        var decoded = (ServerboundChatCommandPacket) roundTrip(reply, ProtocolState.GAME, false);
        assertTrue(("login " + INPUT.password()).equals(decoded.getCommand()));
        assertThrows(IllegalArgumentException.class, () -> roundTrip(reply, ProtocolState.CONFIGURATION, false));
        var id = new ClientboundShowDialogGamePacket(Holder.ofId(5));
        assertTrue(((ClientboundShowDialogGamePacket) roundTrip(id, ProtocolState.GAME, true)).getDialog().isId());
        assertInstanceOf(ClientboundClearDialogPacket.class, roundTrip(new ClientboundClearDialogPacket(), ProtocolState.GAME, true));
    }

    @Test void distinguishesEmailAndPasswordConfirmationAndUsesTemplateOrder() {
        for (Layout layout : List.of(Layout.PASSWORD, Layout.PASSWORD_CONFIRM, Layout.PASSWORD_EMAIL, Layout.EMAIL, Layout.EMAIL_CONFIRM)) {
            String[] fields = layout.arguments.toArray(String[]::new);
            var prejoin = Dialogs.parse(Phase.CONFIGURATION, wire(config(Dialogs.REGISTER_ID, fields)));
            assertNotNull(prejoin);
            assertEquals(layout, prejoin.layout());
            var bound = prejoin.bind(INPUT);
            assertEquals(layout.arguments.size(), bound.inputs().size());
            if (layout.arguments.contains("confirm")) {
                assertTrue((layout.password() ? INPUT.password() : INPUT.email()).equals(bound.inputs().get("confirm")));
            }
            String template = "register " + String.join(" ", layout.arguments.stream().map(k -> "$(" + k + ")").toList());
            // AuthMe puts the mandatory email input before password even though its command sends password first.
            if (layout == Layout.PASSWORD_EMAIL) fields = new String[]{"email", "password"};
            var postjoin = Dialogs.parse(Phase.GAME, wire(game(template, fields)));
            assertNotNull(postjoin);
            assertEquals(layout, postjoin.layout());
            if (layout == Layout.PASSWORD_EMAIL) {
                assertTrue(("register " + INPUT.password() + " " + INPUT.email()).equals(postjoin.bind(INPUT).command()));
                assertNull(postjoin.bind(new Vault.Secret(INPUT.password(), null)));
            }
        }
    }

    @Test void rejectsUnknownActionsMismatchedPhaseAndMalformedNbt() {
        for (String template : List.of("different $(password)", "login  $(password)", "login $(password) $(email)",
            "login $(password)\nsecond-command", "/login $(password)", "email recover $(email)", "2fa code $(password)")) {
            assertNull(Dialogs.parse(Phase.GAME, wire(game(template, "password"))));
        }
        var login = config(Dialogs.LOGIN_ID, "password");
        assertNull(Dialogs.parse(Phase.GAME, wire(login)));
        assertNull(Dialogs.parse(Phase.CONFIGURATION, wire(game("login $(password)", "password"))));
        assertNull(Dialogs.parse(Phase.CONFIGURATION, wire(config("authme:prejoin-recovery/submit", "email"))));
        assertNull(Dialogs.parse(Phase.CONFIGURATION, wire(config(Dialogs.REGISTER_ID, "password", "password"))));
        assertNull(Dialogs.parse(Phase.CONFIGURATION, wire(config(Dialogs.REGISTER_ID, "captcha"))));
        var primary = login.getListTag("actions", CompoundTag.class).get(0).getCompoundTag("action");
        primary.put("additions", new CompoundTag());
        assertNull(Dialogs.parse(Phase.CONFIGURATION, wire(login)));
        var valid = wire(config(Dialogs.LOGIN_ID, "password")).getData();
        assertNull(Dialogs.parse(Phase.CONFIGURATION, new MNBT(Arrays.copyOf(valid, valid.length - 1), false, false)));
        assertNull(Dialogs.parse(Phase.CONFIGURATION, new MNBT(Arrays.copyOf(valid, valid.length + 1), false, false)));
        assertNull(Dialogs.parse(Phase.CONFIGURATION, new MNBT(new byte[33_000], false, false)));
    }

    static Packet roundTrip(MinecraftPacket packet, ProtocolState state, boolean clientbound) {
        var registry = MinecraftCodec.CODEC.getCodec(state);
        var buffer = Unpooled.buffer();
        try {
            if (packet instanceof ServerboundCustomClickActionPacket custom) DialogWire.serialize(buffer, custom);
            else packet.serialize(buffer);
            Packet result = clientbound ? registry.createClientboundPacket(registry.getClientboundId(packet), buffer, null)
                : registry.createServerboundPacket(registry.getServerboundId(packet), buffer, null);
            assertFalse(buffer.isReadable());
            return result;
        } finally {
            buffer.release();
        }
    }
}
