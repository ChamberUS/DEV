import SwiftUI

/// Recuperação: assina um pedido do Mac com o PAPEL (dono C). Uma palavra por vez, visível, só aceitando palavras da lista oficial (com sugestões);
/// no fim, revisão das 24 numeradas e conferência da ordem antes de assinar. As palavras existem só nesta tela e somem ao sair ou ao ir para segundo plano.
struct PaperEntryView: View {
    let hash: String
    /// Endereço do papel se este iPhone o conhece (criado aqui); senão o Mac confere.
    let expected: String?
    @Environment(\.scenePhase) private var phase
    @State private var words: [String] = []
    @State private var typing = ""
    @State private var editing: Int?
    @State private var problem: String?
    @State private var response: String?
    @State private var busy = false
    @FocusState private var focused: Bool

    private var index: Int { editing ?? words.count }
    private var reviewing: Bool { words.count == 24 && editing == nil }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                if let r = response {
                    Text("Assinado com o papel. Mostre este QR para a câmera do Mac:").font(.headline)
                    QrView(text: r)
                } else if !reviewing {
                    Text("Palavra \(index + 1) de 24").font(.title2.bold())
                    TextField("digite a palavra nº \(index + 1)", text: $typing)
                        .textInputAutocapitalization(.never).autocorrectionDisabled().textFieldStyle(.roundedBorder).font(.title3.monospaced())
                        .focused($focused).onSubmit { accept(typing) }
                    let options = PaperSigner.suggestions(typing)
                    if !typing.isEmpty && options.isEmpty {
                        Text("Não existe palavra na lista começando assim. Confira a letra no papel.").foregroundStyle(.red)
                    }
                    FlowRow(items: options) { w in
                        Button(w) { accept(w) }.buttonStyle(.bordered).font(.title3.monospaced())
                    }
                    HStack {
                        if words.count > 0 && editing == nil {
                            Button("Voltar uma palavra") {
                                typing = words.removeLast()
                            }
                        }
                        Spacer()
                        Text("\(words.count)/24").foregroundStyle(.secondary)
                    }
                    if !words.isEmpty {
                        Text(words.enumerated().map { "\($0.offset + 1). \($0.element)" }.joined(separator: "  ")).font(.footnote.monospaced()).foregroundStyle(.secondary)
                    }
                } else {
                    Text("Confira com o papel").font(.title2.bold())
                    Text("Toque numa palavra para corrigir.").font(.footnote).foregroundStyle(.secondary)
                    LazyVGrid(columns: [GridItem(.flexible()), GridItem(.flexible())], alignment: .leading, spacing: 8) {
                        ForEach(Array(words.enumerated()), id: \.offset) { i, w in
                            Button("\(i + 1). \(w)") {
                                editing = i
                                typing = w
                                focused = true
                            }.font(.title3.monospaced()).foregroundStyle(.primary)
                        }
                    }
                    Button(busy ? "Assinando…" : "Está igual ao papel: assinar") { sign() }.buttonStyle(.borderedProminent).disabled(busy)
                }
                if let p = problem { Text(p).foregroundStyle(.red) }
            }.padding()
        }
        .navigationTitle("Papel")
        .onAppear { focused = true }
        .onChange(of: phase) { _, p in if p != .active { forget() } }
        .onDisappear { forget() }
    }

    /// Só entra palavra que existe na lista oficial.
    private func accept(_ w: String) {
        let word = w.lowercased().trimmingCharacters(in: .whitespaces)
        guard Bip39.words.contains(word) else {
            problem = "“\(word)” não está na lista oficial. Toque numa sugestão."
            return
        }
        problem = nil
        if let e = editing {
            words[e] = word
            editing = nil
        } else {
            words.append(word)
        }
        typing = ""
        focused = !reviewing
    }

    private func sign() {
        do {
            try Bip39.validate(words)
        } catch {
            problem = "As 24 palavras existem, mas a combinação não confere: alguma está fora de ordem ou trocada por uma parecida (ex.: art/arm). Compare com o papel e toque para corrigir."
            return
        }
        busy = true
        let w = words, h = hash, exp = expected
        Task.detached {
            let result: Result<PaperSignResponse, Error> = Result { try PaperSigner.sign(words: w, hash: SafeWebAuthn.hexBytes(h)!) }
            await MainActor.run {
                busy = false
                switch result {
                case .success(let r):
                    if let e = exp, e.lowercased() != r.address.lowercased() {
                        problem = "Estas palavras são de OUTRO papel (\(r.address.prefix(8))…), não do dono deste Safe."
                    } else {
                        forget()
                        response = Qr.encode(r)
                    }
                case .failure:
                    problem = "Não foi possível assinar."
                }
            }
        }
    }

    private func forget() {
        words = []
        typing = ""
        editing = nil
    }
}

/// Linha de botões que quebra sozinha.
struct FlowRow<Content: View>: View {
    let items: [String]
    let content: (String) -> Content

    var body: some View {
        LazyVGrid(columns: [GridItem(.adaptive(minimum: 110), alignment: .leading)], alignment: .leading, spacing: 8) {
            ForEach(items, id: \.self) { content($0) }
        }
    }
}
