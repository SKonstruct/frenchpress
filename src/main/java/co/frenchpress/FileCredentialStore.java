package co.frenchpress;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.prefs.Preferences;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Default store: one owner-only file at {@code $FRENCHPRESS_CRED_FILE}, else {@code
 * $XDG_DATA_HOME/frenchpress/steam.creds}, else {@code ~/.local/share/frenchpress/steam.creds}.
 *
 * <p>Sealed with AES-256-GCM, but the key lives in {@link Preferences} beside the file (same app
 * container on mobile), so this stops a casual copy of one file, not a container or backup export.
 * It does guarantee integrity: a modified or planted file fails the GCM tag and is discarded. Real
 * confidentiality needs a Keychain/Keystore store through the {@link CredentialStore} SPI.
 */
public final class FileCredentialStore implements CredentialStore {

    private static final Logger log = Logger.getLogger(FileCredentialStore.class.getName());

    private static final String PREF_KEY = "frenchpress_aes_key_v2";

    /** Legacy AES-128 key: read once for migration, then removed. */
    private static final String LEGACY_PREF_KEY = "frenchpress_aes_key";

    private static final int IV_BYTES = 12;
    private static final int TAG_BYTES = 16;

    private static final Set<PosixFilePermission> FILE_PERMS =
            Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    private static final Set<PosixFilePermission> DIR_PERMS =
            Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);

    private final Path file;

    public FileCredentialStore() {
        this(defaultPath());
    }

    /** Test seam. */
    FileCredentialStore(Path file) {
        this.file = file;
    }

    @Override
    public String load() {
        try {
            if (!Files.isReadable(file)) return null;
            String blob = Files.readString(file).strip();
            if (blob.isEmpty()) return null;

            String plain = decryptWith(currentKey(), blob);
            if (plain != null) return plain;

            // Migrates the AES-128 format; anything else, plaintext included, failed authentication and is
            // discarded.
            String migrated = readLegacy(blob);
            if (migrated == null) {
                log.warning("[frenchpress] stored credentials failed authentication; discarding");
                clear();
                return null;
            }
            // The old key stays until the re-save worked, or a failed write would strand the old
            // ciphertext without its key.
            if (write(migrated)) {
                prefs().remove(LEGACY_PREF_KEY);
                log.info("[frenchpress] migrated stored credentials to the current key");
            }
            return migrated;
        } catch (Throwable t) {
            log.log(Level.WARNING, "[frenchpress] credential load failed", t);
            return null;
        }
    }

    @Override
    public void save(String data) {
        write(data);
    }

    private boolean write(String data) {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Path dir = file.getParent();
            if (dir != null) createDirectory(dir);

            // Owner-only temp file, then rename: truncating in place would destroy a good token if the
            // write failed.
            Files.deleteIfExists(tmp);
            createOwnerOnly(tmp);
            Files.writeString(tmp, encrypt(data));
            move(tmp, file);
            return true;
        } catch (Throwable t) {
            log.log(Level.WARNING, "[frenchpress] credential save failed", t);
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
            return false;
        }
    }

    @Override
    public void clear() {
        try {
            Files.deleteIfExists(file);
            Files.deleteIfExists(file.resolveSibling(file.getFileName() + ".tmp"));
            // Drop the key too: useless without ciphertext, and the next login makes a fresh one.
            Preferences prefs = prefs();
            prefs.remove(PREF_KEY);
            prefs.remove(LEGACY_PREF_KEY);
            cachedKey = null;
        } catch (Throwable t) {
            log.log(Level.WARNING, "[frenchpress] credential clear failed", t);
        }
    }

    private static volatile SecretKey cachedKey = null;
    private static final SecureRandom secureRandom = new SecureRandom();
    private static final Base64.Decoder BASE64_DECODER = Base64.getDecoder();
    private static final Base64.Encoder BASE64_ENCODER = Base64.getEncoder();
    private static final ThreadLocal<Cipher> cipherCache = ThreadLocal.withInitial(() -> {
        try {
            return Cipher.getInstance("AES/GCM/NoPadding");
        } catch (Exception e) {
            throw new RuntimeException("Failed to initialize Cipher", e);
        }
    });

    private static Preferences prefs() {
        return Preferences.userNodeForPackage(FileCredentialStore.class);
    }

    private static SecretKey currentKey() throws Exception {
        SecretKey key = cachedKey;
        if (key != null) return key;

        synchronized (FileCredentialStore.class) {
            if (cachedKey != null) return cachedKey;

            Preferences prefs = prefs();
            String encoded = prefs.get(PREF_KEY, null);
            if (encoded != null) {
                try {
                    cachedKey = new SecretKeySpec(BASE64_DECODER.decode(encoded), "AES");
                    return cachedKey;
                } catch (IllegalArgumentException e) {
                    // A damaged entry would otherwise fail every load and save from now on.
                    log.log(Level.WARNING, "the credential key is damaged; making a new one", e);
                }
            }
            KeyGenerator keyGen = KeyGenerator.getInstance("AES");
            keyGen.init(256);
            SecretKey generated = keyGen.generateKey();
            prefs.put(PREF_KEY, BASE64_ENCODER.encodeToString(generated.getEncoded()));
            // put() stays in memory until the 30 s prefs timer flushes and Android kills the process
            // outright:
            // an early close kept steam.creds but lost its key.
            try {
                prefs.flush();
            } catch (java.util.prefs.BackingStoreException e) {
                log.log(Level.WARNING, "could not flush the credential key", e);
            }
            cachedKey = generated;
            return generated;
        }
    }

    /** Plaintext if {@code blob} authenticates under an older format, else null. */
    private static String readLegacy(String blob) {
        String encoded = prefs().get(LEGACY_PREF_KEY, null);
        if (encoded != null) {
            byte[] decoded = BASE64_DECODER.decode(encoded);
            String plain = decryptWith(new SecretKeySpec(decoded, "AES"), blob);
            if (plain != null) return plain;
        }
        return null;
    }

    private static String decryptWith(SecretKey key, String blob) {
        try {
            byte[] message = BASE64_DECODER.decode(blob);
            if (message.length < IV_BYTES + TAG_BYTES) return null;
            Cipher cipher = cipherCache.get();
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, message, 0, IV_BYTES));
            return new String(cipher.doFinal(message, IV_BYTES, message.length - IV_BYTES), StandardCharsets.UTF_8);
        } catch (Exception e) {
            // Wrong key, tampered, or not base64: not ours.
            return null;
        }
    }

    private static String encrypt(String data) throws Exception {
        SecretKey key = currentKey();
        Cipher cipher = cipherCache.get();
        byte[] iv = new byte[IV_BYTES];
        secureRandom.nextBytes(iv);
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
        byte[] encrypted = cipher.doFinal(data.getBytes(StandardCharsets.UTF_8));

        ByteBuffer buffer = ByteBuffer.allocate(iv.length + encrypted.length);
        buffer.put(iv);
        buffer.put(encrypted);
        return BASE64_ENCODER.encodeToString(buffer.array());
    }

    private static void createDirectory(Path dir) throws IOException {
        try {
            Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(DIR_PERMS));
        } catch (UnsupportedOperationException e) {
            Files.createDirectories(dir);
            trySetPerms(dir, DIR_PERMS);
        }
    }

    /** Empty and owner-only from creation, never world-readable. */
    private static void createOwnerOnly(Path p) throws IOException {
        try {
            Files.createFile(p, PosixFilePermissions.asFileAttribute(FILE_PERMS));
        } catch (UnsupportedOperationException e) {
            Files.createFile(p);
            trySetPerms(p, FILE_PERMS);
        }
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
            trySetPerms(to, FILE_PERMS);
        }
    }

    private static void trySetPerms(Path p, Set<PosixFilePermission> perms) {
        try {
            Files.setPosixFilePermissions(p, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
            java.io.File f = p.toFile();
            f.setReadable(false, false);
            f.setWritable(false, false);
            f.setExecutable(false, false);
            if (perms.contains(PosixFilePermission.OWNER_READ)) f.setReadable(true, true);
            if (perms.contains(PosixFilePermission.OWNER_WRITE)) f.setWritable(true, true);
            if (perms.contains(PosixFilePermission.OWNER_EXECUTE)) f.setExecutable(true, true);
        }
    }

    private static Path defaultPath() {
        String override = System.getenv("FRENCHPRESS_CRED_FILE");
        if (override != null && !override.isEmpty()) return Path.of(override);

        String xdg = System.getenv("XDG_DATA_HOME");
        Path base = (xdg != null && !xdg.isEmpty())
                ? Path.of(xdg)
                : Path.of(System.getProperty("user.home", "."), ".local", "share");
        return base.resolve("frenchpress").resolve("steam.creds");
    }
}
