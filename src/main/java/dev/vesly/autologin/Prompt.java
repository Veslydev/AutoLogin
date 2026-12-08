package dev.vesly.autologin;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.StringJoiner;

import static dev.vesly.autologin.Rules.*;

record Prompt(Phase phase, Action action, Layout layout, Route route, String command, Map<String, Integer> limits) {
    enum Route { CHAT, DIALOG_COMMAND, DIALOG_CUSTOM }

    static Prompt chat(Settings.Profile profile, Action action) {
        // AuthMe's built-in register prompt advertises exactly this layout. A customized layout
        // must have a custom prompt that explicitly describes what that server expects.
        Layout layout = action == Action.LOGIN ? Layout.PASSWORD : profile.registerLayout();
        return new Prompt(Phase.GAME, action, layout, Route.CHAT, profile.command(action), Map.of());
    }

    Submission bind(Vault.Secret secret) {
        if (secret == null) return null;
        var args = new LinkedHashMap<String, String>();
        var line = new StringJoiner(" ").add(command);
        for (String key : layout.arguments) {
            String value = switch (key) {
                case "email" -> secret.email();
                case "confirm" -> layout.password() ? secret.password() : secret.email();
                default -> secret.password();
            };
            if (value == null || value.length() > limits.getOrDefault(key, 254)) return null;
            args.put(key, value);
            line.add(value);
        }
        if (route == Route.DIALOG_CUSTOM) return new Submission(phase, route, command, Map.copyOf(args));
        String text = line.toString();
        return text.length() <= 256 ? new Submission(phase, route, text, Map.of()) : null;
    }

    Vault.Secret parseControllerCommand(String line) {
        if (phase != Phase.GAME || route == Route.DIALOG_CUSTOM || line.length() > 256 || !line.startsWith(command + " ")) return null;
        String[] words = line.substring(command.length() + 1).split(" ", -1);
        if (words.length != layout.arguments.size()) return null;
        String password = null;
        String email = null;
        for (int i = 0; i < words.length; i++) {
            if (layout.arguments.get(i).equals("password")) password = words[i];
            if (layout.arguments.get(i).equals("email")) email = words[i];
        }
        try {
            var secret = new Vault.Secret(password, email);
            var expected = bind(secret);
            return expected != null && expected.command().equals(line) ? secret : null;
        } catch (IllegalArgumentException invalidInput) {
            return null;
        }
    }

    record Submission(Phase phase, Route route, String command, Map<String, String> inputs) {
        @Override public String toString() { return "[redacted auth submission]"; }
    }
}
