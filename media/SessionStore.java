package local.astra.media;

import java.util.regex.Pattern;

/**
 * Holds the session in memory only: transport mode, session token and any TLS pin the viewer typed.
 * Never written to disk, preferences or logs. Process death is the intended way to forget it.
 */
final class SessionStore {
    /** The only three endpoints this app can ever reach. CatalogClient maps each to a fixed URL. */
    enum Mode {
        /** http://127.0.0.1:18080 over the ADB reverse tunnel (M2 default). */
        LOOPBACK_HTTP,
        /** https://10.77.42.1:18443 directly on the isolated ProjectorLab network (M3). */
        PROJLAB_TLS,
        /** https://127.0.0.1:18443 pinned TLS through the tunnel, for lab tests of the M3 path. */
        LOOPBACK_TLS
    }

    private static final Pattern FULL_PIN = Pattern.compile("[0-9a-f]{64}");
    private static volatile Mode mode = bakedPin() != null ? Mode.PROJLAB_TLS : Mode.LOOPBACK_HTTP;
    private static volatile String sessionToken;
    /**
     * A pin the viewer typed: the first 48 bits of SHA-256(DER SPKI) as 12 lowercase hex chars,
     * tls_session.py short_pin without dashes. Null means "use the pin baked into this build".
     */
    private static volatile String pinHex;

    private SessionStore() {}

    static void setMode(Mode next) { mode = next == null ? Mode.LOOPBACK_HTTP : next; }

    static Mode getMode() { return mode; }

    static void setToken(String token) { sessionToken = token; }

    static String getToken() { return sessionToken; }

    /**
     * The full SHA-256(DER SPKI) of the laptop key that tools/build.sh compiled into this APK as
     * 64 lowercase hex chars, or null on a generic build that carries no pin.
     */
    static String bakedPin() {
        String pin = BuildPin.PIN_HEX;
        return pin != null && FULL_PIN.matcher(pin).matches() ? pin : null;
    }

    /** A typed 12-character pin, or null to go back to the baked one. */
    static void setPinHex(String pin) { pinHex = pin; }

    /** The typed pin when there is one, else the baked pin, else null. */
    static String getPinHex() {
        String pin = pinHex;
        return pin != null ? pin : bakedPin();
    }

    /**
     * Ends the session. The pin and mode stay so the best-effort revoke that follows can still
     * open its pinned connection, and so re-pairing does not mean retyping 12 hex characters.
     */
    static void clear() { sessionToken = null; }

    /** Forgets the token and any typed pin. The baked pin is part of the build and stays. */
    static void clearAll() {
        sessionToken = null;
        pinHex = null;
    }
}
