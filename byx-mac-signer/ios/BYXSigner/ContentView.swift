import CoreImage
import SwiftUI

struct ContentView: View {
    @EnvironmentObject var state: AppState

    var body: some View {
        NavigationStack {
            Group {
                if !state.secureEnclave {
                    Text("Este aparelho não tem Secure Enclave. O BYX Signer não funciona aqui.").padding()
                } else if state.myKey == nil {
                    SetupView()
                } else if state.macKey == nil {
                    PairView()
                } else {
                    HomeView()
                }
            }
            .navigationTitle("BYX Signer")
            .safeAreaInset(edge: .top) {
                Text("REDE DE TESTE · Arbitrum Sepolia").font(.caption.bold()).padding(6).frame(maxWidth: .infinity).background(Color.orange.opacity(0.25))
            }
        }
    }
}

struct SetupView: View {
    @EnvironmentObject var state: AppState

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text("Chave deste iPhone").font(.title2.bold())
            Text("A chave nasce no chip de segurança do iPhone e nunca sai dele: nem para o iCloud, nem para backup. Cada assinatura pede Face ID. Se outro rosto for cadastrado, a chave para de funcionar.")
            Button("Criar a chave") { state.createKey() }.buttonStyle(.borderedProminent)
            if let m = state.message { Text(m).foregroundStyle(.red) }
            Spacer()
        }.padding()
    }
}

struct PairView: View {
    @EnvironmentObject var state: AppState
    @State private var scanning = false

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                Text("1. No Mac, leia este código com a câmera (byx-qr-scan).").frame(maxWidth: .infinity, alignment: .leading)
                if let c = state.myPairCode { QrView(text: c) }
                Text("2. Depois leia o código de pareamento que o Mac mostra.").frame(maxWidth: .infinity, alignment: .leading)
                Button("Ler o código do Mac") { scanning = true }.buttonStyle(.borderedProminent)
                if let m = state.message { Text(m).foregroundStyle(.red) }
            }.padding()
        }
        .sheet(isPresented: $scanning) {
            ScannerView { code in
                scanning = false
                state.pairMac(code)
            }
        }
    }
}

struct HomeView: View {
    @EnvironmentObject var state: AppState
    @State private var scanning = false
    @State private var request: SignRequest?
    @State private var refusal: String?
    @State private var showPair = false
    @State private var showOwners = false

    var body: some View {
        VStack(spacing: 20) {
            Text("Pareado com o Mac.").foregroundStyle(.secondary)
            Button {
                refusal = nil
                scanning = true
            } label: {
                Label("Ler pedido do Mac", systemImage: "qrcode.viewfinder").font(.title3).frame(maxWidth: .infinity).padding()
            }.buttonStyle(.borderedProminent)
            if let r = refusal {
                Text(r).foregroundStyle(.red).multilineTextAlignment(.center)
            }
            Spacer()
            if let p = state.paperAddress {
                Text("Papel de recuperação criado: \(p.prefix(8))…\(p.suffix(6))").font(.footnote).foregroundStyle(.secondary)
                Button("Mostrar código dos donos (para o Mac)") { showOwners = true }.font(.footnote)
            } else {
                NavigationLink("Criar papel de recuperação") { PaperKeyView() }
            }
            Button("Mostrar meu código de pareamento") { showPair = true }.font(.footnote)
        }
        .padding()
        .sheet(isPresented: $scanning) {
            ScannerView { code in
                scanning = false
                do {
                    let req = try Qr.decode(SignRequest.self, code)
                    _ = try Review.review(req, macKey: state.macKey!, allowedChains: AppState.allowedChains, pairedSafe: nil)
                    request = req
                } catch {
                    refusal = AppState.refusalText(error)
                }
            }
        }
        .navigationDestination(item: $request) { req in ReviewView(request: req) }
        .sheet(isPresented: $showOwners) {
            VStack(spacing: 12) {
                Text("No Mac: leia com byx-qr-scan").font(.footnote)
                if let c = state.ownersCode { QrView(text: c) }
                Button("Fechar") { showOwners = false }
            }.padding()
        }
        .sheet(isPresented: $showPair) {
            VStack(spacing: 12) {
                if let c = state.myPairCode { QrView(text: c) }
                Button("Fechar") { showPair = false }
            }.padding()
        }
    }
}

extension SignRequest: Hashable {
    public func hash(into h: inout Hasher) {
        h.combine(r)
        h.combine(s)
    }
}

struct ReviewView: View {
    @EnvironmentObject var state: AppState
    let request: SignRequest
    @State private var response: String?
    @State private var error: String?
    @State private var busy = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                if let r = try? Review.review(request, macKey: state.macKey!, allowedChains: AppState.allowedChains, pairedSafe: nil) {
                    Text(r.network).font(.caption.bold()).padding(6).background(Color.orange.opacity(0.25)).clipShape(Capsule())
                    Text(r.action).font(.title2.bold())
                    ForEach(r.lines, id: \.self) { Text($0).font(.callout.monospaced()).textSelection(.enabled) }
                    Text("Safe: \(r.safe)").font(.footnote.monospaced()).foregroundStyle(.secondary)
                    Text("Código: \(String(r.hash.prefix(6)))…\(String(r.hash.suffix(4)))").font(.headline.monospaced())
                    Text("Confira se é o mesmo código que o Touch ID mostrou no Mac.").font(.footnote).foregroundStyle(.secondary)
                    Text("O Mac já aprovou com Touch ID.").font(.footnote).foregroundStyle(.green)
                    if let resp = response {
                        Text("Assinado. Mostre este QR para a câmera do Mac:").font(.headline)
                        QrView(text: resp)
                    } else {
                        Button(busy ? "Aguardando Face ID…" : "Assinar com Face ID") { sign(r.hash) }
                            .buttonStyle(.borderedProminent).disabled(busy)
                        Text("ou").font(.footnote).foregroundStyle(.secondary)
                        NavigationLink { PaperEntryView(hash: r.hash, expected: state.paperAddress) } label: {
                            Label("Assinar com o PAPEL (24 palavras)", systemImage: "doc.text")
                        }.buttonStyle(.bordered).tint(.orange)
                    }
                    if let e = error { Text(e).foregroundStyle(.red) }
                } else {
                    Text("Pedido recusado.").foregroundStyle(.red)
                }
            }.padding()
        }
        .navigationTitle("Conferir")
    }

    private func sign(_ hash: String) {
        busy = true
        error = nil
        let store = state.store
        Task.detached {
            do {
                let signer = try store.signer(reason: "assinar no Safe")
                let s = try ChallengeSigner.sign(challengeHex: hash, with: signer)
                let out = Qr.encode(SignResponse(hash: hash, r: s.r, s: s.s))
                await MainActor.run {
                    response = out
                    busy = false
                }
            } catch {
                await MainActor.run {
                    self.error = "Não assinado (Face ID cancelado ou recusado)."
                    busy = false
                }
            }
        }
    }
}

struct QrView: View {
    let text: String

    var body: some View {
        if let img = QrView.image(text) {
            Image(uiImage: img).interpolation(.none).resizable().scaledToFit().frame(maxWidth: 320).padding(8).background(.white)
        }
    }

    static func image(_ text: String) -> UIImage? {
        let f = CIFilter(name: "CIQRCodeGenerator")!
        f.setValue(Data(text.utf8), forKey: "inputMessage")
        f.setValue("M", forKey: "inputCorrectionLevel")
        guard let out = f.outputImage?.transformed(by: CGAffineTransform(scaleX: 8, y: 8)), let cg = CIContext().createCGImage(out, from: out.extent) else { return nil }
        return UIImage(cgImage: cg)
    }
}
