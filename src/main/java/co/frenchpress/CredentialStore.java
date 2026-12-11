package co.frenchpress;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Persistence for the Steam refresh token. The blob is an opaque secret, as sensitive as a password
 * at rest. {@link FileCredentialStore} is the default; a host can supply an OS-backed one via the
 * {@code frenchpress.credentialStore} property or {@link java.util.ServiceLoader}.
 */
public interface CredentialStore {

    /** Null if none or unreadable. */
    String load();

    void save(String data);

    void clear();

    /**
     * Order: system property, ServiceLoader, file store. Resolved once and not re-read: this decides
     * who receives the refresh token inside a JVM shared with game code and mods. The property is
     * snapshotted at class load and the ServiceLoader is pinned to our loader, so a META-INF/services
     * entry in a game jar cannot claim it.
     */
    static CredentialStore resolve() {
        return Holder.resolve();
    }

    final class Holder {

        /** Snapshotted at class-load so a later {@code setProperty} cannot redirect us. */
        private static final String OVERRIDE = System.getProperty("frenchpress.credentialStore", "");

        private static volatile CredentialStore instance;

        private Holder() {}

        static CredentialStore resolve() {
            CredentialStore resolved = instance;
            if (resolved != null) return resolved;
            synchronized (Holder.class) {
                if (instance == null) instance = create();
                return instance;
            }
        }

        private static CredentialStore create() {
            if (!OVERRIDE.isEmpty()) {
                try {
                    return (CredentialStore)
                            Class.forName(OVERRIDE).getDeclaredConstructor().newInstance();
                } catch (Throwable t) {
                    Logger.getLogger(CredentialStore.class.getName())
                            .log(
                                    Level.WARNING,
                                    "[frenchpress] credentialStore '"
                                            + OVERRIDE
                                            + "' failed to load; falling back to default",
                                    t);
                }
            }
            try {
                // Own loader: the thread-context one is the game's, so any jar on its classpath could claim
                // the store.
                var it = java.util.ServiceLoader.load(CredentialStore.class, CredentialStore.class.getClassLoader())
                        .iterator();
                if (it.hasNext()) return it.next();
            } catch (Throwable t) {
                Logger.getLogger(CredentialStore.class.getName())
                        .log(Level.SEVERE, "[frenchpress] ServiceLoader for CredentialStore failed", t);
            }
            return new FileCredentialStore();
        }
    }
}
