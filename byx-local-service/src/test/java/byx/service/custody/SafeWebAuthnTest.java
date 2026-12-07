package byx.service.custody;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

class SafeWebAuthnTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final String FIELDS = "\"origin\":\"https://byx.local\",\"crossOrigin\":false";

    /** Saída real de `byx-mac-signer selftest` (Swift/CryptoKit, chave descartável): o Java confere o que o Mac assina. */
    private static SafeWebAuthn.Signed fromMacSigner() {
        return new SafeWebAuthn.Signed(HEX.parseHex("1f2e3d4c5b6a79881f2e3d4c5b6a79881f2e3d4c5b6a79881f2e3d4c5b6a7988"),
                new BigInteger("8d7cf63c3c3b0bbf169bbaf4d9c732f3e6c15d3d81519c488ef9330241a284fa", 16),
                new BigInteger("7ab17d5e4528dec86dea8b64b451c9bf06ae9bf7c1227acabe4d76468c9da260", 16),
                new BigInteger("285dbe899b87dc3852b7c805de78363f36947f4637d64ce9d75b6c90beac63cb", 16),
                new BigInteger("31e04814c66545c20aad8def6d92ca4713db643bcd1aad1eb9ebbf57f686f569", 16),
                HEX.parseHex("6358389eb291ac6bcb574c933c22e5b4b50ebf734d700f9dd687fe7c6db257ee0500000000"), FIELDS);
    }

    @Test
    void aSignatureFromTheMacSignerVerifiesAndAnyChangeBreaksIt() {
        SafeWebAuthn.Signed ok = fromMacSigner();
        assertTrue(SafeWebAuthn.verify(ok, ok.challenge()));
        byte[] other = ok.challenge().clone();
        other[31] ^= 1;
        assertFalse(SafeWebAuthn.verify(ok, other), "signed for another transaction");
        assertFalse(SafeWebAuthn.verify(new SafeWebAuthn.Signed(other, ok.x(), ok.y(), ok.r(), ok.s(), ok.authenticatorData(), FIELDS), other));
        assertFalse(SafeWebAuthn.verify(new SafeWebAuthn.Signed(ok.challenge(), ok.x(), ok.y(), ok.r(), ok.s(), ok.authenticatorData(),
                "\"origin\":\"https://evil\",\"crossOrigin\":false"), ok.challenge()));
        assertFalse(SafeWebAuthn.verify(new SafeWebAuthn.Signed(ok.challenge(), ok.x(), ok.y(), ok.r(), SafeWebAuthn.N.subtract(ok.s()), ok.authenticatorData(), FIELDS),
                ok.challenge()), "the high-s twin is refused like the Safe does");
        byte[] noUv = ok.authenticatorData().clone();
        noUv[32] = 0x01;
        assertFalse(SafeWebAuthn.verify(new SafeWebAuthn.Signed(ok.challenge(), ok.x(), ok.y(), ok.r(), ok.s(), noUv, FIELDS), ok.challenge()), "no biometrics");
        assertFalse(SafeWebAuthn.verify(new SafeWebAuthn.Signed(ok.challenge(), ok.y(), ok.x(), ok.r(), ok.s(), ok.authenticatorData(), FIELDS), ok.challenge()),
                "a point off the curve");
    }

    @Test
    void theClientDataMatchesTheMacSignerByteForByte() {
        byte[] ff = new byte[32];
        java.util.Arrays.fill(ff, (byte) 0xff);
        assertEquals("{\"type\":\"webauthn.get\",\"challenge\":\"__________________________________________8\"," + FIELDS + "}", SafeWebAuthn.clientDataJson(ff, FIELDS));
        assertEquals(69, SafeWebAuthn.signingMessage(ff, fromMacSigner().authenticatorData(), FIELDS).length);
    }

    @Test
    void anIndependentJavaKeyRoundTrips() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = g.generateKeyPair();
        ECPublicKey pub = (ECPublicKey) kp.getPublic();
        byte[] challenge = SafeWebAuthn.sha256("tx".getBytes(StandardCharsets.UTF_8));
        byte[] auth = fromMacSigner().authenticatorData();
        Signature s = Signature.getInstance("SHA256withECDSAinP1363Format");
        s.initSign(kp.getPrivate());
        s.update(SafeWebAuthn.signingMessage(challenge, auth, FIELDS));
        byte[] rs = s.sign();
        BigInteger r = new BigInteger(1, java.util.Arrays.copyOf(rs, 32));
        BigInteger sv = new BigInteger(1, java.util.Arrays.copyOfRange(rs, 32, 64));
        if (sv.compareTo(SafeWebAuthn.HALF_N) > 0) {
            sv = SafeWebAuthn.N.subtract(sv);
        }
        assertTrue(SafeWebAuthn.verify(new SafeWebAuthn.Signed(challenge, pub.getW().getAffineX(), pub.getW().getAffineY(), r, sv, auth, FIELDS), challenge));
    }

    @Test
    void theOwnerSignatureIsAbiEncoded() {
        SafeWebAuthn.Signed sig = fromMacSigner();
        byte[] enc = SafeWebAuthn.encodeOwnerSignature(sig);
        assertEquals(128 + 32 + 64 + 32 + 64, enc.length, "37 bytes and 49 chars each pad to 64");
        assertEquals(BigInteger.valueOf(128), new BigInteger(1, java.util.Arrays.copyOfRange(enc, 0, 32)));
        assertEquals(BigInteger.valueOf(224), new BigInteger(1, java.util.Arrays.copyOfRange(enc, 32, 64)));
        assertEquals(sig.r(), new BigInteger(1, java.util.Arrays.copyOfRange(enc, 64, 96)));
        assertEquals(sig.s(), new BigInteger(1, java.util.Arrays.copyOfRange(enc, 96, 128)));
        assertEquals(BigInteger.valueOf(37), new BigInteger(1, java.util.Arrays.copyOfRange(enc, 128, 160)));
        assertArrayEquals(sig.authenticatorData(), java.util.Arrays.copyOfRange(enc, 160, 197));
        assertEquals(BigInteger.valueOf(FIELDS.length()), new BigInteger(1, java.util.Arrays.copyOfRange(enc, 224, 256)));
        assertEquals(FIELDS, new String(enc, 256, FIELDS.length(), StandardCharsets.UTF_8));
    }

    @Test
    void theCustodyPackageOnlyVerifies() throws Exception {
        // fase 2a: o serviço não cria chave, não assina e não usa rede; quem assina é o Secure Enclave (Mac) ou o iPhone
        try (var files = Files.walk(Path.of("src/main/java/byx/service/custody"))) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String text = Files.readString(f).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\n]*", "");
                for (String banned : List.of("KeyPairGenerator", "PrivateKey", "initSign", "HttpClient", "java.net", "Socket", "mnemonic", "seed", "Keychain",
                        "sendRawTransaction", "eth_sign")) {
                    assertFalse(text.contains(banned), f + " must not contain " + banned);
                }
            }
        }
    }
}
