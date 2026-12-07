import AVFoundation
import Foundation
import Vision

// byx-qr-scan: abre a câmera do Mac, lê UM QR e imprime o texto (uma linha). Nada é salvo nem enviado; sem rede.
// Uso: byx-qr-scan [segundos=90]. Saída de erro: {"error":"NO_CAMERA"|"CAMERA_DENIED"|"TIMEOUT"}

func fail(_ code: String) -> Never {
    print("{\"error\":\"\(code)\"}")
    exit(1)
}

final class Reader: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate {
    let session = AVCaptureSession()
    private var done = false

    func start() {
        guard let cam = AVCaptureDevice.default(for: .video), let input = try? AVCaptureDeviceInput(device: cam), session.canAddInput(input) else { fail("NO_CAMERA") }
        session.addInput(input)
        let out = AVCaptureVideoDataOutput()
        out.alwaysDiscardsLateVideoFrames = true
        out.setSampleBufferDelegate(self, queue: DispatchQueue(label: "byx.qr"))
        guard session.canAddOutput(out) else { fail("NO_CAMERA") }
        session.addOutput(out)
        session.startRunning()
        FileHandle.standardError.write(Data("Mostre o QR do iPhone para a câmera do Mac…\n".utf8))
    }

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        guard !done, let px = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        let req = VNDetectBarcodesRequest()
        req.symbologies = [.qr]
        try? VNImageRequestHandler(cvPixelBuffer: px).perform([req])
        guard let text = req.results?.compactMap({ $0.payloadStringValue }).first, text.utf8.count <= 4096 else { return }
        done = true
        session.stopRunning()
        // o Vision pode ter escrito um aviso no stdout sem quebra de linha: o QR sai sempre na SUA linha (o serviço lê a última)
        print("\n" + text.replacingOccurrences(of: "\n", with: ""))
        exit(0)
    }
}

let seconds = CommandLine.arguments.count > 1 ? Double(CommandLine.arguments[1]) ?? 90 : 90
let reader = Reader()
switch AVCaptureDevice.authorizationStatus(for: .video) {
case .authorized:
    reader.start()
case .notDetermined:
    AVCaptureDevice.requestAccess(for: .video) { ok in
        if ok { DispatchQueue.main.async { reader.start() } } else { fail("CAMERA_DENIED") }
    }
default:
    fail("CAMERA_DENIED")
}
DispatchQueue.main.asyncAfter(deadline: .now() + seconds) { fail("TIMEOUT") }
RunLoop.main.run()
