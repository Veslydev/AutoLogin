package dev.vesly.autologin;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static dev.vesly.autologin.Rules.*;

final class AuthEngine {
    static final int WINDOW_MS = 30_000;
    enum Manual { DRAFT, PENDING }
    enum Status { IDLE, EXPECTING, AWAITING_RESULT, LOCAL_INPUT_NEEDED, UNSUPPORTED_DIALOG, PACKET_LOGGING,
        EXTERNAL_SUBMISSION, OUTCOME_UNKNOWN, REJECTED, VERIFIED, VAULT_UNAVAILABLE }

    interface Connection {
        ProfileKey target();
        boolean current();
        boolean ready(Phase phase);
        boolean packetLogging();
        void schedule(int delayMs, Runnable task);
        boolean send(Prompt.Submission submission);
    }

    private static final class Session {
        final Connection connection;
        final EnumSet<Action> attempted = EnumSet.noneOf(Action.class);
        final List<String> echoValues = new ArrayList<>(4);
        Phase phase;
        Phase lastSentPhase;
        Ticket ticket;
        Flight flight;
        boolean failed;
        boolean enteredGame;
        boolean dialogOpen;
        Status status = Status.IDLE;

        Session(Connection connection) { this.connection = connection; }
    }

    private record Ticket(ProfileKey key, Settings.Profile profile, Prompt prompt, long deadline) {}
    private record Flight(Ticket ticket, Vault.Entry vaultBefore, Vault.Secret candidate, boolean promote, long deadline) {
        @Override public String toString() { return "[redacted auth attempt]"; }
    }

    private final Vault vault;
    private final LongSupplier now;
    private final Mac fingerprints = newFingerprints();
    private final Map<ProfileKey, byte[]> rejected = new LinkedHashMap<>();
    private Settings settings = Settings.OFF;
    private Session session;

    AuthEngine(Vault vault) { this(vault, System::nanoTime); }

    AuthEngine(Vault vault, LongSupplier now) {
        this.vault = vault;
        this.now = now;
    }

    synchronized Settings settings() { return settings; }

    synchronized void replace(Settings replacement) {
        settings = replacement;
        if (session != null) {
            session.ticket = null;
            session.flight = null;
            session.status = Status.IDLE;
        }
    }

    synchronized void disconnect() {
        if (session != null && !session.connection.current()) discard();
    }

    private void discard() {
        session.ticket = null;
        session.flight = null;
        session.echoValues.clear();
        session = null;
    }

    synchronized Status status() {
        disconnect();
        return session == null ? Status.IDLE : session.status;
    }

    synchronized Phase lastSentPhase() {
        disconnect();
        return session == null ? null : session.lastSentPhase;
    }

    synchronized boolean echo(Connection connection, String text) {
        if (session == null || session.connection != connection || text == null) return false;
        for (String value : session.echoValues) {
            if (text.contains(value)) return true;
        }
        return false;
    }

    synchronized void advance(Connection connection, Phase phase) {
        Session state = state(connection);
        if (state != null) phase(state, phase);
    }

    private void phase(Session state, Phase phase) {
        if (state.phase == phase) return;
        state.ticket = null;
        state.dialogOpen = false;
        if (state.phase == Phase.GAME) {
            state.flight = null;
            state.status = Status.IDLE;
        } else if (state.flight == null) {
            state.status = Status.IDLE;
        }
        state.phase = phase;
        if (phase == Phase.GAME) state.enteredGame = true;
    }

    synchronized void clear(Connection connection, Phase phase) {
        Session state = state(connection);
        if (state == null) return;
        phase(state, phase);
        state.dialogOpen = false;
        boolean cancelled = state.ticket != null && state.ticket.prompt.route() != Prompt.Route.CHAT;
        if (cancelled) state.ticket = null;
        if (state.flight == null && (cancelled || state.status == Status.UNSUPPORTED_DIALOG)) state.status = Status.IDLE;
    }

    synchronized void dialog(Connection connection, Phase phase, Prompt prompt) {
        Session state = state(connection);
        if (state == null) return;
        phase(state, phase);
        ProfileKey key = settings.resolve(connection.target());
        if (key == null || phase == Phase.CONFIGURATION && state.enteredGame) return;
        Settings.Profile profile = settings.profiles().get(key);
        state.dialogOpen = true;
        if (prompt == null || prompt.phase() != phase || !profile.authmeDialogs()) {
            state.ticket = null;
            if (state.flight == null) state.status = Status.UNSUPPORTED_DIALOG;
            return;
        }
        if (state.ticket != null && !state.ticket.prompt.equals(prompt)) {
            state.ticket = null;
            if (state.flight == null) state.status = Status.IDLE;
        }
        offer(state, key, profile, prompt);
    }

    synchronized void systemMessage(Connection connection, String text) {
        ProfileKey key = settings.resolve(connection.target());
        if (key == null || text == null) return;
        Settings.Profile profile = settings.profiles().get(key);
        Signal signal = profile.triggers().get(text);
        if (signal == null) return;
        Session state = state(connection);
        if (state == null) return;
        phase(state, Phase.GAME);
        switch (signal) {
            case LOGIN_PROMPT -> offerChat(state, key, profile, Action.LOGIN);
            case REGISTER_PROMPT -> {
                boolean mismatchedPreset = profile.registerLayout() != Layout.PASSWORD_CONFIRM
                    && Rules.preset(profile.preset()).stream().anyMatch(trigger -> trigger.text().equals(text));
                if (!mismatchedPreset) offerChat(state, key, profile, Action.REGISTER);
            }
            case LOGIN_SUCCESS -> success(state, Action.LOGIN);
            case REGISTER_SUCCESS -> success(state, Action.REGISTER);
            case FAILURE -> reject(state);
        }
    }

    synchronized void disconnectedWithMessage(Connection connection, String text) {
        if (session == null || session.connection != connection || text == null) return;
        ProfileKey key = settings.resolve(connection.target());
        if (key != null && settings.profiles().get(key).triggers().get(text) == Signal.FAILURE) reject(session);
    }

    private void reject(Session state) {
        if (state.flight == null && state.ticket == null) return;
        Flight flight = state.flight;
        if (flight != null && !expired(flight.deadline) && flight.ticket.prompt.action() == Action.LOGIN) {
            rejected.put(flight.ticket.key, fingerprint(flight.candidate.password()));
            if (rejected.size() > 256) rejected.remove(rejected.keySet().iterator().next());
        }
        state.ticket = null;
        state.flight = null;
        state.failed = true;
        state.status = Status.REJECTED;
    }

    private void offerChat(Session state, ProfileKey key, Settings.Profile profile, Action action) {
        if (!state.dialogOpen && (state.ticket == null || state.ticket.prompt.route() == Prompt.Route.CHAT)) {
            offer(state, key, profile, Prompt.chat(profile, action));
        }
    }

    private void offer(Session state, ProfileKey key, Settings.Profile profile, Prompt prompt) {
        if (state.failed || !profile.allows(prompt.action()) || state.attempted.contains(prompt.action())) return;
        if (state.ticket != null && state.ticket.prompt.equals(prompt)) return;
        // Only an explicit login prompt can follow an in-flight registration, and still needs verified registration.
        if (state.flight != null && (state.flight.ticket.prompt.action() != Action.REGISTER || prompt.action() != Action.LOGIN)) return;
        var ticket = new Ticket(key, profile, prompt, deadline());
        state.ticket = ticket;
        state.status = Status.EXPECTING;
        state.connection.schedule(WINDOW_MS, () -> expire(state, ticket));
        if (state.flight == null) queue(state, ticket, null);
    }

    private synchronized void expire(Session state, Ticket ticket) {
        if (session == state && state.ticket == ticket) {
            state.ticket = null;
            state.status = state.flight == null ? Status.OUTCOME_UNKNOWN : Status.AWAITING_RESULT;
        }
    }

    private synchronized void expireFlight(Session state, Ticket ticket) {
        if (session == state && state.flight != null && state.flight.ticket == ticket) {
            state.ticket = null;
            state.flight = null;
            state.failed = true;
            state.status = Status.OUTCOME_UNKNOWN;
        }
    }

    synchronized boolean manual(Manual source) {
        Session state = session;
        if (state == null || state.ticket == null || state.flight != null || !state.ticket.profile.autosave()
            || !state.connection.current() || expired(state.ticket.deadline)) return false;
        queue(state, state.ticket, source);
        return true;
    }

    private void queue(Session state, Ticket ticket, Manual source) {
        state.connection.schedule(source == null ? ticket.profile.delayMs() : 0, () -> submit(state, ticket, source));
    }

    private synchronized void submit(Session state, Ticket ticket, Manual manual) {
        if (!valid(state, ticket)) return;
        if (state.connection.packetLogging()) {
            state.status = Status.PACKET_LOGGING;
            return;
        }
        try {
            Vault.Entry entry = vault.get(ticket.key);
            var prompt = ticket.prompt;
            boolean register = prompt.action() == Action.REGISTER;
            Vault.Secret candidate = candidate(entry, prompt, manual);
            byte[] lastRejected = rejected.get(ticket.key);
            if (manual == null && !register && lastRejected != null && candidate != null && candidate.password() != null
                && Arrays.equals(lastRejected, fingerprint(candidate.password()))) {
                state.status = Status.REJECTED;
                return;
            }
            Prompt.Submission submission = prompt.bind(candidate);
            if (submission == null) {
                state.status = Status.LOCAL_INPUT_NEEDED;
                return;
            }

            boolean generated = manual == null && register;
            if (generated || manual == Manual.DRAFT) {
                Vault.Entry original = entry;
                Vault.Entry prepared = new Vault.Entry(entry.active(), generated ? candidate : entry.pending(),
                    manual == Manual.DRAFT ? null : entry.draft());
                entry = vault.update(ticket.key, existing -> existing.equals(original) ? prepared : existing);
                if (!entry.equals(prepared)) {
                    state.status = Status.LOCAL_INPUT_NEEDED;
                    return;
                }
            }
            if (!valid(state, ticket) || state.connection.packetLogging()) return;
            state.attempted.add(prompt.action());
            state.ticket = null;
            var flight = new Flight(ticket, entry, candidate, generated || manual != null, deadline());
            state.flight = flight;
            rememberEcho(state, prompt, candidate);
            if (!state.connection.send(submission)) {
                state.flight = null;
                state.failed = true;
                state.status = Status.OUTCOME_UNKNOWN;
                return;
            }
            state.lastSentPhase = prompt.phase();
            if (prompt.route() == Prompt.Route.DIALOG_COMMAND) state.dialogOpen = false;
            state.status = Status.AWAITING_RESULT;
            state.connection.schedule(WINDOW_MS, () -> expireFlight(state, ticket));
        } catch (IOException | RuntimeException failure) {
            state.flight = null;
            state.ticket = null;
            state.failed = true;
            state.status = Status.VAULT_UNAVAILABLE;
        }
    }

    private static Vault.Secret candidate(Vault.Entry entry, Prompt prompt, Manual manual) {
        if (manual == Manual.DRAFT) return entry.draft();
        if (manual == Manual.PENDING) return prompt.action() == Action.LOGIN ? entry.pending() : null;
        if (entry.draft() != null) return null;
        if (prompt.action() == Action.LOGIN) return entry.active();
        if (entry.pending() != null || entry.active() != null && entry.active().password() != null) return null;
        String email = entry.active() == null ? null : entry.active().email();
        if (prompt.layout().email() && email == null) return null;
        return new Vault.Secret(prompt.layout().password() ? Vault.generatePassword() : null, email);
    }

    private boolean valid(Session state, Ticket ticket) {
        return session == state && state.ticket == ticket && state.flight == null && !state.failed
            && !state.attempted.contains(ticket.prompt.action()) && !expired(ticket.deadline)
            && state.connection.current() && state.connection.ready(ticket.prompt.phase());
    }

    private void success(Session state, Action action) {
        Flight flight = state.flight;
        if (flight == null || flight.ticket.prompt.action() != action || expired(flight.deadline)) return;
        state.flight = null;
        if (flight.promote) {
            try {
                Vault.Entry prior = flight.vaultBefore;
                Vault.Entry result = vault.update(flight.ticket.key, current -> {
                    if (!Objects.equals(prior.active(), current.active()) || !Objects.equals(prior.pending(), current.pending())) return current;
                    var pending = Objects.equals(flight.candidate, current.pending()) ? null : current.pending();
                    return new Vault.Entry(flight.candidate, pending, current.draft());
                });
                if (!Objects.equals(result.active(), flight.candidate)) {
                    state.ticket = null;
                    state.status = Status.OUTCOME_UNKNOWN;
                    return;
                }
            } catch (IOException | RuntimeException failure) {
                state.ticket = null;
                state.status = Status.VAULT_UNAVAILABLE;
                return;
            }
        }
        state.status = Status.VERIFIED;
        if (state.ticket != null && state.ticket.prompt.action() == Action.LOGIN) queue(state, state.ticket, null);
    }

    synchronized void external(Connection connection, Phase phase, String actionOrCommand, boolean custom) {
        if (session == null || session.connection != connection || !connection.current()) return;
        Ticket expected = session.ticket == null && session.flight != null ? session.flight.ticket : session.ticket;
        if (expected == null || expected.prompt.phase() != phase || !expected.prompt.command().equals(actionOrCommand)
            || (expected.prompt.route() == Prompt.Route.DIALOG_CUSTOM) != custom) return;
        session.attempted.add(expected.prompt.action());
        session.ticket = null;
        session.flight = null;
        session.failed = true;
        session.status = Status.EXTERNAL_SUBMISSION;
    }

    private static void rememberEcho(Session state, Prompt prompt, Vault.Secret candidate) {
        if (prompt.layout().password()) state.echoValues.add(candidate.password());
        if (prompt.layout().email()) state.echoValues.add(candidate.email());
    }

    private Session state(Connection connection) {
        if (!connection.current()) return null;
        if (session != null && session.connection != connection) discard();
        if (session == null) session = new Session(connection);
        return session;
    }

    private long deadline() { return now.getAsLong() + TimeUnit.MILLISECONDS.toNanos(WINDOW_MS); }
    private boolean expired(long deadline) { return now.getAsLong() - deadline >= 0; }

    private byte[] fingerprint(String password) {
        byte[] bytes = password.getBytes(StandardCharsets.US_ASCII);
        try {
            return fingerprints.doFinal(bytes);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private static Mac newFingerprints() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, mac.getAlgorithm()));
            return mac;
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("Cannot initialize login rejection tracking");
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }
}
