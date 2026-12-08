package dev.vesly.autologin;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

final class Vault {
    private static final String KEY_FILE = "vault.key";
    private static final String VAULT_FILE = "vault.bin";
    private static final byte[] MAGIC = {'A', 'L', 'O', 'G', 2};
    private static final int MAX_BYTES = 1024 * 1024;
    private static final int MAX_ENTRIES = 1024;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

    record Secret(String password, String email) {
        Secret {
            if (password != null && !Rules.validPassword(password) || email != null && !Rules.validEmail(email)
                || password == null && email == null) throw new IllegalArgumentException("Invalid secret fields");
        }
        @Override public String toString() { return "[redacted]"; }
    }

    record Entry(Secret active, Secret pending, Secret draft) {
        static final Entry EMPTY = new Entry(null, null, null);
        boolean empty() { return equals(EMPTY); }
        @Override public String toString() { return "[redacted]"; }
    }

    private final PrivateFiles files;

    Vault(PrivateFiles files) { this.files = files; }

    Entry get(ProfileKey profile) throws IOException {
        return files.locked(() -> read().getOrDefault(profile, Entry.EMPTY));
    }

    Entry update(ProfileKey profile, Function<Entry, Entry> change) throws IOException {
        return files.locked(() -> {
            var entries = read();
            Entry before = entries.getOrDefault(profile, Entry.EMPTY);
            Entry after = Objects.requireNonNull(change.apply(before));
            if (after.equals(before)) return before;
            if (after.empty()) {
                entries.remove(profile);
            } else {
                checkReuse(entries, profile, after);
                entries.put(profile, after);
            }
            save(entries);
            return after;
        });
    }

    boolean moveOffline(ProfileKey original, ProfileKey destination, BooleanSupplier current) throws IOException {
        if (original.offline() || !destination.offline() || !original.server().equals(destination.server())) return false;
        return files.locked(() -> {
            var entries = read();
            var source = entries.get(original);
            if (source == null || source.active() == null || source.pending() != null || source.draft() != null
                || entries.containsKey(destination) || !current.getAsBoolean()) return false;
            entries.remove(original);
            checkReuse(entries, destination, source);
            entries.put(destination, source);
            save(entries);
            return true;
        });
    }

    boolean whenCurrent(ProfileKey profile, Entry expected, BooleanSupplier send) throws IOException {
        return files.locked(() -> read().getOrDefault(profile, Entry.EMPTY).equals(expected) && send.getAsBoolean());
    }

    private static void checkReuse(Map<ProfileKey, Entry> entries, ProfileKey profile, Entry after) throws IOException {
        Secret[] proposed = {after.active, after.pending, after.draft};
        for (var other : entries.entrySet()) {
            if (other.getKey().equals(profile)) continue;
            Secret[] existing = {other.getValue().active, other.getValue().pending, other.getValue().draft};
            for (Secret candidate : proposed) {
                if (candidate == null || candidate.password == null) continue;
                for (Secret previous : existing) {
                    if (previous != null && candidate.password.equals(previous.password)) {
                        throw new IOException("Password is already present in another profile");
                    }
                }
            }
        }
    }

    static String generatePassword(int length) {
        var password = new StringBuilder(length);
        for (int i = 0; i < length; i++) password.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        return password.toString();
    }

    private Map<ProfileKey, Entry> read() throws IOException {
        byte[] encrypted = files.read(VAULT_FILE, MAX_BYTES);
        if (encrypted == null) return new HashMap<>();
        byte[] clear = decrypt(encrypted);
        try (var in = new DataInputStream(new ByteArrayInputStream(clear))) {
            int count = in.readInt();
            if (count < 0 || count > MAX_ENTRIES) throw new IOException("Invalid vault");
            var values = new HashMap<ProfileKey, Entry>();
            for (int i = 0; i < count; i++) {
                String account = encrypted[MAGIC.length - 1] == 1
                    ? new UUID(in.readLong(), in.readLong()).toString() : in.readUTF();
                var key = new ProfileKey(account, ProfileKey.Endpoint.parse(in.readUTF()));
                var entry = new Entry(readSecret(in), readSecret(in), readSecret(in));
                if (entry.empty() || values.putIfAbsent(key, entry) != null) throw new IOException("Invalid vault");
            }
            if (in.read() != -1) throw new IOException("Invalid vault");
            return values;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid vault");
        } finally {
            Arrays.fill(clear, (byte) 0);
        }
    }

    private void save(Map<ProfileKey, Entry> entries) throws IOException {
        if (entries.size() > MAX_ENTRIES) throw new IOException("Vault exceeds limit");
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeInt(entries.size());
            for (var mapping : entries.entrySet()) {
                ProfileKey key = mapping.getKey();
                Entry entry = mapping.getValue();
                out.writeUTF(key.account());
                out.writeUTF(key.server().toString());
                writeSecret(out, entry.active);
                writeSecret(out, entry.pending);
                writeSecret(out, entry.draft);
            }
            out.flush();
        }
        byte[] clear = buffer.toByteArray();
        try {
            byte[] nonce = new byte[12];
            RANDOM.nextBytes(nonce);
            byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, nonce, MAGIC, true).doFinal(clear);
            byte[] stored = ByteBuffer.allocate(MAGIC.length + nonce.length + encrypted.length)
                .put(MAGIC).put(nonce).put(encrypted).array();
            if (stored.length > MAX_BYTES) throw new IOException("Vault exceeds limit");
            files.write(VAULT_FILE, stored);
        } catch (GeneralSecurityException failure) {
            throw new IOException("Vault encryption failed");
        } finally {
            Arrays.fill(clear, (byte) 0);
        }
    }

    private byte[] decrypt(byte[] stored) throws IOException {
        if (stored.length < MAGIC.length + 12 + 16 || !Arrays.equals(MAGIC, 0, MAGIC.length - 1, stored, 0, MAGIC.length - 1)
            || (stored[MAGIC.length - 1] != 1 && stored[MAGIC.length - 1] != MAGIC[MAGIC.length - 1])) {
            throw new IOException("Invalid vault header");
        }
        int payload = MAGIC.length + 12;
        byte[] nonce = Arrays.copyOfRange(stored, MAGIC.length, payload);
        try {
            return cipher(Cipher.DECRYPT_MODE, nonce, Arrays.copyOf(stored, MAGIC.length), false)
                .doFinal(stored, payload, stored.length - payload);
        } catch (GeneralSecurityException failure) {
            throw new IOException("Vault authentication failed");
        }
    }

    private Cipher cipher(int mode, byte[] nonce, byte[] header, boolean create) throws GeneralSecurityException, IOException {
        byte[] key = files.read(KEY_FILE, 32);
        if (key == null && create) {
            key = new byte[32];
            RANDOM.nextBytes(key);
            files.write(KEY_FILE, key);
        }
        if (key == null || key.length != 32) throw new IOException("Invalid or missing vault key");
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(header);
            return cipher;
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private static Secret readSecret(DataInputStream in) throws IOException {
        if (!in.readBoolean()) return null;
        String password = in.readUTF();
        String email = in.readUTF();
        return new Secret(password.isEmpty() ? null : password, email.isEmpty() ? null : email);
    }

    private static void writeSecret(DataOutputStream out, Secret secret) throws IOException {
        out.writeBoolean(secret != null);
        if (secret == null) return;
        out.writeUTF(secret.password == null ? "" : secret.password);
        out.writeUTF(secret.email == null ? "" : secret.email);
    }
}
