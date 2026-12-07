import CommonCrypto
import CryptoKit
import Foundation
import Security

/// Dono C do Safe: a chave de PAPEL. 24 palavras BIP39 (padrão das carteiras), caminho m/44'/60'/0'/0/0 (o mesmo do MetaMask e afins),
/// então o papel pode ser usado em qualquer carteira se o BYX não existir mais. As palavras aparecem UMA vez e nunca são salvas.
public enum Bip39 {
    public enum MnemonicError: Error, Equatable {
        case badWord, badChecksum, badLength
    }

    public static var words: [String] { Bip39Words.all }

    /// 24 palavras a partir de 32 bytes de entropia (o iPhone usa o gerador seguro do sistema).
    public static func mnemonic(entropy: [UInt8]) -> [String] {
        precondition([16, 32].contains(entropy.count))
        let check = [UInt8](SHA256.hash(data: entropy))
        var bits: [UInt8] = []
        for b in entropy {
            for j in 0..<8 { bits.append((b >> UInt8(7 - j)) & 1) }
        }
        for j in 0..<(entropy.count / 4) { bits.append((check[0] >> UInt8(7 - j)) & 1) }
        var out: [String] = []
        var i = 0
        while i < bits.count {
            var idx = 0
            for j in i..<(i + 11) { idx = idx << 1 | Int(bits[j]) }
            out.append(words[idx])
            i += 11
        }
        return out
    }

    public static func generate() throws -> [String] {
        var e = [UInt8](repeating: 0, count: 32)
        guard SecRandomCopyBytes(kSecRandomDefault, 32, &e) == errSecSuccess else { throw MnemonicError.badLength }
        return mnemonic(entropy: e)
    }

    /// Confere palavras e soma de verificação (pega palavra errada ou trocada de lugar na hora de recuperar).
    public static func validate(_ m: [String]) throws {
        guard [12, 24].contains(m.count) else { throw MnemonicError.badLength }
        var bits: [UInt8] = []
        for w in m {
            guard let i = words.firstIndex(of: w.lowercased()) else { throw MnemonicError.badWord }
            bits += (0..<11).map { UInt8((i >> (10 - $0)) & 1) }
        }
        let entBits = m.count * 11 * 32 / 33
        let entropy = stride(from: 0, to: entBits, by: 8).map { i in bits[i..<(i + 8)].reduce(UInt8(0)) { $0 << 1 | $1 } }
        guard mnemonic(entropy: entropy) == m.map({ $0.lowercased() }) else { throw MnemonicError.badChecksum }
    }

    public static func seed(_ m: [String], passphrase: String = "") -> [UInt8] {
        let pwd = Array(m.joined(separator: " ").decomposedStringWithCompatibilityMapping.utf8)
        let salt = Array(("mnemonic" + passphrase).decomposedStringWithCompatibilityMapping.utf8)
        var out = [UInt8](repeating: 0, count: 64)
        let rc = pwd.withUnsafeBufferPointer { p in
            p.baseAddress!.withMemoryRebound(to: Int8.self, capacity: pwd.count) { pp in
                CCKeyDerivationPBKDF(CCPBKDFAlgorithm(kCCPBKDF2), pp, pwd.count, salt, salt.count, CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA512), 2048, &out, 64)
            }
        }
        precondition(rc == kCCSuccess)
        return out
    }
}

public enum Bip32 {
    static let hardened: UInt32 = 0x8000_0000
    /// m/44'/60'/0'/0/0
    public static let ethPath: [UInt32] = [44 | hardened, 60 | hardened, 0 | hardened, 0, 0]

    static func hmac512(_ key: [UInt8], _ data: [UInt8]) -> [UInt8] {
        [UInt8](HMAC<SHA512>.authenticationCode(for: data, using: SymmetricKey(data: key)))
    }

    public static func derive(seed: [UInt8], path: [UInt32] = ethPath) throws -> [UInt8] {
        var i = hmac512(Array("Bitcoin seed".utf8), seed)
        var k = Array(i[0..<32]), c = Array(i[32..<64])
        guard Secp256k1.isValidPrivateKey(k) else { throw Secp256k1.KeyError.invalidKey }
        for idx in path {
            let data: [UInt8] = idx >= hardened ? [0] + k : Secp256k1.compressed(try Secp256k1.publicKey(k))
            let be: [UInt8] = [UInt8(idx >> 24), UInt8((idx >> 16) & 0xff), UInt8((idx >> 8) & 0xff), UInt8(idx & 0xff)]
            i = hmac512(c, data + be)
            let il = Array(i[0..<32])
            guard Secp256k1.isValidPrivateKey(il) else { throw Secp256k1.KeyError.invalidKey }
            k = Secp256k1.addMod(il, k)
            guard Secp256k1.isValidPrivateKey(k) else { throw Secp256k1.KeyError.invalidKey }
            c = Array(i[32..<64])
        }
        return k
    }

    /// Endereço (EIP-55) que as palavras controlam no caminho padrão.
    public static func address(mnemonic m: [String]) throws -> String {
        try Bip39.validate(m)
        return Secp256k1.address(try Secp256k1.publicKey(try derive(seed: Bip39.seed(m))))
    }
}

/// Assinatura de um pedido do Safe com o papel (dono C, ECDSA secp256k1 direto sobre o hash da transação, v = 27/28).
/// A chave existe só durante esta chamada.
public enum PaperSigner {
    public static func sign(words: [String], hash: [UInt8]) throws -> PaperSignResponse {
        try Bip39.validate(words)
        var k = try Bip32.derive(seed: Bip39.seed(words))
        defer { k = [UInt8](repeating: 0, count: k.count) }
        let addr = Secp256k1.address(try Secp256k1.publicKey(k))
        let s = try Secp256k1.sign(hash: hash, priv: k)
        return PaperSignResponse(hash: SafeWebAuthn.hex(Data(hash)), r: SafeWebAuthn.hex(Data(s.r)), s: SafeWebAuthn.hex(Data(s.s)), v: 27 + Int(s.recId), address: addr)
    }

    /// Sugestões da lista oficial para o que já foi digitado (no máximo `limit`).
    public static func suggestions(_ prefix: String, limit: Int = 6) -> [String] {
        let p = prefix.lowercased().trimmingCharacters(in: .whitespaces)
        guard !p.isEmpty else { return [] }
        return Array(Bip39.words.filter { $0.hasPrefix(p) }.prefix(limit))
    }
}
