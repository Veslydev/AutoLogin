package dev.vesly.autologin;

import com.viaversion.nbt.io.MNBTIO;
import com.viaversion.nbt.io.NBTIO;
import com.viaversion.nbt.limiter.TagLimiter;
import com.viaversion.nbt.mini.MNBT;
import com.viaversion.nbt.tag.CompoundTag;
import com.viaversion.nbt.tag.IntTag;
import com.viaversion.nbt.tag.StringTag;
import com.viaversion.nbt.tag.Tag;
import net.kyori.adventure.key.Key;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundCustomClickActionPacket;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static dev.vesly.autologin.Prompt.Route.*;
import static dev.vesly.autologin.Rules.*;

final class Dialogs {
    static final String LOGIN_ID = "authme:prejoin-login/submit";
    static final String REGISTER_ID = "authme:prejoin-register/submit";
    private static final int MAX_NBT = 32 * 1024;
    private static final Set<String> INPUT_KEYS = Set.of("password", "email", "confirm");

    private record Accepted(Action action, Layout layout) {}

    private static final Map<String, Accepted> TEMPLATES = Map.of(
        "login $(password)", new Accepted(Action.LOGIN, Layout.PASSWORD),
        "register $(password)", new Accepted(Action.REGISTER, Layout.PASSWORD),
        "register $(password) $(confirm)", new Accepted(Action.REGISTER, Layout.PASSWORD_CONFIRM),
        "register $(password) $(email)", new Accepted(Action.REGISTER, Layout.PASSWORD_EMAIL),
        "register $(email)", new Accepted(Action.REGISTER, Layout.EMAIL),
        "register $(email) $(confirm)", new Accepted(Action.REGISTER, Layout.EMAIL_CONFIRM));

    static Prompt parse(Phase phase, MNBT nbt) {
        if (nbt == null || nbt.isEmpty() || nbt.isNamed() || nbt.getData().length > MAX_NBT) return null;
        try (var in = new DataInputStream(new ByteArrayInputStream(nbt.getData()))) {
            var root = NBTIO.readTag(in, TagLimiter.create(MAX_NBT, 24), false, CompoundTag.class);
            return in.read() == -1 && root != null ? parse(phase, root) : null;
        } catch (IOException | RuntimeException malformed) {
            return null;
        }
    }

    private static Prompt parse(Phase phase, CompoundTag root) {
        if (!isType(root, "multi_action") || root.contains("exit_action")) return null;
        var buttons = root.getListTag("actions", CompoundTag.class);
        if (buttons == null || buttons.isEmpty() || buttons.size() > 2) return null;
        var first = buttons.get(0).getCompoundTag("action");
        if (first == null) return null;
        var limits = inputs(root);
        if (limits == null) return null;
        var second = buttons.size() == 2 ? buttons.get(1) : null;
        return phase == Phase.CONFIGURATION ? configuration(root, first, second, limits) : game(root, first, second, limits);
    }

    private static Map<String, Integer> inputs(CompoundTag root) {
        var list = root.getListTag("inputs", CompoundTag.class);
        if (list == null || list.isEmpty() || list.size() > 3) return null;
        var limits = new LinkedHashMap<String, Integer>();
        for (CompoundTag input : list) {
            String key = input.getString("key", "");
            if (!INPUT_KEYS.contains(key) || !isType(input, "text") || input.contains("multiline")) return null;
            Tag initial = input.get("initial");
            if (initial != null && (!(initial instanceof StringTag text) || !text.getValue().isEmpty())) return null;
            Tag cap = input.get("max_length");
            int max = cap == null ? 32 : cap instanceof IntTag number ? number.asInt() : 0;
            if (max < 1 || max > 1024 || limits.putIfAbsent(key, max) != null) return null;
        }
        return Map.copyOf(limits);
    }

    private static Prompt configuration(CompoundTag root, CompoundTag first, CompoundTag second, Map<String, Integer> limits) {
        if (!"wait_for_response".equals(root.getString("after_action", "")) || !custom(first)) return null;
        String id = first.getString("id", "");
        Set<String> keys = limits.keySet();
        Action action;
        Layout layout;
        if (id.equals(LOGIN_ID) && keys.equals(Set.of("password"))) {
            action = Action.LOGIN;
            layout = Layout.PASSWORD;
        } else if (id.equals(REGISTER_ID)) {
            action = Action.REGISTER;
            layout = TEMPLATES.values().stream().filter(accepted -> accepted.action == Action.REGISTER)
                .map(Accepted::layout).filter(candidate -> Set.copyOf(candidate.arguments).equals(keys)).findFirst().orElse(null);
            if (layout == null) return null;
        } else {
            return null;
        }
        if (!configSecondary(action, second)) return null;
        return new Prompt(Phase.CONFIGURATION, action, layout, DIALOG_CUSTOM, id, limits);
    }

    private static boolean configSecondary(Action action, CompoundTag button) {
        if (button == null) return true;
        CompoundTag secondary = button.getCompoundTag("action");
        if (secondary == null || !custom(secondary)) return false;
        String id = secondary.getString("id", "");
        return action == Action.LOGIN ? Set.of("authme:prejoin-login/cancel", "authme:prejoin-login/recovery").contains(id)
            : "authme:prejoin-register/cancel".equals(id);
    }

    private static Prompt game(CompoundTag root, CompoundTag first, CompoundTag second, Map<String, Integer> limits) {
        if (!"close".equals(root.getString("after_action", "close")) || !isType(first, "dynamic/run_command")
            || !first.keySet().equals(Set.of("type", "template"))) return null;
        Accepted accepted = TEMPLATES.get(first.getString("template", ""));
        if (accepted == null) return null;
        Set<String> required = Set.copyOf(accepted.layout.arguments);
        boolean recovery = accepted.action == Action.LOGIN && limits.keySet().equals(Set.of("password", "email"));
        if (!required.equals(limits.keySet()) && !recovery) return null;
        if (second != null) {
            var secondary = second.getCompoundTag("action");
            if (!recovery || secondary == null || !isType(secondary, "dynamic/run_command")
                || !secondary.keySet().equals(Set.of("type", "template"))
                || !"email recover $(email)".equals(secondary.getString("template", ""))) return null;
        }
        return new Prompt(Phase.GAME, accepted.action, accepted.layout, DIALOG_COMMAND,
            accepted.action == Action.LOGIN ? "login" : "register", limits);
    }

    private static boolean custom(CompoundTag action) {
        return isType(action, "dynamic/custom") && action.keySet().equals(Set.of("type", "id"));
    }

    private static boolean isType(CompoundTag tag, String type) {
        String value = tag.getString("type", "");
        return type.equals(value) || ("minecraft:" + type).equals(value);
    }

    static ServerboundCustomClickActionPacket packet(Prompt.Submission submission) {
        var payload = new CompoundTag();
        submission.inputs().forEach(payload::putString);
        return new ServerboundCustomClickActionPacket(Key.key(submission.command()), MNBTIO.write(payload, false));
    }

    private Dialogs() {}
}
