import CoreImage
import Foundation
import ImageIO
import UniformTypeIdentifiers

/// QR em PNG (CoreImage, local). Correção de erro M; ampliado sem suavizar para a câmera do iPhone ler da tela.
#if os(macOS)
public enum QrImage {
    public static func write(_ text: String, to url: URL) throws {
        let f = CIFilter(name: "CIQRCodeGenerator")!
        f.setValue(Data(text.utf8), forKey: "inputMessage")
        f.setValue("M", forKey: "inputCorrectionLevel")
        let img = f.outputImage!.transformed(by: CGAffineTransform(scaleX: 10, y: 10))
        let ctx = CIContext()
        guard let cg = ctx.createCGImage(img, from: img.extent),
              let dest = CGImageDestinationCreateWithURL(url as CFURL, UTType.png.identifier as CFString, 1, nil) else { throw CocoaError(.fileWriteUnknown) }
        CGImageDestinationAddImage(dest, cg, nil)
        guard CGImageDestinationFinalize(dest) else { throw CocoaError(.fileWriteUnknown) }
    }

    /// O mesmo QR como matriz de módulos (n×n, 1 = escuro), em hex compacto, para o painel desenhar sem biblioteca de QR. Inclui a margem do gerador.
    public static func matrix(_ text: String) throws -> (n: Int, bits: String) {
        let f = CIFilter(name: "CIQRCodeGenerator")!
        f.setValue(Data(text.utf8), forKey: "inputMessage")
        f.setValue("M", forKey: "inputCorrectionLevel")
        let img = f.outputImage!
        let n = Int(img.extent.width)
        guard n > 0, n == Int(img.extent.height), let cg = CIContext().createCGImage(img, from: img.extent) else { throw CocoaError(.fileWriteUnknown) }
        var gray = [UInt8](repeating: 255, count: n * n)
        guard let ctx = CGContext(data: &gray, width: n, height: n, bitsPerComponent: 8, bytesPerRow: n, space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGImageAlphaInfo.none.rawValue) else {
            throw CocoaError(.fileWriteUnknown)
        }
        ctx.draw(cg, in: CGRect(x: 0, y: 0, width: n, height: n))
        var bytes = [UInt8](repeating: 0, count: (n * n + 7) / 8)
        for i in 0..<(n * n) where gray[i] < 128 { bytes[i / 8] |= 0x80 >> UInt8(i % 8) }
        return (n, bytes.map { String(format: "%02x", $0) }.joined())
    }
}
#endif
