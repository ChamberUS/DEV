import Foundation
import XCTest
@testable import SignerCore

final class KeccakTests: XCTestCase {
    func testKnownVectors() {
        XCTAssertEqual(SafeWebAuthn.hex(Keccak256.hash(Data())), "c5d2460186f7233c927e7db2dcc703c0e500b653ca82273b7bfad8045d85a470")
        XCTAssertEqual(SafeWebAuthn.hex(Keccak256.hash(Data("abc".utf8))), "4e03657aea45a94fc7d47ba826c8d667c0d1e6e33a64a036ec44f58fa12d6c45")
        // transfer(address,uint256) → a9059cbb
        XCTAssertEqual(SafeWebAuthn.hex(Keccak256.hash(Data("transfer(address,uint256)".utf8)).prefix(4)), "a9059cbb")
        // mais de um bloco (136 bytes)
        XCTAssertEqual(SafeWebAuthn.hex(Keccak256.hash(Data(repeating: 0x61, count: 200))).count, 64)
    }
}
