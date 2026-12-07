package byx.service.custody;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.Arrays;
import java.util.Base64;

/**
 * Fase 2a: confere, ANTES de qualquer envio, a assinatura que o assinador do Mac (Secure Enclave + Touch ID) ou o BYX Signer do iPhone devolvem,
 * no formato que o assinante de passkeys do Safe verifica na rede. Só verifica: não cria chave, não assina, não usa rede.
 * <pre>
 *   clientDataJSON = {"type":"webauthn.get","challenge":"&lt;base64url(hash da transação do Safe)&gt;",&lt;clientDataFields&gt;}
 *   mensagem       = authenticatorData || sha256(clientDataJSON);   ECDSA P-256 sobre sha256(mensagem), s ≤ n/2
 *   assinatura do dono no Safe = abi.encode(bytes authenticatorData, string clientDataFields, uint256 r, uint256 s)
 * </pre>
 * Conferir contra o código do contrato implantado antes de usar na rede (etapa 2c).
 */
public final class SafeWebAuthn {
    public static final BigInteger N = new BigInteger("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16);
    public static final BigInteger HALF_N = N.shiftRight(1);
    /** UP + UV: o usuário estava presente E foi verificado por biometria. */
    public static final int REQUIRED_FLAGS = 0x05;

    private SafeWebAuthn() {
    }

    public record Signed(byte[] challenge, BigInteger x, BigInteger y, BigInteger r, BigInteger s, byte[] authenticatorData, String clientDataFields) {
    }

    public static String clientDataJson(byte[] challenge, String clientDataFields) {
        return "{\"type\":\"webauthn.get\",\"challenge\":\"" + Base64.getUrlEncoder().withoutPadding().encodeToString(challenge) + "\"," + clientDataFields + "}";
    }

    public static byte[] signingMessage(byte[] challenge, byte[] authenticatorData, String clientDataFields) {
        byte[] cd = sha256(clientDataJson(challenge, clientDataFields).getBytes(StandardCharsets.UTF_8));
        byte[] m = Arrays.copyOf(authenticatorData, authenticatorData.length + 32);
        System.arraycopy(cd, 0, m, authenticatorData.length, 32);
        return m;
    }

    /** Verdadeiro só se: desafio de 32 bytes, biometria marcada, s baixo, campos sem aspas soltas e a assinatura P-256 confere. */
    public static boolean verify(Signed sig, byte[] expectedChallenge) {
        if (sig.challenge().length != 32 || !MessageDigest.isEqual(sig.challenge(), expectedChallenge)) {
            return false;
        }
        byte[] a = sig.authenticatorData();
        if (a.length < 37 || (a[32] & REQUIRED_FLAGS) != REQUIRED_FLAGS) {
            return false;
        }
        String f = sig.clientDataFields();
        if (f.isEmpty() || f.length() > 256 || f.contains("\"challenge\"") || f.contains("\"type\"") || f.chars().anyMatch(c -> c < 0x20 || c > 0x7e)) {
            return false;
        }
        if (sig.r().signum() <= 0 || sig.r().compareTo(N) >= 0 || sig.s().signum() <= 0 || sig.s().compareTo(HALF_N) > 0) {
            return false;
        }
        try {
            Signature v = Signature.getInstance("SHA256withECDSA");
            v.initVerify(publicKey(sig.x(), sig.y()));
            v.update(signingMessage(sig.challenge(), a, f));
            return v.verify(der(sig.r(), sig.s()));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    /** abi.encode(bytes, string, uint256, uint256): o que vai no campo de assinatura do dono P-256 no Safe. */
    public static byte[] encodeOwnerSignature(Signed sig) {
        byte[] a = sig.authenticatorData();
        byte[] f = sig.clientDataFields().getBytes(StandardCharsets.UTF_8);
        int aLen = 32 + pad(a.length);
        byte[] out = new byte[128 + aLen + 32 + pad(f.length)];
        word(out, 0, BigInteger.valueOf(128));
        word(out, 32, BigInteger.valueOf(128 + aLen));
        word(out, 64, sig.r());
        word(out, 96, sig.s());
        word(out, 128, BigInteger.valueOf(a.length));
        System.arraycopy(a, 0, out, 160, a.length);
        word(out, 128 + aLen, BigInteger.valueOf(f.length));
        System.arraycopy(f, 0, out, 128 + aLen + 32, f.length);
        return out;
    }

    static PublicKey publicKey(BigInteger x, BigInteger y) throws GeneralSecurityException {
        AlgorithmParameters p = AlgorithmParameters.getInstance("EC");
        p.init(new ECGenParameterSpec("secp256r1"));
        // a JDK recusa pontos fora da curva ao criar/usar a chave
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), p.getParameterSpec(ECParameterSpec.class)));
    }

    static byte[] der(BigInteger r, BigInteger s) {
        byte[] rb = r.toByteArray();
        byte[] sb = s.toByteArray();
        byte[] out = new byte[6 + rb.length + sb.length];
        out[0] = 0x30;
        out[1] = (byte) (4 + rb.length + sb.length);
        out[2] = 0x02;
        out[3] = (byte) rb.length;
        System.arraycopy(rb, 0, out, 4, rb.length);
        out[4 + rb.length] = 0x02;
        out[5 + rb.length] = (byte) sb.length;
        System.arraycopy(sb, 0, out, 6 + rb.length, sb.length);
        return out;
    }

    private static int pad(int n) {
        return (n + 31) / 32 * 32;
    }

    private static void word(byte[] out, int at, BigInteger v) {
        byte[] b = v.toByteArray();
        int len = Math.min(b.length, 32);
        System.arraycopy(b, b.length - len, out, at + 32 - len, len);
    }

    static byte[] sha256(byte[] in) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(in);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
