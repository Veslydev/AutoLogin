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
