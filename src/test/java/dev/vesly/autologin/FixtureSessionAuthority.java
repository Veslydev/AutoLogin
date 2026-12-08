package dev.vesly.autologin;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Loopback TLS fixture for Zenith's real hasJoined request. Never forwards to the public network. */
final class FixtureSessionAuthority implements AutoCloseable {
    private static final String HOST = "sessionserver.mojang.com";
    private static final String STORE_PASSWORD = "synthetic-truststore-only";
    private final Map<String, UUID> challenges = new ConcurrentHashMap<>();
    private final ServerSocket listener = new ServerSocket(0, 4, InetAddress.ofLiteral("127.0.0.1"));
    private final SSLContext tls;
    private final Thread server;
    private final Path store;

    FixtureSessionAuthority(Path directory) throws Exception {
        store = directory.resolve("fixture-trust.p12");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
            "-genkeypair", "-alias", "fixture", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
            "-dname", "CN=" + HOST, "-ext", "SAN=dns:" + HOST, "-keystore", store.toString(), "-storetype", "PKCS12",
            "-storepass", STORE_PASSWORD).redirectErrorStream(true).start();
        if (!keytool.waitFor(15, TimeUnit.SECONDS) || keytool.exitValue() != 0) {
            keytool.destroyForcibly();
            throw new IOException("Fixture truststore generation failed");
        }
        var keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(store)) { keys.load(input, STORE_PASSWORD.toCharArray()); }
        var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, STORE_PASSWORD.toCharArray());
        tls = SSLContext.getInstance("TLS");
        tls.init(managers.getKeyManagers(), null, null);
        server = Thread.startVirtualThread(() -> {
            while (!listener.isClosed()) {
                try (var socket = listener.accept()) { serve(socket); }
                catch (IOException ignored) { /* Ignore unsuccessful or closed fixture requests. */ }
            }
        });
    }

    List<String> javaOptions() {
        return List.of("-Dhttps.proxyHost=127.0.0.1", "-Dhttps.proxyPort=" + listener.getLocalPort(),
            "-Djavax.net.ssl.trustStore=" + store, "-Djavax.net.ssl.trustStorePassword=" + STORE_PASSWORD);
    }

    void authorize(String name, String hash, UUID id) { challenges.put(name + ":" + hash, id); }

    private void serve(Socket socket) throws IOException {
        socket.setSoTimeout(5000);
        String request = readRequest(socket);
        if (!request.startsWith("CONNECT " + HOST + ":443 ")) return;
        write(socket, "HTTP/1.1 200 Connection Established\r\n\r\n");
        try (var ssl = (SSLSocket) tls.getSocketFactory().createSocket(socket, HOST, 443, false)) {
            ssl.setUseClientMode(false);
            ssl.startHandshake();
            String query = readRequest(ssl);
            UUID id = null;
            String name = "";
            if (query.startsWith("GET /session/minecraft/hasJoined?")) {
                URI uri = URI.create(query.split(" ", 3)[1]);
                Map<String, String> fields = new HashMap<>();
                for (String field : uri.getRawQuery().split("&")) {
                    var pair = field.split("=", 2);
                    if (pair.length == 2) fields.put(pair[0], URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
                }
                name = fields.getOrDefault("username", "");
                if (name.matches("[A-Za-z0-9_]{3,16}")) id = challenges.remove(name + ":" + fields.get("serverId"));
            }
            if (id == null) write(ssl, "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n");
            else {
                String body = "{\"id\":\"" + id.toString().replace("-", "") + "\",\"name\":\"" + name + "\",\"properties\":[]}";
                write(ssl, "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: "
                    + body.length() + "\r\n\r\n" + body);
            }
        }
    }

    private static String readRequest(Socket socket) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        String request = reader.readLine();
        if (request == null) throw new IOException("Fixture connection closed");
        int count = 0;
        for (String line; (line = reader.readLine()) != null && !line.isEmpty();) {
            if (++count > 32) throw new IOException("Too many fixture headers");
        }
        return request;
    }

    private static void write(Socket socket, String text) throws IOException {
        socket.getOutputStream().write(text.getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
    }

    @Override public void close() throws IOException, InterruptedException {
        listener.close();
        server.join(6000);
    }
}
