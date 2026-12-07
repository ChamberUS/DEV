import SwiftUI

/// BYX no iPhone (v0.1): Mercado e Carteiras (só leitura de dados públicos) + Autenticador do Safe.
/// O Autenticador é o MESMO código do BYX Signer (byx-mac-signer/ios/BYXSigner + SignerCore): chave no Secure Enclave, Face ID,
/// pedidos só por QR e conferência feita no próprio iPhone. Ele não usa a rede; só as abas de leitura usam (PublicData, hosts fixos).
@main
struct BYXApp: App {
    @StateObject private var signer = AppState()
    @StateObject private var market = MarketModel()
    @StateObject private var wallets = WalletsModel()

    init() {
        BYX.registerFonts()
        BYX.applyAppearance()
    }

    var body: some Scene {
        WindowGroup {
            TabView {
                MarketTab().tabItem { Label("Mercado", systemImage: "chart.line.uptrend.xyaxis") }
                WalletsTab().tabItem { Label("Carteiras", systemImage: "wallet.bifold") }
                BotTab().tabItem { Label("Bot", systemImage: "cpu") }
                ContentView().environmentObject(signer).tint(BYX.byx).tabItem { Label("Autenticador", systemImage: "faceid") }
            }
            .environmentObject(market)
            .environmentObject(wallets)
            .tint(BYX.trading)
            .background(BYX.bg0)
            .preferredColorScheme(.dark)
        }
    }
}

struct BotTab: View {
    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 16) {
                    PageHeader(title: "Bot", subtitle: "BYX PILOT · DEMO", accent: BYX.trading)
                    Card {
                        HStack(spacing: 14) {
                            Image(uiImage: UIImage(named: "mascot-idle") ?? UIImage()).resizable().scaledToFit().frame(width: 56, height: 56)
                                .padding(8).background(Color.white.opacity(0.92), in: Circle())
                            VStack(alignment: .leading, spacing: 6) {
                                Badge(text: "EM BREVE", tone: BYX.warning)
                                Text("Bot no celular").font(BYX.text(18, .semibold)).foregroundStyle(BYX.text1)
                            }
                        }
                        Text("O bot roda no Mac. Ele aparece aqui quando houver o servidor do BYX, com login e acesso seguro.")
                            .font(BYX.text(14)).foregroundStyle(BYX.text2)
                    }
                }.padding(16)
            }
            .background(BYX.bg0)
            .toolbar(.hidden, for: .navigationBar)
        }
    }
}
