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
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import static dev.vesly.autologin.Rules.*;

final class AuthEngine {
    static final int WINDOW_MS = 30_000;
    static final int MAX_REAUTHS = 3;
    static final int REAUTH_COOLDOWN_MS = 5_000;
    enum Manual { DRAFT, PENDING }
    enum Status { IDLE, EXPECTING, AWAITING_RESULT, LOCAL_INPUT_NEEDED, UNSUPPORTED_DIALOG, PACKET_LOGGING,
        EXTERNAL_SUBMISSION, OUTCOME_UNKNOWN, REJECTED, VERIFIED, LOGGED_OUT, VAULT_UNAVAILABLE, LOCAL_INPUT_CHANGED }

    interface Connection {
        ProfileKey target();
        default ProfileKey offlineTarget() { return null; }
        default boolean hasController(UUID uuid) { return false; }
        default boolean hasTrustedLocalController() { return false; }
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
        Authorization authorization;
        CapturedSubmission capturedSubmission;
        Flight flight;
        ProfileKey authenticated;
        Long reauthDeadline;
        long reauthCooldownUntil;
        int reauths;
        boolean failed;
        boolean enteredGame;
        boolean dialogOpen;
        Status status = Status.IDLE;

        Session(Connection connection) { this.connection = connection; }

        void clearTicket() {
            ticket = null;
            authorization = null;
            capturedSubmission = null;
        }
    }

    private record Ticket(ProfileKey key, Settings.Profile profile, Prompt prompt, long deadline) {}
    private record Authorization(Manual source, Vault.Entry entry) {}
    private record CapturedSubmission(Vault.Secret secret, BooleanSupplier current) {}
    record Expected(ProfileKey key, Action action, Phase phase) {}
    private record Flight(Ticket ticket, Vault.Entry vaultBefore, Vault.Secret candidate, boolean promote,
                          long deadline, BooleanSupplier submitterCurrent) {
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
            session.clearTicket();
            session.flight = null;
            session.authenticated = null;
            session.reauthDeadline = null;
            session.status = Status.IDLE;
        }
    }

    synchronized void disconnect() {
        if (session != null && !session.connection.current()) discard();
    }

    private void discard() {
        session.clearTicket();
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

    synchronized Expected expected() {
        disconnect();
        Ticket ticket = session == null ? null : session.ticket;
        return ticket == null || expired(ticket.deadline) ? null : new Expected(ticket.key, ticket.prompt.action(), ticket.prompt.phase());
    }

    synchronized boolean migrateOffline(ProfileKey original, ProfileKey destination, BooleanSupplier current) throws IOException {
        disconnect();
        if (!settings.profiles().containsKey(destination) || session != null && session.flight != null) return false;
        if (!vault.moveOffline(original, destination, current)) return false;
        if (session != null) session.clearTicket();
        return true;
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
        state.clearTicket();
        state.dialogOpen = false;
        if (state.phase == Phase.GAME) {
            state.flight = null;
            state.authenticated = null;
            state.reauthDeadline = null;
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
        if (cancelled) state.clearTicket();
        if (state.flight == null && (cancelled || state.status == Status.UNSUPPORTED_DIALOG)) state.status = Status.IDLE;
    }

    synchronized void dialog(Connection connection, Phase phase, Prompt prompt) {
        Session state = state(connection);
        if (state == null) return;
        phase(state, phase);
        ProfileKey key = configuredKey(connection);
        if (key == null || phase == Phase.CONFIGURATION && state.enteredGame) return;
        Settings.Profile profile = settings.profiles().get(key);
        state.dialogOpen = true;
        if (prompt == null || prompt.phase() != phase || !profile.authmeDialogs()) {
            state.clearTicket();
            if (state.flight == null) state.status = Status.UNSUPPORTED_DIALOG;
            return;
        }
        if (state.ticket != null && !state.ticket.prompt.equals(prompt)) {
            state.clearTicket();
            if (state.flight == null) state.status = Status.IDLE;
        }
        offer(state, key, profile, prompt);
    }

    synchronized void systemMessage(Connection connection, String text) {
        systemMessage(connection, text, false);
    }

    synchronized void systemMessage(Connection connection, String text, boolean nLoginSuggestion) {
        ProfileKey key = configuredKey(connection);
        if (key == null || text == null) return;
        Settings.Profile profile = settings.profiles().get(key);
        if (nLoginSuggestion && profile.preset() != Preset.NLOGIN_EN) return;
        Signal signal = profile.signal(text, nLoginSuggestion);
        if (signal == null) return;
        if (signal.reauthSignal()
            && (nLoginSuggestion || !connection.ready(Phase.GAME) || !key.server().equals(connection.target().server()))) return;
        Session state = state(connection);
        if (state == null) return;
        phase(state, Phase.GAME);
        switch (signal) {
            case LOGIN_PROMPT -> offerChat(state, key, profile, Action.LOGIN, text);
            case REGISTER_PROMPT -> offerChat(state, key, profile, Action.REGISTER, text);
            case LOGIN_SUCCESS -> success(state, Action.LOGIN);
            case REGISTER_SUCCESS -> success(state, Action.REGISTER);
            case SESSION_RESTORED -> restoreSession(state, key);
            case LOGOUT_SUCCESS -> logout(state, key);
            case FAILURE -> reject(state);
        }
    }

    private void restoreSession(Session state, ProfileKey key) {
        if (state.failed || state.status != Status.IDLE || !state.attempted.isEmpty()) return;
        // The server restored its session. No credential was sent or verified by AutoLogin.
        state.attempted.add(Action.LOGIN);
        state.authenticated = key;
        state.status = Status.VERIFIED;
    }

    private void logout(Session state, ProfileKey key) {
        if (state.failed || state.status != Status.VERIFIED || !key.equals(state.authenticated)
            || state.ticket != null || state.flight != null) return;
        if (state.reauths != 0 && !expired(state.reauthCooldownUntil)) return;
        state.authenticated = null;
        state.status = Status.LOGGED_OUT;
        if (state.reauths >= MAX_REAUTHS) return;
        state.reauths++;
        state.reauthDeadline = deadline();
    }

    synchronized void disconnectedWithMessage(Connection connection, String text) {
        if (session == null || session.connection != connection || text == null) return;
        ProfileKey key = configuredKey(connection);
        if (key != null && settings.profiles().get(key).triggers().get(text) == Signal.FAILURE) reject(session);
    }

    private void reject(Session state) {
        if (state.flight == null && state.ticket == null) return;
        Flight flight = state.flight;
        if (flight != null && !expired(flight.deadline) && flight.ticket.prompt.action() == Action.LOGIN) {
            rejected.put(flight.ticket.key, fingerprint(flight.candidate.password()));
            if (rejected.size() > 256) rejected.remove(rejected.keySet().iterator().next());
        }
        state.clearTicket();
        state.flight = null;
        state.failed = true;
        state.status = Status.REJECTED;
    }

    private void offerChat(Session state, ProfileKey key, Settings.Profile profile, Action action, String text) {
        if (action == Action.REGISTER && state.reauths != 0) return;
        if (!state.dialogOpen && (state.ticket == null || state.ticket.prompt.route() == Prompt.Route.CHAT)) {
            if (state.ticket != null && state.ticket.prompt.action() != action) state.clearTicket();
            if (Rules.preset(profile.preset()).stream().anyMatch(trigger -> !trigger.signal().reauthSignal() && trigger.text().equals(text))) {
                boolean matchingCommand = action == Action.LOGIN ? profile.loginCommand().equals("login")
                    : profile.registerCommand().equals("register") && profile.registerLayout() == Layout.PASSWORD_CONFIRM;
                if (!matchingCommand) return;
            }
            offer(state, key, profile, Prompt.chat(profile, action));
        }
    }

    private void offer(Session state, ProfileKey key, Settings.Profile profile, Prompt prompt) {
        boolean manualFlow = prompt.phase() == Phase.GAME && key.server().equals(state.connection.target().server())
            && (profile.autosaveController() != null || profile.terminalAutosave()
                || (profile.trustedLocalAutosave() && state.connection.offlineTarget() != null));
        if (state.failed || (!profile.allows(prompt.action()) && !manualFlow) || !canAttempt(state, prompt)) return;
        if (state.ticket != null && state.ticket.prompt.equals(prompt)) return;
        // Only an explicit login prompt can follow an in-flight registration, and still needs verified registration.
        if (state.flight != null && (state.flight.ticket.prompt.action() != Action.REGISTER || prompt.action() != Action.LOGIN)) return;
        var ticket = new Ticket(key, profile, prompt, state.reauthDeadline == null ? deadline() : state.reauthDeadline);
        state.clearTicket();
        state.ticket = ticket;
        state.status = Status.EXPECTING;
        state.connection.schedule(WINDOW_MS, () -> expire(state, ticket));
        if (state.flight == null) queue(state, ticket, false);
    }

    private synchronized void expire(Session state, Ticket ticket) {
        if (session == state && state.ticket == ticket) {
            state.clearTicket();
            state.status = state.flight == null ? Status.OUTCOME_UNKNOWN : Status.AWAITING_RESULT;
        }
    }

    private synchronized void expireFlight(Session state, Ticket ticket) {
        if (session == state && state.flight != null && state.flight.ticket == ticket) {
            state.clearTicket();
            state.flight = null;
            state.failed = true;
            state.status = Status.OUTCOME_UNKNOWN;
        }
    }

    synchronized boolean manual(Manual source, ProfileKey key, Action action) {
        Session state = session;
        if (state == null || state.ticket == null || state.authorization != null || state.capturedSubmission != null) return false;
        Ticket ticket = state.ticket;
        if (!ticket.key.equals(key) || ticket.prompt.action() != action || !ticket.profile.autosave()
            || !ticket.profile.allows(action) || !valid(state, ticket) || state.connection.packetLogging()) return false;
        try {
            Vault.Entry entry = vault.get(key);
            if (ticket.prompt.bind(candidate(entry, ticket, source)) == null) return false;
            if (!valid(state, ticket)) return false;
            state.authorization = new Authorization(source, entry);
            queue(state, ticket, true);
            return true;
        } catch (IOException | RuntimeException failure) {
            state.clearTicket();
            state.status = Status.VAULT_UNAVAILABLE;
            return false;
        }
    }

    private void queue(Session state, Ticket ticket, boolean authorized) {
        state.connection.schedule(authorized ? 0 : ticket.profile.delayMs(), () -> submit(state, ticket, authorized));
    }

    private synchronized void submit(Session state, Ticket ticket, boolean authorized) {
        if (!valid(state, ticket)) return;
        Authorization authorization = state.authorization;
        if (authorized != (authorization != null) || state.capturedSubmission != null) return;
        if (!authorized && (!ticket.profile.allows(ticket.prompt.action())
            || (ticket.key.server().equals(state.connection.target().server())
                && ((ticket.profile.autosaveController() != null && state.connection.hasController(ticket.profile.autosaveController()))
                    || (ticket.profile.trustedLocalAutosave() && state.connection.offlineTarget() != null
                        && state.connection.hasTrustedLocalController()))))) return;
        if (state.connection.packetLogging()) {
            state.clearTicket();
            state.status = Status.PACKET_LOGGING;
            return;
        }
        state.authorization = null;
        Manual manual = authorization == null ? null : authorization.source;
        try {
            Vault.Entry entry = vault.get(ticket.key);
            if (authorization != null && !authorization.entry.equals(entry)) {
                state.clearTicket();
                state.status = Status.LOCAL_INPUT_CHANGED;
                return;
            }
            var prompt = ticket.prompt;
            boolean register = prompt.action() == Action.REGISTER;
            Vault.Secret candidate = candidate(entry, ticket, manual);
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
                boolean[] changed = {false};
                entry = vault.update(ticket.key, existing -> {
                    if (!existing.equals(original) || !valid(state, ticket) || state.connection.packetLogging()) return existing;
                    changed[0] = true;
                    return prepared;
                });
                if (!changed[0]) {
                    if (authorized) state.clearTicket();
                    state.status = Status.LOCAL_INPUT_CHANGED;
                    return;
                }
            }
            Flight flight = new Flight(ticket, entry, candidate, generated || manual != null, deadline(), null);
            if (!vault.whenCurrent(ticket.key, entry, () -> dispatch(state, flight, submission)) && state.ticket == ticket) {
                state.clearTicket();
                state.status = Status.LOCAL_INPUT_CHANGED;
            }
        } catch (IOException | RuntimeException failure) {
            state.flight = null;
            state.clearTicket();
            state.failed = true;
            state.status = Status.VAULT_UNAVAILABLE;
        }
    }

    synchronized boolean controllerCommand(Connection connection, UUID controller, BooleanSupplier controllerCurrent, String command) {
        Session state = session;
        if (state == null || state.connection != connection || state.ticket == null || state.authorization != null
            || state.capturedSubmission != null) return false;
        Ticket ticket = state.ticket;
        if (!controllerAllowed(connection, ticket.profile, controller) || !ticket.key.server().equals(connection.target().server())
            || ticket.prompt.phase() != Phase.GAME || connection.packetLogging() || !valid(state, ticket)
            || !controllerCurrent.getAsBoolean()) return false;
        return capture(state, ticket, controllerCurrent, command);
    }

    synchronized boolean recognizesTerminalCommand(String name) {
        return name.equals("login") || name.equals("register")
            || settings.profiles().values().stream().anyMatch(profile -> profile.terminalAutosave()
                && (name.equals(profile.loginCommand()) || name.equals(profile.registerCommand())));
    }

    synchronized boolean terminalCommand(Connection connection, String command) {
        Session state = session;
        if (connection == null || state == null || state.connection != connection || state.ticket == null
            || state.authorization != null || state.capturedSubmission != null) return false;
        Ticket ticket = state.ticket;
        if (!ticket.profile.terminalAutosave() || !ticket.key.server().equals(connection.target().server())
            || !valid(state, ticket) || connection.packetLogging()) return false;
        return capture(state, ticket, connection::current, command);
    }

    private boolean capture(Session state, Ticket ticket, BooleanSupplier submitterCurrent, String command) {
        Vault.Secret secret = ticket.prompt.parseControllerCommand(command);
        if (secret == null) return false;
        state.capturedSubmission = new CapturedSubmission(secret, submitterCurrent);
        state.connection.schedule(0, () -> submitCaptured(state, ticket));
        return true;
    }

    synchronized boolean showHeldGameDialog(Connection connection, UUID controller, Prompt prompt) {
        Session state = session;
        if (state == null || state.connection != connection || state.ticket == null || state.capturedSubmission != null) return false;
        Ticket ticket = state.ticket;
        return ticket.prompt.equals(prompt) && prompt.route() == Prompt.Route.DIALOG_COMMAND
            && controllerAllowed(connection, ticket.profile, controller) && ticket.key.server().equals(connection.target().server())
            && !connection.packetLogging() && valid(state, ticket);
    }

    private static boolean controllerAllowed(Connection connection, Settings.Profile profile, UUID controller) {
        return controller == null ? profile.trustedLocalAutosave() && connection.offlineTarget() != null
            : controller.equals(profile.autosaveController());
    }

    private synchronized void submitCaptured(Session state, Ticket ticket) {
        if (!valid(state, ticket) || state.capturedSubmission == null) return;
        CapturedSubmission capture = state.capturedSubmission;
        if (!capture.current.getAsBoolean() || state.connection.packetLogging()) {
            state.clearTicket();
            state.status = Status.LOCAL_INPUT_CHANGED;
            return;
        }
        try {
            Vault.Entry entry = vault.get(ticket.key);
            var flight = new Flight(ticket, entry, capture.secret, true, deadline(), capture.current);
            if (!vault.whenCurrent(ticket.key, entry, () -> dispatch(state, flight, ticket.prompt.bind(capture.secret)))
                && state.ticket == ticket) {
                state.clearTicket();
                state.status = Status.LOCAL_INPUT_CHANGED;
            }
        } catch (IOException | RuntimeException failure) {
            state.flight = null;
            state.clearTicket();
            state.failed = true;
            state.status = Status.VAULT_UNAVAILABLE;
        }
    }

    private boolean dispatch(Session state, Flight flight, Prompt.Submission submission) {
        Ticket ticket = flight.ticket;
        if (!valid(state, ticket) || state.connection.packetLogging()
            || (flight.submitterCurrent != null && !flight.submitterCurrent.getAsBoolean())) return false;
        Prompt prompt = ticket.prompt;
        state.attempted.add(prompt.action());
        state.authenticated = null;
        state.reauthDeadline = null;
        state.clearTicket();
        state.flight = flight;
        rememberEcho(state, prompt, flight.candidate);
        if (!state.connection.send(submission)) {
            state.flight = null;
            state.failed = true;
            state.status = Status.OUTCOME_UNKNOWN;
            return false;
        }
        state.lastSentPhase = prompt.phase();
        if (prompt.route() == Prompt.Route.DIALOG_COMMAND) state.dialogOpen = false;
        state.status = Status.AWAITING_RESULT;
        state.connection.schedule(WINDOW_MS, () -> expireFlight(state, ticket));
        return true;
    }

    private static Vault.Secret candidate(Vault.Entry entry, Ticket ticket, Manual manual) {
        Prompt prompt = ticket.prompt;
        if (manual == Manual.DRAFT) return entry.draft();
        if (manual == Manual.PENDING) return prompt.action() == Action.LOGIN ? entry.pending() : null;
        if (entry.draft() != null) return null;
        if (prompt.action() == Action.LOGIN) return entry.active();
        if (entry.pending() != null || entry.active() != null && entry.active().password() != null) return null;
        String email = entry.active() == null ? null : entry.active().email();
        if (prompt.layout().email() && email == null) return null;
        // OpeNLogin 2.0.0-alpha.0 rejects lengths greater than or equal to its default maximum of 15.
        int length = ticket.profile.preset() == Preset.OPENLOGIN_EN && prompt.route() == Prompt.Route.CHAT ? 14 : 24;
        return new Vault.Secret(prompt.layout().password() ? Vault.generatePassword(length) : null, email);
    }

    private boolean valid(Session state, Ticket ticket) {
        return session == state && state.ticket == ticket && state.flight == null && !state.failed
            && canAttempt(state, ticket.prompt) && !expired(ticket.deadline)
            && state.connection.current() && state.connection.ready(ticket.prompt.phase())
            && ticket.key.equals(configuredKey(state.connection));
    }

    private boolean canAttempt(Session state, Prompt prompt) {
        if (state.reauths == 0) return !state.attempted.contains(prompt.action());
        return prompt.action() == Action.LOGIN && prompt.phase() == Phase.GAME
            && state.reauthDeadline != null && !expired(state.reauthDeadline);
    }

    private ProfileKey configuredKey(Connection connection) { return settings.resolve(connection.target(), connection.offlineTarget()); }

    private void success(Session state, Action action) {
        Flight flight = state.flight;
        if (flight == null || flight.ticket.prompt.action() != action || expired(flight.deadline) || !state.connection.current()) return;
        state.flight = null;
        if (flight.submitterCurrent != null && (!flight.submitterCurrent.getAsBoolean() || state.connection.packetLogging())) {
            state.clearTicket();
            state.status = Status.LOCAL_INPUT_CHANGED;
            return;
        }
        if (flight.promote) {
            try {
                Vault.Entry prior = flight.vaultBefore;
                Vault.Entry result = vault.update(flight.ticket.key, current -> {
                    if (!state.connection.current() || expired(flight.deadline) || !flight.ticket.key.equals(configuredKey(state.connection))
                        || (flight.submitterCurrent != null && (!flight.submitterCurrent.getAsBoolean() || state.connection.packetLogging()))
                        || !Objects.equals(prior.active(), current.active()) || !Objects.equals(prior.pending(), current.pending())) return current;
                    var pending = Objects.equals(flight.candidate, current.pending()) ? null : current.pending();
                    return new Vault.Entry(flight.candidate, pending, current.draft());
                });
                if (!Objects.equals(result.active(), flight.candidate)) {
                    state.clearTicket();
                    state.status = Status.OUTCOME_UNKNOWN;
                    return;
                }
            } catch (IOException | RuntimeException failure) {
                state.clearTicket();
                state.status = Status.VAULT_UNAVAILABLE;
                return;
            }
        }
        if (action == Action.LOGIN) {
            state.authenticated = flight.ticket.key;
            if (state.reauths != 0) state.reauthCooldownUntil = now.getAsLong() + TimeUnit.MILLISECONDS.toNanos(REAUTH_COOLDOWN_MS);
        }
        state.status = Status.VERIFIED;
        if (state.ticket != null && state.ticket.prompt.action() == Action.LOGIN) queue(state, state.ticket, false);
    }

    synchronized void external(Connection connection, Phase phase, String actionOrCommand, boolean custom) {
        if (session == null || session.connection != connection || !connection.current()) return;
        Ticket expected = session.ticket;
        if (!matches(expected, phase, actionOrCommand, custom)) {
            expected = session.flight == null ? null : session.flight.ticket;
            if (!matches(expected, phase, actionOrCommand, custom)) {
                if (custom || phase != Phase.GAME || session.reauthDeadline == null || expired(session.reauthDeadline)
                    || !connection.ready(Phase.GAME)) return;
                ProfileKey key = configuredKey(connection);
                if (key == null || !settings.profiles().get(key).loginCommand().equals(actionOrCommand)) return;
                expected = null;
            }
        }
        if (expected != null) session.attempted.add(expected.prompt.action());
        session.clearTicket();
        session.flight = null;
        session.reauthDeadline = null;
        session.failed = true;
        session.status = Status.EXTERNAL_SUBMISSION;
    }

    private static boolean matches(Ticket ticket, Phase phase, String actionOrCommand, boolean custom) {
        return ticket != null && ticket.prompt.phase() == phase && ticket.prompt.command().equals(actionOrCommand)
            && (ticket.prompt.route() == Prompt.Route.DIALOG_CUSTOM) == custom;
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
