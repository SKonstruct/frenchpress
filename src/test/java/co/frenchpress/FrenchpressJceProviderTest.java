package co.frenchpress;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Provider;
import java.security.Security;
import javax.crypto.Cipher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class FrenchpressJceProviderTest {

    @BeforeEach
    @AfterEach
    public void cleanUp() {
        Security.removeProvider(FrenchpressJceProvider.NAME);
    }

    @Test
    public void testEnsureRegisteredAddsProvider() {
        assertNull(Security.getProvider(FrenchpressJceProvider.NAME), "Provider should not be registered initially");

        FrenchpressJceProvider.ensureRegistered();

        Provider provider = Security.getProvider(FrenchpressJceProvider.NAME);
        assertNotNull(provider, "Provider should be registered after ensureRegistered()");
        assertTrue(
                provider instanceof FrenchpressJceProvider, "Provider should be an instance of FrenchpressJceProvider");
        assertEquals(FrenchpressJceProvider.NAME, provider.getName());
    }

    @Test
    public void testEnsureRegisteredIsIdempotent() {
        FrenchpressJceProvider.ensureRegistered();
        Provider firstRegistration = Security.getProvider(FrenchpressJceProvider.NAME);

        FrenchpressJceProvider.ensureRegistered();
        Provider secondRegistration = Security.getProvider(FrenchpressJceProvider.NAME);

        assertSame(
                firstRegistration,
                secondRegistration,
                "Provider instance should be the same across multiple registrations");
    }

    @Test
    public void testCipherIsAvailable() throws Exception {
        FrenchpressJceProvider.ensureRegistered();

        Cipher cipher = Cipher.getInstance("RSA/None/PKCS1Padding", FrenchpressJceProvider.NAME);
        assertNotNull(cipher, "Cipher should be successfully instantiated from the provider");
    }

    /**
     * The BC-spelled PKCS#1 v1.5 output must decrypt with a plain JDK RSA cipher; loading the class
     * proves nothing.
     */
    @Test
    public void testShimActuallyEncryptsWithPkcs1() throws Exception {
        FrenchpressJceProvider.ensureRegistered();

        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair pair = gen.generateKeyPair();
        byte[] plain = "hunter2".getBytes(StandardCharsets.UTF_8);

        Cipher shim = Cipher.getInstance("RSA/None/PKCS1Padding", FrenchpressJceProvider.NAME);
        shim.init(Cipher.ENCRYPT_MODE, pair.getPublic());
        byte[] encrypted = shim.doFinal(plain);

        Cipher jdk = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        jdk.init(Cipher.DECRYPT_MODE, pair.getPrivate());
        assertArrayEquals(plain, jdk.doFinal(encrypted));
    }

    /** update() then the no-argument doFinal() reaches the SPI with a null input. */
    @Test
    public void testStreamingUpdateThenDoFinal() throws Exception {
        FrenchpressJceProvider.ensureRegistered();

        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair pair = gen.generateKeyPair();
        byte[] plain = "hunter2".getBytes(StandardCharsets.UTF_8);

        Cipher shim = Cipher.getInstance("RSA/None/PKCS1Padding", FrenchpressJceProvider.NAME);
        shim.init(Cipher.ENCRYPT_MODE, pair.getPublic());
        shim.update(plain);
        byte[] encrypted = shim.doFinal();

        Cipher jdk = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        jdk.init(Cipher.DECRYPT_MODE, pair.getPrivate());
        assertArrayEquals(plain, jdk.doFinal(encrypted));
    }

    @Test
    public void testProviderDoesNotClaimRsaForOtherCallers() throws Exception {
        FrenchpressJceProvider.ensureRegistered();

        // Unrelated RSA requests must still land on the platform provider.
        assertNotEquals(
                FrenchpressJceProvider.NAME,
                Cipher.getInstance("RSA/ECB/PKCS1Padding").getProvider().getName());
        assertNotEquals(
                FrenchpressJceProvider.NAME,
                Cipher.getInstance("RSA").getProvider().getName());
    }
}
