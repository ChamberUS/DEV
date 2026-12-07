import Foundation
import SignerCore

/// Únicas saídas de rede do pacote, SÓ redes de TESTE (fase 2c): a Arbitrum Sepolia (nó oficial) e, apenas para a ponte do ETH de teste vindo
/// da torneira, a Ethereum Sepolia (nó público). Nenhuma rede real.
enum Net {
    case arbSepolia, ethSepolia

    var url: URL {
        switch self {
        case .arbSepolia: return URL(string: "https://sepolia-rollup.arbitrum.io/rpc")!
        case .ethSepolia: return URL(string: "https://ethereum-sepolia-rpc.publicnode.com")!
        }
    }

    var chainId: UInt64 { self == .arbSepolia ? 421614 : 11155111 }
}

enum Rpc {
    /// Rede em uso nesta chamada do programa (padrão: Arbitrum Sepolia).
    static var net = Net.arbSepolia
    static var url: URL { net.url }
    static var chainId: UInt64 { net.chainId }
    static let methods: Set<String> = ["eth_chainId", "eth_call", "eth_getBalance", "eth_getTransactionCount", "eth_gasPrice", "eth_estimateGas",
                                       "eth_sendRawTransaction", "eth_getTransactionReceipt", "eth_getCode", "eth_maxPriorityFeePerGas"]

    struct Failure: Error, CustomStringConvertible {
        let description: String
    }

    static func call(_ method: String, _ params: [Any]) throws -> Any {
        precondition(methods.contains(method))
        var req = URLRequest(url: url, timeoutInterval: 20)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try JSONSerialization.data(withJSONObject: ["jsonrpc": "2.0", "id": 1, "method": method, "params": params])
        let sem = DispatchSemaphore(value: 0)
        var out: Result<Data, Error> = .failure(Failure(description: "NO_ANSWER"))
        URLSession.shared.dataTask(with: req) { d, _, e in
            out = d.map { .success($0) } ?? .failure(e ?? Failure(description: "NO_ANSWER"))
            sem.signal()
        }.resume()
        sem.wait()
        let obj = try JSONSerialization.jsonObject(with: try out.get()) as? [String: Any] ?? [:]
        if let e = obj["error"] as? [String: Any] {
            throw Failure(description: "\(method): \(e["message"] ?? e)" + ((e["data"] as? String).map { " data=\($0)" } ?? ""))
        }
        guard let r = obj["result"] else { throw Failure(description: "\(method): no result") }
        return r
    }

    static func hexString(_ method: String, _ params: [Any]) throws -> String {
        guard let s = try call(method, params) as? String else { throw Failure(description: "\(method): not a string") }
        return s
    }

    static func checkChain() throws {
        guard U256(hex: try hexString("eth_chainId", [])) == U256(chainId) else { throw Failure(description: "NETWORK_MISMATCH") }
    }

    static func ethCall(to: String, data: Data, from: String? = nil) throws -> Data {
        var tx: [String: Any] = ["to": to, "data": "0x" + SafeWebAuthn.hex(data)]
        if let f = from { tx["from"] = f }
        let s = try hexString("eth_call", [tx, "latest"])
        return Data(SafeWebAuthn.hexBytes(String(s.dropFirst(2))) ?? [])
    }

    static func uint(_ method: String, _ params: [Any]) throws -> U256 {
        guard let v = U256(hex: try hexString(method, params)) else { throw Failure(description: "\(method): bad number") }
        return v
    }
}

/// ABI do Solidity: só o que o Safe usa.
enum Abi {
    indirect enum Arg {
        case address(String)
        case uint(U256)
        case bytes(Data)
        case addresses([String])
    }

    static func selector(_ sig: String) -> Data { Keccak256.hash(Data(sig.utf8)).prefix(4) }

    static func word(_ u: U256) -> Data { Data(u.bytes) }

    static func addr(_ a: String) -> Data {
        Data(repeating: 0, count: 12) + Data(SafeWebAuthn.hexBytes(String(a.dropFirst(2)).lowercased())!)
    }

    static func padded(_ d: Data) -> Data { d + Data(repeating: 0, count: (32 - d.count % 32) % 32) }

    static func encode(_ args: [Arg]) -> Data {
        var head = Data(), tail = Data()
        let headSize = 32 * args.count
        for a in args {
            switch a {
            case .address(let s): head += addr(s)
            case .uint(let u): head += word(u)
            case .bytes(let d):
                head += word(U256(UInt64(headSize + tail.count)))
                tail += word(U256(UInt64(d.count))) + padded(d)
            case .addresses(let list):
                head += word(U256(UInt64(headSize + tail.count)))
                tail += word(U256(UInt64(list.count)))
                for s in list { tail += addr(s) }
            }
        }
        return head + tail
    }

    static func call(_ sig: String, _ args: [Arg]) -> Data { selector(sig) + encode(args) }

    static func addressAt(_ d: Data, _ i: Int = 0) -> String {
        "0x" + SafeWebAuthn.hex(d.subdata(in: (32 * i + 12)..<(32 * (i + 1))))
    }
}
