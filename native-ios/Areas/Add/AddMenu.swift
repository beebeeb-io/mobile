import BeebeebUIKit
import CoreTransferable
import DriveCore
import DriveKit
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

private struct SymbolLast: LabelStyle {
    func makeBody(configuration: Configuration) -> some View {
        HStack {
            configuration.title.frame(maxWidth: .infinity, alignment: .leading)
            configuration.icon.accessibilityHidden(true)
        }
        .contentShape(Rectangle())
    }
}

/// The + menu (1520). A sheet, because other areas reach it only through its route.
struct AddMenu: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    let folder: FileID?
    /// One row chosen elsewhere (`.add`): its picker or card opens straight away, without the menu.
    var choice: AddChoice? = nil
    /// The chosen row ran: a screen that comes back over it does not start it again.
    @State private var ran = false
    @State private var photos: [PhotosPickerItem] = []
    @State private var pickingPhotos = false
    /// What the one file importer is for; two importers on a view do not work.
    @State private var pickingFolder = false
    @State private var importing = false
    @State private var camera = false
    @State private var cameraDenied = false
    @State private var naming: Naming?
    /// The default name is being looked up: a second tap would replace the card and close the menu.
    @State private var asking = false
    /// This sheet: the pickers close it when they are done with it.
    @State private var sheet: UUID?
    /// `Router.trail` of the folder the menu was opened in.
    @State private var trail: [FileID] = []

    private struct Naming: Identifiable {
        let id = UUID()
        let name: String
        let place: String
    }

    private var blocked: Bool { services.plan?.mayUpload == false }
    /// A choice that cannot be made shows the menu, which says why.
    private var direct: Bool {
        guard let choice else { return false }
        if choice == .takePhoto && !UIImagePickerController.isSourceTypeAvailable(.camera) { return false }
        return choice == .newFolder || !blocked
    }

    var body: some View {
        Group {
            if direct {
                Color.clear
                    .presentationDetents([.height(1)])
                    .presentationBackground(.clear)
                    .task {
                        // Once the sheet is on screen, so that the picker has something to come up from.
                        try? await Task.sleep(for: .milliseconds(100))
                        guard !Task.isCancelled, !ran, sheet != nil, let choice else { return }
                        ran = true
                        run(choice)
                    }
                    // The photo picker says nothing about Cancel.
                    .onChange(of: pickingPhotos) { _, shown in
                        guard !shown else { return }
                        Task {
                            try? await Task.sleep(for: .milliseconds(500))
                            if photos.isEmpty { router.remove(sheet) }
                        }
                    }
            } else {
                menu.addSheet(detents: [.fraction(0.7), .large], grouped: true)
            }
        }
        // Once: after the camera, something else may be on top.
        .onAppear {
            guard sheet == nil, let top = router.presented.last else { return }
            (sheet, trail) = (top.id, top.trail)
        }
        .photosPicker(isPresented: $pickingPhotos, selection: $photos, matching: .any(of: [.images, .videos]),
                      preferredItemEncoding: .current)
        .onChange(of: photos) {
            if !photos.isEmpty { upload(photos: photos) }
        }
        .fileImporter(isPresented: $importing, allowedContentTypes: pickingFolder ? [.folder] : [.item],
                      allowsMultipleSelection: !pickingFolder) { result in
            switch result {
            case .success(let urls):
                if pickingFolder { if let url = urls.first { upload(folder: url) } }
                else {
                    let trail = trail
                    upload { try await $0.transfers.add(urls.map { .file($0) }, to: folder, trail: trail) }
                }
            case .failure(let failure): router.fail(failure)
            }
        } onCancellation: {
            router.remove(sheet)
        }
        .fullScreenCover(isPresented: $camera, onDismiss: { router.remove(sheet) }) {
            // The picker does not close itself after "Use Photo".
            CameraPicker { camera = false; upload(photo: $0) }.ignoresSafeArea()
        }
        .sheet(item: $naming, onDismiss: { router.remove(sheet) }) { naming in
            NameCard("New folder", action: "Create", name: naming.name, in: folder,
                     note: "Goes into \(naming.place). The name is encrypted too.") { name in
                let made = try await services.files.newFolder(name, in: folder, trail: trail)
                if router.close(sheet) { router.push(.folder(made.id, trail: trail + [made.id])) }
            }
        }
        .alert("Camera access needed", isPresented: $cameraDenied) {
            Button("Open Settings") { services.system.openSettings(); if direct { router.remove(sheet) } }
            Button("Cancel", role: .cancel) { if direct { router.remove(sheet) } }
        } message: {
            Text("Allow camera access to take a photo for this folder.")
        }
    }

    private var menu: some View {
        List { AddRows { run($0) } }
            // The sheet's rows look like the menu's: the title, then the symbol.
            .labelStyle(SymbolLast()).tint(t.text)
            .navigationTitle("Add")
    }

    private func run(_ choice: AddChoice) {
        switch choice {
        case .newFolder: Task { await newFolder() }
        case .newFile: if router.close(sheet) { router.present(.newFile(folder), trail: trail) }
        case .uploadPhotos: pickingPhotos = true
        case .uploadFiles: pickingFolder = false; importing = true
        case .uploadFolder: pickingFolder = true; importing = true
        case .scanDocument: if router.close(sheet) { router.cover(.scan(folder), trail: trail) }
        case .takePhoto: Task { await openCamera() }
        }
    }

    private func newFolder() async {
        guard !asking, naming == nil else { return }
        asking = true
        defer { asking = false }
        let wanted = "Untitled folder"
        let name = (try? await services.transfers.freeName(wanted, in: folder)) ?? wanted
        naming = Naming(name: name, place: await services.placeName(folder))
    }

    private func openCamera() async {
        do {
            var state = try await services.system.permission(.camera)
            if state == .notAsked { state = try await services.system.ask(.camera) }
            if state.allows { camera = true } else { cameraDenied = true }
        } catch { router.fail(error) }
    }

    /// Back to the folder (0426): the bar above the tabs shows the progress. Name clashes are asked afterwards.
    private func upload(_ work: @escaping @MainActor (Services) async throws -> Void) {
        let services = services, router = router
        router.remove(sheet)
        // Goes on for a while when the person leaves the app.
        var background = UIBackgroundTaskIdentifier.invalid
        background = UIApplication.shared.beginBackgroundTask { UIApplication.shared.endBackgroundTask(background) }
        Task {
            defer { UIApplication.shared.endBackgroundTask(background) }
            do { try await work(services) } catch { router.fail(error, "Couldn't upload.") }
            // Not over the lock: the card names files.
            guard case .open = services.session.state, router.presented.isEmpty else { return }
            if !services.transfers.conflicts.isEmpty { router.present(.conflicts) }
        }
    }

    /// The picker hands over copies, so no access to the photo library is asked.
    private func upload(photos: [PhotosPickerItem]) {
        let folder = folder, trail = trail, router = router
        router.toast(photos.count == 1 ? "Preparing 1 item…" : "Preparing \(photos.count) items…")
        upload { services in
            let unread = Unread()
            // Each is copied when its turn comes, so that what is copied is on its way.
            let sources = photos.map { photo in
                let video = photo.supportedContentTypes.contains { $0.conforms(to: .movie) }
                return UploadSource.picked(name: video ? "Video" : "Photo") {
                    if let picked = try? await photo.loadTransferable(type: PickedFile.self) { return picked.url }
                    await unread.add()
                    throw Unread.error
                }
            }
            do { try await services.transfers.add(sources, to: folder, trail: trail) } catch let error as DriveError where error.code == Unread.error.code {}
            if unread.count > 0 { router.failed("Couldn't read \(unread.count) of \(photos.count) from your photos. Pick them again.") }
        }
    }

    private func upload(photo: UIImage) {
        let folder = folder, trail = trail
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.dateFormat = "yyyy-MM-dd 'at' HH.mm.ss"
        let name = "Photo \(format.string(from: .now)).jpg"
        upload { services in
            guard let data = await Task.detached(operation: { photo.jpegData(compressionQuality: 0.9) }).value else {
                throw DriveError(kind: .unreadable, code: "photo", text: "The photo could not be saved. Take it again.")
            }
            try await services.transfers.add([.data(data, name: name)], to: folder, trail: trail)
        }
    }

    /// The folder and everything in it, with its folders (0480). A taken name gets a number. What cannot be read or
    /// queued does not stop the rest; the first reason is said at the end.
    private func upload(folder url: URL) {
        let parent = folder, trail = trail
        guard case .open(let account) = services.session.state else { return }
        upload { services in
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            var failure: Error?
            await copy(url, into: parent, trail: trail, of: account.userID, services, &failure)
            if let failure { throw failure }
        }
    }

    private func copy(_ directory: URL, into parent: FileID?, trail: [FileID], of user: String, _ services: Services,
                      _ failure: inout Error?) async {
        do {
            // Read before the folder is made: one that cannot be read leaves nothing behind.
            let (files, folders) = try await contents(of: directory)
            let made = try await make(directory.lastPathComponent, in: parent, trail: trail, of: user, services)
            do {
                if !files.isEmpty { try await services.transfers.add(files.map { .file($0) }, to: made.id, trail: trail + [made.id]) }
            } catch { failure = failure ?? error }
            for child in folders { await copy(child, into: made.id, trail: trail + [made.id], of: user, services, &failure) }
        } catch { failure = failure ?? error }
    }

    /// Waits while the app is locked: a lock halfway leaves no folder out. Signed out, it stops.
    private func make(_ wanted: String, in parent: FileID?, trail: [FileID], of user: String,
                      _ services: Services) async throws -> FileItem {
        while true {
            switch services.session.state {
            case .open(let account) where account.userID == user:
                do {
                    let name = try await services.transfers.freeName(wanted, in: parent)
                    return try await services.files.newFolder(name, in: parent, trail: trail)
                } catch { guard services.session.state == .locked else { throw error } }
            case .open, .signedOut: throw CancellationError()
            default: try await Task.sleep(for: .milliseconds(500))
            }
        }
    }
}

/// What a picked folder holds. Read the coordinated way, so that iCloud or another app can fill it first, and off the
/// main thread, as that can take a while.
private func contents(of directory: URL) async throws -> (files: [URL], folders: [URL]) {
    try await Task.detached {
        let keys: Set<URLResourceKey> = [.isDirectoryKey, .isRegularFileKey]
        var coordination: NSError?
        var listing: Result<[URL], Error> = .failure(CocoaError(.fileReadUnknown))
        NSFileCoordinator().coordinate(readingItemAt: directory, error: &coordination) { readable in
            listing = Result {
                try FileManager.default.contentsOfDirectory(at: readable, includingPropertiesForKeys: Array(keys),
                                                            options: .skipsHiddenFiles)
            }
        }
        if let coordination { throw coordination }
        var files: [URL] = [], folders: [URL] = []
        for child in try listing.get() {
            // One that cannot be asked goes with the files, so that `add` says why. Links are left out.
            let values = try? child.resourceValues(forKeys: keys)
            if values?.isDirectory == true { folders.append(child) }
            else if values?.isRegularFile != false { files.append(child) }
        }
        return (files, folders)
    }.value
}

/// How many picked photos could not be read.
@MainActor private final class Unread {
    nonisolated static let error = DriveError(kind: .unreadable, code: "unread_photo", text: "This photo could not be read.")
    private(set) var count = 0
    func add() { count += 1 }
}

/// A photo or video from the picker, copied to a folder of its own under the name the picker gives it.
private struct PickedFile: Transferable {
    let url: URL

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .movie) { try PickedFile(copying: $0.file) }
        FileRepresentation(importedContentType: .image) { try PickedFile(copying: $0.file) }
    }

    init(copying file: URL) throws {
        // Named so that sign-out clears one that a killed app left behind.
        let directory = URL.cachesDirectory.appending(path: "upload-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        url = directory.appending(path: file.lastPathComponent)
        try FileManager.default.copyItem(at: file, to: url)
    }
}
