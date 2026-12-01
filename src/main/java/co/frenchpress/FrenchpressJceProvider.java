package co.frenchpress;

import java.security.Provider;
import java.security.Security;

/**
 * Lets JavaSteam's {@code Cipher.getInstance("RSA/None/PKCS1Padding", SEC_PROV)} work on a stock JDK without
 * BouncyCastle, routing it to RSA/ECB (see {@link RsaNoneCipherSpi}). Call {@link #ensureRegistered()} before any
 * Steam auth.
 */
public final class FrenchpressJceProvider extends Provider {

    /** Must match CryptoHelper.SEC_PROV. */
    public static final String NAME = "FrenchpressJCE";

    public FrenchpressJceProvider() {
        super(NAME, "1.0", "frenchpress RSA/None -> JDK RSA/ECB shim (no BouncyCastle)");
        put("Cipher.RSA/None/PKCS1Padding", RsaNoneCipherSpi.class.getName());
    }

    public static synchronized void ensureRegistered() {
        if (Security.getProvider(NAME) == null) {
            Security.addProvider(new FrenchpressJceProvider());
        }
    }
}
