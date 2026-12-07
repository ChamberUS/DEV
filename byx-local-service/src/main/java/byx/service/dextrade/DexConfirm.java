package byx.service.dextrade;

import byx.service.custody.SafeTools;
import byx.service.custody.SafeWebAuthn;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;

/**
 * Touch ID antes de mudar o endereço de devolução da carteira REAL (fase 4b). O serviço sorteia um desafio, a ferramenta do bundle pede o Touch ID
 * e assina com a chave A do Mac (Secure Enclave, a mesma do Safe, presa à biometria cadastrada), e aqui se confere a assinatura (formato WebAuthn do Safe,
 * com a marca de biometria) contra a chave pública gravada na pasta do Safe.
 * Não toca a rede.
 */
public interface DexConfirm {
    /** Volta só se o dono confirmou com Touch ID; senão lança com o motivo. */
    void confirm(String summary) throws DexTestAccount.DexException;

    static DexConfirm touchId(SafeTools tools, Path custodyHome) {
        return summary -> {
            if (!tools.available()) {
                throw new DexTestAccount.DexException("TOOLS_MISSING");
            }
            BigInteger x;
            BigInteger y;
            try {
                Path pub = custodyHome.resolve("mac-a.pub");
                if (Files.isSymbolicLink(pub) || !Files.isRegularFile(pub, LinkOption.NOFOLLOW_LINKS)) {
                    throw new DexTestAccount.DexException("NO_MAC_KEY");
                }
                String hex = Files.readString(pub, StandardCharsets.UTF_8).strip();
                if (!hex.matches("[0-9a-f]{128}")) {
                    throw new DexTestAccount.DexException("NO_MAC_KEY");
                }
                x = new BigInteger(hex.substring(0, 64), 16);
                y = new BigInteger(hex.substring(64), 16);
            } catch (java.io.IOException e) {
                throw new DexTestAccount.DexException("NO_MAC_KEY");
            }
            byte[] challenge = new byte[32];
            new SecureRandom().nextBytes(challenge);
            String c = Evm.hex(challenge).substring(2);
            SafeTools.Result r;
            try {
                r = tools.run("byx-safe-tool", List.of("confirm", "--code", c, "--summary", summary, "--home", custodyHome.toString()), Duration.ofSeconds(120));
            } catch (java.io.IOException e) {
                throw new DexTestAccount.DexException("TOOLS_MISSING");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DexTestAccount.DexException("TOUCH_ID_REFUSED");
            }
            String out = r.stdout().strip();
            JsonNode n;
            try {
                n = new ObjectMapper().readTree(out.substring(out.lastIndexOf('\n') + 1));
            } catch (Exception e) {
                n = null;
            }
            if (r.exit() != 0 || n == null || !n.path("r").isTextual() || !n.path("s").isTextual() || !n.path("authenticatorData").asText("").matches("([0-9a-f]{2}){37,64}")
                    || !n.path("clientDataFields").isTextual() || n.path("clientDataFields").asText().length() > 200) {
                throw new DexTestAccount.DexException(r.exit() == -1 ? "TOUCH_ID_TIMEOUT" : "TOUCH_ID_REFUSED");
            }
            try {
                SafeWebAuthn.Signed sig = new SafeWebAuthn.Signed(challenge, x, y, new BigInteger(n.path("r").asText(), 16), new BigInteger(n.path("s").asText(), 16),
                        Evm.unhex(n.path("authenticatorData").asText()), n.path("clientDataFields").asText());
                if (!SafeWebAuthn.verify(sig, challenge)) {
                    throw new DexTestAccount.DexException("TOUCH_ID_REFUSED");
                }
            } catch (NumberFormatException e) {
                throw new DexTestAccount.DexException("TOUCH_ID_REFUSED");
            }
        };
    }
}
