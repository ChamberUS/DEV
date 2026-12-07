import CryptoKit
import Foundation

/// Formato que o assinante de passkeys do Safe (WebAuthn, EIP-1271) verifica na rede:
///   clientDataJSON = {"type":"webauthn.get","challenge":"<base64url(desafio)>",<clientDataFields>}
///   mensagem       = authenticatorData || sha256(clientDataJSON)
///   assinatura P-256 (ECDSA) sobre sha256(mensagem), com s baixo (o Safe recusa s alto)
/// O desafio é o hash da transação do Safe (32 bytes). Conferir contra o código do contrato implantado antes de usar na rede (etapa 2c).
public enum SafeWebAuthn {
    public static let rpId = "byx.local"
    public static let clientDataFields = "\"origin\":\"https://byx.local\",\"crossOrigin\":false"
    /// UP (usuário presente) + UV (usuário verificado: Touch ID/Face ID).
    public static let flags: UInt8 = 0x05

    /// rpIdHash (32) || flags (1) || contador (4, zero: chave presa ao chip, sem contador).
    public static func authenticatorData() -> Data {
        var d = Data(SHA256.hash(data: Data(rpId.utf8)))
        d.append(flags)
        d.append(contentsOf: [0, 0, 0, 0])
        return d
    }

    public static func base64url(_ d: Data) -> String {
        d.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    public static func clientDataJSON(challenge: Data) -> String {
        "{\"type\":\"webauthn.get\",\"challenge\":\"\(base64url(challenge))\",\(clientDataFields)}"
    }

    public static func signingMessage(challenge: Data) -> Data {
        var m = authenticatorData()
        m.append(Data(SHA256.hash(data: Data(clientDataJSON(challenge: challenge).utf8))))
        return m
    }

    /// Ordem da curva P-256.
    static let n: [UInt8] = hexBytes("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551")!
    static let halfN: [UInt8] = hexBytes("7fffffff800000007fffffffffffffffde737d56d38bcf4279dce5617e3192a8")!

    /// r||s (64 bytes) com s trocado por n − s quando s > n/2. A assinatura continua válida (as duas formas são); só a baixa é aceita pelo Safe.
    public static func lowS(_ raw: Data) -> Data {
        precondition(raw.count == 64)
        let r = [UInt8](raw.prefix(32))
        let s = [UInt8](raw.suffix(32))
        guard compare(s, halfN) > 0 else { return raw }
        return Data(r + subtract(n, s))
    }

    static func compare(_ a: [UInt8], _ b: [UInt8]) -> Int {
        for i in 0..<32 where a[i] != b[i] {
            return a[i] < b[i] ? -1 : 1
        }
        return 0
    }

    static func subtract(_ a: [UInt8], _ b: [UInt8]) -> [UInt8] {
        var out = [UInt8](repeating: 0, count: 32)
        var borrow = 0
        for i in stride(from: 31, through: 0, by: -1) {
            var v = Int(a[i]) - Int(b[i]) - borrow
            borrow = v < 0 ? 1 : 0
            if v < 0 { v += 256 }
            out[i] = UInt8(v)
        }
        return out
    }

    public static func hexBytes(_ s: String) -> [UInt8]? {
        guard s.count % 2 == 0 else { return nil }
        var out: [UInt8] = []
        var i = s.startIndex
        while i < s.endIndex {
            let j = s.index(i, offsetBy: 2)
            guard let b = UInt8(s[i..<j], radix: 16) else { return nil }
            out.append(b)
            i = j
        }
        return out
    }

    public static func hex(_ d: Data) -> String {
        d.map { String(format: "%02x", $0) }.joined()
    }
}

/// O que sai do assinador: tudo que o serviço precisa para montar a assinatura do Safe. Nenhuma chave privada.
public struct SignedChallenge: Codable, Equatable {
    public let challenge: String
    public let x: String
    public let y: String
    public let r: String
    public let s: String
    public let authenticatorData: String
    public let clientDataFields: String
}

/// Quem assina: o Secure Enclave (produção) ou uma chave de software (só no autoteste).
public protocol P256Signer {
    var publicKey: P256.Signing.PublicKey { get }
    func sign(_ message: Data) throws -> P256.Signing.ECDSASignature
}

public enum SignerError: Error, Equatable {
    case badChallenge
    case selfCheckFailed
}

public enum ChallengeSigner {
    /// Assina o desafio no formato do Safe, normaliza s e CONFERE a própria assinatura antes de devolvê-la.
    public static func sign(challengeHex: String, with signer: P256Signer) throws -> SignedChallenge {
        guard challengeHex.count == 64, let c = SafeWebAuthn.hexBytes(challengeHex.lowercased()) else {
            throw SignerError.badChallenge
        }
        let challenge = Data(c)
        let message = SafeWebAuthn.signingMessage(challenge: challenge)
        let raw = SafeWebAuthn.lowS(try signer.sign(message).rawRepresentation)
        let sig = try P256.Signing.ECDSASignature(rawRepresentation: raw)
        guard signer.publicKey.isValidSignature(sig, for: message) else {
            throw SignerError.selfCheckFailed
        }
        let pub = signer.publicKey.rawRepresentation // x||y
        return SignedChallenge(challenge: SafeWebAuthn.hex(challenge), x: SafeWebAuthn.hex(pub.prefix(32)), y: SafeWebAuthn.hex(pub.suffix(32)),
                               r: SafeWebAuthn.hex(raw.prefix(32)), s: SafeWebAuthn.hex(raw.suffix(32)),
                               authenticatorData: SafeWebAuthn.hex(SafeWebAuthn.authenticatorData()), clientDataFields: SafeWebAuthn.clientDataFields)
    }
}

public struct SoftwareSigner: P256Signer {
    let key: P256.Signing.PrivateKey
    public init() { key = P256.Signing.PrivateKey() }
    public var publicKey: P256.Signing.PublicKey { key.publicKey }
    public func sign(_ message: Data) throws -> P256.Signing.ECDSASignature { try key.signature(for: message) }
}
