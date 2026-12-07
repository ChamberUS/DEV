import CryptoKit
import Foundation

/// O que passa entre o Mac e o iPhone, SEMPRE por QR (câmera), nunca por rede:
///   pareamento  Mac → iPhone  {"v":1,"kind":"pair","role":"A","x","y"}   (iPhone guarda a chave pública do Mac)
///               iPhone → Mac  {"v":1,"kind":"pair","role":"B","x","y"}   (Mac guarda a do iPhone)
///   pedido      Mac → iPhone  {"v":1,"kind":"sign","tx":{…SafeTx…},"r","s"}  r,s = assinatura A (Touch ID) do MESMO hash
///   resposta    iPhone → Mac  {"v":1,"kind":"sig","hash","r","s"}          r,s = assinatura B (Face ID)
/// authenticatorData e clientDataFields são fixos (SafeWebAuthn), por isso não viajam.
public struct PairCode: Codable, Equatable {
    public var v = 1
    public var kind = "pair"
    public let role: String
    public let x: String
    public let y: String

    public init(role: String, publicKey: P256.Signing.PublicKey) {
        self.role = role
        let raw = publicKey.rawRepresentation
        x = SafeWebAuthn.hex(raw.prefix(32))
        y = SafeWebAuthn.hex(raw.suffix(32))
    }

    public func publicKey() throws -> P256.Signing.PublicKey {
        guard v == 1, kind == "pair", ["A", "B"].contains(role), let b = SafeWebAuthn.hexBytes(x + y), b.count == 64 else { throw QrError.bad }
        return try P256.Signing.PublicKey(rawRepresentation: Data(b))
    }
}

/// iPhone → Mac depois do papel: chave do iPhone (B) + endereço do papel (C), para o Mac montar o Safe 2 de 3.
public struct OwnersCode: Codable, Equatable {
    public var v = 1
    public var kind = "owners"
    public let iphone: PairCode
    public let paper: String

    public init(iphone: PairCode, paper: String) {
        self.iphone = iphone
        self.paper = paper
    }
}

public struct SignRequest: Codable, Equatable {
    public var v = 1
    public var kind = "sign"
    public let tx: SafeTx
    public let r: String
    public let s: String

    public init(tx: SafeTx, r: String, s: String) {
        self.tx = tx
        self.r = r
        self.s = s
    }
}

public struct SignResponse: Codable, Equatable {
    public var v = 1
    public var kind = "sig"
    public let hash: String
    public let r: String
    public let s: String

    public init(hash: String, r: String, s: String) {
        self.hash = hash
        self.r = r
        self.s = s
    }
}

/// iPhone → Mac quando quem assina é o PAPEL: assinatura ECDSA (r, s, v) e o endereço que as palavras controlam (o Mac confere recuperando).
public struct PaperSignResponse: Codable, Equatable {
    public var v1 = 1
    public var kind = "papersig"
    public let hash: String
    public let r: String
    public let s: String
    public let v: Int
    public let address: String

    public init(hash: String, r: String, s: String, v: Int, address: String) {
        self.hash = hash
        self.r = r
        self.s = s
        self.v = v
        self.address = address
    }

    /// Endereço que REALMENTE assinou (ecrecover), sem confiar no campo `address`.
    public func signer() throws -> String {
        guard v == 27 || v == 28, let h = SafeWebAuthn.hexBytes(hash), let rb = SafeWebAuthn.hexBytes(r), let sb = SafeWebAuthn.hexBytes(s), h.count == 32, rb.count == 32, sb.count == 32 else {
            throw QrError.bad
        }
        return Secp256k1.address(try Secp256k1.recover(hash: h, r: rb, s: sb, recId: UInt8(v - 27)))
    }
}

public enum QrError: Error, Equatable {
    case bad
}

public enum Qr {
    public static func encode<T: Encodable>(_ v: T) -> String {
        let e = JSONEncoder()
        e.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        return String(data: try! e.encode(v), encoding: .utf8)!
    }

    public static func decode<T: Decodable>(_ type: T.Type, _ s: String) throws -> T {
        guard s.utf8.count <= 4096, let d = s.data(using: .utf8), let v = try? JSONDecoder().decode(type, from: d) else { throw QrError.bad }
        return v
    }

    /// Confere uma assinatura (r,s) feita no formato do Safe sobre `hash` pela chave `key`. Exige s baixo, como o Safe.
    public static func verify(hash: Data, r: String, s: String, key: P256.Signing.PublicKey) -> Bool {
        guard r.count == 64, s.count == 64, let raw = SafeWebAuthn.hexBytes((r + s).lowercased()),
              SafeWebAuthn.compare([UInt8](raw.suffix(32)), SafeWebAuthn.halfN) <= 0,
              let sig = try? P256.Signing.ECDSASignature(rawRepresentation: Data(raw)) else { return false }
        return key.isValidSignature(sig, for: SafeWebAuthn.signingMessage(challenge: hash))
    }
}

/// O que o iPhone mostra antes do Face ID, montado SÓ a partir dos campos (nunca de um texto vindo do Mac). Qualquer coisa fora do que ele sabe
/// explicar é recusada: chamada desconhecida, delegatecall, reembolso de gás, outra rede, Safe diferente do pareado.
public struct Review: Equatable {
    public let network: String
    public let safe: String
    public let action: String
    public let lines: [String]
    public let hash: String

    public static let networks: [Int: String] = [421614: "Arbitrum Sepolia (TESTE)", 42161: "Arbitrum"]
    /// token (minúsculo) por rede → (símbolo, casas)
    public static let tokens: [Int: [String: (String, Int)]] = [
        42161: ["0xaf88d065e77c8cc2239327c5edb3a432268e5831": ("USDC", 6), "0x82af49447d8a07e3bd95bd0d56f35241523fbab1": ("WETH", 18),
                "0xfd086bc7cd5c481dcc9c85ebe478a1c0b69fcbb9": ("USDT0", 6)],
        421614: ["0x75faf114eafb1bdbe2f0316df893fd58ce46aa4d": ("USDC (teste)", 6), "0x980b62da83eff3d4576c647993b0c1d7faf17c73": ("WETH (teste)", 18)],
    ]

    public enum Refusal: Error, Equatable {
        case network, safe, delegateCall, gasRefund, unknownCall, badFields, badMacSignature
    }

    public static let selTransfer = "a9059cbb"
    public static let selAddOwner = "0d582f13"
    public static let selRemoveOwner = "f8dc5dd9"
    public static let selSwapOwner = "e318b52b"
    public static let selThreshold = "694e80c3"

    /// `allowedChains`: na etapa 2b só a rede de teste. `pairedSafe`: nil enquanto o Safe não existe (2b), depois o endereço fixo.
    public static func review(_ req: SignRequest, macKey: P256.Signing.PublicKey, allowedChains: Set<Int>, pairedSafe: String?) throws -> Review {
        let tx = req.tx
        guard allowedChains.contains(tx.chainId), let net = networks[tx.chainId] else { throw Refusal.network }
        guard let hash = try? tx.hash() else { throw Refusal.badFields }
        if let p = pairedSafe, p.lowercased() != tx.safe.lowercased() { throw Refusal.safe }
        guard tx.operation == 0 else { throw Refusal.delegateCall }
        guard [tx.safeTxGas, tx.baseGas, tx.gasPrice].allSatisfy({ $0 == "0" }), tx.gasToken == SafeTx.zeroAddress, tx.refundReceiver == SafeTx.zeroAddress else {
            throw Refusal.gasRefund
        }
        // o Mac precisa ter aprovado com Touch ID ESTE mesmo hash (o iPhone só aceita pedidos do Mac pareado)
        guard Qr.verify(hash: hash, r: req.r, s: req.s, key: macKey) else { throw Refusal.badMacSignature }
        let data = try SafeTx.bytes(tx.data)
        let value = U256(decimal: tx.value)!
        var action: String
        var lines: [String] = []
        let sel = SafeWebAuthn.hex(data.prefix(4))
        func addr(_ i: Int) -> String { "0x" + SafeWebAuthn.hex(data.subdata(in: (4 + 32 * i + 12)..<(4 + 32 * (i + 1)))) }
        func word(_ i: Int) -> U256 { U256(word: data.subdata(in: (4 + 32 * i)..<(4 + 32 * (i + 1))))! }
        func isAddrWord(_ i: Int) -> Bool { data.subdata(in: (4 + 32 * i)..<(4 + 32 * i + 12)).allSatisfy { $0 == 0 } }
        if data.isEmpty {
            action = "Enviar \(value.formatted(decimals: 18)) ETH"
            lines.append("Para: \(tx.to)")
        } else if !value.isZero {
            throw Refusal.unknownCall
        } else if sel == selTransfer, data.count == 68, isAddrWord(0) {
            let token = tokens[tx.chainId]?[tx.to]
            let amount = word(1)
            action = token.map { "Enviar \(amount.formatted(decimals: $0.1)) \($0.0)" } ?? "Enviar \(amount.decimal) unidades de um token DESCONHECIDO"
            lines.append("Para: \(addr(0))")
            lines.append("Token: \(tx.to)")
        } else if tx.to == tx.safe, sel == selAddOwner, data.count == 68, isAddrWord(0) {
            action = "Adicionar dono ao Safe"
            lines += ["Novo dono: \(addr(0))", "Assinaturas exigidas: \(word(1).decimal)"]
        } else if tx.to == tx.safe, sel == selRemoveOwner, data.count == 100, isAddrWord(0), isAddrWord(1) {
            action = "Remover dono do Safe"
            lines += ["Removido: \(addr(1))", "Assinaturas exigidas: \(word(2).decimal)"]
        } else if tx.to == tx.safe, sel == selSwapOwner, data.count == 100, isAddrWord(0), isAddrWord(1), isAddrWord(2) {
            action = "Trocar dono do Safe"
            lines += ["Sai: \(addr(1))", "Entra: \(addr(2))"]
        } else if tx.to == tx.safe, sel == selThreshold, data.count == 36 {
            action = "Mudar assinaturas exigidas"
            lines.append("Novo mínimo: \(word(0).decimal)")
        } else {
            throw Refusal.unknownCall
        }
        lines.append("Nonce do Safe: \(tx.nonce)")
        return Review(network: net, safe: tx.safe, action: action, lines: lines, hash: SafeWebAuthn.hex(hash))
    }
}
