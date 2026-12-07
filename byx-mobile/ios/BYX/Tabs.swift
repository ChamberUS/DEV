import SwiftUI

enum Fmt {
    static func usd(_ v: Double) -> String {
        let f = NumberFormatter()
        f.numberStyle = .currency
        f.currencyCode = "USD"
        f.locale = Locale(identifier: "pt_BR")
        f.maximumFractionDigits = v >= 100 ? 2 : v >= 1 ? 4 : 6
        return f.string(from: NSNumber(value: v)) ?? "-"
    }

    static func compact(_ v: Double) -> String {
        v >= 1e9 ? String(format: "US$ %.2f bi", v / 1e9) : v >= 1e6 ? String(format: "US$ %.1f mi", v / 1e6) : usd(v)
    }

    static func amount(_ v: Double) -> String {
        v >= 1 ? String(format: "%.4f", v) : String(format: "%.8f", v)
    }

    static func short(_ a: String) -> String { "\(a.prefix(6))…\(a.suffix(4))" }
}

struct MarketTab: View {
    @EnvironmentObject var market: MarketModel

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 12) {
                    PageHeader(title: "Mercado", subtitle: "PREÇOS PÚBLICOS · BINANCE · 24 H", accent: BYX.trading)
                    if let e = market.error { Banner(text: e, tone: BYX.warning) }
                    if market.tickers.isEmpty && market.error == nil {
                        ProgressView().tint(BYX.trading).padding(40)
                    }
                    Card(padding: 0) {
                        ForEach(Array(market.tickers.enumerated()), id: \.element.id) { i, t in
                            if i > 0 { Rectangle().fill(BYX.line).frame(height: 1) }
                            TickerRow(t: t).padding(.horizontal, 16).padding(.vertical, 12)
                        }
                    }
                    .opacity(market.tickers.isEmpty ? 0 : 1)
                    if let u = market.updated {
                        Text("Atualizado \(u.formatted(date: .omitted, time: .standard)) · a cada 15 s")
                            .font(BYX.text(11, .semibold)).foregroundStyle(BYX.text3).frame(maxWidth: .infinity, alignment: .leading)
                    }
                }.padding(16)
            }
            .background(BYX.bg0)
            .refreshable { await market.refresh() }
            .toolbar(.hidden, for: .navigationBar)
        }
        .onAppear { market.start() }
        .onDisappear { market.stop() }
    }
}

struct TickerRow: View {
    let t: Ticker

    var body: some View {
        HStack(spacing: 12) {
            Text(String(t.symbol.prefix(t.symbol.count - 4)))
                .font(BYX.data(11, .semibold)).foregroundStyle(BYX.trading)
                .frame(width: 44, height: 32).background(BYX.trading.opacity(0.12), in: RoundedRectangle(cornerRadius: 8))
            VStack(alignment: .leading, spacing: 2) {
                Text(t.name).font(BYX.text(15, .semibold)).foregroundStyle(BYX.text1)
                Text("Vol. " + Fmt.compact(t.volumeUsd)).font(BYX.text(11, .semibold)).foregroundStyle(BYX.text3)
            }
            Spacer()
            VStack(alignment: .trailing, spacing: 4) {
                Text(Fmt.usd(t.last)).font(BYX.data(15)).foregroundStyle(BYX.text1)
                Badge(text: String(format: "%+.2f%%", t.changePct), tone: t.changePct >= 0 ? BYX.positive : BYX.negative)
            }
        }
        .accessibilityElement(children: .combine)
    }
}

struct Banner: View {
    let text: String
    let tone: Color

    var body: some View {
        Text(text).font(BYX.text(13, .semibold)).foregroundStyle(tone)
            .padding(.horizontal, 12).padding(.vertical, 10).frame(maxWidth: .infinity, alignment: .leading)
            .background(tone.opacity(0.09), in: RoundedRectangle(cornerRadius: 10))
    }
}

struct WalletsTab: View {
    @EnvironmentObject var market: MarketModel
    @EnvironmentObject var wallets: WalletsModel
    @State private var adding = false
    @State private var confirmRemove: Watch?

    private var total: Double {
        wallets.holdings.values.flatMap { $0 }.compactMap(\.usd).reduce(0, +)
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 12) {
                    HStack(alignment: .top) {
                        PageHeader(title: "Carteiras", subtitle: "ETHEREUM · ARBITRUM · BASE · SÓ LEITURA", accent: BYX.byx)
                        Button { adding = true } label: { Label("Adicionar", systemImage: "plus") }
                            .buttonStyle(ByxButtonStyle(accent: BYX.byx))
                            .disabled(wallets.watches.count >= WalletsModel.maxWatches)
                    }
                    if !wallets.watches.isEmpty {
                        Card {
                            Text("TOTAL OBSERVADO").font(BYX.text(11, .semibold)).foregroundStyle(BYX.text3)
                            Text(Fmt.usd(total)).font(BYX.data(30, .semibold)).foregroundStyle(BYX.text1)
                            HStack(spacing: 6) {
                                Badge(text: "\(wallets.watches.count) carteira\(wallets.watches.count == 1 ? "" : "s")")
                                if wallets.loading { Badge(text: "LENDO…", tone: BYX.info) }
                            }
                        }
                    }
                    ForEach(wallets.watches) { w in WalletCard(w: w, confirmRemove: $confirmRemove) }
                    if wallets.watches.isEmpty {
                        Card {
                            Text("Nenhuma carteira").font(BYX.text(18, .semibold)).foregroundStyle(BYX.text1)
                            Text("Adicione o endereço público de uma carteira para ver os saldos. O app só lê: não pede chave nem frase de recuperação.")
                                .font(BYX.text(14)).foregroundStyle(BYX.text2)
                        }
                    }
                }.padding(16)
            }
            .background(BYX.bg0)
            .refreshable { await reload() }
            .toolbar(.hidden, for: .navigationBar)
            .sheet(isPresented: $adding, onDismiss: { Task { await reload() } }) { AddWalletSheet() }
            .confirmationDialog("Remover esta carteira da lista?", isPresented: Binding(get: { confirmRemove != nil }, set: { if !$0 { confirmRemove = nil } }),
                                titleVisibility: .visible) {
                Button("Remover", role: .destructive) { if let w = confirmRemove { wallets.remove(w) } }
            } message: { Text("Só tira da lista do app. A carteira não é alterada.") }
        }
        .task { await reload() }
    }

    private func reload() async {
        if market.tickers.isEmpty { await market.refresh() }
        await wallets.refresh(eth: market.price("ETHUSDT"), btc: market.price("BTCUSDT"))
    }
}

struct WalletCard: View {
    @EnvironmentObject var wallets: WalletsModel
    let w: Watch
    @Binding var confirmRemove: Watch?

    var body: some View {
        let hs = wallets.holdings[w.id] ?? []
        Card {
            HStack {
                VStack(alignment: .leading, spacing: 3) {
                    Text(w.label).font(BYX.text(16, .semibold)).foregroundStyle(BYX.text1)
                    Text(Fmt.short(w.address)).font(BYX.data(12)).foregroundStyle(BYX.text3)
                }
                Spacer()
                Text(Fmt.usd(hs.compactMap(\.usd).reduce(0, +))).font(BYX.data(15)).foregroundStyle(BYX.text1)
                Menu {
                    Button("Copiar endereço") { UIPasteboard.general.string = w.address }
                    Button("Remover da lista", role: .destructive) { confirmRemove = w }
                } label: {
                    Image(systemName: "ellipsis").foregroundStyle(BYX.text2).frame(width: 32, height: 32)
                }.accessibilityLabel("Opções da carteira")
            }
            if hs.isEmpty {
                Text(wallets.loading ? "Lendo…" : "Sem saldo nas moedas acompanhadas.").font(BYX.text(13)).foregroundStyle(BYX.text3)
            }
            ForEach(hs) { h in
                Rectangle().fill(BYX.line).frame(height: 1)
                HStack {
                    Text(h.symbol).font(BYX.text(14, .semibold)).foregroundStyle(BYX.text1)
                    Badge(text: h.network)
                    Spacer()
                    VStack(alignment: .trailing, spacing: 2) {
                        Text(Fmt.amount(h.amount)).font(BYX.data(14)).foregroundStyle(BYX.text1)
                        Text(h.usd.map(Fmt.usd) ?? "—").font(BYX.data(12)).foregroundStyle(BYX.text3)
                    }
                }
            }
            if let e = wallets.errors[w.id] { Banner(text: e, tone: BYX.warning) }
        }
    }
}

struct AddWalletSheet: View {
    @EnvironmentObject var wallets: WalletsModel
    @Environment(\.dismiss) private var dismiss
    @State private var label = ""
    @State private var address = ""
    @State private var error: String?
    @State private var scanning = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    PageHeader(title: "Adicionar carteira", subtitle: "SÓ O ENDEREÇO PÚBLICO", accent: BYX.byx)
                    Field(title: "Nome", placeholder: "ex.: Tesouraria", text: $label, mono: false)
                    Field(title: "Endereço", placeholder: "0x…", text: $address, mono: true)
                    Button { scanning = true } label: { Label("Ler QR do endereço", systemImage: "qrcode.viewfinder") }
                        .buttonStyle(ByxButtonStyle(accent: BYX.byx, secondary: true))
                    if let e = error { Banner(text: e, tone: BYX.negative) }
                    Banner(text: "Nunca digite aqui uma chave privada ou as palavras de recuperação.", tone: BYX.warning)
                    Button {
                        error = wallets.add(label: label, address: address)
                        if error == nil { dismiss() }
                    } label: { Text("Adicionar").frame(maxWidth: .infinity) }
                        .buttonStyle(ByxButtonStyle(accent: BYX.byx))
                }.padding(16)
            }
            .background(BYX.bg0)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancelar") { dismiss() }.tint(BYX.text2) } }
            .sheet(isPresented: $scanning) {
                ScannerView { code in
                    scanning = false
                    if let a = WalletsModel.normalize(code) { address = a } else { error = "Este QR não é um endereço de carteira." }
                }
            }
        }
        .presentationBackground(BYX.bg0)
    }
}

struct Field: View {
    let title: String
    let placeholder: String
    @Binding var text: String
    let mono: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(title.uppercased()).font(BYX.text(11, .semibold)).foregroundStyle(BYX.text3)
            TextField("", text: $text, prompt: Text(placeholder).foregroundStyle(BYX.text3))
                .font(mono ? BYX.data(14) : BYX.text(15)).foregroundStyle(BYX.text1)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
                .padding(12).background(BYX.bg2, in: RoundedRectangle(cornerRadius: 10))
                .overlay(RoundedRectangle(cornerRadius: 10).stroke(BYX.line, lineWidth: 1))
        }
    }
}
