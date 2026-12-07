package dev.vesly.autologin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import com.zenith.util.ComponentSerializer;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundSystemChatPacket;

final class RawMessages {
    static String trigger(Object packet) {
        if (!(packet instanceof ClientboundSystemChatPacket system) || system.isOverlay()) return null;
        return literal(system.getContent());
    }

    static String literal(Component component) {
        var text = new StringBuilder();
        return appendLiteral(component, text, 0) ? text.toString() : null;
    }

    private static boolean appendLiteral(Component component, StringBuilder text, int depth) {
        if (depth > 12 || !(component instanceof TextComponent literal) || component.clickEvent() != null
            || component.hoverEvent() != null || component.insertion() != null) return false;
        text.append(literal.content());
        if (text.length() > 256) return false;
        for (Component child : component.children()) {
            if (!appendLiteral(child, text, depth + 1)) return false;
        }
        return true;
    }

    static String plain(Component component) {
        return component == null ? null : ComponentSerializer.serializePlain(component);
    }

    private RawMessages() {}
}
