package dev.vesly.autologin;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.zenith.command.api.Command;
import com.zenith.command.api.CommandCategory;
import com.zenith.command.api.CommandUsage;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static com.mojang.brigadier.arguments.BoolArgumentType.bool;
import static com.mojang.brigadier.arguments.BoolArgumentType.getBool;
import static com.mojang.brigadier.arguments.IntegerArgumentType.getInteger;
import static com.mojang.brigadier.arguments.IntegerArgumentType.integer;
import static com.mojang.brigadier.arguments.StringArgumentType.*;
import static com.zenith.command.api.CommandSources.TERMINAL;
import static com.zenith.command.brigadier.CustomStringArgumentType.wordWithChars;
import static dev.vesly.autologin.Rules.*;

final class AutoLoginCommand extends Command {
    private static final List<String> USAGE = List.of(
        "help | status | enable | disable | accounts [page] | list [page]",
        "config <reload|validate>",
        "server add <account> <host:port>",
        "server remove <account> <host:port>",
        "server show <account> <host:port>",
        "server <login|register|autosave|dialogs> <account> <host:port> <true|false>",
        "server delay <account> <host:port> <0-3000>",
        "server <preset|layout|login-command|register-command> <account> <host:port> <value>",
        "server controller-autosave <account> <host:port> <verified UUID|off>",
        "server <terminal-autosave|trusted-local-autosave> <account> <host:port> <true|false>",
        "alias list <account> <host:port> [page]",
        "alias <add|remove> <account> <host:port> <alias:port>",
        "trigger list <account> <host:port> [page]",
        "trigger add <account> <host:port> <signal> <exact text>",
        "trigger remove <account> <host:port> <exact text>",
        "trigger contains-add <account> <host:port> <login-prompt|register-prompt> <words>",
        "trigger contains-remove <account> <host:port> <words>",
        "submit <draft|pending> <login|register> <account> <host:port>",
        "offline migrate <offline:Name> <host:port>");

    private final AuthEngine engine;
    private final Settings.File config;

    AutoLoginCommand(AuthEngine engine, Settings.File config) {
        this.engine = engine;
        this.config = config;
    }

    @Override public CommandUsage commandUsage() {
        return CommandUsage.builder().name("autologin").category(CommandCategory.MANAGE)
            .description("Local AutoLogin configuration; no secret arguments.").usageLines(USAGE).build();
    }

    @Override public LiteralArgumentBuilder<com.zenith.command.api.CommandContext> register() {
        LiteralArgumentBuilder<com.zenith.command.api.CommandContext> root = command("autologin")
            .requires(source -> source.getSource() == TERMINAL);
        root.executes(this::help);
        root.then(branch("help").executes(this::help));
        root.then(branch("status").executes(this::status));
        root.then(branch("enable").executes(ctx -> edit(ctx, json -> json.addProperty("enabled", true))));
        root.then(branch("disable").executes(this::disable));
        root.then(paged(branch("accounts"), ctx -> engine.settings().profiles().keySet().stream()
            .map(ProfileKey::account).distinct().sorted().toList()));
        root.then(paged(branch("list"), ctx -> engine.settings().profiles().keySet().stream()
            .map(ProfileKey::toString).sorted().toList()));
        root.then(branch("config").then(branch("reload").executes(ctx -> config(ctx, true)))
            .then(branch("validate").executes(ctx -> config(ctx, false))));
        root.then(branch("submit")
            .then(branch("draft").then(submitAction("login", AuthEngine.Manual.DRAFT, Action.LOGIN))
                .then(submitAction("register", AuthEngine.Manual.DRAFT, Action.REGISTER)))
            .then(branch("pending").then(submitAction("login", AuthEngine.Manual.PENDING, Action.LOGIN))));
        root.then(branch("offline").then(branch("migrate").then(profileArgs(endpoint("server").executes(this::migrate)))));
        root.then(servers());
        root.then(aliases());
        root.then(triggers());
        return root;
    }

    private LiteralArgumentBuilder<com.zenith.command.api.CommandContext> servers() {
        var node = branch("server");
        node.then(branch("add").then(profileArgs(endpoint("server").executes(ctx -> edit(ctx, json -> {
            var key = key(ctx);
            if (find(json, key) != null) throw new IllegalArgumentException();
            var profile = new JsonObject();
            profile.addProperty("account", key.account());
            profile.addProperty("server", key.server().toString());
            editableArray(json, "profiles").add(profile);
        })))));
        node.then(branch("remove").then(profileArgs(endpoint("server").executes(ctx -> edit(ctx, json -> {
            var profile = requireProfile(json, key(ctx));
            editableArray(json, "profiles").remove(profile);
        })))));
        node.then(branch("show").then(profileArgs(endpoint("server").executes(ctx -> view(ctx, profile -> List.of(
            "Login: " + profile.login() + "; register: " + profile.register() + "; autosave: " + profile.autosave()
                + "; AuthMe dialogs: " + profile.authmeDialogs(),
            "Delay: " + profile.delayMs() + " ms; preset: " + profile.preset() + "; layout: " + profile.registerLayout(),
            "Commands: " + profile.loginCommand() + ", " + profile.registerCommand(),
            "Controller autosave: " + (profile.autosaveController() == null ? "off" : profile.autosaveController()),
            "Terminal autosave: " + profile.terminalAutosave() + "; trusted local/offline autosave: " + profile.trustedLocalAutosave(),
            "Aliases: " + profile.aliases().size() + "; exact triggers: " + profile.triggers().size()
                + "; partial prompts: " + profile.partialPrompts().size()))))));
        for (var toggle : Map.of("login", "login", "register", "register", "autosave", "autosave", "dialogs", "authmeDialogs",
                "terminal-autosave", "terminalAutosave", "trusted-local-autosave", "trustedLocalAutosave").entrySet()) {
            node.then(branch(toggle.getKey()).then(profileArgs(endpoint("server").then(arg("value", bool())
                .executes(ctx -> editProfile(ctx, profile -> profile.addProperty(toggle.getValue(), getBool(ctx, "value"))))))));
        }
        node.then(branch("delay").then(profileArgs(endpoint("server").then(arg("value", integer(0, Settings.MAX_DELAY_MS))
            .executes(ctx -> editProfile(ctx, profile -> profile.addProperty("delayMs", getInteger(ctx, "value"))))))));
        node.then(branch("controller-autosave").then(profileArgs(endpoint("server").then(arg("value", word())
            .executes(ctx -> editProfile(ctx, profile -> {
                String value = getString(ctx, "value");
                if (value.equalsIgnoreCase("off")) profile.remove("autosaveController");
                else profile.addProperty("autosaveController", ProfileKey.account(value).toString());
            }))))));
        for (var setting : Map.of("preset", "preset", "layout", "registerLayout", "login-command", "loginCommand",
            "register-command", "registerCommand").entrySet()) {
            node.then(branch(setting.getKey()).then(profileArgs(endpoint("server").then(arg("value", word())
                .executes(ctx -> editProfile(ctx, profile -> profile.addProperty(setting.getValue(), getString(ctx, "value"))))))));
        }
        return node;
    }

    private LiteralArgumentBuilder<com.zenith.command.api.CommandContext> aliases() {
        var node = branch("alias").then(branch("list").then(profileArgs(paged(endpoint("server"), ctx -> loadedProfile(ctx)
            .aliases().stream().map(ProfileKey.Endpoint::toString).sorted().toList()))));
        node.then(branch("add").then(profileArgs(endpoint("server").then(endpoint("alias")
            .executes(ctx -> editProfile(ctx, profile -> editableArray(profile, "aliases")
                .add(ProfileKey.Endpoint.parse(getString(ctx, "alias")).toString())))))));
        node.then(branch("remove").then(profileArgs(endpoint("server").then(endpoint("alias")
            .executes(ctx -> editProfile(ctx, profile -> {
                var endpoint = ProfileKey.Endpoint.parse(getString(ctx, "alias"));
                var array = editableArray(profile, "aliases");
                if (!array.asList().removeIf(value -> ProfileKey.Endpoint.parse(value.getAsString()).equals(endpoint))) {
                    throw new IllegalArgumentException();
                }
            }))))));
        return node;
    }

    private LiteralArgumentBuilder<com.zenith.command.api.CommandContext> triggers() {
        var node = branch("trigger").then(branch("list").then(profileArgs(paged(endpoint("server"), ctx -> {
            var profile = loadedProfile(ctx);
            return java.util.stream.Stream.concat(
                profile.triggers().entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> entry.getValue() + ": " + entry.getKey()),
                profile.partialPrompts().stream().map(entry -> "CONTAINS " + entry.signal() + ": " + entry.text())).toList();
        }))));
        node.then(addTrigger("add", "triggers"));
        node.then(removeTrigger("remove", "triggers"));
        node.then(addTrigger("contains-add", "partialPrompts"));
        node.then(removeTrigger("contains-remove", "partialPrompts"));
        return node;
    }

    private LiteralArgumentBuilder<com.zenith.command.api.CommandContext> addTrigger(String name, String field) {
        return branch(name).then(profileArgs(endpoint("server").then(arg("signal", word()).then(arg("text", greedyString())
            .executes(ctx -> editProfile(ctx, profile -> {
                var trigger = new JsonObject();
                trigger.addProperty("signal", option(Signal.class, getString(ctx, "signal")).name());
                trigger.addProperty("text", getString(ctx, "text"));
                editableArray(profile, field).add(trigger);
            }))))));
    }

    private LiteralArgumentBuilder<com.zenith.command.api.CommandContext> removeTrigger(String name, String field) {
        return branch(name).then(profileArgs(endpoint("server").then(arg("text", greedyString())
            .executes(ctx -> editProfile(ctx, profile -> {
                String text = getString(ctx, "text");
                var array = editableArray(profile, field);
                if (!array.asList().removeIf(value -> Settings.File.string(value.getAsJsonObject(), "text", "").equals(text))) {
                    throw new IllegalArgumentException();
                }
            })))));
    }

    private static ArgumentBuilder<com.zenith.command.api.CommandContext, ?> profileArgs(
            ArgumentBuilder<com.zenith.command.api.CommandContext, ?> server) {
        return arg("account", wordWithChars()).then(server);
    }

    private static LiteralArgumentBuilder<com.zenith.command.api.CommandContext> branch(String name) {
        return LiteralArgumentBuilder.literal(name);
    }

    private static <T> RequiredArgumentBuilder<com.zenith.command.api.CommandContext, T> arg(String name, ArgumentType<T> type) {
        return RequiredArgumentBuilder.argument(name, type);
    }

    private static RequiredArgumentBuilder<com.zenith.command.api.CommandContext, String> endpoint(String key) {
        return arg(key, wordWithChars());
    }

    private synchronized int disable(CommandContext<com.zenith.command.api.CommandContext> ctx) {
        engine.replace(Settings.OFF);
        return edit(ctx, json -> json.addProperty("enabled", false));
    }

    private int status(CommandContext<com.zenith.command.api.CommandContext> ctx) {
        var identity = AutoLoginModule.currentIdentity();
        var phase = engine.lastSentPhase();
        String text = "Enabled: " + engine.settings().enabled() + "; profiles: " + engine.settings().profiles().size()
            + "; session: " + engine.status() + "\nLast submission phase: " + (phase == null ? "none" : phase)
            + "\nUpstream: " + (identity == null ? "none" : identity.original());
        if (identity != null && identity.offline() != null) text += "\nLocal offline identity: " + identity.offline();
        var player = com.zenith.Proxy.getInstance().getCurrentPlayer().get();
        var controller = ControllerAuthentication.authorized(player);
        text += "\nVerified GAME controller: " + (controller == null ? "none" : controller);
        if (controller == null && player != null) text += " (" + ControllerAuthentication.status(player) + ")";
        if (ControllerAuthentication.trustedLocal(player)) text += "\nTrusted local/offline GAME controller: active (not verified)";
        var expected = engine.expected();
        if (expected != null) {
            text += "\nExpected: " + expected.action() + " in " + expected.phase() + " for " + expected.key();
            text += "\nLocal draft: autologin submit draft " + expected.action().name().toLowerCase(java.util.Locale.ROOT)
                + " " + expected.key().account() + " " + expected.key().server();
        }
        return say(ctx, text);
    }

    private LiteralArgumentBuilder<com.zenith.command.api.CommandContext> submitAction(String name, AuthEngine.Manual mode, Action action) {
        return branch(name).then(profileArgs(endpoint("server").executes(ctx -> {
            try {
                if (engine.manual(mode, key(ctx), action)) return say(ctx, "Authorized one local submission for this prompt. Check status.");
            } catch (IllegalArgumentException invalid) {
                return fail(ctx, "Invalid account or endpoint.");
            }
            return fail(ctx, "No eligible local input and prompt. Check profile, action opt-in, autosave, vault and status.");
        })));
    }

    private int migrate(CommandContext<com.zenith.command.api.CommandContext> ctx) {
        try {
            if (AutoLoginModule.migrateOffline(engine, key(ctx))) return say(ctx, "Active vault entry moved. Wait for a new prompt.");
        } catch (IOException | IllegalArgumentException failure) {
            return fail(ctx, "Offline migration could not be completed. Check vault and profile.");
        }
        return fail(ctx, "Migration requires the matching live offline account and primary destination, an active source, and an empty destination.");
    }

    private synchronized int config(CommandContext<com.zenith.command.api.CommandContext> ctx, boolean reload) {
        try {
            Settings loaded = config.load();
            if (reload) engine.replace(loaded);
            return say(ctx, (reload ? "Configuration reloaded. " : "Configuration valid. ") + loaded.profiles().size() + " profile(s).");
        } catch (IOException | RuntimeException invalid) {
            if (reload) engine.replace(Settings.OFF);
            return fail(ctx, "Invalid or unreadable configuration. Check the schema and private file permissions.");
        }
    }

    private synchronized int edit(CommandContext<com.zenith.command.api.CommandContext> ctx, Consumer<JsonObject> change) {
        try {
            engine.replace(config.edit(change));
            return say(ctx, "Configuration updated.");
        } catch (IOException | RuntimeException invalid) {
            return fail(ctx, "Configuration edit failed. Check the profile, values, schema and private file permissions.");
        }
    }

    private int editProfile(CommandContext<com.zenith.command.api.CommandContext> ctx, Consumer<JsonObject> change) {
        return edit(ctx, json -> change.accept(requireProfile(json, key(ctx))));
    }

    private int view(CommandContext<com.zenith.command.api.CommandContext> ctx, java.util.function.Function<Settings.Profile, List<String>> render) {
        try {
            return lines(ctx, render.apply(loadedProfile(ctx)));
        } catch (IllegalArgumentException invalid) {
            return fail(ctx, "Invalid or unknown profile.");
        }
    }

    private Settings.Profile loadedProfile(CommandContext<com.zenith.command.api.CommandContext> ctx) {
        var profile = engine.settings().profiles().get(key(ctx));
        if (profile == null) throw new IllegalArgumentException();
        return profile;
    }

    private static ProfileKey key(CommandContext<com.zenith.command.api.CommandContext> ctx) {
        return new ProfileKey(getString(ctx, "account"), ProfileKey.Endpoint.parse(getString(ctx, "server")));
    }

    private static JsonObject find(JsonObject json, ProfileKey key) {
        for (var value : Settings.File.array(json, "profiles", 256)) {
            var profile = value.getAsJsonObject();
            if (Settings.File.profileKey(profile).equals(key)) return profile;
        }
        return null;
    }

    private static JsonObject requireProfile(JsonObject json, ProfileKey key) {
        var profile = find(json, key);
        if (profile == null) throw new IllegalArgumentException();
        return profile;
    }

    private static JsonArray editableArray(JsonObject object, String field) {
        if (!object.has(field)) object.add(field, new JsonArray());
        return object.getAsJsonArray(field);
    }

    private int help(CommandContext<com.zenith.command.api.CommandContext> ctx) {
        return lines(ctx, USAGE.stream().map(line -> "autologin " + line).toList());
    }

    private static int lines(CommandContext<com.zenith.command.api.CommandContext> ctx, List<String> lines) {
        return say(ctx, lines.isEmpty() ? "None." : String.join("\n", lines));
    }

    private static <T extends ArgumentBuilder<com.zenith.command.api.CommandContext, T>> T paged(T node,
            java.util.function.Function<CommandContext<com.zenith.command.api.CommandContext>, List<String>> items) {
        return node.executes(ctx -> page(ctx, items, 1)).then(arg("page", integer(1, 256))
            .executes(ctx -> page(ctx, items, getInteger(ctx, "page"))));
    }

    private static int page(CommandContext<com.zenith.command.api.CommandContext> ctx,
            java.util.function.Function<CommandContext<com.zenith.command.api.CommandContext>, List<String>> items, int number) {
        try {
            List<String> list = items.apply(ctx);
            if (list.isEmpty()) return say(ctx, "None.");
            int start = (number - 1) * 8;
            if (start >= list.size()) return fail(ctx, "Page does not exist.");
            return say(ctx, "Page " + number + "/" + ((list.size() + 7) / 8) + "\n"
                + String.join("\n", list.subList(start, Math.min(start + 8, list.size()))));
        } catch (IllegalArgumentException invalid) {
            return fail(ctx, "Invalid or unknown profile.");
        }
    }

    private static int say(CommandContext<com.zenith.command.api.CommandContext> ctx, String text) {
        ctx.getSource().getEmbed().title("AutoLogin").description(text);
        return OK;
    }

    private static int fail(CommandContext<com.zenith.command.api.CommandContext> ctx, String text) {
        ctx.getSource().getEmbed().title("AutoLogin").description(text).errorColor();
        return ERROR;
    }
}
