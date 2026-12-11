package co.frenchpress;

import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.Key;
import java.security.NoSuchAlgorithmException;
import java.security.NoSuchProviderException;
import java.security.SecureRandom;
import java.security.spec.AlgorithmParameterSpec;
import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.CipherSpi;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.NoSuchPaddingException;
import javax.crypto.ShortBufferException;

/**
 * "RSA/None/PKCS1Padding" forwarded to the JDK's RSA/ECB: RSA has no chaining, so only the spelling
 * differs.
 */
public final class RsaNoneCipherSpi extends CipherSpi {

    private static final String DELEGATE = "RSA/ECB/PKCS1Padding";

    private final Cipher delegate;

    public RsaNoneCipherSpi() throws GeneralSecurityException {
        // Pinned to the JDK provider: an unqualified lookup would hand the RSA to whichever provider
        // ranks first,
        // including one installed by other code in this process.
        Cipher jdk;
        try {
            jdk = Cipher.getInstance(DELEGATE, "SunJCE");
        } catch (NoSuchProviderException e) {
            jdk = Cipher.getInstance(DELEGATE);
        }
        this.delegate = jdk;
    }

    // Unreachable today, but must refuse rather than ignore: answering "RSA/GCM/OAEPPadding" with
    // PKCS#1 v1.5
    // would be a downgrade if the registration is ever broadened.

    @Override
    protected void engineSetMode(String mode) throws NoSuchAlgorithmException {
        if (!"None".equalsIgnoreCase(mode) && !"ECB".equalsIgnoreCase(mode)) {
            throw new NoSuchAlgorithmException("unsupported mode: " + mode);
        }
    }

    @Override
    protected void engineSetPadding(String padding) throws NoSuchPaddingException {
        if (!"PKCS1Padding".equalsIgnoreCase(padding)) {
            throw new NoSuchPaddingException("unsupported padding: " + padding);
        }
    }

    @Override
    protected int engineGetBlockSize() {
        return delegate.getBlockSize();
    }

    @Override
    protected int engineGetOutputSize(int inputLen) {
        return delegate.getOutputSize(inputLen);
    }

    @Override
    protected byte[] engineGetIV() {
        return delegate.getIV();
    }

    @Override
    protected AlgorithmParameters engineGetParameters() {
        return delegate.getParameters();
    }

    @Override
    protected void engineInit(int opmode, Key key, SecureRandom random) throws InvalidKeyException {
        delegate.init(opmode, key, random);
    }

    @Override
    protected void engineInit(int opmode, Key key, AlgorithmParameterSpec spec, SecureRandom random)
            throws InvalidKeyException, InvalidAlgorithmParameterException {
        delegate.init(opmode, key, spec, random);
    }

    @Override
    protected void engineInit(int opmode, Key key, AlgorithmParameters params, SecureRandom random)
            throws InvalidKeyException, InvalidAlgorithmParameterException {
        delegate.init(opmode, key, params, random);
    }

    @Override
    protected byte[] engineUpdate(byte[] input, int inputOffset, int inputLen) {
        return delegate.update(input, inputOffset, inputLen);
    }

    @Override
    protected int engineUpdate(byte[] input, int inputOffset, int inputLen, byte[] output, int outputOffset)
            throws ShortBufferException {
        return delegate.update(input, inputOffset, inputLen, output, outputOffset);
    }

    @Override
    protected byte[] engineDoFinal(byte[] input, int inputOffset, int inputLen)
            throws IllegalBlockSizeException, BadPaddingException {
        // Cipher.doFinal() reaches here with a null input, which the delegate rejects.
        return input == null ? delegate.doFinal() : delegate.doFinal(input, inputOffset, inputLen);
    }

    @Override
    protected int engineDoFinal(byte[] input, int inputOffset, int inputLen, byte[] output, int outputOffset)
            throws ShortBufferException, IllegalBlockSizeException, BadPaddingException {
        return input == null
                ? delegate.doFinal(output, outputOffset)
                : delegate.doFinal(input, inputOffset, inputLen, output, outputOffset);
    }
}
