import Foundation

/// Única porta de rede do app: SÓ leitura de dados públicos, em hosts fixos, sem cookies, sem chave, sem conta.
/// Quando existir a API do BYX (servidor próprio), ela substitui estes hosts aqui.
enum PublicData {
    static let hosts: Set<String> = ["api.binance.com", "ethereum-rpc.publicnode.com", "arb1.arbitrum.io", "mainnet.base.org"]

    private static let session: URLSession = {
        let c = URLSessionConfiguration.ephemeral
        c.httpCookieStorage = nil
        c.urlCache = nil
        c.timeoutIntervalForRequest = 12
        return URLSession(configuration: c)
    }()

    enum Failure: Error { case host, http, body }

    static func get(_ url: URL) async throws -> Data {
        try await send(URLRequest(url: url))
    }

    static func post(_ url: URL, json: Any) async throws -> Data {
        var r = URLRequest(url: url)
        r.httpMethod = "POST"
        r.setValue("application/json", forHTTPHeaderField: "Content-Type")
        r.httpBody = try JSONSerialization.data(withJSONObject: json)
        return try await send(r)
    }

    private static func send(_ r: URLRequest) async throws -> Data {
        guard let u = r.url, u.scheme == "https", let h = u.host, hosts.contains(h) else { throw Failure.host }
        let (data, resp) = try await session.data(for: r)
        guard (resp as? HTTPURLResponse)?.statusCode == 200, data.count <= 256 * 1024 else { throw Failure.http }
        return data
    }
}

// MARK: - Mercado (Binance, público)

struct Ticker: Identifiable {
    let symbol: String
    let name: String
    let last: Double
    let changePct: Double
    let high: Double
    let low: Double
    let volumeUsd: Double
    var id: String { symbol }
}

@MainActor
final class MarketModel: ObservableObject {
    static let pairs: [(String, String)] = [("BTCUSDT", "Bitcoin"), ("ETHUSDT", "Ethereum"), ("BNBUSDT", "BNB"), ("SOLUSDT", "Solana"),
                                            ("XRPUSDT", "XRP"), ("ARBUSDT", "Arbitrum"), ("OPUSDT", "Optimism"), ("LINKUSDT", "Chainlink")]
    @Published var tickers: [Ticker] = []
    @Published var updated: Date?
    @Published var error: String?
    private var task: Task<Void, Never>?

    func price(_ symbol: String) -> Double? { tickers.first { $0.symbol == symbol }?.last }

    func start() {
        guard task == nil else { return }
        task = Task { [weak self] in
            while !Task.isCancelled {
                await self?.refresh()
                try? await Task.sleep(nanoseconds: 15_000_000_000)
            }
        }
    }

    func stop() {
        task?.cancel()
        task = nil
    }

    func refresh() async {
        let syms = "[" + MarketModel.pairs.map { "\"\($0.0)\"" }.joined(separator: ",") + "]"
        var c = URLComponents(string: "https://api.binance.com/api/v3/ticker/24hr")!
        c.queryItems = [URLQueryItem(name: "symbols", value: syms)]
        do {
            let data = try await PublicData.get(c.url!)
            guard let arr = try JSONSerialization.jsonObject(with: data) as? [[String: Any]] else { throw PublicData.Failure.body }
            func d(_ o: [String: Any], _ k: String) -> Double { Double(o[k] as? String ?? "") ?? .nan }
            var out: [Ticker] = []
            for (sym, name) in MarketModel.pairs {
                guard let o = arr.first(where: { $0["symbol"] as? String == sym }) else { continue }
                out.append(Ticker(symbol: sym, name: name, last: d(o, "lastPrice"), changePct: d(o, "priceChangePercent"), high: d(o, "highPrice"),
                                  low: d(o, "lowPrice"), volumeUsd: d(o, "quoteVolume")))
            }
            tickers = out
            updated = Date()
            error = nil
        } catch {
            self.error = "Sem resposta da Binance. Tentando de novo."
        }
    }
}

// MARK: - Carteiras (nós públicos, só leitura)

struct EvmNetwork: Identifiable {
    enum PriceRef { case usd, eth, btc }
    struct Token { let symbol: String; let address: String; let decimals: Int; let price: PriceRef }
    let id: Int
    let name: String
    let rpc: URL
    let tokens: [Token]

    /// Mesmas listas fechadas e conferidas na cadeia do livro-razão do serviço (byx.service.ledger.EvmNet).
    static let all: [EvmNetwork] = [
        EvmNetwork(id: 1, name: "Ethereum", rpc: URL(string: "https://ethereum-rpc.publicnode.com")!, tokens: [
            Token(symbol: "USDT", address: "0xdac17f958d2ee523a2206206994597c13d831ec7", decimals: 6, price: .usd),
            Token(symbol: "USDC", address: "0xa0b86991c6218b36c1d19d4a2e9eb0ce3606eb48", decimals: 6, price: .usd),
            Token(symbol: "WETH", address: "0xc02aaa39b223fe8d0a0e5c4f27ead9083c756cc2", decimals: 18, price: .eth),
            Token(symbol: "WBTC", address: "0x2260fac5e5542a773aa44fbcfedf7c193bc2c599", decimals: 8, price: .btc)]),
        EvmNetwork(id: 42161, name: "Arbitrum", rpc: URL(string: "https://arb1.arbitrum.io/rpc")!, tokens: [
            Token(symbol: "USDT0", address: "0xfd086bc7cd5c481dcc9c85ebe478a1c0b69fcbb9", decimals: 6, price: .usd),
            Token(symbol: "USDC", address: "0xaf88d065e77c8cc2239327c5edb3a432268e5831", decimals: 6, price: .usd),
            Token(symbol: "WETH", address: "0x82af49447d8a07e3bd95bd0d56f35241523fbab1", decimals: 18, price: .eth),
            Token(symbol: "WBTC", address: "0x2f2a2543b76a4166549f7aab2e75bef0aefc5b0f", decimals: 8, price: .btc)]),
        EvmNetwork(id: 8453, name: "Base", rpc: URL(string: "https://mainnet.base.org")!, tokens: [
            Token(symbol: "USDC", address: "0x833589fcd6edb6e08f4c7c32d4f71b54bda02913", decimals: 6, price: .usd),
            Token(symbol: "WETH", address: "0x4200000000000000000000000000000000000006", decimals: 18, price: .eth),
            Token(symbol: "cbBTC", address: "0xcbb7c0000ab88b473b1f5afd9ef808440eed33bf", decimals: 8, price: .btc)]),
    ]
}

struct Watch: Codable, Identifiable, Equatable {
    let id: UUID
    var label: String
    var address: String
}

struct Holding: Identifiable {
    let network: String
    let symbol: String
    let amount: Double
    let usd: Double?
    var id: String { network + symbol }
}

@MainActor
final class WalletsModel: ObservableObject {
    static let maxWatches = 10
    @Published private(set) var watches: [Watch] = []
    @Published var holdings: [UUID: [Holding]] = [:]
    @Published var errors: [UUID: String] = [:]
    @Published var loading = false
    private let file = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("byx-watches.json")

    init() {
        if let d = try? Data(contentsOf: file), let w = try? JSONDecoder().decode([Watch].self, from: d) { watches = w }
    }

    static func normalize(_ raw: String) -> String? {
        var s = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if s.hasPrefix("ethereum:") { s = String(s.dropFirst(9)) }
        if let at = s.firstIndex(where: { $0 == "@" || $0 == "?" || $0 == "/" }) { s = String(s[..<at]) }
        return SafeTx.isAddress(s) ? s : nil
    }

    func add(label: String, address: String) -> String? {
        guard let a = WalletsModel.normalize(address) else { return "Endereço inválido (0x + 40 caracteres)." }
        guard watches.count < WalletsModel.maxWatches else { return "Máximo de \(WalletsModel.maxWatches) carteiras." }
        guard !watches.contains(where: { $0.address == a }) else { return "Esta carteira já está na lista." }
        let name = label.trimmingCharacters(in: .whitespacesAndNewlines)
        watches.append(Watch(id: UUID(), label: name.isEmpty ? "Carteira \(watches.count + 1)" : String(name.prefix(40)), address: a))
        save()
        return nil
    }

    func remove(_ w: Watch) {
        watches.removeAll { $0.id == w.id }
        holdings[w.id] = nil
        save()
    }

    private func save() {
        try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? JSONEncoder().encode(watches).write(to: file, options: [.atomic, .completeFileProtection])
    }

    func refresh(eth: Double?, btc: Double?) async {
        loading = true
        defer { loading = false }
        for w in watches {
            var out: [Holding] = []
            var failed: [String] = []
            for net in EvmNetwork.all {
                do {
                    out += try await WalletsModel.read(w.address, on: net, eth: eth, btc: btc)
                } catch {
                    failed.append(net.name)
                }
            }
            holdings[w.id] = out
            errors[w.id] = failed.isEmpty ? nil : "Sem resposta: " + failed.joined(separator: ", ")
        }
    }

    /// Um pedido por rede: chainId (conferido), saldo nativo e balanceOf de cada token da lista fechada.
    static func read(_ address: String, on net: EvmNetwork, eth: Double?, btc: Double?) async throws -> [Holding] {
        var batch: [[String: Any]] = [["jsonrpc": "2.0", "id": 0, "method": "eth_chainId", "params": []],
                                      ["jsonrpc": "2.0", "id": 1, "method": "eth_getBalance", "params": [address, "latest"]]]
        for (i, t) in net.tokens.enumerated() {
            let data = "0x70a08231" + String(repeating: "0", count: 24) + address.dropFirst(2)
            batch.append(["jsonrpc": "2.0", "id": 2 + i, "method": "eth_call", "params": [["to": t.address, "data": data], "latest"]])
        }
        let body = try await PublicData.post(net.rpc, json: batch)
        guard let arr = try JSONSerialization.jsonObject(with: body) as? [[String: Any]] else { throw PublicData.Failure.body }
        var r: [Int: String] = [:]
        for o in arr { if let id = o["id"] as? Int, let s = o["result"] as? String { r[id] = s } }
        guard let chain = r[0], Int(chain.dropFirst(2), radix: 16) == net.id else { throw PublicData.Failure.body }
        func amount(_ hex: String?, _ decimals: Int) -> Double? {
            guard let h = hex, h.hasPrefix("0x"), h.count <= 66 else { return nil }
            let body = String(h.dropFirst(2))
            guard let w = U256(word: Data(SafeWebAuthn.hexBytes(String(repeating: "0", count: 64 - body.count) + body) ?? [])) else { return nil }
            return Double(w.formatted(decimals: decimals))
        }
        func usd(_ p: EvmNetwork.PriceRef, _ a: Double) -> Double? {
            switch p { case .usd: return a; case .eth: return eth.map { $0 * a }; case .btc: return btc.map { $0 * a } }
        }
        var out: [Holding] = []
        if let a = amount(r[1], 18), a > 0 { out.append(Holding(network: net.name, symbol: "ETH", amount: a, usd: usd(.eth, a))) }
        for (i, t) in net.tokens.enumerated() {
            if let a = amount(r[2 + i], t.decimals), a > 0 { out.append(Holding(network: net.name, symbol: t.symbol, amount: a, usd: usd(t.price, a))) }
        }
        return out
    }
}
