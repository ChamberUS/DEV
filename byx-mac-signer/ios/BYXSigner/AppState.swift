import CryptoKit
import Foundation

@MainActor
final class AppState: ObservableObject {
    /// Etapa 2b: só Arbitrum Sepolia (rede de teste). A rede real entra numa etapa aprovada depois.
    static let allowedChains: Set<Int> = [421614]

    let dir: URL
    let store: EnclaveKeyStore
    let macPairing: PairingStore
    @Published var myKey: P256.Signing.PublicKey?
    @Published var macKey: P256.Signing.PublicKey?
    @Published var message: String?
    /// Endereço do papel (dono C). Só o endereço; as palavras nunca são guardadas.
    @Published var paperAddress: String?

    init() {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("custody", isDirectory: true)
        dir = base
        store = EnclaveKeyStore(dir: base, name: "iphone-b")
        macPairing = PairingStore(dir: base, name: "paired-mac-a.pub")
        myKey = try? store.publicKey()
        macKey = try? macPairing.iphone()
        paperAddress = (try? String(contentsOf: base.appendingPathComponent("paper-c.address"), encoding: .utf8)).flatMap { SafeTx.isAddress($0) ? $0 : nil }
    }

    func savePaperAddress(_ a: String) {
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        FileManager.default.createFile(atPath: dir.appendingPathComponent("paper-c.address").path, contents: Data(a.utf8))
        paperAddress = a
    }

    /// O que o Mac lê para montar o Safe: os dois donos deste lado (iPhone B e o endereço do papel C).
    var ownersCode: String? {
        guard let k = myKey, let p = paperAddress else { return nil }
        return Qr.encode(OwnersCode(iphone: PairCode(role: "B", publicKey: k), paper: p))
    }

    var secureEnclave: Bool { SecureEnclaveInfo.available }

    func createKey() {
        do {
            myKey = try store.create()
            message = nil
        } catch {
            message = "Não foi possível criar a chave (\(error)). Confira se o Face ID está ativado."
        }
    }

    func pairMac(_ code: String) {
        do {
            let p = try Qr.decode(PairCode.self, code)
            guard p.role == "A" else { throw QrError.bad }
            try macPairing.save(try p.publicKey())
            macKey = try macPairing.iphone()
            message = nil
        } catch PairingStore.PairError.alreadyPaired {
            message = "Este iPhone já está pareado com um Mac."
        } catch {
            message = "Este QR não é um código de pareamento do Mac BYX."
        }
    }

    var myPairCode: String? {
        myKey.map { Qr.encode(PairCode(role: "B", publicKey: $0)) }
    }

    static func refusalText(_ e: Error) -> String {
        switch e as? Review.Refusal {
        case .network: return "Rede não permitida. Nesta etapa só a rede de TESTE (Arbitrum Sepolia)."
        case .safe: return "Este pedido é para outro Safe."
        case .delegateCall: return "Pedido do tipo delegatecall: nunca assinado."
        case .gasRefund: return "Pedido com reembolso de gás para terceiros: nunca assinado."
        case .unknownCall: return "Não sei explicar esta operação, então não assino."
        case .badFields: return "Pedido com campos inválidos."
        case .badMacSignature: return "O Mac pareado NÃO aprovou este pedido (ou ele foi alterado). Não assine."
        case nil: return "Este QR não é um pedido do Mac BYX."
        }
    }
}
