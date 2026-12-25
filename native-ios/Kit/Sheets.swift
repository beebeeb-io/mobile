import BeebeebUIKit
import DriveCore
import SwiftUI
import UIKit

/// The system share sheet for files that are ready (Save to Files, Save Image, send, open in). Present it as a sheet;
/// `done` closes it after something was chosen.
public struct ShareSheet: UIViewControllerRepresentable {
    let urls: [URL]
    let done: @MainActor () -> Void
    public init(_ urls: [URL], done: @escaping @MainActor () -> Void) { self.urls = urls; self.done = done }
    public func makeUIViewController(context: Context) -> UIActivityViewController {
        let sheet = UIActivityViewController(activityItems: urls, applicationActivities: nil)
        // Without this the sheet stays behind, empty, after something was chosen.
        sheet.completionWithItemsHandler = { activity, completed, _, _ in if completed || activity == nil { done() } }
        return sheet
    }
    public func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}

/// Makes a readable copy of files, then hands it to `ShareSheet`. Present it as a sheet; it closes itself.
public struct ExportSheet: View {
    @Environment(\.services) private var services
    @Environment(\.dismiss) private var dismiss
    @Environment(Router.self) private var router
    let ids: [FileID]
    let zip: Bool
    let name: String?
    @State private var urls: [URL]?
    public init(_ ids: [FileID], zip: Bool = false, name: String? = nil) { self.ids = ids; self.zip = zip; self.name = name }

    public var body: some View {
        Group {
            if let urls {
                ShareSheet(urls) { dismiss() }.ignoresSafeArea()
            } else {
                VStack(spacing: Space.xl) {
                    ProgressView(name.map { "Preparing \($0)…" } ?? "Preparing…").multilineTextAlignment(.center)
                    Button("Cancel") { dismiss() }.buttonStyle(.glass)
                }
                .padding(Space.xl)
                .task {
                    do {
                        let made = try await services.files.unlocking(ids.count == 1 ? ids[0] : nil) {
                            try await services.files.exportCopy(ids, zip: zip)
                        }
                        if Task.isCancelled { services.files.discardCopies(made) } else { urls = made }
                    } catch {
                        if !Task.isCancelled { router.fail(error); dismiss() }
                    }
                }
            }
        }
        .presentationDetents([.medium, .large])
        .onDisappear { if let urls { services.files.discardCopies(urls) } }
    }
}

/// The rows of the + menu (1520): the menu on the plus, and the sheet other places open. Without the right to upload
/// only a new folder is left.
public struct AddRows: View {
    @Environment(\.services) private var services
    let choose: @MainActor (AddChoice) -> Void
    public init(choose: @escaping @MainActor (AddChoice) -> Void) { self.choose = choose }

    public var body: some View {
        let blocked = services.plan?.mayUpload == false
        Section {
            row("New folder", "folder.fill", .newFolder)
            row("New file", "doc.text.fill", .newFile).disabled(blocked)
        } header: {
            if blocked { Text(services.plan?.notice ?? "Your vault is read-only") }
        }
        Section {
            row("Upload photos", "photo.fill", .uploadPhotos)
            row("Upload files", "doc.text.fill", .uploadFiles)
            row("Upload a folder", "folder.fill", .uploadFolder)
        }
        .disabled(blocked)
        Section {
            row("Scan a document", "doc.viewfinder", .scanDocument)
            if UIImagePickerController.isSourceTypeAvailable(.camera) { row("Take a photo", "camera", .takePhoto) }
        }
        .disabled(blocked)
    }

    private func row(_ title: String, _ symbol: String, _ choice: AddChoice) -> some View {
        Button(title, systemImage: symbol) { choose(choice) }
    }
}

public extension View {
    /// "Open in another app": says that the copy leaves the encryption, then hands a readable one to the share sheet.
    func openElsewhere(_ id: FileID, asked: Binding<Bool>) -> some View { modifier(OpenElsewhere(id: id, asked: asked)) }
}

private struct OpenElsewhere: ViewModifier {
    let id: FileID
    @Binding var asked: Bool
    @State private var exporting = false

    func body(content: Content) -> some View {
        content
            .alert("Open in another app?", isPresented: $asked) {
                Button("Open") { exporting = true }
                Button("Cancel", role: .cancel) {}
            } message: {
                Text("This copy leaves Beebeeb's encryption. Changes made there stay in that app until you upload them again.")
            }
            .sheet(isPresented: $exporting) { ExportSheet([id]) }
    }
}

/// Two versions, choose one (0429, 1526): the file, the two, and Keep both, this iPhone's or the other one. A list with
/// its title; put it in a NavigationStack.
public struct TwoVersions: View {
    @Environment(\.theme) private var t
    let name: String
    let note: String
    let mine: (label: String, value: String)
    let theirs: String?
    let device: String?
    let busy: ConflictChoice?
    let error: String?
    let all: (count: Int, on: Binding<Bool>)?
    let cancel: (@MainActor () -> Void)?
    let choose: @MainActor (ConflictChoice) -> Void

    /// `mine` and `theirs` are what each version says about itself ("Today, 09:12 · 1.2 MB"); `device` is where the
    /// other one comes from, nil = it is a file that is already here. `busy` is the choice being carried out.
    /// `all` offers the choice for that many files at once. `.overwrite` keeps this iPhone's, `.skip` the other one.
    public init(name: String, note: String, mine: String?, theirs: String?, device: String?, mineLabel: String = "This iPhone",
                busy: ConflictChoice? = nil, error: String? = nil, all: (count: Int, on: Binding<Bool>)? = nil,
                cancel: (@MainActor () -> Void)? = nil, choose: @escaping @MainActor (ConflictChoice) -> Void) {
        self.name = name; self.note = note; self.mine = (mineLabel, mine ?? ""); self.theirs = theirs; self.device = device
        self.busy = busy; self.error = error; self.all = all; self.cancel = cancel; self.choose = choose
    }

    private var keepTheirs: String {
        guard let device else { return "Keep the one already here" }
        // What stands for a device whose name is not known does not take "'s".
        return device == "Another device" ? "Keep the other one" : "Keep \(device)'s"
    }

    public var body: some View {
        List {
            Section {
                // The stack keeps the row's own insets out: the card around it has them already.
                VStack { PlaceRow(name, symbol: "doc.text.fill", subtitle: note) }
                    .listRowInsets(EdgeInsets(top: Space.xs, leading: 0, bottom: Space.xs, trailing: 0))
                    .listRowBackground(Color.clear)
                    .listRowSeparator(.hidden)
            }
            if !mine.value.isEmpty || theirs != nil {
                Section {
                    LabeledContent(mine.label, value: mine.value)
                    LabeledContent(device ?? "Already here", value: theirs ?? "")
                }
            }
            Section {
                Group {
                    if let all { Toggle("Do this for all \(all.count) files", isOn: all.on).inkSwitch() }
                    ErrorLine(text: error)
                    PrimaryButton(title: "Keep both", busy: busy == .keepBoth) { choose(.keepBoth) }
                    GlassButton(title: "Keep this iPhone's") { choose(.overwrite) }
                    GlassButton(title: keepTheirs) { choose(.skip) }
                }
                .disabled(busy != nil)
                .listRowInsets(EdgeInsets(top: Space.xs, leading: 0, bottom: Space.xs, trailing: 0))
                .listRowBackground(Color.clear)
                .listRowSeparator(.hidden)
            }
        }
        // Close rows, so the three choices stand in the half sheet.
        .listStyle(.insetGrouped).listSectionSpacing(Space.md).contentMargins(.top, Space.xs, for: .scrollContent)
        .scrollContentBackground(.hidden).background(t.surface)
        .presentationBackground(t.surface)
        .navigationTitle("Two versions")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if let cancel { ToolbarItem(placement: .cancellationAction) { Button("Cancel", action: cancel) } }
        }
    }
}

public extension View {
    /// The one question before this app is signed out (A57), and the sign-out itself.
    func signOutQuestion(_ asked: Binding<Bool>) -> some View { modifier(SignOutQuestion(asked: asked)) }
    /// The question before another account's key leaves this iPhone (`SessionService.replacesKey`).
    func replaceKeyQuestion() -> some View { modifier(ReplaceKeyQuestion()) }
}

private struct ReplaceKeyQuestion: ViewModifier {
    @Environment(\.services) private var services
    @State private var inFiles: Int? = 0
    @State private var counted = false

    func body(content: Content) -> some View {
        let session = services.session
        content.onChange(of: session.replacesKey, initial: true) { _, now in
            counted = false
            guard now else { return }
            Task {
                inFiles = await waitingInFiles(services)
                counted = true
            }
        }
        .alert("Remove the other account?", isPresented: Binding(get: { counted && session.replacesKey }, set: { _ in })) {
            Button("Remove", role: .destructive) { session.answerReplace(true) }
            Button("Cancel", role: .cancel) { session.answerReplace(false) }
        } message: {
            Text("Another account is still on this iPhone. Going on removes its key, its files kept offline and uploads that have not finished.\(lostInFiles(inFiles)) Opening that account's files here again takes its 12 words.")
        }
    }
}

private struct SignOutQuestion: ViewModifier {
    @Binding var asked: Bool
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @State private var busy = false
    @State private var shown = false
    /// What iOS has not uploaded from the Files app; nil = it did not say.
    @State private var inFiles: Int? = 0
    /// What was added to shared folders and their members cannot open yet.
    @State private var closed = 0

    func body(content: Content) -> some View {
        content.disabled(busy).onChange(of: asked) { _, now in
            guard now else { return }
            asked = false
            Task {
                async let files = waitingInFiles(services)
                async let keys = services.transfers.sendWaitingKeys()
                (inFiles, closed) = await (files, keys)
                shown = true
            }
        }
        .confirmationDialog("Sign out of Drive?", isPresented: $shown, titleVisibility: .visible) {
            Button("Sign out", role: .destructive) {
                busy = true
                Task {
                    do {
                        let left = try await services.session.signOut()
                        // Shell says what stayed behind.
                        router.leftBehind = left
                    } catch { router.fail(error, "Couldn't sign out.") }
                    busy = false
                }
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Files kept offline and uploads that have not finished are removed from this iPhone.\(lostInFiles(inFiles))\(closedToMembers(closed)) Your files in Beebeeb stay, and the other Beebeeb apps stay signed in. You need your 12 words to open your files here again.")
        }
    }
}

private func lostInFiles(_ count: Int?) -> String {
    switch count {
    case 0: ""
    case 1: " 1 change made in the Files app is not uploaded yet and will be lost."
    case let count?: " \(count) changes made in the Files app are not uploaded yet and will be lost."
    case nil: " Changes made in the Files app that are not uploaded yet will be lost."
    }
}

private func closedToMembers(_ count: Int) -> String {
    switch count {
    case 0: ""
    case 1: " 1 item you added to a shared folder can't be opened by its members yet. If you sign out now, take the members out of that folder and invite them again."
    default: " \(count) items you added to shared folders can't be opened by their members yet. If you sign out now, take the members out of those folders and invite them again."
    }
}

/// iOS gets two seconds to say it.
@MainActor private func waitingInFiles(_ services: Services) async -> Int? {
    let (answers, answer) = AsyncStream<Int?>.makeStream()
    Task {
        let status = try? await services.system.filesStatus()
        answer.yield(status?.waitingCount)
    }
    Task {
        try? await Task.sleep(for: .seconds(2))
        answer.yield(nil)
    }
    for await count in answers { return count }
    return nil
}
