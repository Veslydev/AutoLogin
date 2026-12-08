package dev.vesly.autologin;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

final class Rules {
    static final String NLOGIN_LOGIN = "Use the command /login <password>.";
    static final String NLOGIN_REGISTER = "Use the command /register <password> <password>.";
    enum Action { LOGIN, REGISTER }
    enum Phase { CONFIGURATION, GAME }
    enum Preset { NONE, AUTHME_EN, AUTHME_TR, OPENLOGIN_EN, LIBRELOGIN_EN, LIMBOAUTH_EN, NLOGIN_EN }
    enum Signal {
        LOGIN_PROMPT, REGISTER_PROMPT, LOGIN_SUCCESS, REGISTER_SUCCESS, SESSION_RESTORED, LOGOUT_SUCCESS, FAILURE;

        boolean reauthSignal() { return this == LOGOUT_SUCCESS || this == SESSION_RESTORED; }
    }
    enum Layout {
        PASSWORD("password"), PASSWORD_CONFIRM("password", "confirm"), PASSWORD_EMAIL("password", "email"),
        EMAIL_PASSWORD("email", "password"), EMAIL("email"), EMAIL_CONFIRM("email", "confirm");

        final List<String> arguments;
        Layout(String... arguments) { this.arguments = List.of(arguments); }
        boolean password() { return arguments.contains("password"); }
        boolean email() { return arguments.contains("email"); }
    }

    record Trigger(Signal signal, String text) {
        Trigger {
            if (signal == null || text == null || text.length() > 256 || text.length() < 5
                || text.codePoints().anyMatch(Rules::unsafeText)
                || !text.equals(text.strip()) || text.startsWith("<") || text.startsWith("/")
                || text.codePoints().noneMatch(Character::isLetter)) {
                throw new IllegalArgumentException("Invalid literal trigger");
            }
        }
    }

    static boolean unsafeText(int cp) { return Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT; }
    static boolean word(int cp) { return Character.isLetterOrDigit(cp) || cp == '_' || Character.getType(cp) == Character.NON_SPACING_MARK; }

    static boolean containsWords(String text, String literal) {
        for (int i = text.indexOf(literal); i >= 0; i = text.indexOf(literal, i + 1)) {
            int end = i + literal.length();
            if ((i == 0 || !word(text.codePointBefore(i))) && (end == text.length() || !word(text.codePointAt(end)))) return true;
        }
        return false;
    }

    static List<Trigger> preset(Preset preset) {
        return switch (preset) {
            case NONE -> List.of();
            case AUTHME_EN -> List.of(
                new Trigger(Signal.LOGIN_PROMPT, "Please, login with the command: /login <password>"),
                new Trigger(Signal.REGISTER_PROMPT, "Please, register to the server with the command: /register <password> <ConfirmPassword>"),
                new Trigger(Signal.LOGIN_SUCCESS, "Successful login!"),
                new Trigger(Signal.REGISTER_SUCCESS, "Successfully registered!"),
                new Trigger(Signal.SESSION_RESTORED, "Logged-in due Session Reconnection."),
                new Trigger(Signal.LOGOUT_SUCCESS, "Logged out successfully!"),
                new Trigger(Signal.FAILURE, "Wrong password!"),
                new Trigger(Signal.FAILURE, "Passwords didn't match, check them again!"),
                new Trigger(Signal.FAILURE, "The chosen password isn't safe, please choose another one..."),
                new Trigger(Signal.FAILURE, "In-game registration is disabled!"),
                new Trigger(Signal.FAILURE, "You already have registered this username!"));
            case AUTHME_TR -> List.of(
                new Trigger(Signal.LOGIN_PROMPT, "Lutfen giris komutunu kullanin \"/login <sifre>\""),
                new Trigger(Signal.REGISTER_PROMPT, "Lutfen kayit komutunu kullanin \"/register <sifre> <TekrarSifre>\""),
                new Trigger(Signal.LOGIN_SUCCESS, "Giris basarili!"),
                new Trigger(Signal.REGISTER_SUCCESS, "Basariyla kaydoldun!"),
                new Trigger(Signal.SESSION_RESTORED, "Oturuma girisiniz otomatikmen yapilmistir."),
                new Trigger(Signal.LOGOUT_SUCCESS, "Basariyla cikis yaptin!"),
                new Trigger(Signal.FAILURE, "Yanlis sifre!"),
                new Trigger(Signal.FAILURE, "Sifre eslesmiyor, tekrar deneyin!"),
                new Trigger(Signal.FAILURE, "Sifreniz guvenli degil, lutfen farkli birsey secin!"),
                new Trigger(Signal.FAILURE, "Oyun icin kayit olma kapatildi!"),
                new Trigger(Signal.FAILURE, "Senin adinda daha once birisi kaydolmus!"));
            case OPENLOGIN_EN -> List.of(
                new Trigger(Signal.LOGIN_PROMPT, "Use the command /login <password>"),
                new Trigger(Signal.REGISTER_PROMPT, "Use the command /register <password> <password>"),
                new Trigger(Signal.LOGIN_SUCCESS, "You have successfully logged."),
                new Trigger(Signal.REGISTER_SUCCESS, "You have successfully registered."),
                new Trigger(Signal.FAILURE, "Incorrect password. Please, try again."),
                new Trigger(Signal.FAILURE, "You entered the incorrect password."),
                new Trigger(Signal.FAILURE, "Passwords are not the same."),
                new Trigger(Signal.FAILURE, "This nickname has already been registered."),
                new Trigger(Signal.FAILURE, "The password entered was too large."),
                new Trigger(Signal.FAILURE, "The password entered was too small."));
            case LIBRELOGIN_EN -> List.of(
                new Trigger(Signal.LOGIN_PROMPT, "Please login using: /login <password> [2fa_code]"),
                new Trigger(Signal.REGISTER_PROMPT, "Please register using: /register <password> <password>"),
                new Trigger(Signal.LOGIN_SUCCESS, "Logged in!"),
                new Trigger(Signal.REGISTER_SUCCESS, "Registered!"),
                new Trigger(Signal.FAILURE, "Wrong password!"),
                new Trigger(Signal.FAILURE, "Passwords do not match!"));
            case NLOGIN_EN -> List.of(
                new Trigger(Signal.LOGIN_PROMPT, NLOGIN_LOGIN),
                new Trigger(Signal.REGISTER_PROMPT, NLOGIN_REGISTER),
                new Trigger(Signal.LOGIN_SUCCESS, "You have successfully logged."),
                new Trigger(Signal.REGISTER_SUCCESS, "You have successfully registered."),
                new Trigger(Signal.FAILURE, "Incorrect password. Please, try again."),
                new Trigger(Signal.FAILURE, "You entered the incorrect password."),
                new Trigger(Signal.FAILURE, "Passwords are not the same."),
                new Trigger(Signal.FAILURE, "You must confirm your password."));
            case LIMBOAUTH_EN -> List.of(
                new Trigger(Signal.LOGIN_PROMPT, "LimboAuth >> Please, login using /login <password>, you have 3 attempts."),
                new Trigger(Signal.LOGIN_PROMPT, "LimboAuth >> Please, login using /login <password>, you have 2 attempts."),
                new Trigger(Signal.LOGIN_PROMPT, "LimboAuth >> Please, login using /login <password>, you have 1 attempts."),
                new Trigger(Signal.REGISTER_PROMPT, "LimboAuth >> Please, register using /register <password> <repeat password>"),
                new Trigger(Signal.LOGIN_SUCCESS, "LimboAuth >> Successfully logged in!"),
                new Trigger(Signal.REGISTER_SUCCESS, "LimboAuth >> Successfully registered!"),
                new Trigger(Signal.FAILURE, "LimboAuth >> You've entered the wrong password, you have 2 attempts left."),
                new Trigger(Signal.FAILURE, "LimboAuth >> You've entered the wrong password, you have 1 attempts left."),
                new Trigger(Signal.FAILURE, "LimboAuth >> The entered passwords differ from each other!"),
                new Trigger(Signal.FAILURE, "LimboAuth >> Your password is unsafe, use a different one!"));
        };
    }

    static String commandName(String name) {
        if (name == null || !name.matches("[a-z0-9_][a-z0-9_-]{0,31}")) {
            throw new IllegalArgumentException("Invalid command alias");
        }
        return name;
    }

    static <T extends Enum<T>> T option(Class<T> type, String value) {
        return Enum.valueOf(type, value.toUpperCase(Locale.ROOT).replace('-', '_'));
    }

    private static final Pattern PASSWORD = Pattern.compile("[!-~]{1,128}");
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+");

    static boolean validPassword(String value) { return value != null && PASSWORD.matcher(value).matches(); }
    static boolean validEmail(String value) { return value != null && value.length() <= 254 && EMAIL.matcher(value).matches(); }

    private Rules() {}
}
