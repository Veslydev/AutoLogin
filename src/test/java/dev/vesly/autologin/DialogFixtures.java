package dev.vesly.autologin;

import com.viaversion.nbt.io.MNBTIO;
import com.viaversion.nbt.mini.MNBT;
import com.viaversion.nbt.tag.CompoundTag;
import com.viaversion.nbt.tag.ListTag;

/** AuthMe form structure from its Paper builders and the vanilla 1.21.11 dialog codecs. */
final class DialogFixtures {
    static CompoundTag config(String id, String... inputs) {
        String secondary = id.equals(Dialogs.LOGIN_ID) ? "authme:prejoin-login/recovery" : "authme:prejoin-register/cancel";
        return form("wait_for_response", action("minecraft:dynamic/custom", "id", id),
            action("minecraft:dynamic/custom", "id", secondary), inputs);
    }

    static CompoundTag game(String template, String... inputs) {
        return form("close", action("minecraft:dynamic/run_command", "template", template), null, inputs);
    }

    static MNBT wire(CompoundTag data) { return MNBTIO.write(data, false); }

    private static CompoundTag form(String after, CompoundTag first, CompoundTag second, String... inputs) {
        var root = new CompoundTag();
        root.putString("type", "minecraft:multi_action");
        root.putString("title", "Fixture only");
        root.putString("after_action", after);
        var fields = new ListTag<>(CompoundTag.class);
        for (String key : inputs) {
            var field = new CompoundTag();
            field.putString("type", "minecraft:text");
            field.putString("key", key);
            field.putString("label", key);
            field.putInt("max_length", 128);
            fields.add(field);
        }
        root.put("inputs", fields);
        var actions = new ListTag<>(CompoundTag.class);
        actions.add(button(first));
        if (second != null) actions.add(button(second));
        root.put("actions", actions);
        return root;
    }

    private static CompoundTag action(String type, String field, String value) {
        var action = new CompoundTag();
        action.putString("type", type);
        action.putString(field, value);
        return action;
    }

    private static CompoundTag button(CompoundTag action) {
        var button = new CompoundTag();
        button.putString("label", "Fixture button");
        button.put("action", action);
        return button;
    }

    private DialogFixtures() {}
}
