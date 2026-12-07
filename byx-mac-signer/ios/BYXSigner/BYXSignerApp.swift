import SwiftUI

/// BYX Signer (fase 2b): dono B do Safe 2 de 3. Chave no Secure Enclave do iPhone, Face ID a cada assinatura.
/// Conversa com o Mac SÓ por QR (câmera): sem rede, sem servidor, sem conta. Nesta etapa só aceita a rede de TESTE.
@main
struct BYXSignerApp: App {
    @StateObject private var state = AppState()

    var body: some Scene {
        WindowGroup {
            ContentView().environmentObject(state)
        }
    }
}
