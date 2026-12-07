import Foundation
import SignerCore

// byx-mac-signer: chamado pelo serviço local. Saída: UMA linha JSON. Nunca imprime nem grava chave privada; não usa rede.
//   status                                  → {secureEnclave, exists, x, y}
//   create                                  → cria a chave A (uma vez) e devolve {x, y}
//   sign --challenge <64 hex> [--summary t] → Touch ID e {challenge, x, y, r, s, authenticatorData, clientDataFields}
//   selftest                                → mesmo caminho de assinatura com chave de software descartável (sem Secure Enclave)
//   pair [--qr arq.png]                     → código de pareamento do Mac (chave pública A) para o iPhone ler
//   pair-iphone --code '<json>'             → guarda a chave pública do iPhone (B), lida do QR do iPhone (uma vez)
//   request --chain --safe --to [--value] [--data] --nonce [--qr arq.png]
//                                           → Touch ID: assina (A) a transação do Safe e gera o QR de pedido para o iPhone
//   check --request '<json>' --code '<json>' → confere a resposta do iPhone (B) para aquele pedido
// Opção: --home <pasta> (padrão ~/.byx-local-service/custody)

func emit(_ obj: [String: Any]) -> Never {
    let data = try! JSONSerialization.data(withJSONObject: obj, options: [.sortedKeys])
    FileHandle.standardOutput.write(data)
    FileHandle.standardOutput.write(Data("\n".utf8))
    exit(obj["error"] == nil ? 0 : 1)
}

func fail(_ code: String) -> Never {
    emit(["error": code])
}

func dict(_ s: SignedChallenge) -> [String: Any] {
    ["challenge": s.challenge, "x": s.x, "y": s.y, "r": s.r, "s": s.s, "authenticatorData": s.authenticatorData, "clientDataFields": s.clientDataFields]
}

var args = Array(CommandLine.arguments.dropFirst())
guard let command = args.first else { fail("USAGE") }
args.removeFirst()
var opts: [String: String] = [:]
while !args.isEmpty {
    let k = args.removeFirst()
    guard ["--home", "--challenge", "--summary", "--qr", "--code", "--chain", "--safe", "--to", "--value", "--data", "--nonce", "--request"].contains(k), !args.isEmpty, opts[k] == nil else { fail("USAGE") }
    opts[k] = args.removeFirst()
}
let home = opts["--home"].map { URL(fileURLWithPath: $0) }
    ?? FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent(".byx-local-service/custody")
let store = EnclaveKeyStore(dir: home)

func code(_ e: Error) -> String {
    switch e {
    case EnclaveKeyStore.StoreError.noSecureEnclave: return "NO_SECURE_ENCLAVE"
    case EnclaveKeyStore.StoreError.keyExists: return "KEY_EXISTS"
    case EnclaveKeyStore.StoreError.noKey: return "NO_KEY"
    case EnclaveKeyStore.StoreError.keyMismatch: return "KEY_MISMATCH"
    case EnclaveKeyStore.StoreError.unsafePath: return "UNSAFE_PATH"
    case SignerError.badChallenge: return "BAD_CHALLENGE"
    case SignerError.selfCheckFailed: return "SELF_CHECK_FAILED"
    case QrError.bad: return "BAD_CODE"
    case SafeTx.TxError.badField(let f): return "BAD_" + f.uppercased()
    case PairingStore.PairError.alreadyPaired: return "ALREADY_PAIRED"
    case PairingStore.PairError.notPaired: return "NOT_PAIRED"
    default:
        let ns = e as NSError
        // LAError: cancelado pelo usuário, Touch ID bloqueado, digitais trocadas (a chave ficou inválida)
        if ns.domain == "com.apple.LocalAuthentication" || ns.domain.contains("CryptoKit") { return "NOT_AUTHORIZED" }
        return "FAILED"
    }
}

switch command {
case "status":
    var o: [String: Any] = ["secureEnclave": SecureEnclaveInfo.available, "exists": store.exists()]
    if let k = try? store.publicKey() {
        let raw = k.rawRepresentation
        o["x"] = SafeWebAuthn.hex(raw.prefix(32))
        o["y"] = SafeWebAuthn.hex(raw.suffix(32))
    }
    emit(o)
case "create":
    do {
        let raw = try store.create().rawRepresentation
        emit(["x": SafeWebAuthn.hex(raw.prefix(32)), "y": SafeWebAuthn.hex(raw.suffix(32))])
    } catch {
        fail(code(error))
    }
case "sign":
    guard let c = opts["--challenge"] else { fail("USAGE") }
    do {
        guard c.count == 64, SafeWebAuthn.hexBytes(c.lowercased()) != nil else { throw SignerError.badChallenge }
        let signer = try store.signer(reason: Reason.text(summary: opts["--summary"] ?? "", challengeHex: c))
        emit(dict(try ChallengeSigner.sign(challengeHex: c, with: signer)))
    } catch {
        fail(code(error))
    }
case "selftest":
    do {
        emit(dict(try ChallengeSigner.sign(challengeHex: opts["--challenge"] ?? String(repeating: "ab", count: 32), with: SoftwareSigner())))
    } catch {
        fail(code(error))
    }
case "pair":
    do {
        let code = Qr.encode(PairCode(role: "A", publicKey: try store.publicKey()))
        if let q = opts["--qr"] { try QrImage.write(code, to: URL(fileURLWithPath: q)) }
        emit(["code": code])
    } catch {
        fail(code(error))
    }
case "pair-iphone":
    guard let c = opts["--code"] else { fail("USAGE") }
    do {
        let p = try Qr.decode(PairCode.self, c)
        guard p.role == "B" else { throw QrError.bad }
        try PairingStore(dir: home).save(try p.publicKey())
        emit(["paired": true, "x": p.x, "y": p.y])
    } catch {
        fail(code(error))
    }
case "request":
    guard let chain = opts["--chain"].flatMap(Int.init), let safe = opts["--safe"], let to = opts["--to"], let nonce = opts["--nonce"] else { fail("USAGE") }
    do {
        let tx = SafeTx(chainId: chain, safe: safe, to: to, value: opts["--value"] ?? "0", data: opts["--data"] ?? "0x", nonce: nonce)
        let h = SafeWebAuthn.hex(try tx.hash())
        let signer = try store.signer(reason: Reason.text(summary: "pedido para o iPhone", challengeHex: h))
        let s = try ChallengeSigner.sign(challengeHex: h, with: signer)
        let req = Qr.encode(SignRequest(tx: tx, r: s.r, s: s.s))
        if let q = opts["--qr"] { try QrImage.write(req, to: URL(fileURLWithPath: q)) }
        emit(["hash": h, "request": req])
    } catch {
        fail(code(error))
    }
case "check":
    guard let rq = opts["--request"], let c = opts["--code"] else { fail("USAGE") }
    do {
        let req = try Qr.decode(SignRequest.self, rq)
        let resp = try Qr.decode(SignResponse.self, c)
        let hash = try req.tx.hash()
        guard resp.hash == SafeWebAuthn.hex(hash) else { fail("OTHER_TRANSACTION") }
        guard Qr.verify(hash: hash, r: resp.r, s: resp.s, key: try PairingStore(dir: home).iphone()) else { fail("BAD_SIGNATURE") }
        emit(["ok": true, "hash": resp.hash])
    } catch {
        fail(code(error))
    }
default:
    fail("USAGE")
}
