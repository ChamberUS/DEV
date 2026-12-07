import Foundation

/// Número de 256 bits (big-endian), só o necessário: ler decimal/hex, escrever decimal.
public struct U256: Equatable {
    public let bytes: [UInt8] // 32

    public static let zero = U256(bytes: [UInt8](repeating: 0, count: 32))

    public init(bytes: [UInt8]) {
        self.bytes = bytes
    }

    public init?(decimal s: String) {
        guard !s.isEmpty, s.count <= 78, s.allSatisfy({ $0.isASCII && $0.isNumber }) else { return nil }
        var b = [UInt8](repeating: 0, count: 32)
        for ch in s {
            var carry = Int(ch.asciiValue! - 48)
            for i in stride(from: 31, through: 0, by: -1) {
                let v = Int(b[i]) * 10 + carry
                b[i] = UInt8(v & 0xff)
                carry = v >> 8
            }
            if carry != 0 { return nil } // passou de 2^256
        }
        bytes = b
    }

    public init?(word: Data) {
        guard word.count == 32 else { return nil }
        bytes = [UInt8](word)
    }

    public var isZero: Bool { bytes.allSatisfy { $0 == 0 } }

    public var decimal: String {
        var b = bytes
        var digits: [Character] = []
        while !b.allSatisfy({ $0 == 0 }) {
            var rem = 0
            for i in 0..<32 {
                let v = rem << 8 | Int(b[i])
                b[i] = UInt8(v / 10)
                rem = v % 10
            }
            digits.append(Character(String(rem)))
        }
        return digits.isEmpty ? "0" : String(digits.reversed())
    }

    /// "1234500" com 6 casas → "1.2345"
    public func formatted(decimals: Int) -> String {
        let d = decimal
        guard decimals > 0 else { return d }
        let padded = String(repeating: "0", count: max(0, decimals + 1 - d.count)) + d
        let cut = padded.index(padded.endIndex, offsetBy: -decimals)
        var frac = String(padded[cut...])
        while frac.hasSuffix("0") { frac.removeLast() }
        return frac.isEmpty ? String(padded[..<cut]) : "\(padded[..<cut]).\(frac)"
    }
}

/// Transação do Safe (v1.3/1.4.1) e o hash EIP-712 que os donos assinam. O iPhone recalcula isto sozinho a partir dos campos.
public struct SafeTx: Codable, Equatable {
    public var chainId: Int
    public var safe: String
    public var to: String
    public var value: String // wei, decimal
    public var data: String // 0x…
    public var operation: Int
    public var safeTxGas: String
    public var baseGas: String
    public var gasPrice: String
    public var gasToken: String
    public var refundReceiver: String
    public var nonce: String

    public static let zeroAddress = "0x0000000000000000000000000000000000000000"

    public init(chainId: Int, safe: String, to: String, value: String = "0", data: String = "0x", nonce: String) {
        self.chainId = chainId
        self.safe = safe.lowercased()
        self.to = to.lowercased()
        self.value = value
        self.data = data.lowercased()
        operation = 0
        safeTxGas = "0"
        baseGas = "0"
        gasPrice = "0"
        gasToken = SafeTx.zeroAddress
        refundReceiver = SafeTx.zeroAddress
        self.nonce = nonce
    }

    public static let domainTypeHash = Keccak256.hash(Data("EIP712Domain(uint256 chainId,address verifyingContract)".utf8))
    public static let safeTxTypeHash = Keccak256.hash(Data(
        "SafeTx(address to,uint256 value,bytes data,uint8 operation,uint256 safeTxGas,uint256 baseGas,uint256 gasPrice,address gasToken,address refundReceiver,uint256 nonce)".utf8))

    public enum TxError: Error, Equatable {
        case badField(String)
    }

    public func hash() throws -> Data {
        var domain = SafeTx.domainTypeHash
        domain.append(try SafeTx.uint(String(chainId), "chainId"))
        domain.append(try SafeTx.address(safe, "safe"))
        var body = SafeTx.safeTxTypeHash
        body.append(try SafeTx.address(to, "to"))
        body.append(try SafeTx.uint(value, "value"))
        body.append(Keccak256.hash(try SafeTx.bytes(data)))
        body.append(try SafeTx.uint(String(operation), "operation"))
        body.append(try SafeTx.uint(safeTxGas, "safeTxGas"))
        body.append(try SafeTx.uint(baseGas, "baseGas"))
        body.append(try SafeTx.uint(gasPrice, "gasPrice"))
        body.append(try SafeTx.address(gasToken, "gasToken"))
        body.append(try SafeTx.address(refundReceiver, "refundReceiver"))
        body.append(try SafeTx.uint(nonce, "nonce"))
        var m = Data([0x19, 0x01])
        m.append(Keccak256.hash(domain))
        m.append(Keccak256.hash(body))
        return Keccak256.hash(m)
    }

    static func uint(_ s: String, _ name: String) throws -> Data {
        guard let v = U256(decimal: s) else { throw TxError.badField(name) }
        return Data(v.bytes)
    }

    public static func isAddress(_ s: String) -> Bool {
        s.count == 42 && s.hasPrefix("0x") && SafeWebAuthn.hexBytes(String(s.dropFirst(2)).lowercased()) != nil
    }

    static func address(_ s: String, _ name: String) throws -> Data {
        guard isAddress(s) else { throw TxError.badField(name) }
        return Data(repeating: 0, count: 12) + Data(SafeWebAuthn.hexBytes(String(s.dropFirst(2)).lowercased())!)
    }

    public static func bytes(_ s: String) throws -> Data {
        guard s.hasPrefix("0x"), let b = SafeWebAuthn.hexBytes(String(s.dropFirst(2)).lowercased()) else { throw TxError.badField("data") }
        return Data(b)
    }
}
