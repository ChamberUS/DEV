import CryptoKit
import Foundation

/// A chave pública do OUTRO aparelho pareado (no Mac: a do iPhone, dono B; no iPhone: a do Mac, dono A), lida uma vez do QR do iPhone. Trocar exige apagar o arquivo de propósito.
public struct PairingStore {
    public enum PairError: Error, Equatable {
        case alreadyPaired, notPaired
    }

    let file: URL

    /// No Mac guarda "iphone-b.pub"; no iPhone, "paired-mac-a.pub".
    public init(dir: URL, name: String = "iphone-b.pub") {
        file = dir.appendingPathComponent(name)
    }

    public func save(_ key: P256.Signing.PublicKey) throws {
        guard !FileManager.default.fileExists(atPath: file.path) else { throw PairError.alreadyPaired }
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        guard FileManager.default.createFile(atPath: file.path, contents: Data(SafeWebAuthn.hex(key.rawRepresentation).utf8), attributes: [.posixPermissions: 0o600]) else {
            throw PairError.notPaired
        }
    }

    public func exists() -> Bool {
        FileManager.default.fileExists(atPath: file.path)
    }

    public func iphone() throws -> P256.Signing.PublicKey {
        guard let hex = try? String(contentsOf: file, encoding: .utf8), let b = SafeWebAuthn.hexBytes(hex.trimmingCharacters(in: .whitespacesAndNewlines)) else {
            throw PairError.notPaired
        }
        return try P256.Signing.PublicKey(rawRepresentation: Data(b))
    }
}
