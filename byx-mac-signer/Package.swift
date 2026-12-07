// swift-tools-version:5.9
import PackageDescription

// Fase 2a: assinador do Mac (dono A do Safe 2 de 3). A chave nasce no Secure Enclave e nunca sai dele; cada assinatura pede Touch ID.
// Sem rede: nenhum alvo deste pacote importa Network/URLSession. Mac ↔ iPhone só por QR.
let package = Package(
    name: "byx-mac-signer",
    platforms: [.macOS(.v13)],
    targets: [
        .target(name: "SignerCore"),
        .executableTarget(name: "byx-mac-signer", dependencies: ["SignerCore"]),
        // câmera do Mac para ler o QR de resposta do iPhone; separado do assinador (que não abre câmera nem rede)
        .executableTarget(name: "byx-qr-scan", exclude: ["Info.plist"],
                          linkerSettings: [.unsafeFlags(["-Xlinker", "-sectcreate", "-Xlinker", "__TEXT", "-Xlinker", "__info_plist", "-Xlinker", "Sources/byx-qr-scan/Info.plist"])]),
        // fase 2c, SÓ rede de teste: cria/opera o Safe. ÚNICO alvo com rede (o nó público da Arbitrum Sepolia, fixo em Rpc.swift)
        .executableTarget(name: "byx-safe-tool", dependencies: ["SignerCore"]),
        .testTarget(name: "SignerCoreTests", dependencies: ["SignerCore"]),
    ]
)
