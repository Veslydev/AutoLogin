package dev.vesly.autologin;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

final class PrivateFiles {
    static final Path DIRECTORY = Path.of("plugins", "autologin");
    private static final Set<PosixFilePermission> DIRECTORY_MODE = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> FILE_MODE = PosixFilePermissions.fromString("rw-------");

    private final Path directory;

    PrivateFiles(Path directory) { this.directory = directory.toAbsolutePath().normalize(); }

    void prepare() throws IOException {
        Files.createDirectories(directory.getParent());
        try {
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(DIRECTORY_MODE));
        } catch (java.nio.file.FileAlreadyExistsException ignored) {
            // Check the existing directory below.
        }
        var attrs = attributes(directory);
        if (!attrs.isDirectory() || !attrs.permissions().equals(DIRECTORY_MODE)) {
            throw new IOException("Private directory must be mode 0700");
        }
    }

    byte[] read(String name, int maxBytes) throws IOException {
        Path path = directory.resolve(name);
        try {
            checkFile(path);
        } catch (NoSuchFileException absent) {
            return null;
        }
        try (var channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            var buffer = ByteBuffer.allocate(maxBytes + 1);
            while (buffer.hasRemaining() && channel.read(buffer) != -1) {
                // Read at most one byte beyond the limit.
            }
            if (buffer.position() > maxBytes) throw new IOException("Private file exceeds limit");
            return java.util.Arrays.copyOf(buffer.array(), buffer.position());
        }
    }

    void write(String name, byte[] bytes) throws IOException {
        Path target = directory.resolve(name);
        try {
            checkFile(target);
        } catch (NoSuchFileException ignored) {
            // A new file gets its mode at creation, before any data is written.
        }
        Path temporary = Files.createTempFile(directory, ".write-", ".tmp",
            PosixFilePermissions.asFileAttribute(FILE_MODE));
        try {
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                var buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
                channel.force(true);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    // The JVM lock avoids overlapping file locks with the terminal and packet threads in the same process.
    <T> T locked(Operation<T> operation) throws IOException {
        synchronized (PrivateFiles.class) {
            prepare();
            Path lock = directory.resolve("write.lock");
            try (var channel = FileChannel.open(lock,
                     Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                     PosixFilePermissions.asFileAttribute(FILE_MODE))) {
                checkFile(lock);
                try (var ignored = channel.lock()) {
                    return operation.run();
                }
            }
        }
    }

    private void checkFile(Path path) throws IOException {
        var attrs = attributes(path);
        if (!attrs.isRegularFile() || !attrs.permissions().equals(FILE_MODE)
            || !attrs.owner().equals(attributes(directory).owner())) {
            throw new IOException("Private file must be owned by the directory owner and mode 0600");
        }
    }

    private static PosixFileAttributes attributes(Path path) throws IOException {
        return Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    @FunctionalInterface interface Operation<T> { T run() throws IOException; }

}
