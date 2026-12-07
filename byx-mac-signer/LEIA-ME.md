# byx-mac-signer — fase 2a (dono A do Safe 2 de 3)

Assinador do Mac: a chave P-256 nasce no Secure Enclave e nunca sai dele; cada assinatura pede Touch ID
(digitais cadastradas hoje; cadastrar outra invalida a chave). Sem rede, sem senha alternativa, sem iCloud.

- `status` · `create` (uma vez; segunda vez = KEY_EXISTS) · `sign --challenge <64 hex> [--summary texto]` · `selftest`
- `--home <pasta>` (padrão `~/.byx-local-service/custody`): só a referência cifrada (`mac-a.se`) e a chave pública (`mac-a.pub`), 0600.
- Saída: uma linha JSON. Erros: USAGE, BAD_CHALLENGE, NO_KEY, KEY_EXISTS, KEY_MISMATCH, UNSAFE_PATH, NO_SECURE_ENCLAVE, NOT_AUTHORIZED.
- Formato: o do assinante de passkeys do Safe (WebAuthn): authenticatorData || sha256(clientDataJSON), s baixo.
  Conferido por `byx.service.custody.SafeWebAuthn` (Java) e pelo verificador P-256 da Arbitrum (0x…0100).

Build: `swift test` · `swift build -c release`, assinar com a identidade Apple Development (`dist/`).
A chave A de verdade só é criada na etapa 2c/2d, com aprovação.
