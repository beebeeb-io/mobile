import BeebeebUIKit
import DriveCore
import SwiftUI

/// The card that asks for a name (0410, 0417): Cancel, the field, and `action`. A name that is taken is said under
/// the field while typing. Present it as a sheet; it closes itself.
public struct NameCard: View {
    @Environment(\.services) private var services
    @Environment(\.dismiss) private var dismiss
    @Environment(\.theme) private var t
    @FocusState private var focused: Bool
    let title: String
    let action: String
    let folder: FileID?
    let isFolder: Bool
    let renaming: Bool
    let note: String?
    let save: @MainActor (String) async throws -> Void
    private let first: String
    @State private var name: String
    @State private var selection: TextSelection?
    /// The name that is known to be taken.
    @State private var taken: String?
    @State private var failed: String?
    @State private var busy = false

    /// `folder` is where the name has to be free. `renaming`: the unchanged name is not saved.
    public init(_ title: String, action: String, name: String, in folder: FileID?, isFolder: Bool = true, renaming: Bool = false,
                note: String? = nil, save: @escaping @MainActor (String) async throws -> Void) {
        self.title = title; self.action = action; self.folder = folder; self.isFolder = isFolder; self.renaming = renaming
        self.note = note; self.save = save; first = name
        _name = State(initialValue: name)
    }

    private var clean: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var problem: String? {
        if clean == taken { return "There's already \(isFolder ? "a folder" : "a file") called \(clean) here. Choose another name." }
        return failed
    }

    public var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: Space.sm) {
                    TextField("Name", text: $name, selection: $selection)
                        .autocorrectionDisabled().focused($focused).submitLabel(.done).onSubmit(submit)
                        .tint(t.accentDeep)
                        .padding(Space.md)
                        .background(problem == nil ? t.card : t.errorTint, in: RoundedRectangle(cornerRadius: Radius.xl))
                        .overlay(RoundedRectangle(cornerRadius: Radius.xl).strokeBorder(problem == nil ? t.separatorStrong : t.errorOutline))
                    ErrorLine(text: problem)
                    if let note { Text(note).font(.footnote).foregroundStyle(t.textSecondary) }
                }
                .padding(16)
            }
            .navigationTitle(title).navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button(action, action: submit).disabled(clean.isEmpty || clean == taken || busy)
                }
            }
        }
        .presentationDetents([.medium, .large]).presentationBackground(t.surface)
        .onAppear {
            focused = true
            // The name without its extension, so typing keeps ".pdf".
            let dot = isFolder ? nil : name.lastIndex(of: ".")
            let end = dot == name.startIndex ? name.endIndex : dot ?? name.endIndex
            selection = TextSelection(range: name.startIndex..<end)
        }
        .task(id: name) {
            failed = nil
            let asked = clean
            // Other capitals are still the item's own name.
            guard !asked.isEmpty, !(renaming && asked.lowercased() == first.lowercased()) else { return }
            try? await Task.sleep(for: .milliseconds(250))
            guard !Task.isCancelled, let free = try? await services.transfers.freeName(asked, in: folder), !Task.isCancelled else { return }
            taken = free == asked ? nil : asked
        }
    }

    private func submit() {
        let name = clean
        guard !name.isEmpty, name != taken, !busy else { return }
        if renaming && name == first { return dismiss() }
        busy = true
        Task {
            do {
                try await save(name)
                dismiss()
            } catch { failed = error.words }
            busy = false
        }
    }
}
