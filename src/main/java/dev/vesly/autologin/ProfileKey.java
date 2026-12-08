package dev.vesly.autologin;

import java.net.IDN;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

record ProfileKey(String account, Endpoint server) {
    ProfileKey {
        Objects.requireNonNull(account);
        Objects.requireNonNull(server);
        if (account.startsWith("offline:")) {
            if (!account.substring("offline:".length()).matches("[A-Za-z0-9_]{3,16}")) {
                throw new IllegalArgumentException("Invalid local offline name");
            }
        } else {
            account = account(account).toString();
        }
    }

    ProfileKey(UUID account, Endpoint server) { this(account.toString(), server); }

    boolean offline() { return account.startsWith("offline:"); }

    ProfileKey at(Endpoint endpoint) { return new ProfileKey(account, endpoint); }

    record Endpoint(String host, int port) {
        Endpoint {
            host = canonicalHost(host);
            if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid port");
        }

        static Endpoint parse(String value) {
            int separator = value.lastIndexOf(':');
            if (separator < 1 || !value.substring(separator + 1).matches("[0-9]{1,5}")) {
                throw new IllegalArgumentException("Expected host:port or [IPv6]:port");
            }
            String host = value.substring(0, separator);
            if (host.indexOf(':') >= 0 && !(host.startsWith("[") && host.endsWith("]"))) {
                throw new IllegalArgumentException("IPv6 must be bracketed");
            }
            return new Endpoint(host, Integer.parseInt(value.substring(separator + 1)));
        }

        private static String canonicalHost(String host) {
            if (host.startsWith("[") && host.endsWith("]")) {
                host = host.substring(1, host.length() - 1);
                if (host.indexOf(':') < 0) throw new IllegalArgumentException("Invalid IPv6 address");
            }
            if (host.indexOf(':') >= 0) {
                if (!host.matches("[0-9a-fA-F:.]+") || !(InetAddress.ofLiteral(host) instanceof Inet6Address address)) {
                    throw new IllegalArgumentException("Invalid IPv6 address");
                }
                return address.getHostAddress();
            }
            String dns = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
            if (dns.endsWith(".")) dns = dns.substring(0, dns.length() - 1);
            if (dns.isEmpty() || dns.length() > 253 || dns.endsWith(".")) {
                throw new IllegalArgumentException("Invalid host");
            }
            return dns;
        }

        @Override public String toString() {
            return (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
        }
    }

    static UUID account(String value) {
        if (!value.matches("(?i)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
            throw new IllegalArgumentException("Expected an account UUID");
        }
        return UUID.fromString(value);
    }

    @Override public String toString() { return account + "@" + server; }
}
