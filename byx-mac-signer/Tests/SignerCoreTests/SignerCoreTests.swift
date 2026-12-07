import CryptoKit
import Foundation
import XCTest
@testable import SignerCore

final class SignerCoreTests: XCTestCase {
    func testClientDataAndAuthenticatorDataFollowTheSafeLayout() {
        let challenge = Data(repeating: 0xff, count: 32)
        XCTAssertEqual(SafeWebAuthn.base64url(challenge), "__________________________________________8")
        XCTAssertEqual(SafeWebAuthn.clientDataJSON(challenge: challenge),
                       "{\"type\":\"webauthn.get\",\"challenge\":\"__________________________________________8\",\"origin\":\"https://byx.local\",\"crossOrigin\":false}")
        let a = SafeWebAuthn.authenticatorData()
        XCTAssertEqual(a.count, 37)
        XCTAssertEqual(a.prefix(32), Data(SHA256.hash(data: Data("byx.local".utf8))))
        XCTAssertEqual(a[32], 0x05, "user present + user verified")
        XCTAssertEqual(SafeWebAuthn.signingMessage(challenge: challenge).count, 69)
    }

    func testHighSIsFlippedToLowSAndStaysValid() throws {
        let key = P256.Signing.PrivateKey()
        let msg = Data("byx".utf8)
        // procura uma assinatura com s alto (metade das vezes)
        var raw = Data()
        repeat {
            raw = try key.signature(for: msg).rawRepresentation
        } while SafeWebAuthn.compare([UInt8](raw.suffix(32)), SafeWebAuthn.halfN) <= 0
        let low = SafeWebAuthn.lowS(raw)
        XCTAssertEqual(low.prefix(32), raw.prefix(32))
        XCTAssertLessThanOrEqual(SafeWebAuthn.compare([UInt8](low.suffix(32)), SafeWebAuthn.halfN), 0)
        XCTAssertTrue(key.publicKey.isValidSignature(try P256.Signing.ECDSASignature(rawRepresentation: low), for: msg))
        XCTAssertEqual(SafeWebAuthn.lowS(low), low, "low s stays as is")
    }

    func testSignedChallengeVerifiesOverTheSafeMessageAlwaysWithLowS() throws {
        let signer = SoftwareSigner()
        for i in 0..<20 {
            let c = String(format: "%064x", i + 1)
            let out = try ChallengeSigner.sign(challengeHex: c, with: signer)
            XCTAssertEqual(out.challenge, c)
            let sig = try P256.Signing.ECDSASignature(rawRepresentation: Data(SafeWebAuthn.hexBytes(out.r + out.s)!))
            XCTAssertTrue(signer.publicKey.isValidSignature(sig, for: SafeWebAuthn.signingMessage(challenge: Data(SafeWebAuthn.hexBytes(c)!))))
            XCTAssertLessThanOrEqual(SafeWebAuthn.compare(SafeWebAuthn.hexBytes(out.s)!, SafeWebAuthn.halfN), 0)
            XCTAssertEqual(out.x + out.y, SafeWebAuthn.hex(signer.publicKey.rawRepresentation))
        }
    }

    func testBadChallengesAreRefused() {
        for c in ["", "00", String(repeating: "g", count: 64), String(repeating: "0", count: 66)] {
            XCTAssertThrowsError(try ChallengeSigner.sign(challengeHex: c, with: SoftwareSigner())) { XCTAssertEqual($0 as? SignerError, .badChallenge) }
        }
    }

    func testAStoreWithoutAKeyNeverSignsAndRefusesSymlinks() throws {
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let store = EnclaveKeyStore(dir: tmp)
        XCTAssertFalse(store.exists())
        XCTAssertThrowsError(try store.publicKey()) { XCTAssertEqual($0 as? EnclaveKeyStore.StoreError, .noKey) }
        let link = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
        try FileManager.default.createSymbolicLink(at: link, withDestinationURL: tmp)
        XCTAssertThrowsError(try EnclaveKeyStore(dir: link).publicKey()) { XCTAssertEqual($0 as? EnclaveKeyStore.StoreError, .unsafePath) }
    }

    func testTouchIdReasonIsCleanAndShowsTheChallengeEnds() {
        let r = Reason.text(summary: "enviar 10 USDC para 0xabc\n\u{202E}evil", challengeHex: String(repeating: "a", count: 60) + "1234")
        XCTAssertFalse(r.contains("\n"))
        XCTAssertFalse(r.contains("\u{202E}"))
        XCTAssertTrue(r.hasSuffix("· aaaaaa…1234"))
    }

    func testNoNetworkCodeInTheSigner() throws {
        // vale para o Mac (Sources) E para o app do iPhone (ios/BYXSigner): Mac ↔ iPhone só por QR
        let pkg = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let files = ["Sources", "ios/BYXSigner"].flatMap { d in
            FileManager.default.enumerator(at: pkg.appendingPathComponent(d), includingPropertiesForKeys: nil)!.compactMap { $0 as? URL }.filter { $0.pathExtension == "swift" }
        }.filter { !$0.path.contains("/byx-safe-tool/") }
        XCTAssertGreaterThanOrEqual(files.count, 10)
        // a ferramenta do Safe (2c) é a ÚNICA com rede, e só fala com o nó oficial da rede de TESTE
        let rpc = try String(contentsOf: pkg.appendingPathComponent("Sources/byx-safe-tool/Rpc.swift"), encoding: .utf8)
        XCTAssertTrue(rpc.contains("URL(string: \"https://sepolia-rollup.arbitrum.io/rpc\")!"))
        XCTAssertTrue(rpc.contains("URL(string: \"https://ethereum-sepolia-rpc.publicnode.com\")!"))
        XCTAssertEqual(rpc.components(separatedBy: "https://").count, 3, "two TEST hosts only")
        XCTAssertTrue(rpc.contains("self == .arbSepolia ? 421614 : 11155111"), "test chain ids only")
        for f in files {
            let text = try String(contentsOf: f, encoding: .utf8)
            for banned in ["import Network", "URLSession", "URLRequest", "socket(", "NWConnection", "CFStream", "kSecAttrSynchronizable", "exportKey"] {
                XCTAssertFalse(text.contains(banned), "\(f.lastPathComponent) must not contain \(banned)")
            }
            // as 24 palavras só existem em PaperKey (gerar/conferir) e na tela do papel no iPhone; e ali nunca são gravadas, copiadas ou enviadas
            let paperFiles = ["PaperKey.swift", "PaperKeyView.swift", "PaperEntryView.swift", "Bip39Words.swift"]
            if !paperFiles.contains(f.lastPathComponent) {
                XCTAssertFalse(text.lowercased().contains("mnemonic"), "\(f.lastPathComponent) must not handle the paper words")
            } else {
                for banned in ["write(", "createFile", "UserDefaults", "SecItemAdd", "UIPasteboard", "NSPasteboard", "print(", "NSLog", "os_log", "Logger("] {
                    XCTAssertFalse(text.contains(banned), "\(f.lastPathComponent) must never store or copy the paper words (\(banned))")
                }
            }
        }
    }
}
