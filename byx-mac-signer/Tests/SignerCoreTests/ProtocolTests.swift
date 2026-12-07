import CryptoKit
import Foundation
import XCTest
@testable import SignerCore

final class ProtocolTests: XCTestCase {
    let mac = SoftwareSigner()
    let safe = "0x29fcb43b46531bca003ddc8fcb67ffe91900c762"

    func testTypeHashesAndSelectorsMatchTheSafeContract() {
        XCTAssertEqual(SafeWebAuthn.hex(SafeTx.domainTypeHash), "47e79534a245952e8b16893a336b85a3d9ea9fa8c573f3d803afb92a79469218")
        XCTAssertEqual(SafeWebAuthn.hex(SafeTx.safeTxTypeHash), "bb8310d486368db6bd6f849402fdd73ad53d316b5a4b2644ad6efe0f941286d8")
        for (sig, sel) in [("transfer(address,uint256)", Review.selTransfer), ("addOwnerWithThreshold(address,uint256)", Review.selAddOwner),
                           ("removeOwner(address,address,uint256)", Review.selRemoveOwner), ("swapOwner(address,address,address)", Review.selSwapOwner),
                           ("changeThreshold(uint256)", Review.selThreshold)] {
            XCTAssertEqual(SafeWebAuthn.hex(Keccak256.hash(Data(sig.utf8)).prefix(4)), sel, sig)
        }
    }

    /// Vetor tirado da PRÓPRIA rede: Safe L2 1.4.1 na Arbitrum, getTransactionHash(...) via eth_call em 2026-12-06.
    func testSafeTxHashMatchesTheContractOnArbitrum() throws {
        let tx = SafeTx(chainId: 42161, safe: safe, to: "0x1111111111111111111111111111111111111111", value: "12345",
                        data: "0xa9059cbb" + String(repeating: "0", count: 24) + String(repeating: "22", count: 20) + String(format: "%064x", 5_000_000), nonce: "7")
        XCTAssertEqual(SafeWebAuthn.hex(try tx.hash()), "15fc6e90841bc24655c89b1b18cee07e9c2d88a6f0b963db0b72ea6b2b865faa")
    }

    func testU256() {
        XCTAssertEqual(U256(decimal: "115792089237316195423570985008687907853269984665640564039457584007913129639935")?.decimal,
                       "115792089237316195423570985008687907853269984665640564039457584007913129639935")
        XCTAssertNil(U256(decimal: "115792089237316195423570985008687907853269984665640564039457584007913129639936"))
        XCTAssertNil(U256(decimal: "-1"))
        XCTAssertEqual(U256(decimal: "1234500")!.formatted(decimals: 6), "1.2345")
        XCTAssertEqual(U256(decimal: "5")!.formatted(decimals: 18), "0.000000000000000005")
        XCTAssertEqual(U256(decimal: "2000000")!.formatted(decimals: 6), "2")
    }

    private func request(_ tx: SafeTx, signer: P256Signer? = nil) throws -> SignRequest {
        let s = try ChallengeSigner.sign(challengeHex: SafeWebAuthn.hex(try tx.hash()), with: signer ?? mac)
        return SignRequest(tx: tx, r: s.r, s: s.s)
    }

    func testAUsdcTransferOnTheTestNetworkIsExplainedFromTheFieldsOnly() throws {
        let usdc = "0x75faf114eafb1bdbe2f0316df893fd58ce46aa4d"
        let to = "0x" + String(repeating: "ab", count: 20)
        let tx = SafeTx(chainId: 421614, safe: safe, to: usdc, data: "0xa9059cbb" + String(repeating: "0", count: 24) + String(repeating: "ab", count: 20)
                        + String(format: "%064x", 12_500_000), nonce: "3")
        let req = try request(tx)
        // ida e volta pelo QR
        let back = try Qr.decode(SignRequest.self, Qr.encode(req))
        XCTAssertEqual(back, req)
        let r = try Review.review(back, macKey: mac.publicKey, allowedChains: [421614], pairedSafe: nil)
        XCTAssertEqual(r.network, "Arbitrum Sepolia (TESTE)")
        XCTAssertEqual(r.action, "Enviar 12.5 USDC (teste)")
        XCTAssertEqual(r.lines, ["Para: \(to)", "Token: \(usdc)", "Nonce do Safe: 3"])
        XCTAssertEqual(r.hash, SafeWebAuthn.hex(try tx.hash()))
    }

    func testEverythingOutsideTheRulesIsRefused() throws {
        let base = SafeTx(chainId: 421614, safe: safe, to: "0x" + String(repeating: "cd", count: 20), value: "1000000000000000", nonce: "0")
        XCTAssertNoThrow(try Review.review(try request(base), macKey: mac.publicKey, allowedChains: [421614], pairedSafe: safe))
        func refused(_ tx: SafeTx, _ why: Review.Refusal, chains: Set<Int> = [421614], paired: String? = nil, signer: P256Signer? = nil, file: StaticString = #filePath, line: UInt = #line) throws {
            XCTAssertThrowsError(try Review.review(try request(tx, signer: signer), macKey: mac.publicKey, allowedChains: chains, pairedSafe: paired), file: file, line: line) {
                XCTAssertEqual($0 as? Review.Refusal, why, file: file, line: line)
            }
        }
        var t = base
        t.chainId = 42161
        try refused(t, .network) // 2b: rede real ainda não
        try refused(base, .safe, paired: "0x" + String(repeating: "99", count: 20))
        t = base
        t.operation = 1
        try refused(t, .delegateCall)
        t = base
        t.gasPrice = "1"
        try refused(t, .gasRefund)
        t = base
        t.refundReceiver = "0x" + String(repeating: "66", count: 20)
        try refused(t, .gasRefund)
        t = base
        t.value = "0"
        t.data = "0x095ea7b3" + String(repeating: "0", count: 128) // approve: não sabemos explicar → não assina
        try refused(t, .unknownCall)
        t = base
        t.data = "0xa9059cbb" + String(repeating: "0", count: 128) // transferência COM ETH junto
        try refused(t, .unknownCall)
        try refused(base, .badMacSignature, signer: SoftwareSigner()) // pedido não aprovado pelo Mac pareado
        // pedido adulterado depois da assinatura do Mac
        var req = try request(base)
        req = SignRequest(tx: { var x = base; x.to = "0x" + String(repeating: "ee", count: 20); return x }(), r: req.r, s: req.s)
        XCTAssertThrowsError(try Review.review(req, macKey: mac.publicKey, allowedChains: [421614], pairedSafe: nil)) { XCTAssertEqual($0 as? Review.Refusal, .badMacSignature) }
    }

    func testOwnerChangesAreExplained() throws {
        let newOwner = String(repeating: "0", count: 24) + String(repeating: "77", count: 20)
        let tx = SafeTx(chainId: 421614, safe: safe, to: safe, data: "0x0d582f13" + newOwner + String(format: "%064x", 2), nonce: "1")
        let r = try Review.review(try request(tx), macKey: mac.publicKey, allowedChains: [421614], pairedSafe: safe)
        XCTAssertEqual(r.action, "Adicionar dono ao Safe")
        XCTAssertEqual(r.lines.prefix(2), ["Novo dono: 0x" + String(repeating: "77", count: 20), "Assinaturas exigidas: 2"])
    }

    func testPairCodesAndResponsesRoundTrip() throws {
        let p = PairCode(role: "B", publicKey: mac.publicKey)
        XCTAssertEqual(try Qr.decode(PairCode.self, Qr.encode(p)).publicKey().rawRepresentation, mac.publicKey.rawRepresentation)
        XCTAssertThrowsError(try Qr.decode(PairCode.self, "{\"v\":1,\"kind\":\"pair\",\"role\":\"Z\",\"x\":\"00\",\"y\":\"00\"}").publicKey())
        let hash = try SafeTx(chainId: 421614, safe: safe, to: safe, nonce: "0").hash()
        let s = try ChallengeSigner.sign(challengeHex: SafeWebAuthn.hex(hash), with: mac)
        let resp = try Qr.decode(SignResponse.self, Qr.encode(SignResponse(hash: SafeWebAuthn.hex(hash), r: s.r, s: s.s)))
        XCTAssertTrue(Qr.verify(hash: hash, r: resp.r, s: resp.s, key: mac.publicKey))
        XCTAssertFalse(Qr.verify(hash: hash, r: resp.r, s: SafeWebAuthn.hex(Data(SafeWebAuthn.subtract(SafeWebAuthn.n, SafeWebAuthn.hexBytes(resp.s)!))), key: mac.publicKey))
        XCTAssertThrowsError(try Qr.decode(SignRequest.self, String(repeating: "x", count: 5000)))
    }
}

#if os(macOS)
final class QrMatrixTests: XCTestCase {
    /// A matriz que o painel desenha: n×n módulos, com os três quadrados de posição nos cantos (escuros na borda de cada um).
    func testMatrixHasFinderPatternsInThreeCorners() throws {
        let m = try QrImage.matrix(String(repeating: "x", count: 700))
        XCTAssertGreaterThanOrEqual(m.n, 21)
        let bytes = SafeWebAuthn.hexBytes(m.bits)!
        XCTAssertEqual(bytes.count, (m.n * m.n + 7) / 8)
        func dark(_ x: Int, _ y: Int) -> Bool { let i = y * m.n + x; return bytes[i / 8] & (0x80 >> UInt8(i % 8)) != 0 }
        // encontra a margem: primeiro módulo escuro da diagonal
        let q = (0..<m.n).first { dark($0, $0) }!
        for (x, y) in [(q, q), (m.n - 1 - q, q), (q, m.n - 1 - q)] { XCTAssertTrue(dark(x, y), "finder corner at \(x),\(y)") }
        XCTAssertFalse(dark(m.n - 1 - q, m.n - 1 - q) && dark(m.n - 2 - q, m.n - 1 - q) && dark(m.n - 1 - q, m.n - 2 - q) && dark(m.n - 7 - q, m.n - 1 - q),
                       "no finder pattern bottom-right")
    }
}
#endif
