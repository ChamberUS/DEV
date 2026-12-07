package byx.service.dextrade;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.crypto.digests.KeccakDigest;
import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.ec.CustomNamedCurves;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.bouncycastle.crypto.signers.HMacDSAKCalculator;
import org.bouncycastle.math.ec.ECAlgorithms;
import org.bouncycastle.math.ec.ECPoint;

/** O mínimo de Ethereum para a carteira do bot: Keccak-256, chave secp256k1 (RFC 6979, s baixo), RLP e transação EIP-1559. Sem rede, sem estado. */
public final class Evm {
    private Evm() {
    }

    static final HexFormat HEX = HexFormat.of();
    static final X9ECParameters CURVE = CustomNamedCurves.getByName("secp256k1");
    static final ECDomainParameters DOMAIN = new ECDomainParameters(CURVE.getCurve(), CURVE.getG(), CURVE.getN(), CURVE.getH());
    static final BigInteger HALF_N = CURVE.getN().shiftRight(1);

    public static byte[] keccak(byte[] in) {
        KeccakDigest d = new KeccakDigest(256);
        d.update(in, 0, in.length);
        byte[] out = new byte[32];
        d.doFinal(out, 0);
        return out;
    }

    public static String hex(byte[] b) {
        return "0x" + HEX.formatHex(b);
    }

    public static byte[] unhex(String s) {
        String h = s.startsWith("0x") ? s.substring(2) : s;
        return HEX.parseHex(h.length() % 2 == 1 ? "0" + h : h);
    }

    /** Endereço em minúsculas a partir da chave pública não comprimida (65 bytes). */
    static String address(ECPoint pub) {
        byte[] enc = pub.normalize().getEncoded(false);
        byte[] h = keccak(Arrays.copyOfRange(enc, 1, 65));
        return hex(Arrays.copyOfRange(h, 12, 32));
    }

    /** Seletor de função: 4 primeiros bytes do Keccak da assinatura. */
    public static String selector(String signature) {
        return HEX.formatHex(Arrays.copyOf(keccak(signature.getBytes(java.nio.charset.StandardCharsets.US_ASCII)), 4));
    }

    /** Chave privada da carteira do bot. Fica só na memória do serviço (vem do Keychain); nunca é serializada para fora. */
    public static final class Key {
        private final BigInteger d;
        public final String address;

        public Key(byte[] secret) {
            BigInteger v = new BigInteger(1, secret);
            if (secret.length != 32 || v.signum() == 0 || v.compareTo(CURVE.getN()) >= 0) {
                throw new IllegalArgumentException("BAD_KEY");
            }
            d = v;
            address = Evm.address(DOMAIN.getG().multiply(d));
        }

        public record Sig(BigInteger r, BigInteger s, int recId) {
        }

        public Sig sign(byte[] hash) {
            ECDSASigner signer = new ECDSASigner(new HMacDSAKCalculator(new SHA256Digest()));
            signer.init(true, new ECPrivateKeyParameters(d, DOMAIN));
            BigInteger[] rs = signer.generateSignature(hash);
            BigInteger r = rs[0];
            BigInteger s = rs[1].compareTo(HALF_N) > 0 ? CURVE.getN().subtract(rs[1]) : rs[1];
            for (int rec = 0; rec < 2; rec++) {
                if (address.equals(recover(hash, r, s, rec))) {
                    return new Sig(r, s, rec);
                }
            }
            throw new IllegalStateException("SIGNATURE_SELF_CHECK_FAILED");
        }

        @Override
        public String toString() {
            return "Key[" + address + "]";
        }
    }

    /** ecrecover: endereço que assinou {@code hash} com (r, s, recId), ou null. */
    public static String recover(byte[] hash, BigInteger r, BigInteger s, int recId) {
        BigInteger n = CURVE.getN();
        if (r.signum() <= 0 || r.compareTo(n) >= 0 || s.signum() <= 0 || s.compareTo(n) >= 0) {
            return null;
        }
        byte[] x = toBytes32(r);
        byte[] enc = new byte[33];
        enc[0] = (byte) (0x02 | (recId & 1));
        System.arraycopy(x, 0, enc, 1, 32);
        ECPoint R;
        try {
            R = CURVE.getCurve().decodePoint(enc);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (!R.multiply(n).isInfinity()) {
            return null;
        }
        BigInteger e = new BigInteger(1, hash);
        BigInteger rInv = r.modInverse(n);
        BigInteger eInvR = BigInteger.ZERO.subtract(e).mod(n).multiply(rInv).mod(n);
        BigInteger sR = s.multiply(rInv).mod(n);
        ECPoint q = ECAlgorithms.sumOfTwoMultiplies(DOMAIN.getG(), eInvR, R, sR);
        return q.isInfinity() ? null : address(q);
    }

    static byte[] toBytes32(BigInteger v) {
        byte[] b = v.toByteArray();
        if (b.length == 32) {
            return b;
        }
        byte[] out = new byte[32];
        if (b.length > 32) {
            System.arraycopy(b, b.length - 32, out, 0, 32);
        } else {
            System.arraycopy(b, 0, out, 32 - b.length, b.length);
        }
        return out;
    }

    // ---- RLP --------------------------------------------------------------------------------------------------------------------------------

    static byte[] rlp(Object item) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (item instanceof List<?> list) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            for (Object o : list) {
                body.writeBytes(rlp(o));
            }
            out.writeBytes(lengthPrefix(body.size(), 0xc0));
            out.writeBytes(body.toByteArray());
            return out.toByteArray();
        }
        byte[] b = item instanceof BigInteger v ? unsigned(v) : (byte[]) item;
        if (b.length == 1 && (b[0] & 0xff) < 0x80) {
            return b;
        }
        out.writeBytes(lengthPrefix(b.length, 0x80));
        out.writeBytes(b);
        return out.toByteArray();
    }

    private static byte[] lengthPrefix(int len, int base) {
        if (len < 56) {
            return new byte[] {(byte) (base + len)};
        }
        byte[] l = unsigned(BigInteger.valueOf(len));
        byte[] out = new byte[1 + l.length];
        out[0] = (byte) (base + 55 + l.length);
        System.arraycopy(l, 0, out, 1, l.length);
        return out;
    }

    /** Inteiro sem sinal, mínimo (zero = vazio), como o RLP exige. */
    static byte[] unsigned(BigInteger v) {
        if (v.signum() < 0) {
            throw new IllegalArgumentException("negative");
        }
        if (v.signum() == 0) {
            return new byte[0];
        }
        byte[] b = v.toByteArray();
        return b[0] == 0 ? Arrays.copyOfRange(b, 1, b.length) : b;
    }

    // ---- transação EIP-1559 ---------------------------------------------------------------------------------------------------------------------

    public record Tx(long chainId, BigInteger nonce, BigInteger maxPriorityFee, BigInteger maxFee, BigInteger gas, String to, BigInteger value, byte[] data) {
        List<Object> fields() {
            return List.of(BigInteger.valueOf(chainId), nonce, maxPriorityFee, maxFee, gas, unhex(to), value, data, List.of());
        }

        public byte[] signingHash() {
            return keccak(typed(rlp(fields())));
        }

        /** Transação assinada, pronta para eth_sendRawTransaction. */
        public byte[] signed(Key key) {
            Key.Sig sig = key.sign(signingHash());
            List<Object> all = new java.util.ArrayList<>(fields());
            all.add(BigInteger.valueOf(sig.recId()));
            all.add(sig.r());
            all.add(sig.s());
            return typed(rlp(all));
        }

        private static byte[] typed(byte[] rlp) {
            byte[] out = new byte[rlp.length + 1];
            out[0] = 0x02;
            System.arraycopy(rlp, 0, out, 1, rlp.length);
            return out;
        }
    }

    // ---- ABI (só palavras estáticas) ------------------------------------------------------------------------------------------------------------

    static String word(BigInteger v) {
        String h = v.toString(16);
        if (v.signum() < 0 || h.length() > 64) {
            throw new IllegalArgumentException("word");
        }
        return "0".repeat(64 - h.length()) + h;
    }

    static String word(String address) {
        String a = address.toLowerCase(java.util.Locale.ROOT);
        if (!a.matches("0x[0-9a-f]{40}")) {
            throw new IllegalArgumentException("address");
        }
        return "0".repeat(24) + a.substring(2);
    }
}
