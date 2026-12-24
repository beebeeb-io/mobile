import DriveCore
import DriveKit
import PDFKit
import SwiftUI

/// A PDF: its pages, their thumbnails and the system's find.
struct PDFScreen: View {
    let url: URL
    @Environment(\.openURL) private var openURL
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    @State private var view = PDFView()
    @State private var document: PDFDocument?
    @State private var unreadable = false
    @State private var protected = false
    /// Typed for this opening only; never stored.
    @State private var password = ""
    @State private var asking = false
    @State private var wrong = false
    @State private var page = 1
    @State private var link: URL?

    var body: some View {
        // Stays when the page inside it changes, so the alerts hang on one view.
        ZStack {
            if unreadable {
                StatePage(symbol: "doc", title: "Couldn't open PDF", text: "This file may be damaged or unsupported.")
            } else if protected {
                StatePage(symbol: "lock.doc", title: "Password-protected", text: "This PDF has its own password.",
                          action: ("Enter password", { asking = true }))
            } else if let document {
                VStack(spacing: 6) {
                    Pages(view: view) { link = $0 }
                    Text("Page \(page) of \(document.pageCount)").font(.footnote).foregroundStyle(t.textSecondary)
                    Thumbnails(view: view).frame(height: 64)
                }
                .background(Color(.secondarySystemBackground))
                .toolbar {
                    ToolbarItem(placement: .topBarTrailing) { Button("Find", systemImage: "magnifyingglass") { find() } }
                    ToolbarSpacer(.fixed, placement: .topBarTrailing)
                }
            } else {
                ProgressView()
            }
        }
        .task { load() }
        .onReceive(NotificationCenter.default.publisher(for: .PDFViewPageChanged, object: view)) { _ in
            if let current = view.currentPage, let index = view.document?.index(for: current) { page = index + 1 }
        }
        .alert(wrong ? "Wrong password" : "Password", isPresented: $asking) {
            SecureField("Password", text: $password)
            Button("Open") { open() }
            Button("Cancel", role: .cancel) { password = "" }
        } message: {
            Text("This PDF has its own password.")
        }
        .alert("Open this link?", isPresented: Binding(get: { link != nil }, set: { if !$0 { link = nil } }), presenting: link) { url in
            Button("Open in Safari") { openURL(url) }
            Button("Cancel", role: .cancel) {}
        } message: { url in
            Text(url.absoluteString)
        }
    }

    private func load() {
        guard document == nil, !unreadable else { return }
        guard let read = PDFDocument(url: url) else {
            unreadable = true
            return
        }
        document = read
        if read.isLocked {
            protected = true
            asking = true
        } else {
            show(read)
        }
    }

    private func open() {
        defer { password = "" }
        guard let document, document.unlock(withPassword: password) else {
            wrong = true
            // The alert has to leave before it can come back.
            Task { asking = true }
            return
        }
        protected = false
        show(document)
    }

    private func show(_ document: PDFDocument) {
        view.autoScales = true
        view.displayMode = .singlePageContinuous
        view.isFindInteractionEnabled = true
        view.backgroundColor = .secondarySystemBackground
        view.document = document
    }

    private func find() {
        // Stops at the first page with text, or after a moment in a long scan without any: the find bar then says itself
        // that there is nothing.
        let end = ContinuousClock.now + .milliseconds(300)
        guard let document = view.document, (0..<document.pageCount).contains(where: {
            (document.page(at: $0)?.numberOfCharacters ?? 0) > 0 || ContinuousClock.now > end
        }) else {
            router.toast("No text to search in this PDF.")
            return
        }
        view.findInteraction.presentFindNavigator(showingReplace: false)
    }
}

private struct Pages: UIViewRepresentable {
    let view: PDFView
    let link: (URL) -> Void

    final class Coordinator: NSObject, PDFViewDelegate {
        let link: (URL) -> Void
        init(_ link: @escaping (URL) -> Void) { self.link = link }
        /// With this in place PDFKit opens nothing by itself. Only web links are offered.
        func pdfViewWillClick(onLink sender: PDFView, with url: URL) {
            if ["http", "https"].contains(url.scheme?.lowercased() ?? "") { link(url) }
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator(link) }
    func makeUIView(context: Context) -> PDFView {
        view.delegate = context.coordinator
        return view
    }
    func updateUIView(_ view: PDFView, context: Context) {}
}

private struct Thumbnails: UIViewRepresentable {
    let view: PDFView

    func makeUIView(context: Context) -> PDFThumbnailView {
        let strip = PDFThumbnailView()
        strip.layoutMode = .horizontal
        strip.thumbnailSize = CGSize(width: 36, height: 48)
        strip.backgroundColor = .clear
        strip.pdfView = view
        return strip
    }
    func updateUIView(_ strip: PDFThumbnailView, context: Context) {}
}
