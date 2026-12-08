package dev.vesly.autologin;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static dev.vesly.autologin.Rules.*;

record Settings(boolean enabled, Map<ProfileKey, Settings.Profile> profiles, Map<ProfileKey, ProfileKey> aliases) {
    static final Settings OFF = new Settings(false, Map.of(), Map.of());
    static final int DEFAULT_DELAY_MS = 300;
    static final int MAX_DELAY_MS = 3000;

    record Profile(boolean login, boolean register, boolean autosave, boolean authmeDialogs, int delayMs,
                   Preset preset, String loginCommand, String registerCommand, Layout registerLayout,
                   List<ProfileKey.Endpoint> aliases, Map<String, Signal> triggers, UUID autosaveController,
                   List<Trigger> partialPrompts, boolean terminalAutosave, boolean trustedLocalAutosave) {
        Profile(boolean login, boolean register, boolean autosave, boolean authmeDialogs, int delayMs,
                Preset preset, String loginCommand, String registerCommand, Layout registerLayout,
                List<ProfileKey.Endpoint> aliases, Map<String, Signal> triggers) {
            this(login, register, autosave, authmeDialogs, delayMs, preset, loginCommand, registerCommand, registerLayout,
                aliases, triggers, null, List.of(), false, false);
        }
        Profile(boolean login, boolean register, boolean autosave, boolean authmeDialogs, int delayMs,
                Preset preset, String loginCommand, String registerCommand, Layout registerLayout,
                List<ProfileKey.Endpoint> aliases, Map<String, Signal> triggers, UUID autosaveController, List<Trigger> partialPrompts) {
            this(login, register, autosave, authmeDialogs, delayMs, preset, loginCommand, registerCommand, registerLayout,
                aliases, triggers, autosaveController, partialPrompts, false, false);
        }
        boolean allows(Action action) { return action == Action.LOGIN ? login : register; }
        String command(Action action) { return action == Action.LOGIN ? loginCommand : registerCommand; }

        Signal signal(String text, boolean exactOnly) {
            var exact = triggers.get(text);
            if (exact != null || exactOnly || partialPrompts.isEmpty() || text.length() > 256
                || text.startsWith("<") || text.startsWith("/") || text.codePoints().anyMatch(Rules::unsafeText)) return exact;
            var folded = text.toLowerCase(java.util.Locale.ROOT);
            Signal match = null;
            for (Trigger candidate : partialPrompts) {
                if (!Rules.containsWords(folded, candidate.text())) continue;
                if (match != null && match != candidate.signal()) return null;
                match = candidate.signal();
            }
            return match;
        }
    }

    ProfileKey resolve(ProfileKey target) {
        if (!enabled || target == null) return null;
        return profiles.containsKey(target) ? target : aliases.get(target);
    }

    ProfileKey resolve(ProfileKey uuid, ProfileKey offline) {
        ProfileKey a = resolve(uuid);
        ProfileKey b = resolve(offline);
        if (b == null) return a;
        return a == null ? b : null;
    }

    static final class File {
        private static final String NAME = "config.json";
        private static final int LIMIT = 256 * 1024;
        private static final Set<String> ROOT_FIELDS = Set.of("enabled", "profiles");
        private static final Set<String> PROFILE_FIELDS = Set.of("account", "server", "login", "register", "autosave",
            "authmeDialogs", "delayMs", "preset", "loginCommand", "registerCommand", "registerLayout", "aliases", "triggers",
            "autosaveController", "partialPrompts", "terminalAutosave", "trustedLocalAutosave");
        private final PrivateFiles files;

        File(PrivateFiles files) { this.files = files; }

        Settings load() throws IOException { return files.locked(() -> parse(read())); }

        Settings edit(Consumer<JsonObject> change) throws IOException {
            return files.locked(() -> {
                JsonObject root = read();
                parse(root);
                change.accept(root);
                Settings updated = parse(root);
                var json = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(root) + "\n";
                byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                if (bytes.length > LIMIT) throw new IllegalArgumentException("Configuration exceeds limit");
                files.write(NAME, bytes);
                return updated;
            });
        }

        private JsonObject read() throws IOException {
            byte[] saved = files.read(NAME, LIMIT);
            if (saved == null) {
                var root = new JsonObject();
                root.addProperty("enabled", false);
                root.add("profiles", new JsonArray());
                return root;
            }
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(saved)).toString();
            try (var reader = new JsonReader(new StringReader(json))) {
                reader.setStrictness(Strictness.STRICT);
                JsonElement value = readElement(reader, 0);
                if (!value.isJsonObject() || reader.peek() != JsonToken.END_DOCUMENT) throw invalid();
                return value.getAsJsonObject();
            } catch (IllegalStateException | IllegalArgumentException failure) {
                throw new IOException("Invalid configuration");
            }
        }

        private static JsonElement readElement(JsonReader reader, int depth) throws IOException {
            if (depth > 8) throw new IOException("Configuration nesting exceeds limit");
            return switch (reader.peek()) {
                case BEGIN_OBJECT -> {
                    reader.beginObject();
                    var object = new JsonObject();
                    while (reader.hasNext()) {
                        String name = reader.nextName();
                        if (object.has(name)) throw new IOException("Duplicate configuration field");
                        object.add(name, readElement(reader, depth + 1));
                    }
                    reader.endObject();
                    yield object;
                }
                case BEGIN_ARRAY -> {
                    reader.beginArray();
                    var array = new JsonArray();
                    while (reader.hasNext()) array.add(readElement(reader, depth + 1));
                    reader.endArray();
                    yield array;
                }
                case STRING -> new JsonPrimitive(reader.nextString());
                case BOOLEAN -> new JsonPrimitive(reader.nextBoolean());
                case NUMBER -> new JsonPrimitive(Integer.valueOf(reader.nextString()));
                default -> throw new IOException("Unsupported configuration value");
            };
        }

        static Settings parse(JsonObject root) {
            fields(root, ROOT_FIELDS);
            var profiles = new LinkedHashMap<ProfileKey, Profile>();
            var aliases = new LinkedHashMap<ProfileKey, ProfileKey>();
            var offlineNames = new LinkedHashMap<String, String>();
            for (var value : array(root, "profiles", 256)) {
                JsonObject entry = object(value);
                fields(entry, PROFILE_FIELDS);
                ProfileKey key = profileKey(entry);
                if (key.offline()) {
                    String prior = offlineNames.putIfAbsent(key.account().toLowerCase(java.util.Locale.ROOT), key.account());
                    if (prior != null && !prior.equals(key.account())) throw invalid();
                }
                Preset preset = option(Preset.class, string(entry, "preset", "NONE"));
                var triggers = new LinkedHashMap<String, Signal>();
                var presetTriggers = Rules.preset(preset);
                for (Trigger trigger : presetTriggers) {
                    if (!trigger.signal().reauthSignal()) triggers.put(trigger.text(), trigger.signal());
                }
                for (var triggerValue : array(entry, "triggers", 64)) {
                    JsonObject triggerObject = object(triggerValue);
                    fields(triggerObject, Set.of("signal", "text"));
                    Trigger trigger = new Trigger(option(Signal.class, string(triggerObject, "signal", "")),
                        string(triggerObject, "text", ""));
                    if (triggers.putIfAbsent(trigger.text(), trigger.signal()) != null) throw invalid();
                }
                // A pre-existing literal trigger takes priority over the new session signals.
                for (Trigger trigger : presetTriggers) triggers.putIfAbsent(trigger.text(), trigger.signal());
                var partial = new ArrayList<Trigger>();
                for (var valueOfPrompt : array(entry, "partialPrompts", 16)) {
                    JsonObject rule = object(valueOfPrompt);
                    fields(rule, Set.of("signal", "text"));
                    var signal = option(Signal.class, string(rule, "signal", ""));
                    var text = string(rule, "text", "").toLowerCase(java.util.Locale.ROOT);
                    if ((signal != Signal.LOGIN_PROMPT && signal != Signal.REGISTER_PROMPT) || text.isEmpty() || text.length() > 96
                        || !Rules.word(text.codePointAt(0)) || !Rules.word(text.codePointBefore(text.length()))) throw invalid();
                    partial.add(new Trigger(signal, text));
                }
                List<ProfileKey.Endpoint> endpoints = new ArrayList<>();
                for (var alias : array(entry, "aliases", 32)) {
                    var endpoint = ProfileKey.Endpoint.parse(string(alias));
                    var aliasKey = key.at(endpoint);
                    if (aliases.putIfAbsent(aliasKey, key) != null) throw invalid();
                    endpoints.add(endpoint);
                }
                Profile profile = new Profile(bool(entry, "login"), bool(entry, "register"), bool(entry, "autosave"),
                    bool(entry, "authmeDialogs"), delay(entry), preset,
                    commandName(string(entry, "loginCommand", "login")), commandName(string(entry, "registerCommand", "register")),
                    option(Layout.class, string(entry, "registerLayout", "PASSWORD_CONFIRM")), List.copyOf(endpoints), Map.copyOf(triggers),
                    entry.has("autosaveController") ? ProfileKey.account(string(entry, "autosaveController", "")) : null,
                    List.copyOf(partial), bool(entry, "terminalAutosave"), bool(entry, "trustedLocalAutosave"));
                if (profile.loginCommand().equals(profile.registerCommand()) || profiles.putIfAbsent(key, profile) != null) throw invalid();
            }
            if (aliases.keySet().stream().anyMatch(profiles::containsKey)) throw invalid();
            return new Settings(bool(root, "enabled"), Map.copyOf(profiles), Map.copyOf(aliases));
        }

        static ProfileKey profileKey(JsonObject profile) {
            return new ProfileKey(string(profile, "account", ""),
                ProfileKey.Endpoint.parse(string(profile, "server", "")));
        }

        static JsonObject object(JsonElement element) {
            if (!element.isJsonObject()) throw invalid();
            return element.getAsJsonObject();
        }

        private static void fields(JsonObject object, Set<String> allowed) {
            if (!allowed.containsAll(object.keySet())) throw invalid();
        }

        static JsonArray array(JsonObject object, String key, int max) {
            if (!object.has(key)) return new JsonArray();
            if (!object.get(key).isJsonArray() || object.getAsJsonArray(key).size() > max) throw invalid();
            return object.getAsJsonArray(key);
        }

        static String string(JsonObject object, String key, String fallback) {
            return object.has(key) ? string(object.get(key)) : fallback;
        }

        private static String string(JsonElement value) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw invalid();
            return value.getAsString();
        }

        private static boolean bool(JsonObject object, String key) {
            if (!object.has(key)) return false;
            var value = object.get(key);
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw invalid();
            return value.getAsBoolean();
        }

        private static int delay(JsonObject object) {
            if (!object.has("delayMs")) return DEFAULT_DELAY_MS;
            var value = object.get("delayMs");
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                || !value.getAsString().matches("[0-9]{1,4}")) throw invalid();
            int delay = value.getAsInt();
            if (delay > MAX_DELAY_MS) throw invalid();
            return delay;
        }

        private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid configuration"); }
    }
}
