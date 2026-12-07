import Foundation

/// RLP e transação EIP-1559 (tipo 2), assinada com secp256k1. Na 2c só a rede de TESTE usa isto (carteira de gás de teste e o papel).
public indirect enum Rlp {
    case bytes([UInt8])
    case list([Rlp])

    public static func uint(_ v: U256) -> Rlp {
        .bytes(Array(v.bytes.drop(while: { $0 == 0 })))
    }

    public static func uint(_ v: UInt64) -> Rlp {
        var b: [UInt8] = []
        var x = v
        while x > 0 {
            b.insert(UInt8(x & 0xff), at: 0)
            x >>= 8
        }
        return .bytes(b)
    }

    static func length(_ n: Int, _ offset: UInt8) -> [UInt8] {
        if n <= 55 { return [offset + UInt8(n)] }
        var b: [UInt8] = []
        var x = n
        while x > 0 {
            b.insert(UInt8(x & 0xff), at: 0)
            x >>= 8
        }
        return [offset + 55 + UInt8(b.count)] + b
    }

    public var encoded: [UInt8] {
        switch self {
        case .bytes(let b):
            return b.count == 1 && b[0] < 0x80 ? b : Rlp.length(b.count, 0x80) + b
        case .list(let items):
            let payload = items.flatMap { $0.encoded }
            return Rlp.length(payload.count, 0xc0) + payload
        }
    }
}

public struct EthTx1559 {
    public var chainId: UInt64
    public var nonce: UInt64
    public var maxPriorityFeePerGas: U256
    public var maxFeePerGas: U256
    public var gas: UInt64
    public var to: String? // nil = criação de contrato
    public var value: U256
    public var data: [UInt8]

    public init(chainId: UInt64, nonce: UInt64, maxPriorityFeePerGas: U256, maxFeePerGas: U256, gas: UInt64, to: String?, value: U256 = .zero, data: [UInt8]) {
        self.chainId = chainId
        self.nonce = nonce
        self.maxPriorityFeePerGas = maxPriorityFeePerGas
        self.maxFeePerGas = maxFeePerGas
        self.gas = gas
        self.to = to
        self.value = value
        self.data = data
    }

    func fields() throws -> [Rlp] {
        var toBytes: [UInt8] = []
        if let t = to {
            guard SafeTx.isAddress(t) else { throw SafeTx.TxError.badField("to") }
            toBytes = SafeWebAuthn.hexBytes(String(t.dropFirst(2)).lowercased())!
        }
        return [.uint(chainId), .uint(nonce), .uint(maxPriorityFeePerGas), .uint(maxFeePerGas), .uint(gas), .bytes(toBytes), .uint(value), .bytes(data), .list([])]
    }

    public func signingHash() throws -> [UInt8] {
        [UInt8](Keccak256.hash(Data([0x02] + Rlp.list(try fields()).encoded)))
    }

    /// Transação assinada, pronta para eth_sendRawTransaction.
    public func signed(priv: [UInt8]) throws -> [UInt8] {
        let sig = try Secp256k1.sign(hash: try signingHash(), priv: priv)
        let all = try fields() + [.uint(UInt64(sig.recId)), .bytes(Array(sig.r.drop(while: { $0 == 0 }))), .bytes(Array(sig.s.drop(while: { $0 == 0 })))]
        return [0x02] + Rlp.list(all).encoded
    }
}

extension U256 {
    public init(_ v: UInt64) {
        var b = [UInt8](repeating: 0, count: 32)
        for i in 0..<8 { b[31 - i] = UInt8((v >> UInt64(8 * i)) & 0xff) }
        self.init(bytes: b)
    }

    public init?(hex: String) {
        var h = hex.hasPrefix("0x") ? String(hex.dropFirst(2)) : hex
        guard !h.isEmpty, h.count <= 64 else { return nil }
        if h.count % 2 == 1 { h = "0" + h }
        guard let b = SafeWebAuthn.hexBytes(h.lowercased()) else { return nil }
        self.init(bytes: [UInt8](repeating: 0, count: 32 - b.count) + b)
    }
}
