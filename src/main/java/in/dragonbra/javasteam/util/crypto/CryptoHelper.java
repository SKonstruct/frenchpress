package in.dragonbra.javasteam.util.crypto;

import in.dragonbra.javasteam.util.Passable;
import in.dragonbra.javasteam.util.log.LogManager;
import in.dragonbra.javasteam.util.log.Logger;
import java.io.ByteArrayOutputStream;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.Key;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.NoSuchProviderException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.zip.CRC32;
import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.Mac;
import javax.crypto.NoSuchPaddingException;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * frenchpress shadow of JavaSteam's {@code CryptoHelper}.
 *
 * <p>Functionally identical to upstream 1.8.0, but uses only the stock JDK security providers — no
 * BouncyCastle. Two BC-flavored transformation strings are replaced with their JDK spellings,
 * verified to produce byte-identical results for AES:
 *
 * <ul>
 *   <li>{@code AES/CBC/PKCS7Padding} (BC) -&gt; {@code AES/CBC/PKCS5Padding} (JDK). For AES's
 *       16-byte block these padding schemes are identical bytes.
 *   <li>All {@code getInstance(algo, SEC_PROV)} calls drop the provider argument and use the
 *       default JDK provider search.
 * </ul>
 *
 * <p>{@link #SEC_PROV} is retained only so other upstream classes that read it ({@code DepotChunk},
 * {@code DepotManifest}) still link. frenchpress never exercises those depot paths, and none of the
 * methods here use it.
 */
public class CryptoHelper {
    private static final Logger logger = LogManager.getLogger(CryptoHelper.class);

    /**
     * Provider name used by JavaSteam's SteamAuthentication for {@code
     * Cipher.getInstance("RSA/None/PKCS1Padding", SEC_PROV)}. The stock JDK has no provider that
     * answers to the BC-spelled "None" mode, so we route it to the frenchpress shim provider ({@code
     * co.frenchpress.FrenchpressJceProvider}, registered via its ensureRegistered() before login),
     * which delegates to the JDK's "RSA/ECB/PKCS1Padding". Kept as a literal to avoid a crypto ->
     * co.frenchpress package dependency; must equal FrenchpressJceProvider.NAME.
     */
    public static final String SEC_PROV = "FrenchpressJCE";

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    public static byte[] shaHash(MessageDigest digest, byte[] input) {
        if (input == null) {
            throw new IllegalArgumentException("input is null");
        }
        if (digest == null) {
            throw new IllegalArgumentException("digest is null");
        }
        digest.reset();
        return digest.digest(input);
    }

    private static final ThreadLocal<MessageDigest> SHA1_DIGEST = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-1 algorithm not found", e);
        }
    });

    private static final ThreadLocal<Cipher> AES_ECB_CIPHER = ThreadLocal.withInitial(() -> {
        try {
            return Cipher.getInstance("AES/ECB/NoPadding");
        } catch (NoSuchAlgorithmException | NoSuchPaddingException e) {
            throw new RuntimeException("AES/ECB/NoPadding cipher not found", e);
        }
    });

    private static final ThreadLocal<Cipher> AES_CBC_CIPHER = ThreadLocal.withInitial(() -> {
        try {
            return Cipher.getInstance("AES/CBC/PKCS5Padding");
        } catch (NoSuchAlgorithmException | NoSuchPaddingException e) {
            throw new RuntimeException("AES/CBC/PKCS5Padding cipher not found", e);
        }
    });

    private static final ThreadLocal<Mac> HMAC_SHA1_MAC = ThreadLocal.withInitial(() -> {
        try {
            return Mac.getInstance("HmacSHA1");
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("HmacSHA1 mac not found", e);
        }
    });

    // NoSuchProviderException kept in the signature for binary compatibility with
    // upstream callers, even though the default-provider lookup never throws it.
    public static byte[] shaHash(byte[] input) throws NoSuchAlgorithmException, NoSuchProviderException {
        if (input == null) {
            throw new IllegalArgumentException("input is null");
        }
        MessageDigest sha = SHA1_DIGEST.get();
        sha.reset();
        return sha.digest(input);
    }

    public static byte[] generateRandomBlock(int size) {
        byte[] b = new byte[size];
        SECURE_RANDOM.nextBytes(b);
        return b;
    }

    public static byte[] crcHash(byte[] input) {
        if (input == null) {
            throw new IllegalArgumentException("input is null");
        }
        CRC32 crc = new CRC32();
        crc.update(input, 0, input.length);
        int hash = (int) crc.getValue();
        // Upstream writes via BinaryWriter.writeInt, which is little-endian.
        return new byte[] {
            (byte) (hash & 0xFF),
            (byte) ((hash >>> 8) & 0xFF),
            (byte) ((hash >>> 16) & 0xFF),
            (byte) ((hash >>> 24) & 0xFF),
        };
    }

    /**
     * Steam's legacy envelope: AES-256-CBC whose IV is carried in the first 16 bytes, itself
     * AES-ECB-encrypted under the same key. Note what this does <i>not</i> have: the IV is
     * unauthenticated, and in this (non-HMAC) mode nothing covers the ciphertext either, so an
     * attacker who can modify the stream controls the recovered IV and therefore the first plaintext
     * block. The HMAC variant below decrypts before it verifies, which is a padding oracle by
     * exception type and by timing, and derives its IV from 24 bits of entropy. All three are
     * properties of the protocol and match upstream JavaSteam byte for byte — they cannot be fixed
     * here without breaking interoperability with Steam.
     */
    public static byte[] symmetricDecrypt(byte[] input, byte[] key) throws CryptoException {
        return symmetricDecrypt(input, key, new Passable<>());
    }

    public static byte[] symmetricDecrypt(byte[] input, byte[] key, Passable<byte[]> iv) throws CryptoException {
        if (input == null) {
            throw new IllegalArgumentException("input is null");
        }
        if (key == null) {
            throw new IllegalArgumentException("key is null");
        }
        if (key.length != 32) {
            // CryptoException, not IllegalArgumentException: NetFilterEncryption only
            // handles the checked type, so an unchecked throw here kills the net thread.
            throw new CryptoException("SymmetricDecrypt used with non 32 byte key!");
        }
        if (input.length < 16) {
            throw new CryptoException("SymmetricDecrypt used with input shorter than 16 bytes!");
        }
        try {
            // Step 1: the first 16 bytes are the IV, itself AES/ECB-encrypted with the key.
            Cipher cipher = AES_ECB_CIPHER.get();
            byte[] cryptedIv = Arrays.copyOfRange(input, 0, 16);
            byte[] cipherText = Arrays.copyOfRange(input, cryptedIv.length, input.length);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));
            iv.setValue(cipher.doFinal(cryptedIv));
            // Step 2: decrypt the body in CBC mode using the recovered IV.
            cipher = AES_CBC_CIPHER.get();
            cipher.init(Cipher.DECRYPT_MODE, (Key) new SecretKeySpec(key, "AES"), new IvParameterSpec(iv.getValue()));
            return cipher.doFinal(cipherText);
        } catch (InvalidAlgorithmParameterException
                | InvalidKeyException
                | BadPaddingException
                | IllegalBlockSizeException e) {
            throw new CryptoException("failed to symmetric decrypt", e);
        }
    }

    public static byte[] symmetricEncryptWithIV(byte[] input, byte[] key, byte[] iv) throws CryptoException {
        if (input == null) {
            throw new IllegalArgumentException("input is null");
        }
        if (key == null) {
            throw new IllegalArgumentException("key is null");
        }
        if (iv == null) {
            throw new IllegalArgumentException("iv is null");
        }
        if (key.length != 32) {
            // Without this a short key silently encrypts under AES-128/192 while the
            // decrypt side rejects it -- fail on the same condition, both directions.
            throw new CryptoException("SymmetricEncrypt used with non 32 byte key!");
        }
        try {
            // ECB-encrypt Iv (for safety along the network)
            Cipher cipher = AES_ECB_CIPHER.get();
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
            byte[] cryptedIv = cipher.doFinal(iv);

            // CBC-encrypt (plain Iv drives the algo, since it will be decrypted first later)
            cipher = AES_CBC_CIPHER.get();
            cipher.init(Cipher.ENCRYPT_MODE, (Key) new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            byte[] cipherText = cipher.doFinal(input);

            // Pack together in expected order [cryptedIv|cipherText]
            byte[] cryptedPkt = new byte[cryptedIv.length + cipherText.length];
            System.arraycopy(cryptedIv, 0, cryptedPkt, 0, cryptedIv.length);
            System.arraycopy(cipherText, 0, cryptedPkt, cryptedIv.length, cipherText.length);
            return cryptedPkt;
        } catch (InvalidAlgorithmParameterException
                | InvalidKeyException
                | BadPaddingException
                | IllegalBlockSizeException e) {
            throw new CryptoException("failed to symmetric encrypt", e);
        }
    }

    public static byte[] symmetricEncrypt(byte[] input, byte[] key) throws CryptoException {
        return symmetricEncryptWithIV(input, key, generateRandomBlock(16));
    }

    public static byte[] symmetricDecryptHMACIV(byte[] input, byte[] key, byte[] hmacSecret) throws CryptoException {
        if (input == null) {
            throw new IllegalArgumentException("input is null");
        }
        if (key == null) {
            throw new IllegalArgumentException("key is null");
        }
        if (hmacSecret == null) {
            throw new IllegalArgumentException("hmacSecret is null");
        }
        if (key.length < 16) {
            logger.debug("symmetricDecryptHMACIV used with shorter than 16 byte key!");
        }
        Passable<byte[]> iv = new Passable<>(new byte[16]);
        byte[] plaintextData = symmetricDecrypt(input, key, iv);
        // Recompute HMAC over (last 3 IV bytes || plaintext) and compare the
        // truncated result against the leading 13 IV bytes.
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        baos.write(iv.getValue(), iv.getValue().length - 3, 3);
        baos.write(plaintextData, 0, plaintextData.length);
        try {
            Mac mac = HMAC_SHA1_MAC.get();
            mac.init(new SecretKeySpec(hmacSecret, "HmacSHA1"));
            byte[] hmacBytes = mac.doFinal(baos.toByteArray());
            byte[] ivBytes = iv.getValue();
            // Constant-time: the byte-by-byte loop upstream uses exits early, leaking
            // the length of the matching prefix of the tag through timing.
            int tagLength = ivBytes.length - 3;
            if (!MessageDigest.isEqual(Arrays.copyOf(hmacBytes, tagLength), Arrays.copyOf(ivBytes, tagLength))) {
                throw new CryptoException("NetFilterEncryption was unable to decrypt packet: "
                        + "HMAC from server did not match computed HMAC.");
            }
        } catch (InvalidKeyException e) {
            throw new CryptoException("NetFilterEncryption was unable to decrypt packet", e);
        }
        return plaintextData;
    }

    public static byte[] symmetricEncryptWithHMACIV(byte[] input, byte[] key, byte[] hmacSecret)
            throws CryptoException {
        if (input == null) {
            throw new IllegalArgumentException("input is null");
        }
        if (key == null) {
            throw new IllegalArgumentException("key is null");
        }
        if (hmacSecret == null) {
            throw new IllegalArgumentException("hmacSecret is null");
        }
        // IV = HMAC-SHA1(random[3] || input)[0..13] || random[3]
        byte[] iv = new byte[16];
        byte[] random = generateRandomBlock(3);
        System.arraycopy(random, 0, iv, iv.length - random.length, random.length);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        baos.write(random, 0, random.length);
        baos.write(input, 0, input.length);
        try {
            Mac mac = HMAC_SHA1_MAC.get();
            mac.init(new SecretKeySpec(hmacSecret, "HmacSHA1"));
            byte[] hash = mac.doFinal(baos.toByteArray());
            System.arraycopy(hash, 0, iv, 0, iv.length - random.length);
            return symmetricEncryptWithIV(input, key, iv);
        } catch (InvalidKeyException e) {
            throw new CryptoException("NetFilterEncryption was unable to decrypt packet", e);
        }
    }
}
