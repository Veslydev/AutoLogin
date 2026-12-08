package dev.vesly.autologin;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static dev.vesly.autologin.Rules.*;
import static org.junit.jupiter.api.Assertions.*;

class AuthEngineTest {
    private static final UUID ACCOUNT = UUID.fromString("12345678-1234-4321-8234-123456789abc");
    private static final ProfileKey KEY = key(ACCOUNT, "auth.example.invalid:25565");
    private static final Vault.Secret EXISTING = new Vault.Secret("FixtureAlpha457", null);
    private static final Vault.Secret DRAFT = new Vault.Secret("FixtureBeta021", "fixture@example.invalid");
    private static final Map<String, Signal> EN = signals(Preset.AUTHME_EN);

    @TempDir Path temporary;
    private Vault vault;
    private AuthEngine engine;
    private FakeConnection active;
    private long millis;
    private long order;
    private final PriorityQueue<Task> tasks = new PriorityQueue<>(Comparator.comparingLong(Task::time).thenComparingLong(Task::order));

    @BeforeEach void setup() {
        vault = new Vault(new PrivateFiles(temporary.resolve("private")));
        engine = new AuthEngine(vault, () -> TimeUnit.MILLISECONDS.toNanos(millis));
        active = new FakeConnection(KEY);
        engine.replace(settings(true, true, true, Layout.PASSWORD_CONFIRM, EN, Map.of()));
    }

    @Test void exactRawPromptDeduplicatesAndWrongPasswordNeverRetries() throws Exception {
        setActive(EXISTING);
        chat("<somebody> " + value(EN, Signal.LOGIN_PROMPT));
        chat("Please use /login now");
        chat(value(EN, Signal.LOGIN_PROMPT) + " ");
        tick(300);
        assertTrue(active.sent.isEmpty());
        signal(Signal.LOGIN_PROMPT);
        signal(Signal.LOGIN_PROMPT);
        tick(299);
        assertTrue(active.sent.isEmpty());
        tick(1);
        assertEquals(1, active.sent.size());
        assertTrue(active.sent.getFirst().command().equals("login " + EXISTING.password()));
        chat("Wrong password!");
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertEquals(1, active.sent.size());
        assertEquals(AuthEngine.Status.REJECTED, engine.status());
        assertEquals(EXISTING, vault.get(KEY).active());
        active = new FakeConnection(KEY);
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertTrue(active.sent.isEmpty());
        assertEquals(AuthEngine.Status.REJECTED, engine.status());
        setActive(DRAFT);
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertTrue(active.sent.isEmpty(), "A replaced credential must wait for a new prompt window or explicit local submission");
        active = new FakeConnection(KEY);
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertEquals(1, active.sent.size());
        assertTrue(active.sent.getFirst().command().equals("login " + DRAFT.password()));
        engine.disconnectedWithMessage(active, "Wrong password!");
        active = new FakeConnection(KEY);
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertTrue(active.sent.isEmpty());
    }

    @Test void turkishPresetDoesNotDependOnChatSchema() throws Exception {
        setActive(EXISTING);
        var tr = signals(Preset.AUTHME_TR);
        engine.replace(settings(true, true, true, Layout.PASSWORD_CONFIRM, tr, Map.of()));
        signal(Signal.LOGIN_PROMPT); // English fixture does not match this server.
        tick(300);
        assertTrue(active.sent.isEmpty());
        chat(value(tr, Signal.LOGIN_PROMPT));
        tick(300);
        assertEquals(1, active.sent.size());
    }

    @Test void gameDialogClearAfterVerifiedLoginKeepsTheOutcome() throws Exception {
        setActive(EXISTING);
        var form = Dialogs.parse(Phase.GAME, DialogFixtures.wire(DialogFixtures.game("login $(password)", "password")));
        engine.dialog(active, Phase.GAME, form);
        tick(300);
        signal(Signal.LOGIN_SUCCESS);
        engine.clear(active, Phase.GAME);
        assertEquals(Phase.GAME, engine.lastSentPhase());
        assertEquals(AuthEngine.Status.VERIFIED, engine.status());
    }

    @Test void logoutArmsOnlyOneLoginPerCycleWithCooldownAndConnectionLimit() throws Exception {
        verifyLogin();
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertEquals(1, active.sent.size());
        for (int cycle = 1; cycle <= AuthEngine.MAX_REAUTHS; cycle++) {
            signal(Signal.LOGOUT_SUCCESS);
            assertEquals(AuthEngine.Status.LOGGED_OUT, engine.status());
            signal(Signal.REGISTER_PROMPT);
            assertNull(engine.expected());
            signal(Signal.LOGIN_PROMPT);
            signal(Signal.REGISTER_PROMPT);
            signal(Signal.LOGOUT_SUCCESS);
            signal(Signal.LOGIN_PROMPT);
            assertEquals(AuthEngine.Status.EXPECTING, engine.status());
            tick(300);
            assertEquals(1 + cycle, active.sent.size());
            assertTrue(("login " + EXISTING.password()).equals(active.sent.getLast().command()));
            signal(Signal.LOGOUT_SUCCESS);
            signal(Signal.LOGIN_PROMPT);
            assertEquals(AuthEngine.Status.AWAITING_RESULT, engine.status());
            signal(Signal.LOGIN_SUCCESS);
            signal(Signal.LOGOUT_SUCCESS); // Replay after success, still within the cooldown.
            signal(Signal.LOGIN_PROMPT);
            assertEquals(AuthEngine.Status.VERIFIED, engine.status());
            tick(AuthEngine.REAUTH_COOLDOWN_MS);
            assertEquals(1 + cycle, active.sent.size());
        }
        signal(Signal.LOGOUT_SUCCESS);
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertEquals(AuthEngine.Status.LOGGED_OUT, engine.status());
        assertEquals(1 + AuthEngine.MAX_REAUTHS, active.sent.size());
        assertEquals(new Vault.Entry(EXISTING, null, null), vault.get(KEY));
    }

    @Test void logoutRequiresProofAndExactSystemTextAtTheCurrentGameDestination() throws Exception {
        setActive(EXISTING);
        signal(Signal.LOGIN_SUCCESS); // No matching flight.
        signal(Signal.LOGOUT_SUCCESS);
        assertEquals(AuthEngine.Status.IDLE, engine.status());
        verifyLogin();
        var logout = value(EN, Signal.LOGOUT_SUCCESS);
        chat("<player> " + logout);
        chat(logout + " ");
        chat(RawMessages.trigger(new org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundSystemChatPacket(
            net.kyori.adventure.text.Component.text(logout), true)));
        active.phase = Phase.CONFIGURATION;
        signal(Signal.LOGOUT_SUCCESS);
        active.phase = Phase.GAME;
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertEquals(1, active.sent.size());
        assertEquals(AuthEngine.Status.VERIFIED, engine.status());

        FakeConnection old = active;
        ProfileKey alias = KEY.at(ProfileKey.Endpoint.parse("alias.example.invalid:25565"));
        engine.replace(settings(true, true, true, Layout.PASSWORD_CONFIRM, EN, Map.of(alias, KEY)));
        active = new FakeConnection(alias);
        verifyLogin();
        signal(Signal.LOGOUT_SUCCESS);
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertEquals(1, active.sent.size());
        assertEquals(AuthEngine.Status.VERIFIED, engine.status());
        for (ProfileKey unknown : new ProfileKey[]{KEY.at(ProfileKey.Endpoint.parse("auth.example.invalid:25566")),
            key(UUID.randomUUID(), KEY.server().toString())}) {
            active = new FakeConnection(unknown);
            engine.systemMessage(old, logout);
            signal(Signal.SESSION_RESTORED);
            signal(Signal.LOGOUT_SUCCESS);
            signal(Signal.LOGIN_PROMPT);
            tick(300);
            assertTrue(active.sent.isEmpty());
            assertNull(engine.expected());
        }
    }

    @Test void exactRestoredSessionCanReauthWithoutTreatingItAsCredentialSuccess() throws Exception {
        setActive(EXISTING);
        putDraft();
        signal(Signal.SESSION_RESTORED);
        assertEquals(AuthEngine.Status.VERIFIED, engine.status());
        assertNull(engine.lastSentPhase());
        assertEquals(new Vault.Entry(EXISTING, null, DRAFT), vault.get(KEY));
        signal(Signal.LOGIN_PROMPT);
        assertNull(engine.expected());
        vault.update(KEY, entry -> new Vault.Entry(entry.active(), null, null));
        signal(Signal.LOGOUT_SUCCESS);
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertEquals(1, active.sent.size());
        chat("Wrong password!");
        signal(Signal.SESSION_RESTORED);
        signal(Signal.LOGOUT_SUCCESS);
        signal(Signal.LOGIN_PROMPT);
        tick(AuthEngine.REAUTH_COOLDOWN_MS);
        assertEquals(AuthEngine.Status.REJECTED, engine.status());
        assertEquals(1, active.sent.size());
        active = new FakeConnection(KEY);
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertTrue(active.sent.isEmpty(), "A rejected reauth credential stays suppressed across reconnect");
    }

    @Test void oldTimersCannotCancelReauthAndCompetingManualLoginStopsTheCycle() throws Exception {
        verifyLogin();
        tick(1_000);
        signal(Signal.LOGOUT_SUCCESS);
        signal(Signal.LOGIN_PROMPT);
        tick(AuthEngine.WINDOW_MS - 1_000); // Initial flight timer fires during the new flight.
        assertEquals(AuthEngine.Status.AWAITING_RESULT, engine.status());
        signal(Signal.LOGIN_SUCCESS);
        tick(AuthEngine.REAUTH_COOLDOWN_MS);
        signal(Signal.LOGOUT_SUCCESS);
        signal(Signal.LOGIN_PROMPT);
        engine.external(active, Phase.GAME, "login", false);
        signal(Signal.LOGIN_SUCCESS);
        signal(Signal.LOGOUT_SUCCESS);
        signal(Signal.LOGIN_PROMPT);
        tick(AuthEngine.WINDOW_MS);
        assertEquals(AuthEngine.Status.EXTERNAL_SUBMISSION, engine.status());
        assertEquals(2, active.sent.size());
    }

    @Test void competingManualLoginBeforeTheNewPromptConsumesTheRearm() throws Exception {
        verifyLogin();
        signal(Signal.LOGOUT_SUCCESS);
        engine.external(active, Phase.GAME, "login", false);
        signal(Signal.LOGIN_SUCCESS);
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertEquals(AuthEngine.Status.EXTERNAL_SUBMISSION, engine.status());
        assertEquals(1, active.sent.size());
    }

    @Test void reauthWindowExpiresAndCannotSurviveLeavingGameOrReloading() throws Exception {
        for (String invalidation : java.util.List.of("expiry", "phase", "reload", "disconnect")) {
            active = new FakeConnection(KEY);
            verifyLogin();
            signal(Signal.LOGOUT_SUCCESS);
            signal(Signal.LOGIN_PROMPT);
            // Prevent dispatch without consuming the ticket, so the timer can outlive the window.
            if (invalidation.equals("expiry")) {
                active.phase = Phase.CONFIGURATION;
                tick(AuthEngine.WINDOW_MS);
                active.phase = Phase.GAME;
            } else if (invalidation.equals("phase")) {
                engine.advance(active, Phase.CONFIGURATION);
                engine.advance(active, Phase.GAME);
            } else if (invalidation.equals("reload")) {
                engine.replace(engine.settings());
            } else {
                var previous = active;
                active = new FakeConnection(KEY);
                engine.disconnect();
                tick(300);
                assertEquals(1, previous.sent.size());
                continue;
            }
            signal(Signal.LOGIN_PROMPT);
            tick(300);
            assertEquals(1, active.sent.size(), invalidation);
        }
    }

    @Test void customExactLogoutTriggerRearmsButPresetLiteralDoesNot() throws Exception {
        var custom = new java.util.HashMap<>(EN);
        custom.remove(value(EN, Signal.LOGOUT_SUCCESS));
        custom.put("Local backend ended the login session.", Signal.LOGOUT_SUCCESS);
        engine.replace(settings(true, true, true, Layout.PASSWORD_CONFIRM, custom, Map.of()));
        verifyLogin();
        signal(Signal.LOGOUT_SUCCESS);
        chat("[Auth] Local backend ended the login session.");
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertEquals(1, active.sent.size());
        chat("Local backend ended the login session.");
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertEquals(2, active.sent.size());
    }

    private void verifyLogin() throws Exception {
        setActive(EXISTING);
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertEquals(1, active.sent.size());
        signal(Signal.LOGIN_SUCCESS);
        assertEquals(AuthEngine.Status.VERIFIED, engine.status());
    }

    @Test void unknownAccountPortAndSubdomainCannotSendOrMakePendingCredentials() throws Exception {
        for (ProfileKey unknown : new ProfileKey[]{key(UUID.randomUUID(), KEY.server().toString()),
            key(ACCOUNT, "auth.example.invalid:25566"), key(ACCOUNT, "other.auth.example.invalid:25565"),
            key(ACCOUNT, "127.0.0.1:25565")}) {
            active = new FakeConnection(unknown);
            signal(Signal.LOGIN_PROMPT);
            signal(Signal.REGISTER_PROMPT);
            tick(300);
            assertTrue(active.sent.isEmpty());
            assertEquals(Vault.Entry.EMPTY, vault.get(unknown));
        }
        assertEquals(Vault.Entry.EMPTY, vault.get(KEY));
    }

    @Test void explicitAliasIsAccountAndPortScoped() throws Exception {
        setActive(EXISTING);
        ProfileKey alias = key(ACCOUNT, "alias.example.invalid:29999");
        engine.replace(settings(true, true, true, Layout.PASSWORD_CONFIRM, EN, Map.of(alias, KEY)));
        active = new FakeConnection(alias);
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertEquals(1, active.sent.size());
        assertEquals(Vault.Entry.EMPTY, vault.get(alias));
        active = new FakeConnection(key(UUID.randomUUID(), alias.server().toString()));
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertTrue(active.sent.isEmpty());
    }

    @Test void reloadDisablePhaseChangeAndNewConnectionInvalidateDelayedWork() throws Exception {
        setActive(EXISTING);
        signal(Signal.LOGIN_PROMPT);
        engine.replace(Settings.OFF);
        tick(300);
        assertTrue(active.sent.isEmpty());
        var config = settings(true, true, true, Layout.PASSWORD_CONFIRM, EN, Map.of());
        engine.replace(config);
        signal(Signal.LOGIN_PROMPT);
        engine.replace(config);
        tick(300);
        assertTrue(active.sent.isEmpty());
        signal(Signal.LOGIN_PROMPT);
        active.phase = Phase.CONFIGURATION;
        engine.advance(active, active.phase);
        tick(300);
        assertTrue(active.sent.isEmpty());
        active.phase = Phase.GAME;
        signal(Signal.LOGIN_PROMPT);
        FakeConnection old = active;
        active = new FakeConnection(KEY);
        engine.disconnect();
        tick(300);
        assertTrue(old.sent.isEmpty());
        assertTrue(active.sent.isEmpty());
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertEquals(1, active.sent.size());
    }

    @Test void doesNotActOnClearedUnknownOrReplacingIneligibleDialog() throws Exception {
        setActive(EXISTING);
        engine.replace(settings(true, false, false, Layout.PASSWORD_CONFIRM, EN, Map.of()));
        active.phase = Phase.CONFIGURATION;
        var login = Dialogs.parse(active.phase, DialogFixtures.wire(DialogFixtures.config(Dialogs.LOGIN_ID, "password")));
        engine.dialog(active, active.phase, login);
        engine.clear(active, active.phase);
        tick(300);
        engine.dialog(active, active.phase, login);
        engine.dialog(active, active.phase, null);
        tick(300);
        engine.dialog(active, active.phase, login);
        var other = Dialogs.parse(active.phase, DialogFixtures.wire(DialogFixtures.config(Dialogs.REGISTER_ID, "password")));
        engine.dialog(active, active.phase, other);
        tick(300);
        assertTrue(active.sent.isEmpty());
    }

    @Test void registersThenLogsInOnlyOnExplicitPromptAndVerifiedRegistration() throws Exception {
        signal(Signal.REGISTER_PROMPT);
        tick(300);
        assertEquals(1, active.sent.size());
        Vault.Entry stage = vault.get(KEY);
        assertNotNull(stage.pending());
        assertNull(stage.active());
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertEquals(1, active.sent.size());
        signal(Signal.LOGIN_SUCCESS);
        assertNull(vault.get(KEY).active());
        signal(Signal.REGISTER_SUCCESS);
        assertEquals(stage.pending(), vault.get(KEY).active());
        assertNull(vault.get(KEY).pending());
        tick(300);
        assertEquals(2, active.sent.size());
        assertTrue(("login " + stage.pending().password()).equals(active.sent.getLast().command()));
        signal(Signal.LOGIN_SUCCESS);
        assertEquals(AuthEngine.Status.VERIFIED, engine.status());
    }

    @Test void missingMandatoryEmailDoesNotGenerateOrSendPassword() throws Exception {
        active.phase = Phase.CONFIGURATION;
        var form = Dialogs.parse(active.phase, DialogFixtures.wire(DialogFixtures.config(Dialogs.REGISTER_ID, "email", "password")));
        engine.dialog(active, active.phase, form);
        tick(300);
        assertEquals(AuthEngine.Status.LOCAL_INPUT_NEEDED, engine.status());
        assertEquals(Vault.Entry.EMPTY, vault.get(KEY));
        assertTrue(active.sent.isEmpty());
        setActive(new Vault.Secret(null, "fixture@example.invalid"));
        active = new FakeConnection(KEY);
        active.phase = Phase.CONFIGURATION;
        engine.dialog(active, active.phase, form);
        tick(300);
        assertEquals(1, active.sent.size());
        assertTrue(active.sent.getFirst().inputs().get("email").equals("fixture@example.invalid"));
    }

    @Test void configCompletionAndAmbiguousOutcomeNeverPromotePending() throws Exception {
        active.phase = Phase.CONFIGURATION;
        var prompt = Dialogs.parse(active.phase, DialogFixtures.wire(DialogFixtures.config(Dialogs.REGISTER_ID, "password")));
        engine.dialog(active, active.phase, prompt);
        tick(300);
        var pending = vault.get(KEY).pending();
        assertNotNull(pending);
        active.phase = Phase.GAME;
        engine.advance(active, active.phase);
        signal(Signal.LOGIN_PROMPT);
        assertNull(vault.get(KEY).active());
        tick(AuthEngine.WINDOW_MS);
        signal(Signal.REGISTER_SUCCESS);
        assertEquals(pending, vault.get(KEY).pending());
        assertNull(vault.get(KEY).active());
        active = new FakeConnection(KEY);
        signal(Signal.REGISTER_PROMPT);
        tick(300);
        assertTrue(active.sent.isEmpty());
        signal(Signal.LOGIN_PROMPT);
        assertTrue(engine.manual(AuthEngine.Manual.PENDING, KEY, Action.LOGIN));
        tick(0);
        assertEquals(1, active.sent.size());
        assertNull(vault.get(KEY).active());
        signal(Signal.LOGIN_SUCCESS);
        assertEquals(pending, vault.get(KEY).active());
        assertNull(vault.get(KEY).pending());
    }

    @Test void savesOnlyLocallyAuthorizedDraftAndNeverOverwritesAfterFailureOrDisconnect() throws Exception {
        setActive(EXISTING);
        putDraft();
        signal(Signal.LOGIN_PROMPT);
        tick(300);
        assertTrue(active.sent.isEmpty());
        engine.external(active, Phase.GAME, "login", false);
        assertFalse(engine.manual(AuthEngine.Manual.DRAFT, KEY, Action.LOGIN));
        signal(Signal.LOGIN_SUCCESS);
        assertEquals(EXISTING, vault.get(KEY).active());
        assertEquals(DRAFT, vault.get(KEY).draft());
        active = new FakeConnection(KEY);
        signal(Signal.LOGIN_PROMPT);
        assertTrue(engine.manual(AuthEngine.Manual.DRAFT, KEY, Action.LOGIN));
        tick(0);
        assertNull(vault.get(KEY).draft());
        assertEquals(EXISTING, vault.get(KEY).active());
        chat("Wrong password!");
        signal(Signal.LOGIN_SUCCESS);
        assertEquals(EXISTING, vault.get(KEY).active());
        putDraft();
        active = new FakeConnection(KEY);
        signal(Signal.LOGIN_PROMPT);
        assertTrue(engine.manual(AuthEngine.Manual.DRAFT, KEY, Action.LOGIN));
        tick(0);
        active = new FakeConnection(KEY);
        engine.disconnect();
        signal(Signal.LOGIN_SUCCESS);
        assertEquals(EXISTING, vault.get(KEY).active());
    }

    @Test void verifiesDraftAndRespectsConcurrentLocalEdits() throws Exception {
        setActive(EXISTING);
        putDraft();
        signal(Signal.LOGIN_PROMPT);
        assertTrue(engine.manual(AuthEngine.Manual.DRAFT, KEY, Action.LOGIN));
        tick(0);
        assertTrue(engine.echo(active, "echo " + DRAFT.password()));
        assertFalse(active.sent.getFirst().toString().contains(DRAFT.password()));
        var edit = new Vault.Secret("FixtureNewEdit29", null);
        setActive(edit);
        signal(Signal.LOGIN_SUCCESS);
        assertEquals(edit, vault.get(KEY).active());
        active = new FakeConnection(KEY);
        putDraft();
        signal(Signal.LOGIN_PROMPT);
        assertTrue(engine.manual(AuthEngine.Manual.DRAFT, KEY, Action.LOGIN));
        tick(0);
        signal(Signal.LOGIN_SUCCESS);
        assertEquals(DRAFT, vault.get(KEY).active());
    }

    @Test void packetLoggingBlocksDispatchAndRegistrationPersistence() throws Exception {
        active.packetLogging = true;
        signal(Signal.REGISTER_PROMPT);
        tick(300);
        assertEquals(AuthEngine.Status.PACKET_LOGGING, engine.status());
        assertEquals(Vault.Entry.EMPTY, vault.get(KEY));
        assertTrue(active.sent.isEmpty());
    }

    @Test void authorizationBindsTheDraftRevisionActionProfileAndCurrentPrompt() throws Exception {
        putDraft();
        signal(Signal.LOGIN_PROMPT);
        assertFalse(engine.manual(AuthEngine.Manual.DRAFT, KEY, Action.REGISTER));
        assertFalse(engine.manual(AuthEngine.Manual.DRAFT, key(UUID.randomUUID(), KEY.server().toString()), Action.LOGIN));
        assertFalse(engine.manual(AuthEngine.Manual.DRAFT, KEY.at(ProfileKey.Endpoint.parse("auth.example.invalid:25566")), Action.LOGIN));
        assertTrue(engine.manual(AuthEngine.Manual.DRAFT, KEY, Action.LOGIN));
        assertFalse(engine.manual(AuthEngine.Manual.DRAFT, KEY, Action.LOGIN));
        vault.update(KEY, e -> new Vault.Entry(null, null, EXISTING));
        tick(0);
        assertEquals(AuthEngine.Status.LOCAL_INPUT_CHANGED, engine.status());
        assertTrue(active.sent.isEmpty());
        assertEquals(EXISTING, vault.get(KEY).draft());
        signal(Signal.LOGIN_PROMPT);
        assertTrue(engine.manual(AuthEngine.Manual.DRAFT, KEY, Action.LOGIN));
        FakeConnection old = active;
        active = new FakeConnection(KEY);
        signal(Signal.LOGIN_PROMPT);
        tick(0);
        assertTrue(old.sent.isEmpty());
        assertTrue(active.sent.isEmpty());
        tick(AuthEngine.WINDOW_MS);
        assertFalse(engine.manual(AuthEngine.Manual.DRAFT, KEY, Action.LOGIN));
        assertEquals(EXISTING, vault.get(KEY).draft());
        assertNull(vault.get(KEY).active());
    }

    @Test void competingRegistrationInvalidatesFlightEvenAfterServerOffersLogin() throws Exception {
        signal(Signal.REGISTER_PROMPT);
        tick(300);
        assertNotNull(vault.get(KEY).pending());
        signal(Signal.LOGIN_PROMPT);
        engine.external(active, Phase.GAME, "register", false);
        signal(Signal.REGISTER_SUCCESS);
        assertEquals(AuthEngine.Status.EXTERNAL_SUBMISSION, engine.status());
        assertNull(vault.get(KEY).active());
        assertNotNull(vault.get(KEY).pending());
    }

    @Test void turningOnPacketLoggingCancelsAuthorizationWithoutConsumingDraft() throws Exception {
        putDraft();
        signal(Signal.LOGIN_PROMPT);
        assertTrue(engine.manual(AuthEngine.Manual.DRAFT, KEY, Action.LOGIN));
        active.packetLogging = true;
        tick(0);
        assertEquals(AuthEngine.Status.PACKET_LOGGING, engine.status());
        assertEquals(DRAFT, vault.get(KEY).draft());
        assertTrue(active.sent.isEmpty());
    }

    @Test void persistentlyAuthorizedControllerSavesManualAliasOnlyAfterSuccess() throws Exception {
        UUID controller = UUID.randomUUID();
        active.controller = controller;
        controllerSettings(controller, Map.of());
        chat("Сервер просит ПОДТВЕРДИТЬ РЕГИСТРАЦИЮ /reg");
        tick(300);
        assertTrue(active.sent.isEmpty(), "An attached authorized controller gets the expected prompt");
        String command = "reg " + DRAFT.password() + " " + DRAFT.password();
        assertFalse(engine.controllerCommand(active, UUID.randomUUID(), () -> true, command));
        assertFalse(engine.controllerCommand(active, controller, () -> false, command));
        assertFalse(engine.controllerCommand(active, controller, () -> true, "register " + DRAFT.password()));
        assertFalse(engine.controllerCommand(active, controller, () -> true, "reg " + DRAFT.password() + " WrongConfirmation"));
        assertTrue(engine.controllerCommand(active, controller, () -> true, command));
        assertEquals(Vault.Entry.EMPTY, vault.get(KEY));
        tick(0);
        assertEquals(1, active.sent.size());
        assertTrue(command.equals(active.sent.getFirst().command()));
        assertEquals(Vault.Entry.EMPTY, vault.get(KEY));
        signal(Signal.REGISTER_SUCCESS);
        assertTrue(DRAFT.password().equals(vault.get(KEY).active().password()));

        active = new FakeConnection(KEY);
        chat("Lütfen parolanızı girin: /l");
        tick(300);
        assertEquals(1, active.sent.size());
        assertTrue(("l " + DRAFT.password()).equals(active.sent.getFirst().command()));
    }

    @Test void controllerCandidateNeverSurvivesFailureLossOfControlOrLogging() throws Exception {
        UUID controller = UUID.randomUUID();
        controllerSettings(controller, Map.of());
        setActive(EXISTING);
        String command = "l " + DRAFT.password();
        active.controller = controller;
        chat("Lütfen parolanızı girin: /l");
        active.packetLogging = true;
        assertFalse(engine.controllerCommand(active, controller, () -> true, command));
        active.packetLogging = false;
        assertTrue(engine.controllerCommand(active, controller, () -> true, command));
        tick(0);
        chat("Wrong password!");
        signal(Signal.LOGIN_SUCCESS);
        assertEquals(EXISTING, vault.get(KEY).active());
        active = new FakeConnection(KEY);
        active.controller = controller;
        var stillController = new java.util.concurrent.atomic.AtomicBoolean(true);
        chat("Lütfen parolanızı girin: /l");
        assertTrue(engine.controllerCommand(active, controller, stillController::get, command));
        tick(0);
        stillController.set(false);
        signal(Signal.LOGIN_SUCCESS);
        assertEquals(EXISTING, vault.get(KEY).active());
        active = new FakeConnection(KEY);
        active.controller = controller;
        chat("Lütfen parolanızı girin: /l");
        assertTrue(engine.controllerCommand(active, controller, () -> true, command));
        tick(AuthEngine.WINDOW_MS + 1);
        signal(Signal.LOGIN_SUCCESS);
        assertEquals(EXISTING, vault.get(KEY).active());
        active = new FakeConnection(KEY);
        active.controller = controller;
        chat("Lütfen parolanızı girin: /l");
        assertTrue(engine.controllerCommand(active, controller, () -> true, command));
        FakeConnection previous = active;
        active = new FakeConnection(KEY.at(ProfileKey.Endpoint.parse("auth.example.invalid:25567")));
        engine.disconnect();
        tick(0);
        assertTrue(previous.sent.isEmpty());
        signal(Signal.LOGIN_SUCCESS);
        assertEquals(EXISTING, vault.get(KEY).active());
    }

    @Test void partialPromptsUseWholeWordsAndNeverSaveToAnAliasOrUnknownEndpoint() throws Exception {
        UUID controller = UUID.randomUUID();
        ProfileKey alias = KEY.at(ProfileKey.Endpoint.parse("alias.example.invalid:25565"));
        controllerSettings(controller, Map.of(alias, KEY));
        active = new FakeConnection(alias);
        active.controller = controller;
        chat("Вам необходимо подтвердить регистрацию сейчас");
        assertFalse(engine.controllerCommand(active, controller, () -> true, "reg FixturePass012 FixturePass012"));
        active = new FakeConnection(KEY.at(ProfileKey.Endpoint.parse("unknown.example.invalid:25565")));
        active.controller = controller;
        chat("Вам необходимо подтвердить регистрацию сейчас");
        assertFalse(engine.controllerCommand(active, controller, () -> true, "reg FixturePass012 FixturePass012"));
        active = new FakeConnection(KEY);
        active.controller = controller;
        chat("<player> Lütfen parolanızı girin");
        assertEquals(AuthEngine.Status.IDLE, engine.status());
        chat("парольпароль parolanızı girinXYZ");
        assertEquals(AuthEngine.Status.IDLE, engine.status());
        chat("подтвердить регистрацию; parolanızı girin");
        assertEquals(AuthEngine.Status.IDLE, engine.status(), "Conflicting partial rules are ignored");
        chat("[Auth] Lütfen parolanızı girin");
        assertNotNull(engine.expected());
        assertEquals(Action.LOGIN, engine.expected().action());
    }

    private void controllerSettings(UUID controller, Map<ProfileKey, ProfileKey> aliases) {
        var profile = new Settings.Profile(true, false, false, true, 300, Preset.NONE, "l", "reg", Layout.PASSWORD_CONFIRM,
            java.util.List.of(), EN, controller, java.util.List.of(new Trigger(Signal.REGISTER_PROMPT, "подтвердить регистрацию"),
                new Trigger(Signal.LOGIN_PROMPT, "parolanızı girin")));
        engine.replace(new Settings(true, Map.of(KEY, profile), aliases));
    }

    @Test void sourcePresetsUseOnlyLiteralSystemPromptsAndTheDocumentedDefaultCommands() throws Exception {
        var loginText = Map.of(Preset.OPENLOGIN_EN, "Use the command /login <password>",
            Preset.NLOGIN_EN, "Use the command /login <password>.",
            Preset.LIBRELOGIN_EN, "Please login using: /login <password> [2fa_code]",
            Preset.LIMBOAUTH_EN, "LimboAuth >> Please, login using /login <password>, you have 3 attempts.");
        setActive(EXISTING);
        for (var fixture : loginText.entrySet()) {
            active = new FakeConnection(KEY);
            var preset = fixture.getKey();
            var triggers = signals(preset);
            var profile = new Settings.Profile(true, true, false, false, 300, preset, "login", "register",
                Layout.PASSWORD_CONFIRM, java.util.List.of(), triggers);
            engine.replace(new Settings(true, Map.of(KEY, profile), Map.of()));
            var message = net.kyori.adventure.text.Component.text(fixture.getValue());
            chat(RawMessages.trigger(new org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundSystemChatPacket(message, true)));
            chat("<player> " + fixture.getValue());
            tick(300);
            assertTrue(active.sent.isEmpty());
            chat(RawMessages.trigger(new org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundSystemChatPacket(message, false)));
            tick(300);
            assertEquals(1, active.sent.size());
            assertTrue(("login " + EXISTING.password()).equals(active.sent.getFirst().command()));
        }
        active = new FakeConnection(KEY);
        var preset = Preset.OPENLOGIN_EN;
        var custom = new java.util.HashMap<>(signals(preset));
        custom.put("Use the locally configured login command", Signal.LOGIN_PROMPT);
        var profile = new Settings.Profile(true, false, false, false, 300, preset, "fixture_login", "register",
            Layout.PASSWORD_CONFIRM, java.util.List.of(), custom);
        engine.replace(new Settings(true, Map.of(KEY, profile), Map.of()));
        chat(loginText.get(preset));
        tick(300);
        assertTrue(active.sent.isEmpty());
        chat("Use the locally configured login command");
        tick(300);
        assertEquals(1, active.sent.size());
        assertTrue(("fixture_login " + EXISTING.password()).equals(active.sent.getFirst().command()));
    }

    private record Task(long time, long order, Runnable run) {}

    private final class FakeConnection implements AuthEngine.Connection {
        final ProfileKey key;
        final ArrayList<Prompt.Submission> sent = new ArrayList<>();
        Phase phase = Phase.GAME;
        boolean packetLogging;
        UUID controller;

        FakeConnection(ProfileKey key) { this.key = key; }
        @Override public ProfileKey target() { return key; }
        @Override public boolean current() { return active == this; }
        @Override public boolean ready(Phase requested) { return requested == phase; }
        @Override public boolean packetLogging() { return packetLogging; }
        @Override public boolean hasController(UUID uuid) { return uuid.equals(controller); }
        @Override public void schedule(int delayMs, Runnable task) { tasks.add(new Task(millis + delayMs, order++, task)); }
        @Override public boolean send(Prompt.Submission submission) { sent.add(submission); return true; }
    }

    private void tick(int elapsed) {
        long until = millis + elapsed;
        while (!tasks.isEmpty() && tasks.peek().time <= until) {
            var task = tasks.remove();
            millis = task.time;
            task.run.run();
        }
        millis = until;
    }

    private void setActive(Vault.Secret input) throws Exception {
        vault.update(KEY, entry -> new Vault.Entry(input, entry.pending(), entry.draft()));
    }

    private void putDraft() throws Exception {
        vault.update(KEY, entry -> new Vault.Entry(entry.active(), entry.pending(), DRAFT));
    }

    private void chat(String text) { engine.systemMessage(active, text); }
    private void signal(Signal signal) { chat(value(EN, signal)); }

    private static ProfileKey key(UUID uuid, String endpoint) { return new ProfileKey(uuid, ProfileKey.Endpoint.parse(endpoint)); }

    private static String value(Map<String, Signal> signals, Signal signal) {
        return signals.entrySet().stream().filter(e -> e.getValue() == signal).findFirst().orElseThrow().getKey();
    }

    private static Map<String, Signal> signals(Preset preset) {
        return Rules.preset(preset).stream().collect(Collectors.toMap(Trigger::text, Trigger::signal));
    }

    private static Settings settings(boolean login, boolean register, boolean autosave, Layout layout, Map<String, Signal> triggers,
                                     Map<ProfileKey, ProfileKey> aliases) {
        var profile = new Settings.Profile(login, register, autosave, true, 300, Preset.NONE, "login", "register", layout,
            aliases.keySet().stream().map(ProfileKey::server).toList(), triggers);
        return new Settings(true, Map.of(KEY, profile), aliases);
    }
}
