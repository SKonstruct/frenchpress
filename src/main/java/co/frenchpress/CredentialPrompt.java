package co.frenchpress;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * SPI for the Steam sign-in UI (QR code, optional username and password). A host supplies one via
 * {@link #register} before {@link com.threerings.froth.SteamAPI#init()}, the {@code
 * frenchpress.credentialPrompt} property, or {@link java.util.ServiceLoader}; {@link
 * SwingCredentialPrompt} is the desktop fallback.
 */
public interface CredentialPrompt {

    /**
     * Must not block. Called again with a new URL when Steam rotates the challenge: update in place.
     * {@code qrModules}: one row per line, '1' dark, '0' light, no quiet zone (draw your own margin).
     */
    void showSignIn(String challengeUrl, String qrModules);

    /** Must not block. */
    void hideSignIn();

    /** True once the user gave up; the launch continues with a web account. */
    boolean isSignInCancelled();

    // Optional username and password sign-in; hosts that skip it keep the defaults and QR only.
    // Polled, non-blocking.

    /** False again once the user goes back to the QR code; not a cancel. */
    default boolean isPasswordSignInRequested() {
        return false;
    }

    /**
     * {@code failure}: "password" for wrong credentials, anything else for another failure, null on
     * first show.
     */
    default void showCredentialsForm(String failure) {}

    /** {@code {username, password}} once after submit, else null. */
    default String[] takeCredentials() {
        return null;
    }

    /**
     * {@code emailCode}: emailed (to {@code emailHint}, masked) rather than from the Steam app;
     * {@code wrong}: previous code refused.
     */
    default void showGuardCodeForm(boolean emailCode, String emailHint, boolean wrong) {}

    /** The code once after submit, else null. */
    default String takeGuardCode() {
        return null;
    }

    /**
     * Overrides auto-detection; call before any login. Preferred for Android hosts, and the one route
     * game code cannot use later: once the prompt is resolved further calls are refused, so nothing
     * can substitute the dialog.
     */
    static void register(CredentialPrompt p) {
        Holder.register(p);
    }

    /**
     * Order: {@link #register}, the system property, ServiceLoader, Swing, else null (no UI, no Steam
     * login). Resolved once per JVM, for the reasons in {@link CredentialStore#resolve}.
     */
    static CredentialPrompt resolve() {
        return Holder.resolve();
    }

    final class Holder {

        /** Snapshotted at class-load so a later {@code setProperty} cannot redirect us. */
        private static final String OVERRIDE = System.getProperty("frenchpress.credentialPrompt", "");

        private static volatile CredentialPrompt registered;
        private static volatile CredentialPrompt resolved;
        private static volatile boolean locked;

        private Holder() {}

        static synchronized void register(CredentialPrompt p) {
            if (locked) {
                Logger.getLogger(CredentialPrompt.class.getName())
                        .warning("[frenchpress] credential prompt already in use; ignoring late register()");
                return;
            }
            registered = p;
        }

        static CredentialPrompt resolve() {
            CredentialPrompt r = resolved;
            if (r != null) return r;
            synchronized (Holder.class) {
                if (resolved == null) {
                    CredentialPrompt created = create();
                    // No prompt yet (headless, no host): a host registering later must still be honoured.
                    if (created == null) return null;
                    locked = true;
                    resolved = created;
                }
                return resolved;
            }
        }

        private static CredentialPrompt create() {
            if (registered != null) return registered;

            if (!OVERRIDE.isEmpty()) {
                try {
                    return (CredentialPrompt)
                            Class.forName(OVERRIDE).getDeclaredConstructor().newInstance();
                } catch (Throwable t) {
                    Logger.getLogger(CredentialPrompt.class.getName())
                            .log(
                                    Level.WARNING,
                                    "[frenchpress] credentialPrompt '" + OVERRIDE + "' failed to load; falling back",
                                    t);
                }
            }

            try {
                // Own loader, not the thread-context one (see CredentialStore).
                var it = java.util.ServiceLoader.load(CredentialPrompt.class, CredentialPrompt.class.getClassLoader())
                        .iterator();
                if (it.hasNext()) return it.next();
            } catch (Throwable t) {
                Logger.getLogger(CredentialPrompt.class.getName())
                        .log(Level.SEVERE, "[frenchpress] ServiceLoader for CredentialPrompt failed", t);
            }

            return SwingCredentialPrompt.createIfSupported();
        }
    }
}
