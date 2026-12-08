package dev.vesly.autologin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickEvent;
import com.zenith.util.ComponentSerializer;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundSystemChatPacket;

final class RawMessages {
    static String trigger(Object packet) {
        if (!(packet instanceof ClientboundSystemChatPacket system) || system.isOverlay()) return null;
        return literal(system.getContent());
    }

    static String literal(Component component) {
        var text = new StringBuilder();
        return appendLiteral(component, text, 0, null) ? text.toString() : null;
    }

    static String nLoginPrompt(ClientboundSystemChatPacket system) {
        if (system.isOverlay()) return null;
        var text = new StringBuilder();
        if (appendLiteral(system.getContent(), text, 0, "/login ") && Rules.NLOGIN_LOGIN.contentEquals(text)) return Rules.NLOGIN_LOGIN;
        text.setLength(0);
        if (appendLiteral(system.getContent(), text, 0, "/register ") && Rules.NLOGIN_REGISTER.contentEquals(text)) return Rules.NLOGIN_REGISTER;
        return null;
    }

    private static boolean appendLiteral(Component component, StringBuilder text, int depth, String allowedSuggestion) {
        if (depth > 12 || !(component instanceof TextComponent literal) || component.hoverEvent() != null
            || component.insertion() != null) return false;
        var click = component.clickEvent();
        // nLogin 2.0.25 decorates its exact prompt with a fixed suggestion. Never execute it or accept a payload with arguments.
        if (click != null && (allowedSuggestion == null || click.action() != ClickEvent.Action.SUGGEST_COMMAND
            || !(click.payload() instanceof ClickEvent.Payload.Text suggestion) || !allowedSuggestion.equals(suggestion.value()))) return false;
        text.append(literal.content());
        if (text.length() > 256) return false;
        for (Component child : component.children()) {
            if (!appendLiteral(child, text, depth + 1, allowedSuggestion)) return false;
        }
        return true;
    }

    static String plain(Component component) {
        return component == null ? null : ComponentSerializer.serializePlain(component);
    }

    private RawMessages() {}
}
