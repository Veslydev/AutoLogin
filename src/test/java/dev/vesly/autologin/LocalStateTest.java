package dev.vesly.autologin;

import com.zenith.command.api.CommandContext;
import com.zenith.command.api.CommandSources;
import com.mojang.brigadier.CommandDispatcher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class LocalStateTest {
    @Test void unverifiedControllerSocketCannotUseAPublicBindOrANonlocalPeer() {
        var local = new java.net.InetSocketAddress(java.net.InetAddress.ofLiteral("127.0.0.1"), 25565);
        var remote = new java.net.InetSocketAddress(java.net.InetAddress.ofLiteral("192.0.2.10"), 44220);
        assertTrue(ControllerAuthentication.loopbackOnly("127.0.0.1", "127.0.0.1", local, local));
        assertFalse(ControllerAuthentication.loopbackOnly("0.0.0.0", "127.0.0.1", local, local));
        assertFalse(ControllerAuthentication.loopbackOnly("127.0.0.1", "0.0.0.0", local, local));
        assertFalse(ControllerAuthentication.loopbackOnly("127.0.0.1", "127.0.0.1", local, remote));
        assertFalse(ControllerAuthentication.loopbackOnly("localhost", "localhost", local, local));
    }

    @Test void onlyLocalTerminalSaySetsTheSensitiveFlagForAuth() throws Exception {
        var store = new Vault(new PrivateFiles(temporary.resolve("terminal-wrapper")));
        var engine = new AuthEngine(store);
        var wrapper = new TerminalSayCommand(engine, new AutoLoginModule(engine));
        var dispatcher = new com.mojang.brigadier.CommandDispatcher<com.zenith.command.api.CommandContext>();
        var message = dispatcher.register(wrapper.register());
        dispatcher.register(wrapper.redirect("say", message));
        dispatcher.register(wrapper.redirect("m", message));
        for (String alias : new String[]{"say", "m", "sendMessage"}) {
            String input = alias + " /login FixtureSensitive907";
            var local = com.zenith.command.api.CommandContext.create(input, com.zenith.command.api.CommandSources.TERMINAL);
            dispatcher.execute(input.replace("sendMessage", "sendmessage"), local);
            assertTrue(local.isSensitiveInput());
            var other = com.zenith.command.api.CommandContext.create(input, com.zenith.command.api.CommandSources.DISCORD);
            dispatcher.execute(input.replace("sendMessage", "sendmessage"), other);
            assertFalse(other.isSensitiveInput());
        }
        String plain = "say fixture public message";
        var local = com.zenith.command.api.CommandContext.create(plain, com.zenith.command.api.CommandSources.TERMINAL);
        dispatcher.execute(plain, local);
        assertFalse(local.isSensitiveInput());
    }
    private static final String UUID = "12345678-1234-4321-8234-123456789abc";
    private static final ProfileKey KEY = key(UUID, "auth.example.invalid:25565");
    private static final Vault.Secret FIXTURE = new Vault.Secret("FixtureOnly9367", "fixture@example.invalid");

    @TempDir Path temporary;

    @Test void enforcesPrivateModesAtomicReplacementAndAuthenticatedEncryption() throws Exception {
        Path directory = temporary.resolve("private");
        var vault = new Vault(new PrivateFiles(directory));
        vault.update(KEY, ignored -> new Vault.Entry(FIXTURE, null, null));
        var data = directory.resolve("vault.bin");
        byte[] first = Files.readAllBytes(data);
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(directory));
        for (String name : new String[]{"vault.bin", "vault.key", "write.lock"}) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(directory.resolve(name)));
        }
        String raw = new String(first, StandardCharsets.ISO_8859_1);
        assertFalse(raw.contains(FIXTURE.password()));
        assertFalse(raw.contains(FIXTURE.email()));
        assertFalse(raw.contains(KEY.server().toString()));
        // An open reader continues reading the previous inode after replacement.
        try (var oldReader = Files.newInputStream(data)) {
            vault.update(KEY, entry -> new Vault.Entry(entry.active(), null, FIXTURE));
            assertArrayEquals(first, oldReader.readAllBytes());
        }
        var second = Files.readAllBytes(data);
        assertFalse(Arrays.equals(Arrays.copyOfRange(first, 5, 17), Arrays.copyOfRange(second, 5, 17)));
        assertEquals(FIXTURE, vault.get(KEY).active());
        assertFalse(vault.get(KEY).toString().contains(FIXTURE.password()));
        second[second.length - 1] ^= 1;
        Files.write(data, second);
        assertThrows(IOException.class, () -> vault.get(KEY));
        assertThrows(IOException.class, () -> vault.update(KEY, ignored -> Vault.Entry.EMPTY));
        assertArrayEquals(second, Files.readAllBytes(data));
    }

    @Test void refusesMissingKeyPermissiveFilesAndSymlinks() throws Exception {
        Path directory = temporary.resolve("private");
        var vault = new Vault(new PrivateFiles(directory));
        vault.update(KEY, ignored -> new Vault.Entry(FIXTURE, null, null));
        Path key = directory.resolve("vault.key");
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-r--r--"));
        assertThrows(IOException.class, () -> vault.get(KEY));
        Files.delete(key);
        assertThrows(IOException.class, () -> vault.update(KEY, ignored -> Vault.Entry.EMPTY));
        assertFalse(Files.exists(key));
        Files.createSymbolicLink(key, directory.resolve("vault.bin"));
        assertThrows(IOException.class, () -> vault.get(KEY));
    }

    @Test void concurrentVaultEditsPreserveBothProfilesAndRejectPasswordReuse() throws Exception {
        var files = new PrivateFiles(temporary.resolve("private"));
        var vault = new Vault(files);
        var other = key(UUID, "auth.example.invalid:25566");
        var second = new Vault.Secret("FixtureOnly0842", null);
        var go = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var one = executor.submit(() -> { go.await(); return vault.update(KEY, e -> new Vault.Entry(FIXTURE, null, null)); });
            var two = executor.submit(() -> { go.await(); return new Vault(files).update(other, e -> new Vault.Entry(second, null, null)); });
            go.countDown();
            one.get();
            two.get();
        }
        assertEquals(FIXTURE, vault.get(KEY).active());
        assertEquals(second, vault.get(other).active());
        assertThrows(IOException.class, () -> vault.update(other, e -> new Vault.Entry(FIXTURE, null, null)));
        assertEquals(second, vault.get(other).active());
    }

    @Test void strictConfigRejectsSecretsDuplicateKeysAndOverlappingAliases() throws Exception {
        var files = new PrivateFiles(temporary.resolve("private"));
        var config = new Settings.File(files);
        assertFalse(config.load().enabled());
        for (String invalid : new String[]{"{\"enabled\":false,\"enabled\":true}", "{\"enabled\":\"true\"}",
            "{\"password\":\"fixture only\"}", "{\"profiles\":null}", "{\"enabled\":false,}",
            """
            {"profiles":[{"account":"%s","server":"auth.example.invalid:25565","aliases":["AUTH.example.invalid.:25565"]}]}
            """.formatted(UUID)}) {
            files.locked(() -> {
                files.write("config.json", invalid.getBytes(StandardCharsets.UTF_8));
                return null;
            });
            assertThrows(Exception.class, config::load);
        }
    }

    @Test void canonicalEndpointUsesOnlyExactHostPortAndAccount() {
        assertEquals(KEY, key(UUID, "AUTH.Example.Invalid.:25565"));
        assertNotEquals(KEY, key(UUID, "x.auth.example.invalid:25565"));
        assertNotEquals(KEY, key(UUID, "auth.example.invalid:25566"));
        assertNotEquals(KEY, key("12345678-1234-4321-8234-123456789abd", "auth.example.invalid:25565"));
        assertEquals(key(UUID, "[::1]:25565"), key(UUID, "[0:0:0:0:0:0:0:1]:25565"));
        assertThrows(IllegalArgumentException.class, () -> key(UUID, "::1:25565"));
        assertThrows(IllegalArgumentException.class, () -> key(UUID, "auth.example.invalid:0"));
        assertThrows(IllegalArgumentException.class, () -> key(UUID, "auth.example.invalid:65536"));
    }

    @Test void newAuthMeSessionLiteralsDoNotInvalidateExistingTriggers() {
        var root = com.google.gson.JsonParser.parseString("""
            {"enabled":true,"profiles":[{"account":"%s","server":"auth.example.invalid:25565","preset":"AUTHME_EN",
              "triggers":[{"signal":"FAILURE","text":"Logged out successfully!"},
                {"signal":"LOGOUT_SUCCESS","text":"The local backend ended your session."}]}]}
            """.formatted(UUID)).getAsJsonObject();
        var profile = Settings.File.parse(root).profiles().get(KEY);
        assertEquals(Rules.Signal.FAILURE, profile.signal("Logged out successfully!", false));
        assertEquals(Rules.Signal.LOGOUT_SUCCESS, profile.signal("The local backend ended your session.", false));
        assertEquals(Rules.Signal.SESSION_RESTORED, profile.signal("Logged-in due Session Reconnection.", false));
    }

    @Test void explicitOfflineIdentityIsCaseSensitiveScopedAndNeverSelectedForOnlineAuth() {
        var offline = new ProfileKey("offline:Fixture", KEY.server());
        var reconnect = LocalIdentity.capture(java.util.UUID.randomUUID(), "Fixture", true, KEY.server());
        var first = LocalIdentity.capture(ProfileKey.account(UUID), "Fixture", true, KEY.server());
        var online = LocalIdentity.capture(ProfileKey.account(UUID), "Fixture", false, KEY.server());
        assertNotEquals(first.original(), reconnect.original());
        assertEquals(offline, first.offline());
        assertEquals(offline, reconnect.offline());
        assertNull(online.offline());
        assertNotEquals(offline, LocalIdentity.capture(ProfileKey.account(UUID), "fixture", true, KEY.server()).offline());
        var root = new com.google.gson.JsonObject();
        root.addProperty("enabled", true);
        var list = new com.google.gson.JsonArray();
        root.add("profiles", list);
        list.add(com.google.gson.JsonParser.parseString("""
            {"account":"offline:Fixture","server":"auth.example.invalid:25565"}
            """));
        Settings settings = Settings.File.parse(root);
        assertEquals(offline, settings.resolve(reconnect.original(), reconnect.offline()));
        assertNull(settings.resolve(online.original(), online.offline()));
        assertNull(settings.resolve(first.original(), offline.at(ProfileKey.Endpoint.parse("auth.example.invalid:25566"))));
        list.add(com.google.gson.JsonParser.parseString("""
            {"account":"offline:fixture","server":"auth.example.invalid:25565"}
            """));
        assertThrows(IllegalArgumentException.class, () -> Settings.File.parse(root));
        list.remove(1);
        var uuidProfile = list.get(0).getAsJsonObject().deepCopy();
        uuidProfile.addProperty("account", UUID);
        list.add(uuidProfile);
        Settings both = Settings.File.parse(root);
        assertNull(both.resolve(first.original(), first.offline()));
        assertEquals(KEY, both.resolve(online.original(), online.offline()));
    }

    @Test void migrationReadsVersionOneAndAtomicallyRefusesCollisionsOrInactiveSource() throws Exception {
        Path path = temporary.resolve("private");
        var files = new PrivateFiles(path);
        var vault = new Vault(files);
        var clear = new java.io.ByteArrayOutputStream();
        try (var out = new java.io.DataOutputStream(clear)) {
            var uuid = ProfileKey.account(UUID);
            out.writeInt(1);
            out.writeLong(uuid.getMostSignificantBits());
            out.writeLong(uuid.getLeastSignificantBits());
            out.writeUTF(KEY.server().toString());
            out.writeBoolean(true);
            out.writeUTF(FIXTURE.password());
            out.writeUTF(FIXTURE.email());
            out.writeBoolean(false);
            out.writeBoolean(false);
        }
        byte[] header = {'A', 'L', 'O', 'G', 1};
        byte[] fixtureKey = new byte[32];
        byte[] nonce = new byte[12];
        var cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(fixtureKey, "AES"),
            new javax.crypto.spec.GCMParameterSpec(128, nonce));
        cipher.updateAAD(header);
        byte[] encrypted = cipher.doFinal(clear.toByteArray());
        files.locked(() -> {
            files.write("vault.key", fixtureKey);
            files.write("vault.bin", java.nio.ByteBuffer.allocate(header.length + nonce.length + encrypted.length)
                .put(header).put(nonce).put(encrypted).array());
            return null;
        });
        assertTrue(FIXTURE.equals(vault.get(KEY).active()));
        var offline = new ProfileKey("offline:Fixture", KEY.server());
        assertFalse(vault.moveOffline(KEY, offline, () -> false));
        assertFalse(vault.moveOffline(KEY, offline.at(ProfileKey.Endpoint.parse("auth.example.invalid:25566")), () -> true));
        vault.update(offline, ignored -> new Vault.Entry(new Vault.Secret("FixtureCollision42", null), null, null));
        assertFalse(vault.moveOffline(KEY, offline, () -> true));
        assertTrue(FIXTURE.equals(vault.get(KEY).active()));
        vault.update(offline, ignored -> Vault.Entry.EMPTY);
        assertTrue(vault.moveOffline(KEY, offline, () -> true));
        assertEquals(Vault.Entry.EMPTY, vault.get(KEY));
        assertTrue(FIXTURE.equals(vault.get(offline).active()));
        assertEquals(2, Files.readAllBytes(path.resolve("vault.bin"))[4]);
    }

    @Test void terminalCommandTreeHasConfigParityAndCannotBeRunByControllersOrSpectators() throws Exception {
        var files = new PrivateFiles(temporary.resolve("private"));
        var config = new Settings.File(files);
        var engine = new AuthEngine(new Vault(files));
        var dispatcher = new CommandDispatcher<CommandContext>();
        dispatcher.register(new AutoLoginCommand(engine, config).register());
        String profile = UUID + " auth.example.invalid:25565";
        String[] commands = {"server add " + profile, "server login " + profile + " true", "server register " + profile + " true",
            "server autosave " + profile + " true", "server dialogs " + profile + " true", "server delay " + profile + " 42",
            "server preset " + profile + " authme-en", "server layout " + profile + " email-password",
            "server login-command " + profile + " l", "server register-command " + profile + " reg",
            "alias add " + profile + " mirror.example.invalid:4096", "trigger add " + profile + " register-prompt Exact fixture request",
            "enable", "config validate", "config reload", "status", "accounts", "list", "server show " + profile,
            "alias list " + profile, "trigger list " + profile, "help"};
        for (String command : commands) assertEquals(1, execute(dispatcher, command));
        var current = config.load();
        assertEquals(KEY, current.resolve(key(UUID, "mirror.example.invalid:4096")));
        var options = current.profiles().get(KEY);
        assertTrue(options.login() && options.register() && options.autosave() && options.authmeDialogs());
        assertEquals(42, options.delayMs());
        assertEquals("l", options.loginCommand());
        assertEquals("reg", options.registerCommand());
        assertEquals(Rules.Layout.EMAIL_PASSWORD, options.registerLayout());
        assertEquals(Rules.Signal.REGISTER_PROMPT, options.triggers().get("Exact fixture request"));
        for (var source : new com.zenith.command.api.CommandSource[]{CommandSources.PLAYER, CommandSources.SPECTATOR, CommandSources.DISCORD}) {
            assertThrows(com.mojang.brigadier.exceptions.CommandSyntaxException.class,
                () -> dispatcher.execute("autologin disable", CommandContext.create("autologin disable", source)));
            String submit = "autologin submit draft login " + profile;
            assertThrows(com.mojang.brigadier.exceptions.CommandSyntaxException.class,
                () -> dispatcher.execute(submit, CommandContext.create(submit, source)));
        }
        assertTrue(engine.settings().enabled());
        for (String command : new String[]{"trigger remove " + profile + " Exact fixture request",
            "alias remove " + profile + " mirror.example.invalid:4096", "server remove " + profile, "disable"}) {
            assertEquals(1, execute(dispatcher, command));
        }
        assertEquals(Settings.OFF, config.load());
    }

    private static int execute(CommandDispatcher<CommandContext> dispatcher, String input) throws Exception {
        String prefixed = "autologin " + input;
        return dispatcher.execute(prefixed, CommandContext.create(prefixed, CommandSources.TERMINAL));
    }

    private static ProfileKey key(String account, String endpoint) {
        return new ProfileKey(ProfileKey.account(account), ProfileKey.Endpoint.parse(endpoint));
    }
}
