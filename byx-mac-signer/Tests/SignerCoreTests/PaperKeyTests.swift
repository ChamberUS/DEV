import CryptoKit
import Foundation
import XCTest
@testable import SignerCore

final class PaperKeyTests: XCTestCase {
    func testWordlistIsTheOfficialOne() {
        let file = Bip39.words.joined(separator: "\n") + "\n"
        XCTAssertEqual(Bip39.words.count, 2048)
        XCTAssertEqual(SafeWebAuthn.hex(Data(SHA256.hash(data: Data(file.utf8)))), "2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda")
    }

    func testGeneratorPointAndAddressOfKeyOne() throws {
        let one = [UInt8](repeating: 0, count: 31) + [1]
        let pub = try Secp256k1.publicKey(one)
        XCTAssertEqual(SafeWebAuthn.hex(Data(pub.prefix(32))), "79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")
        XCTAssertEqual(Secp256k1.address(pub), "0x7E5F4552091A69125d5DfCb7b8C2659029395Bdf")
        XCTAssertThrowsError(try Secp256k1.publicKey(Secp256k1.nBytes))
    }

    /// Vetores oficiais BIP39 (Trezor) e o mnemônico público do Hardhat (endereço conhecido no mundo todo).
    func testBip39AndBip32Vectors() throws {
        let abandon = Bip39.mnemonic(entropy: [UInt8](repeating: 0, count: 16))
        XCTAssertEqual(abandon.joined(separator: " "), "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about")
        XCTAssertEqual(SafeWebAuthn.hex(Data(Bip39.seed(abandon, passphrase: "TREZOR"))),
                       "c55257c360c07c72029aebc1b53c05ed0362ada38ead3e3e9efa3708e53495531f09a6987599d18264c1e1c92f2cf141630c7a3c4ab7c81b2f001698e7463b04")
        XCTAssertEqual(Bip39.mnemonic(entropy: [UInt8](repeating: 0, count: 32)).last, "art")
        let hardhat = "test test test test test test test test test test test junk".split(separator: " ").map(String.init)
        XCTAssertEqual(try Bip32.address(mnemonic: hardhat), "0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266")
    }

    func testValidationCatchesTyposAndSwaps() throws {
        let m = Bip39.mnemonic(entropy: (0..<32).map { UInt8($0 * 7 & 0xff) })
        XCTAssertEqual(m.count, 24)
        XCTAssertNoThrow(try Bip39.validate(m))
        var typo = m
        typo[5] = "zzz"
        XCTAssertThrowsError(try Bip39.validate(typo)) { XCTAssertEqual($0 as? Bip39.MnemonicError, .badWord) }
        var swapped = m
        swapped.swapAt(0, 1)
        if swapped != m { XCTAssertThrowsError(try Bip39.validate(swapped)) }
        XCTAssertThrowsError(try Bip39.validate(Array(m.prefix(23)))) { XCTAssertEqual($0 as? Bip39.MnemonicError, .badLength) }
        XCTAssertEqual(try Bip39.generate().count, 24)
    }

    func testSignaturesRecoverToTheSigner() throws {
        let key = [UInt8](SHA256.hash(data: Data("byx test key".utf8)))
        let pub = try Secp256k1.publicKey(key)
        for i in 0..<5 {
            let h = [UInt8](Keccak256.hash(Data("msg \(i)".utf8)))
            let s = try Secp256k1.sign(hash: h, priv: key)
            XCTAssertLessThanOrEqual(Secp256k1.cmp(Secp256k1.fromBytes(s.s), Secp256k1.halfN), 0, "low s")
            XCTAssertEqual(try Secp256k1.recover(hash: h, r: s.r, s: s.s, recId: s.recId), pub)
            XCTAssertNotEqual(try? Secp256k1.recover(hash: h, r: s.r, s: s.s, recId: s.recId ^ 1), pub)
            XCTAssertEqual(try Secp256k1.sign(hash: h, priv: key).r, s.r, "deterministic (RFC 6979)")
        }
    }

    func testRlpVectors() {
        XCTAssertEqual(Rlp.bytes(Array("dog".utf8)).encoded, [0x83, 0x64, 0x6f, 0x67])
        XCTAssertEqual(Rlp.list([.bytes(Array("cat".utf8)), .bytes(Array("dog".utf8))]).encoded, [0xc8, 0x83, 0x63, 0x61, 0x74, 0x83, 0x64, 0x6f, 0x67])
        XCTAssertEqual(Rlp.uint(UInt64(0)).encoded, [0x80])
        XCTAssertEqual(Rlp.uint(UInt64(15)).encoded, [0x0f])
        XCTAssertEqual(Rlp.uint(UInt64(1024)).encoded, [0x82, 0x04, 0x00])
        XCTAssertEqual(Rlp.bytes([UInt8](repeating: 0x61, count: 56)).encoded.prefix(2), [0xb8, 56])
    }

    func testPaperSignatureRecoversToThePaperAddress() throws {
        let hardhat = "test test test test test test test test test test test junk".split(separator: " ").map(String.init)
        let h = [UInt8](Keccak256.hash(Data("safe tx".utf8)))
        let r = try PaperSigner.sign(words: hardhat, hash: h)
        XCTAssertEqual(r.address, "0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266")
        let back = try Qr.decode(PaperSignResponse.self, Qr.encode(r))
        XCTAssertEqual(try back.signer(), r.address)
        let forged = PaperSignResponse(hash: back.hash, r: back.r, s: back.s, v: back.v, address: "0x" + String(repeating: "1", count: 40))
        XCTAssertNotEqual(try forged.signer(), forged.address, "the claimed address is never trusted")
        XCTAssertEqual(PaperSigner.suggestions("aba"), ["abandon"])
        XCTAssertEqual(PaperSigner.suggestions("zo"), ["zone", "zoo"])
        XCTAssertEqual(PaperSigner.suggestions(""), [])
    }
}
