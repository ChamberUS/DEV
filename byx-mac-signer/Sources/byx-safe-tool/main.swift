import CryptoKit
import Foundation
import Security
import SignerCore

// byx-safe-tool — fase 2c, SÓ REDE DE TESTE (Arbitrum Sepolia, 421614). Monta e opera o Safe 2 de 3: A = Mac (Touch ID), B = iPhone (Face ID),
// C = papel. A carteira de gás é uma chave de TESTE sem valor, só para pagar a taxa da rede de teste.
//   gas                                   carteira de gás de teste: endereço e saldo (cria na 1ª vez)
//   owners --code '<json do iPhone>'      guarda os donos do lado do iPhone (B + endereço do papel C)
//   deploy                                cria os assinantes P-256 de A e B e o Safe 2 de 3
//   status                                donos, mínimo, nonce e saldo do Safe
//   request --to <addr> [--value wei] [--data 0x…] [--qr arq.png]   Touch ID (A) e QR para o iPhone
//   swap-iphone --code '<pareamento do iPhone NOVO>' [--qr arq.png]  ensaio de perda: troca o dono B pelo iPhone novo (Touch ID)
//   exec --code '<assinatura do iPhone ou do papel no iPhone>' | exec --paper   junta 2 assinaturas, simula e envia
//   confirm --code <desafio 64 hex> --summary <texto>   SÓ Touch ID (chave A do Mac), sem rede: o serviço sorteia o desafio e confere
//   bridge                                passa o ETH de teste da carteira de gás da Ethereum Sepolia para a Arbitrum Sepolia (ponte oficial)
// --home <pasta> (padrão ~/.byx-local-service/custody)

let singleton = "0x29fcb43b46531bca003ddc8fcb67ffe91900c762" // Safe L2 1.4.1
let proxyFactory = "0x4e1dcf7ad4e460cfd30791ccc4f9c8a4f820ec67" // SafeProxyFactory 1.4.1
let fallbackHandler = "0xfd0732dc9e303f09fcef3a7388ad10a83459ec99" // CompatibilityFallbackHandler 1.4.1
let signerFactory = "0x1d31f259ee307358a26dfb23eb365939e8641195" // SafeWebAuthnSignerFactory 0.2.1
let fclVerifier = "445a0683e494ea0c5af3e83c5159fbe47cf9e765" // FCLP256Verifier (reserva); precompile 0x100 primeiro
let verifiers = U256(hex: "0100" + fclVerifier)! // uint176 = (0x0100 << 160) | FCL
let sentinel = "0x0000000000000000000000000000000000000001"

func out(_ o: [String: Any]) -> Never {
    let d = try! JSONSerialization.data(withJSONObject: o, options: [.sortedKeys, .withoutEscapingSlashes])
    print(String(data: d, encoding: .utf8)!)
    exit(o["error"] == nil ? 0 : 1)
}

func fail(_ s: String) -> Never { out(["error": s]) }

var args = Array(CommandLine.arguments.dropFirst())
guard let command = args.first else { fail("USAGE") }
args.removeFirst()
var opts: [String: String] = [:]
var flags = Set<String>()
while !args.isEmpty {
    let k = args.removeFirst()
    if k == "--paper" {
        flags.insert(k)
        continue
    }
    guard ["--home", "--code", "--to", "--value", "--data", "--qr", "--summary"].contains(k), !args.isEmpty else { fail("USAGE") }
    opts[k] = args.removeFirst()
}
let home = opts["--home"].map { URL(fileURLWithPath: $0) } ?? FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent(".byx-local-service/custody")

// MARK: arquivos (0600)

func file(_ n: String) -> URL { home.appendingPathComponent(n) }

func save(_ n: String, _ data: Data) {
    try? FileManager.default.createDirectory(at: home, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
    try? FileManager.default.removeItem(at: file(n))
    guard FileManager.default.createFile(atPath: file(n).path, contents: data, attributes: [.posixPermissions: 0o600]) else { fail("CANNOT_WRITE_" + n) }
}

func loadJSON(_ n: String) -> [String: Any]? {
    (try? Data(contentsOf: file(n))).flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
}

func saveJSON(_ n: String, _ o: [String: Any]) { save(n, try! JSONSerialization.data(withJSONObject: o, options: [.sortedKeys, .prettyPrinted])) }

// MARK: carteira de gás (TESTE)

func gasKey() -> [UInt8] {
    if let hex = try? String(contentsOf: file("testnet-gas.key"), encoding: .utf8), let k = SafeWebAuthn.hexBytes(hex.trimmingCharacters(in: .whitespacesAndNewlines)),
       Secp256k1.isValidPrivateKey(k) {
        return k
    }
    var k = [UInt8](repeating: 0, count: 32)
    repeat {
        guard SecRandomCopyBytes(kSecRandomDefault, 32, &k) == errSecSuccess else { fail("NO_RANDOM") }
    } while !Secp256k1.isValidPrivateKey(k)
    save("testnet-gas.key", Data(SafeWebAuthn.hex(Data(k)).utf8))
    return k
}

func address(_ k: [UInt8]) -> String { try! Secp256k1.address(Secp256k1.publicKey(k)) }

func eth(_ u: U256) -> String { u.formatted(decimals: 18) }

/// Envia uma transação da carteira de gás (TESTE), espera o recibo e devolve o hash.
func send(to: String?, data: Data, value: U256 = .zero, label: String) throws -> String {
    let k = gasKey()
    let from = address(k)
    let nonce = UInt64(try Rpc.uint("eth_getTransactionCount", [from, "pending"]).decimal)!
    let price = try Rpc.uint("eth_gasPrice", [])
    var est: [String: Any] = ["from": from, "data": "0x" + SafeWebAuthn.hex(data), "value": "0x" + (value.isZero ? "0" : String(SafeWebAuthn.hex(Data(value.bytes)).drop(while: { $0 == "0" })))]
    if let t = to { est["to"] = t }
    let gas = UInt64(try Rpc.uint("eth_estimateGas", [est]).decimal)! * 13 / 10 + 20_000
    let maxFee = U256(decimal: String(UInt64(price.decimal)! * 2))!
    // Ethereum Sepolia precisa de gorjeta; a Arbitrum ignora
    let tip = Rpc.net == .ethSepolia ? U256(decimal: String(UInt64(price.decimal)! / 2 + 1))! : .zero
    let tx = EthTx1559(chainId: Rpc.chainId, nonce: nonce, maxPriorityFeePerGas: tip, maxFeePerGas: maxFee, gas: gas, to: to, value: value, data: [UInt8](data))
    let raw = try tx.signed(priv: k)
    let hash = try Rpc.hexString("eth_sendRawTransaction", ["0x" + SafeWebAuthn.hex(Data(raw))])
    FileHandle.standardError.write(Data("\(label): enviada \(hash), esperando…\n".utf8))
    for _ in 0..<180 {
        if let r = try Rpc.call("eth_getTransactionReceipt", [hash]) as? [String: Any] {
            guard (r["status"] as? String) == "0x1" else { throw Rpc.Failure(description: "\(label): REVERTED \(hash)") }
            return hash
        }
        Thread.sleep(forTimeInterval: 1)
    }
    throw Rpc.Failure(description: "\(label): no receipt \(hash)")
}

func hasCode(_ a: String) throws -> Bool { try Rpc.hexString("eth_getCode", [a, "latest"]).count > 2 }

// MARK: donos

func macKey() -> PairCode {
    guard let k = try? EnclaveKeyStore(dir: home).publicKey() else { fail("NO_MAC_KEY") }
    return PairCode(role: "A", publicKey: k)
}

func signerAddress(_ p: PairCode) throws -> String {
    let d = try Rpc.ethCall(to: signerFactory, data: Abi.call("getSigner(uint256,uint256,uint176)", [.uint(U256(hex: p.x)!), .uint(U256(hex: p.y)!), .uint(verifiers)]))
    return Abi.addressAt(d)
}

func ensureSigner(_ p: PairCode, _ label: String) throws -> String {
    let a = try signerAddress(p)
    if try !hasCode(a) {
        _ = try send(to: signerFactory, data: Abi.call("createSigner(uint256,uint256,uint176)", [.uint(U256(hex: p.x)!), .uint(U256(hex: p.y)!), .uint(verifiers)]), label: label)
    }
    return a
}

func safeState() -> [String: Any] {
    guard let s = loadJSON("testnet-safe.json"), s["safe"] is String else { fail("NO_SAFE") }
    return s
}

func owners(_ safe: String) throws -> [String] {
    let d = try Rpc.ethCall(to: safe, data: Abi.selector("getOwners()"))
    let n = Int(U256(word: d.subdata(in: 32..<64))!.decimal)!
    return (0..<n).map { Abi.addressAt(d, 2 + $0) }
}

// MARK: assinaturas do Safe

/// Uma assinatura de dono para o Safe: P-256 (contrato, v=0 + dados) ou papel (ECDSA r,s,v).
struct OwnerSig {
    let owner: String
    let contractData: Data?
    let rsv: Data?
}

func p256Sig(owner: String, r: String, s: String) -> OwnerSig {
    let auth = Data(SafeWebAuthn.authenticatorData())
    let data = Abi.encode([.bytes(auth), .bytes(Data(SafeWebAuthn.clientDataFields.utf8)), .uint(U256(hex: r)!), .uint(U256(hex: s)!)])
    return OwnerSig(owner: owner.lowercased(), contractData: data, rsv: nil)
}

func pack(_ sigs: [OwnerSig]) -> Data {
    let sorted = sigs.sorted { $0.owner < $1.owner }
    var head = Data(), tail = Data()
    for s in sorted {
        if let d = s.contractData {
            head += Abi.addr(s.owner) + Abi.word(U256(UInt64(65 * sorted.count + tail.count))) + Data([0])
            tail += Abi.word(U256(UInt64(d.count))) + d
        } else {
            head += s.rsv!
        }
    }
    return head + tail
}

func readWords() -> [String] {
    FileHandle.standardError.write(Data("Digite as 24 palavras do papel (não aparecem na tela) e Enter:\n".utf8))
    var t = termios()
    tcgetattr(STDIN_FILENO, &t)
    let saved = t
    t.c_lflag &= ~tcflag_t(ECHO)
    tcsetattr(STDIN_FILENO, TCSANOW, &t)
    let line = readLine() ?? ""
    var back = saved
    tcsetattr(STDIN_FILENO, TCSANOW, &back)
    return line.split(whereSeparator: { $0 == " " || $0 == "\t" }).map { String($0).lowercased() }
}

// MARK: comandos

/// Entrada oficial da ponte da Arbitrum Sepolia na Ethereum Sepolia (bridge() = 0x38f918d0…33a9, conferido em 2026-12-06).
let arbSepoliaInbox = "0xaae29b0366299461418f5324a79afc425be5ae21"

// Confirmação local (fase 4b): assina o desafio do serviço com a chave A do Mac. Não toca a rede nem o Safe; serve para o serviço exigir Touch ID
// antes de trocar o endereço de devolução da carteira REAL do bot.
if command == "confirm" {
    guard let c = opts["--code"], c.count == 64, SafeWebAuthn.hexBytes(c.lowercased()) != nil else { fail("USAGE") }
    do {
        let signer = try EnclaveKeyStore(dir: home).signer(reason: Reason.text(summary: opts["--summary"] ?? "", challengeHex: c))
        let s = try ChallengeSigner.sign(challengeHex: c, with: signer)
        out(["challenge": s.challenge, "x": s.x, "y": s.y, "r": s.r, "s": s.s, "authenticatorData": s.authenticatorData, "clientDataFields": s.clientDataFields])
    } catch {
        fail("NOT_CONFIRMED")
    }
}

do {
    if command == "bridge" { Rpc.net = .ethSepolia }
    try Rpc.checkChain()
    switch command {
    case "bridge":
        let a = address(gasKey())
        let bal = try Rpc.uint("eth_getBalance", [a, "latest"])
        // deixa 0,005 ETH de teste na Ethereum Sepolia para a taxa da ponte
        guard let reserve = U256(decimal: "5000000000000000"), Secp256k1.cmp(Secp256k1.fromBytes(bal.bytes), Secp256k1.fromBytes(reserve.bytes)) > 0 else { fail("NOT_ENOUGH_SEPOLIA_ETH") }
        let amount = U256(bytes: Secp256k1.toBytes(Secp256k1.subb(Secp256k1.fromBytes(bal.bytes), Secp256k1.fromBytes(reserve.bytes)).0))
        let h = try send(to: arbSepoliaInbox, data: Abi.selector("depositEth()"), value: amount, label: "ponte para a Arbitrum Sepolia")
        out(["tx": h, "amountEth": eth(amount), "note": "chega na Arbitrum Sepolia em ~10-20 min"])

    case "gas":
        let a = address(gasKey())
        out(["network": "Arbitrum Sepolia (TESTE)", "address": a, "balanceEth": eth(try Rpc.uint("eth_getBalance", [a, "latest"]))])

    case "owners":
        guard let c = opts["--code"], let o = try? Qr.decode(OwnersCode.self, c), o.iphone.role == "B", SafeTx.isAddress(o.paper) else { fail("BAD_CODE") }
        let paired = try PairingStore(dir: home).iphone()
        guard try o.iphone.publicKey().rawRepresentation == paired.rawRepresentation else { fail("NOT_THE_PAIRED_IPHONE") }
        saveJSON("testnet-owners.json", ["iphoneX": o.iphone.x, "iphoneY": o.iphone.y, "paper": o.paper])
        out(["ok": true, "paper": o.paper])

    case "deploy":
        guard let o = loadJSON("testnet-owners.json"), let ix = o["iphoneX"] as? String, let iy = o["iphoneY"] as? String, let paper = o["paper"] as? String else {
            fail("NO_OWNERS")
        }
        let a = macKey()
        let b = try Qr.decode(PairCode.self, "{\"v\":1,\"kind\":\"pair\",\"role\":\"B\",\"x\":\"\(ix)\",\"y\":\"\(iy)\"}")
        let signerA = try ensureSigner(a, "assinante A (Mac)")
        let signerB = try ensureSigner(b, "assinante B (iPhone)")
        let list = [signerA, signerB, paper.lowercased()]
        let setup = Abi.call("setup(address[],uint256,address,bytes,address,address,uint256,address)",
                             [.addresses(list), .uint(U256(2)), .address(SafeTx.zeroAddress), .bytes(Data()), .address(fallbackHandler),
                              .address(SafeTx.zeroAddress), .uint(.zero), .address(SafeTx.zeroAddress)])
        let create = Abi.call("createProxyWithNonce(address,bytes,uint256)", [.address(singleton), .bytes(setup), .uint(.zero)])
        let predicted = Abi.addressAt(try Rpc.ethCall(to: proxyFactory, data: create, from: address(gasKey())))
        if try !hasCode(predicted) {
            _ = try send(to: proxyFactory, data: create, label: "Safe 2 de 3")
        }
        let got = try owners(predicted)
        guard Set(got.map { $0.lowercased() }) == Set(list) else { fail("OWNERS_MISMATCH") }
        saveJSON("testnet-safe.json", ["safe": predicted, "signerA": signerA, "signerB": signerB, "paper": paper.lowercased(), "chainId": 421614])
        out(["safe": predicted, "owners": got, "threshold": 2])

    case "fund":
        // carteira de gás (TESTE) → Safe: só para os testes terem saldo
        let st = safeState()
        guard let v = U256(decimal: opts["--value"] ?? "") else { fail("USAGE") }
        let h = try send(to: st["safe"] as? String, data: Data(), value: v, label: "ETH de teste para o Safe")
        out(["tx": h, "valueEth": eth(v)])

    case "status":
        let safe = safeState()["safe"] as! String
        let th = try Rpc.ethCall(to: safe, data: Abi.selector("getThreshold()"))
        let nonce = try Rpc.ethCall(to: safe, data: Abi.selector("nonce()"))
        let st = safeState()
        var pending: Any = NSNull()
        if let t = try? String(contentsOf: file("testnet-pending.json"), encoding: .utf8), let r = try? Qr.decode(SignRequest.self, t), let h = try? r.tx.hash() {
            pending = ["hash": SafeWebAuthn.hex(h), "nonce": r.tx.nonce]
        }
        out(["safe": safe, "chainId": 421614, "network": "Arbitrum Sepolia (TESTE)", "owners": try owners(safe), "threshold": U256(word: th)!.decimal,
             "nonce": U256(word: nonce)!.decimal, "balanceEth": eth(try Rpc.uint("eth_getBalance", [safe, "latest"])),
             "gas": address(gasKey()), "gasEth": eth(try Rpc.uint("eth_getBalance", [address(gasKey()), "latest"])),
             "signerA": st["signerA"] ?? NSNull(), "signerB": st["signerB"] ?? NSNull(), "paper": st["paper"] ?? NSNull(),
             "iphonePaired": PairingStore(dir: home).exists(), "pending": pending])

    case "request", "swap-iphone":
        var st = safeState()
        let safe = st["safe"] as! String
        var to = opts["--to"] ?? ""
        var data = opts["--data"] ?? "0x"
        var summary = "pedido para o iPhone"
        if command == "swap-iphone" {
            guard let c = opts["--code"], let p = try? Qr.decode(PairCode.self, c), p.role == "B", (try? p.publicKey()) != nil else { fail("BAD_CODE") }
            let oldB = (st["signerB"] as! String).lowercased()
            let newB = try ensureSigner(p, "assinante do iPhone NOVO")
            let list = try owners(safe).map { $0.lowercased() }
            guard let i = list.firstIndex(of: oldB) else { fail("OLD_IPHONE_NOT_OWNER") }
            let prev = i == 0 ? sentinel : list[i - 1]
            to = safe
            data = "0x" + SafeWebAuthn.hex(Abi.call("swapOwner(address,address,address)", [.address(prev), .address(oldB), .address(newB)]))
            st["pendingNewB"] = ["signer": newB, "x": p.x, "y": p.y]
            summary = "trocar o iPhone dono do Safe"
        }
        guard SafeTx.isAddress(to) else { fail("USAGE") }
        let nonce = U256(word: try Rpc.ethCall(to: safe, data: Abi.selector("nonce()")))!.decimal
        let tx = SafeTx(chainId: 421614, safe: safe, to: to, value: opts["--value"] ?? "0", data: data, nonce: nonce)
        let h = SafeWebAuthn.hex(try tx.hash())
        // o hash local tem de bater com o do contrato
        let onchain = try Rpc.ethCall(to: safe, data: Abi.call("getTransactionHash(address,uint256,bytes,uint8,uint256,uint256,uint256,address,address,uint256)",
                                                               [.address(tx.to), .uint(U256(decimal: tx.value)!), .bytes(try SafeTx.bytes(tx.data)), .uint(.zero), .uint(.zero),
                                                                .uint(.zero), .uint(.zero), .address(SafeTx.zeroAddress), .address(SafeTx.zeroAddress), .uint(U256(decimal: nonce)!)]))
        guard SafeWebAuthn.hex(onchain) == h else { fail("HASH_MISMATCH") }
        let signer = try EnclaveKeyStore(dir: home).signer(reason: Reason.text(summary: summary, challengeHex: h))
        let s = try ChallengeSigner.sign(challengeHex: h, with: signer)
        let req = Qr.encode(SignRequest(tx: tx, r: s.r, s: s.s))
        save("testnet-pending.json", Data(req.utf8))
        saveJSON("testnet-safe.json", st)
        if let q = opts["--qr"] { try QrImage.write(req, to: URL(fileURLWithPath: q)) }
        let m = try QrImage.matrix(req)
        out(["hash": h, "request": req, "qr": ["n": m.n, "bits": m.bits], "summary": summary, "to": tx.to, "valueWei": tx.value, "nonce": nonce])

    case "exec":
        var st = safeState()
        let safe = st["safe"] as! String
        guard let reqText = try? String(contentsOf: file("testnet-pending.json"), encoding: .utf8), let req = try? Qr.decode(SignRequest.self, reqText) else { fail("NO_PENDING") }
        let hash = try req.tx.hash()
        guard Qr.verify(hash: hash, r: req.r, s: req.s, key: try EnclaveKeyStore(dir: home).publicKey()) else { fail("BAD_MAC_SIGNATURE") }
        var sigs = [p256Sig(owner: st["signerA"] as! String, r: req.r, s: req.s)]
        if flags.contains("--paper") {
            var words = readWords()
            defer { words = [] }
            // diz ONDE está o problema, sem nunca mostrar as palavras
            if words.count != 24 { fail("PAPER_WORD_COUNT_\(words.count)_EXPECTED_24") }
            let unknown = words.enumerated().filter { !Bip39.words.contains($0.element) }.map { String($0.offset + 1) }
            if !unknown.isEmpty { fail("PAPER_WORDS_NOT_IN_LIST_AT_POSITIONS_" + unknown.joined(separator: "_")) }
            do { try Bip39.validate(words) } catch { fail("PAPER_CHECKSUM_FAILED_ORDER_OR_A_SIMILAR_WORD_IS_WRONG") }
            var k = try Bip32.derive(seed: Bip39.seed(words))
            defer { k = [] }
            guard address(k).lowercased() == (st["paper"] as! String).lowercased() else { fail("NOT_THE_PAPER_OWNER") }
            let sig = try Secp256k1.sign(hash: [UInt8](hash), priv: k)
            sigs.append(OwnerSig(owner: (st["paper"] as! String).lowercased(), contractData: nil, rsv: Data(sig.r + sig.s + [27 + sig.recId])))
        } else if let c = opts["--code"], let ps = try? Qr.decode(PaperSignResponse.self, c), ps.kind == "papersig" {
            // papel assinado no iPhone: confere quem REALMENTE assinou (ecrecover) contra o dono C
            guard ps.hash == SafeWebAuthn.hex(hash) else { fail("OTHER_TRANSACTION") }
            guard (try? ps.signer().lowercased()) == (st["paper"] as! String).lowercased() else { fail("NOT_THE_PAPER_OWNER") }
            sigs.append(OwnerSig(owner: (st["paper"] as! String).lowercased(), contractData: nil,
                                 rsv: Data(SafeWebAuthn.hexBytes(ps.r)! + SafeWebAuthn.hexBytes(ps.s)! + [UInt8(ps.v)])))
        } else {
            guard let c = opts["--code"], let resp = try? Qr.decode(SignResponse.self, c), resp.hash == SafeWebAuthn.hex(hash) else { fail("OTHER_TRANSACTION") }
            guard Qr.verify(hash: hash, r: resp.r, s: resp.s, key: try PairingStore(dir: home).iphone()) else { fail("BAD_IPHONE_SIGNATURE") }
            sigs.append(p256Sig(owner: st["signerB"] as! String, r: resp.r, s: resp.s))
        }
        let tx = req.tx
        let call = Abi.call("execTransaction(address,uint256,bytes,uint8,uint256,uint256,uint256,address,address,bytes)",
                            [.address(tx.to), .uint(U256(decimal: tx.value)!), .bytes(try SafeTx.bytes(tx.data)), .uint(.zero), .uint(.zero), .uint(.zero), .uint(.zero),
                             .address(SafeTx.zeroAddress), .address(SafeTx.zeroAddress), .bytes(pack(sigs))])
        // simula antes: se o Safe recusaria, nada é enviado
        let sim = try Rpc.ethCall(to: safe, data: call, from: address(gasKey()))
        guard sim.count == 32, sim.last == 1 else { fail("SIMULATION_FAILED") }
        let txHash = try send(to: safe, data: call, label: "execução no Safe")
        try? FileManager.default.removeItem(at: file("testnet-pending.json"))
        var extra: [String: Any] = [:]
        if let nb = st["pendingNewB"] as? [String: String], try owners(safe).map({ $0.lowercased() }).contains(nb["signer"]!.lowercased()) {
            // a troca entrou: o Mac passa a confiar no iPhone novo
            st["signerB"] = nb["signer"]
            st.removeValue(forKey: "pendingNewB")
            saveJSON("testnet-safe.json", st)
            try? FileManager.default.removeItem(at: file("iphone-b.pub"))
            try PairingStore(dir: home).save(try Qr.decode(PairCode.self, "{\"v\":1,\"kind\":\"pair\",\"role\":\"B\",\"x\":\"\(nb["x"]!)\",\"y\":\"\(nb["y"]!)\"}").publicKey())
            extra["iphoneSwapped"] = true
        }
        out(["ok": true, "tx": txHash, "owners": try owners(safe)].merging(extra) { a, _ in a })

    default:
        fail("USAGE")
    }
} catch {
    fail("\(error)")
}
