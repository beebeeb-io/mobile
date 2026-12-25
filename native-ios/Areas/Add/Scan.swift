import BeebeebUIKit
import DriveCore
import DriveKit
import PDFKit
import SwiftUI
import VisionKit

/// The system document camera, a name, then the pages as one PDF with readable text (0419).
struct Scan: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    let folder: FileID?
    @State private var camera: PermissionState?
    @State private var pages: [UIImage] = []
    @State private var pdf: Pdf?
    /// The PDF is made: nothing spins behind the name card.
    @State private var made = false
    @State private var error: String?
    /// This scanner's cover.
    @State private var cover: UUID?
    /// `Router.trail` of the folder it was opened in.
    @State private var trail: [FileID] = []

    private struct Pdf: Identifiable {
        let id = UUID()
        let data: Data
        let name: String
        let place: String
    }

    private var blocked: Bool { services.plan?.mayUpload == false }

    var body: some View {
        Group {
            if blocked && pages.isEmpty {
                page("Scanning unavailable", services.plan?.notice ?? "Your vault is read-only", "Close") { router.dismiss() }
            } else if !VNDocumentCameraViewController.isSupported {
                page("Scanning unavailable", "This device cannot scan documents.", "Close") { router.dismiss() }
            } else if let error {
                page("Scan failed", error, "Close") { router.dismiss() }
            } else if made {
                Color.clear
            } else if !pages.isEmpty {
                ProgressView("Reading text…")
            } else if camera == .granted {
                DocumentCamera { result in
                    switch result {
                    case .success(let scanned) where !scanned.isEmpty: pages = scanned
                    case .success: router.dismiss()
                    case .failure(let failure): error = failure.words
                    }
                }
                .ignoresSafeArea()
            } else if camera != nil {
                page("Camera access needed", "Allow camera access to scan document pages into an encrypted PDF.", "Open Settings") {
                    services.system.openSettings()
                }
            } else {
                ProgressView()
            }
        }
        // The camera has its own bar at the top, and every other state its own way out.
        .toolbarVisibility(.hidden, for: .navigationBar)
        .onAppear {
            guard cover == nil, let top = router.presented.last else { return }
            (cover, trail) = (top.id, top.trail)
        }
        .task {
            guard !blocked, VNDocumentCameraViewController.isSupported else { return }
            do {
                var state = try await services.system.permission(.camera)
                if state == .notAsked { state = try await services.system.ask(.camera) }
                camera = state
            } catch { self.error = error.words }
        }
        .task(id: pages.count) {
            guard !pages.isEmpty, pdf == nil else { return }
            let images = pages
            let data = await Task.detached { () -> Data? in
                let document = PDFDocument()
                for image in images {
                    if let page = PDFPage(image: image) { document.insert(page, at: document.pageCount) }
                }
                return document.dataRepresentation(options: [PDFDocumentWriteOption.saveTextFromOCROption: true,
                                                             PDFDocumentWriteOption.saveImagesAsJPEGOption: true])
            }.value
            guard let data else { return error = "Could not make the PDF. Please try again." }
            let wanted = "Scan \(Date.now.dayText).pdf"
            let name = (try? await services.transfers.freeName(wanted, in: folder)) ?? wanted
            pdf = Pdf(data: data, name: name, place: await services.placeName(folder))
            made = true
        }
        // Cancel on the name throws the scan away and closes; a swipe does not. After Save the cover is already gone.
        .sheet(item: $pdf, onDismiss: { router.remove(cover) }) { pdf in
            NameCard("Name the scan", action: "Save", name: pdf.name, in: folder, isFolder: false,
                     note: "Goes into \(pdf.place) as one PDF. The name is encrypted too.") { name in
                let file = name.lowercased().hasSuffix(".pdf") ? name : name + ".pdf"
                try await services.transfers.add([.data(pdf.data, name: file)], to: folder, trail: trail)
                if router.close(cover), !services.transfers.conflicts.isEmpty { router.present(.conflicts) }
            }
            .interactiveDismissDisabled()
        }
    }

    private func page(_ title: String, _ text: String, _ button: String, _ run: @escaping @MainActor () -> Void) -> some View {
        VStack {
            StatePage(symbol: "doc.viewfinder", title: title, text: text, action: (button, run))
            if button != "Close" { Button("Cancel") { router.dismiss() }.padding(.bottom) }
        }
    }
}

private struct DocumentCamera: UIViewControllerRepresentable {
    /// Cancel gives no pages.
    let done: @MainActor (Result<[UIImage], Error>) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(done: done) }
    func makeUIViewController(context: Context) -> VNDocumentCameraViewController {
        let camera = VNDocumentCameraViewController()
        camera.delegate = context.coordinator
        return camera
    }
    func updateUIViewController(_ controller: VNDocumentCameraViewController, context: Context) {}

    @MainActor final class Coordinator: NSObject, @preconcurrency VNDocumentCameraViewControllerDelegate {
        let done: @MainActor (Result<[UIImage], Error>) -> Void
        init(done: @escaping @MainActor (Result<[UIImage], Error>) -> Void) { self.done = done }
        func documentCameraViewController(_ controller: VNDocumentCameraViewController, didFinishWith scan: VNDocumentCameraScan) {
            done(.success((0..<scan.pageCount).map(scan.imageOfPage(at:))))
        }
        func documentCameraViewControllerDidCancel(_ controller: VNDocumentCameraViewController) { done(.success([])) }
        func documentCameraViewController(_ controller: VNDocumentCameraViewController, didFailWithError error: Error) { done(.failure(error)) }
    }
}
