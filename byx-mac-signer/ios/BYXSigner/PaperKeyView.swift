import SwiftUI

/// Gera o papel (dono C) UMA vez: 24 palavras na tela, você anota à mão, o app confere 5 palavras e guarda SÓ o endereço.
/// As palavras ficam apenas na memória desta tela e somem ao sair, ao ir para segundo plano ou ao concluir. Nunca são gravadas nem copiadas.
struct PaperKeyView: View {
    @EnvironmentObject var state: AppState
    @Environment(\.scenePhase) private var phase
    @Environment(\.dismiss) private var dismiss
    @State private var words: [String]?
    @State private var checking = false
    @State private var asks: [Int] = []
    @State private var answers = ["", "", "", "", ""]
    @State private var error: String?
    @State private var screenshot = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                if words == nil {
                    Text("Papel de recuperação").font(.title2.bold())
                    Text("1. Ligue o MODO AVIÃO agora.\n2. Tenha papel e caneta. Ninguém olhando, nenhuma câmera.\n3. As 24 palavras aparecem uma única vez. O app não guarda as palavras: se o papel se perder, o Safe ainda funciona com o Mac + iPhone, e um papel novo pode ser criado.")
                    Button("Mostrar as 24 palavras") { generate() }.buttonStyle(.borderedProminent)
                } else if !checking {
                    Text("Anote na ordem, à mão:").font(.headline)
                    LazyVGrid(columns: [GridItem(.flexible()), GridItem(.flexible())], alignment: .leading, spacing: 10) {
                        ForEach(Array(words!.enumerated()), id: \.offset) { i, w in
                            Text("\(i + 1). \(w)").font(.title3.monospaced())
                        }
                    }
                    if screenshot {
                        Text("Foi feita uma captura de tela. APAGUE a foto (e da lixeira) ou gere outro papel.").foregroundStyle(.red)
                    }
                    Button("Anotei, conferir") { startCheck() }.buttonStyle(.borderedProminent)
                } else {
                    Text("Confira o que você anotou").font(.headline)
                    ForEach(0..<5, id: \.self) { j in
                        TextField("Palavra nº \(asks[j] + 1)", text: $answers[j]).textInputAutocapitalization(.never).autocorrectionDisabled().textFieldStyle(.roundedBorder)
                    }
                    Button("Confirmar") { confirm() }.buttonStyle(.borderedProminent)
                }
                if let e = error { Text(e).foregroundStyle(.red) }
            }.padding()
        }
        .navigationTitle("Papel")
        .onChange(of: phase) { _, p in if p != .active { forget() } }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.userDidTakeScreenshotNotification)) { _ in screenshot = true }
        .onDisappear { forget() }
    }

    private func generate() {
        do {
            words = try Bip39.generate()
            error = nil
        } catch {
            self.error = "Não foi possível gerar as palavras."
        }
    }

    private func startCheck() {
        asks = Array((0..<24).shuffled().prefix(5)).sorted()
        answers = ["", "", "", "", ""]
        checking = true
    }

    private func confirm() {
        guard let w = words else { return }
        for j in 0..<5 where answers[j].trimmingCharacters(in: .whitespaces).lowercased() != w[asks[j]] {
            error = "A palavra nº \(asks[j] + 1) não confere. Veja o papel e tente de novo."
            return
        }
        do {
            let addr = try Bip32.address(mnemonic: w)
            forget()
            state.savePaperAddress(addr)
            dismiss()
        } catch {
            self.error = "Falha ao calcular o endereço."
        }
    }

    private func forget() {
        words = nil
        answers = ["", "", "", "", ""]
        checking = false
    }
}
