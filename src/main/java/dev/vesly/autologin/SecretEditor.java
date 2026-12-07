package dev.vesly.autologin;

import java.io.Console;
import java.io.IOException;
import java.util.Arrays;

/** Standalone local editor; uses only JDK classes and never accepts secret values as arguments. */
public final class SecretEditor {
    private SecretEditor() {}

    public static void main(String[] args) {
        if (args.length != 3) {
            System.err.println("Usage: java -jar AutoLogin.jar <put|password|email|draft|clear-active|clear-draft|clear-pending> <account-uuid> <host:port>");
            System.exit(2);
        }
        try {
            var key = new ProfileKey(ProfileKey.account(args[1]), ProfileKey.Endpoint.parse(args[2]));
            var vault = new Vault(new PrivateFiles(PrivateFiles.DIRECTORY));
            switch (args[0]) {
                case "put" -> {
                    var secret = readSecret();
                    vault.update(key, e -> new Vault.Entry(secret, e.pending(), e.draft()));
                }
                case "draft" -> {
                    var secret = readSecret();
                    vault.update(key, e -> new Vault.Entry(e.active(), e.pending(), secret));
                }
                case "password" -> {
                    var password = readHidden(console(), "Password (empty to clear): ");
                    vault.update(key, e -> withActive(e, password, e.active() == null ? null : e.active().email()));
                }
                case "email" -> {
                    var email = readHidden(console(), "Email (empty to clear): ");
                    vault.update(key, e -> withActive(e, e.active() == null ? null : e.active().password(), email));
                }
                case "clear-active" -> vault.update(key, e -> new Vault.Entry(null, e.pending(), e.draft()));
                case "clear-draft" -> vault.update(key, e -> new Vault.Entry(e.active(), e.pending(), null));
                case "clear-pending" -> vault.update(key, e -> new Vault.Entry(e.active(), null, e.draft()));
                default -> throw new IllegalArgumentException();
            }
            System.out.println("Local vault updated.");
        } catch (IOException | IllegalArgumentException | UnsupportedOperationException failure) {
            System.err.println("Vault unchanged or unavailable. Check operation, profile, input policy, permissions and password uniqueness.");
            System.exit(1);
        }
    }

    private static Vault.Secret readSecret() throws IOException {
        Console console = console();
        String password = readHidden(console, "Password (empty if none): ");
        String email = readHidden(console, "Email (empty if none): ");
        return new Vault.Secret(password, email);
    }

    private static Vault.Entry withActive(Vault.Entry entry, String password, String email) {
        Vault.Secret secret = password == null && email == null ? null : new Vault.Secret(password, email);
        return new Vault.Entry(secret, entry.pending(), entry.draft());
    }

    private static Console console() throws IOException {
        Console console = System.console();
        if (console == null || !console.isTerminal()) throw new IOException("A real local terminal is required");
        return console;
    }

    private static String readHidden(Console console, String prompt) throws IOException {
        char[] characters = console.readPassword("%s", prompt);
        if (characters == null) throw new IOException("Input ended");
        try {
            return characters.length == 0 ? null : new String(characters);
        } finally {
            Arrays.fill(characters, '\0');
        }
    }
}
