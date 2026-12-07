import CryptoKit
import Foundation
import LocalAuthentication
import Security

/// Dono A (Mac, Touch ID) ou B (iPhone, Face ID) do Safe: chave P-256 criada DENTRO do Secure Enclave do aparelho. No disco fica só a referência cifrada (inútil em outro aparelho) e a
/// chave pública. Regra de acesso: Touch ID com as digitais cadastradas HOJE (cadastrar outra invalida a chave), só com o Mac desbloqueado,
/// nunca sai deste aparelho (sem iCloud, sem backup). Não há senha alternativa: sem Touch ID, sem assinatura.
public final class EnclaveKeyStore {
    public enum StoreError: Error, Equatable {
        case noSecureEnclave
        case keyExists
        case noKey
        case keyMismatch
        case unsafePath
    }

    let dir: URL
    let name: String
    var blob: URL { dir.appendingPathComponent(name + ".se") }
    var pub: URL { dir.appendingPathComponent(name + ".pub") }

    /// name: "mac-a" no Mac (dono A), "iphone-b" no iPhone (dono B).
    public init(dir: URL, name: String = "mac-a") {
        self.dir = dir
        self.name = name
    }

    public func exists() -> Bool {
        FileManager.default.fileExists(atPath: blob.path)
    }

    public func publicKey() throws -> P256.Signing.PublicKey {
        try checkPaths()
        guard exists(), let hex = try? String(contentsOf: pub, encoding: .utf8), let raw = SafeWebAuthn.hexBytes(hex.trimmingCharacters(in: .whitespacesAndNewlines)) else {
            throw StoreError.noKey
        }
        return try P256.Signing.PublicKey(rawRepresentation: Data(raw))
    }

    /// Cria a chave uma única vez. Uma segunda chamada é recusada: trocar o dono A é feito no Safe (com o iPhone + papel), nunca aqui por cima.
    public func create() throws -> P256.Signing.PublicKey {
        guard SecureEnclave.isAvailable else { throw StoreError.noSecureEnclave }
        try checkPaths()
        guard !exists() else { throw StoreError.keyExists }
        var err: Unmanaged<CFError>?
        guard let access = SecAccessControlCreateWithFlags(nil, kSecAttrAccessibleWhenUnlockedThisDeviceOnly, [.privateKeyUsage, .biometryCurrentSet], &err) else {
            throw err!.takeRetainedValue() as Error
        }
        let key = try SecureEnclave.P256.Signing.PrivateKey(compactRepresentable: false, accessControl: access)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        try write(key.dataRepresentation, to: blob)
        try write(Data(SafeWebAuthn.hex(key.publicKey.rawRepresentation).utf8), to: pub)
        return key.publicKey
    }

    /// Abre a chave para UMA assinatura; o Touch ID aparece com `reason` quando ela for usada.
    public func signer(reason: String) throws -> P256Signer {
        guard SecureEnclave.isAvailable else { throw StoreError.noSecureEnclave }
        let expected = try publicKey()
        let ctx = LAContext()
        ctx.localizedReason = reason
        ctx.touchIDAuthenticationAllowableReuseDuration = 0
        let key = try SecureEnclave.P256.Signing.PrivateKey(dataRepresentation: try Data(contentsOf: blob), authenticationContext: ctx)
        guard key.publicKey.rawRepresentation == expected.rawRepresentation else { throw StoreError.keyMismatch }
        return EnclaveSigner(key: key)
    }

    private func write(_ data: Data, to url: URL) throws {
        guard FileManager.default.createFile(atPath: url.path, contents: data, attributes: [.posixPermissions: 0o600]) else {
            throw StoreError.unsafePath
        }
    }

    /// Nem a pasta nem os arquivos podem ser atalhos (symlink): ninguém troca a chave pública por outra apontando para fora.
    private func checkPaths() throws {
        for u in [dir, blob, pub] {
            if let t = try? FileManager.default.attributesOfItem(atPath: u.path)[.type] as? FileAttributeType, t == .typeSymbolicLink {
                throw StoreError.unsafePath
            }
        }
    }
}

struct EnclaveSigner: P256Signer {
    let key: SecureEnclave.P256.Signing.PrivateKey
    var publicKey: P256.Signing.PublicKey { key.publicKey }
    func sign(_ message: Data) throws -> P256.Signing.ECDSASignature { try key.signature(for: message) }
}

public enum Reason {
    /// Texto do Touch ID: o resumo vindo do serviço (limpo e curto) + o começo e o fim do desafio, para conferir com o iPhone.
    public static func text(summary: String, challengeHex: String) -> String {
        let clean = String(summary.unicodeScalars.filter { $0.properties.isAlphabetic || $0.properties.numericType != nil || " .,:;-$%/()#".unicodeScalars.contains($0) }.prefix(100))
        let c = challengeHex.lowercased()
        return "assinar \(clean.isEmpty ? "uma transação" : clean) · \(c.prefix(6))…\(c.suffix(4))"
    }
}

public enum SecureEnclaveInfo {
    public static var available: Bool { SecureEnclave.isAvailable }
}
