import CoreText
import SwiftUI
import UIKit

/// Mesmo visual do app do Mac: tokens de BYX_DESIGN_TOKENS (mvp-binance-panel/src/main/resources/panel/v2/tokens.css),
/// fontes Schibsted Grotesk (texto) e JetBrains Mono (números), cartões bg1 com raio 14, selos com fundo 12%.
enum BYX {
    static let bg0 = Color(hex: 0x0B0E16)
    static let bg1 = Color(hex: 0x121723)
    static let bg2 = Color(hex: 0x1A2030)
    static let bg3 = Color(hex: 0x232A3D)
    static let line = Color(hex: 0x2A3144)
    static let text1 = Color(hex: 0xEEF1F8)
    static let text2 = Color(hex: 0xAAB3C7)
    static let text3 = Color(hex: 0x8791A8)
    static let onAccent = Color(hex: 0x0A0C14)
    static let trading = Color(hex: 0x7C96FF)
    static let byx = Color(hex: 0x5ED6C4)
    static let positive = Color(hex: 0x42D79B)
    static let negative = Color(hex: 0xFF7A7A)
    static let warning = Color(hex: 0xE9B44C)
    static let info = Color(hex: 0x5CC8FF)
    static let avatarBg = Color(hex: 0x1C253C)

    enum Weight { case regular, semibold }

    static func text(_ size: CGFloat, _ w: Weight = .regular) -> Font {
        .custom(w == .semibold ? "SchibstedGrotesk-SemiBold" : "SchibstedGrotesk-Regular", size: size)
    }

    static func data(_ size: CGFloat, _ w: Weight = .regular) -> Font {
        .custom(w == .semibold ? "JetBrainsMono-SemiBold" : "JetBrainsMono-Medium", size: size)
    }

    static func registerFonts() {
        for name in ["SchibstedGrotesk-Regular", "SchibstedGrotesk-SemiBold", "JetBrainsMono-Medium", "JetBrainsMono-SemiBold"] {
            if let url = Bundle.main.url(forResource: name, withExtension: "ttf") {
                CTFontManagerRegisterFontsForURL(url as CFURL, .process, nil)
            }
        }
    }

    /// Barras do sistema (também nas telas do Autenticador, que é o código do BYX Signer sem alteração).
    static func applyAppearance() {
        let nav = UINavigationBarAppearance()
        nav.configureWithOpaqueBackground()
        nav.backgroundColor = UIColor(bg0)
        nav.shadowColor = UIColor(line)
        nav.titleTextAttributes = [.foregroundColor: UIColor(text1), .font: UIFont(name: "SchibstedGrotesk-SemiBold", size: 17) ?? .systemFont(ofSize: 17)]
        nav.largeTitleTextAttributes = [.foregroundColor: UIColor(text1), .font: UIFont(name: "SchibstedGrotesk-SemiBold", size: 30) ?? .systemFont(ofSize: 30)]
        UINavigationBar.appearance().standardAppearance = nav
        UINavigationBar.appearance().scrollEdgeAppearance = nav
        UINavigationBar.appearance().compactAppearance = nav
        let tab = UITabBarAppearance()
        tab.configureWithOpaqueBackground()
        tab.backgroundColor = UIColor(bg1)
        tab.shadowColor = UIColor(line)
        let item = UITabBarItemAppearance()
        let f = UIFont(name: "SchibstedGrotesk-SemiBold", size: 11) ?? .systemFont(ofSize: 11)
        item.normal.iconColor = UIColor(text3)
        item.normal.titleTextAttributes = [.foregroundColor: UIColor(text3), .font: f]
        item.selected.titleTextAttributes = [.font: f]
        tab.stackedLayoutAppearance = item
        UITabBar.appearance().standardAppearance = tab
        UITabBar.appearance().scrollEdgeAppearance = tab
    }
}

extension Color {
    init(hex: UInt32) {
        self.init(.sRGB, red: Double(hex >> 16 & 0xff) / 255, green: Double(hex >> 8 & 0xff) / 255, blue: Double(hex & 0xff) / 255, opacity: 1)
    }
}

/// .byx-panel / .byx-step: fundo bg1, raio 14, contorno fino.
struct Card<Content: View>: View {
    var padding: CGFloat = 16
    @ViewBuilder var content: Content

    var body: some View {
        VStack(alignment: .leading, spacing: 10) { content }
            .padding(padding)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(BYX.bg1, in: RoundedRectangle(cornerRadius: 14))
            .overlay(RoundedRectangle(cornerRadius: 14).stroke(BYX.line, lineWidth: 1))
    }
}

/// .byx-badge: texto 11 semibold, fundo do tom a 12%, raio 6.
struct Badge: View {
    let text: String
    var tone: Color = BYX.text2

    var body: some View {
        Text(text).font(BYX.text(11, .semibold)).foregroundStyle(tone)
            .padding(.horizontal, 8).padding(.vertical, 3)
            .background(tone == BYX.text2 ? BYX.bg3 : tone.opacity(0.12), in: RoundedRectangle(cornerRadius: 6))
    }
}

/// .byx-btn: accent, raio 9, texto escuro semibold 14.
struct ByxButtonStyle: ButtonStyle {
    var accent: Color
    var secondary = false

    func makeBody(configuration: Configuration) -> some View {
        configuration.label.font(BYX.text(14, .semibold))
            .foregroundStyle(secondary ? BYX.text1 : BYX.onAccent)
            .padding(.horizontal, 16).padding(.vertical, 11)
            .background(secondary ? BYX.bg3 : accent, in: RoundedRectangle(cornerRadius: 9))
            .opacity(configuration.isPressed ? 0.85 : 1)
    }
}

struct PageHeader: View {
    let title: String
    let subtitle: String
    let accent: Color

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 8) {
                RoundedRectangle(cornerRadius: 2).fill(accent).frame(width: 4, height: 22)
                Text(title).font(BYX.text(24, .semibold)).foregroundStyle(BYX.text1)
            }
            Text(subtitle).font(BYX.text(12, .semibold)).foregroundStyle(BYX.text3)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}
