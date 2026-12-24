import BeebeebUIKit
import SwiftUI

struct ShareView: View {
    let model: ShareModel
    @Environment(\.colorScheme) private var scheme
    @ScaledMetric(relativeTo: .body) private var folderTile: CGFloat = 28

    var body: some View {
        Group {
            switch model.phase {
            case .loading: ProgressView().controlSize(.large)
            case .picking: picker
            case let .saving(step, fraction): saving(step, fraction)
            case .saved: state(symbol: "checkmark", tile: 38, title: "Saved", text: model.savedText) { EmptyView() }
            case let .failed(problem):
                state(symbol: problem.symbol, tile: 52, title: problem.title, text: problem.text) {
                    PrimaryButton(title: problem.retry ? "Try again" : "OK") {
                        if problem.retry { model.save() } else { model.cancel() }
                    }
                    .fixedSize(horizontal: true, vertical: false)
                }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color(surface))
        .tint(.primary)
        .onChange(of: model.phase) { old, new in announce(old, new) }
    }

    /// The picker is a grouped list, progress and Saved are a card, a problem is a plain sheet.
    private var surface: UIColor {
        switch model.phase {
        case .loading, .picking: .systemGroupedBackground
        case .saving, .saved: .secondarySystemGroupedBackground
        case .failed: .systemBackground
        }
    }

    // MARK: - Pick a folder

    private var picker: some View {
        NavigationStack {
            List {
                Section {
                    HStack(spacing: 12) {
                        thumbnail
                        VStack(alignment: .leading) {
                            Text(model.summary.title).font(.subheadline.weight(.semibold)).lineLimit(2).truncationMode(.middle)
                            Text(model.summary.size).font(.footnote).foregroundStyle(.secondary)
                        }
                    }
                    .accessibilityElement(children: .combine)
                    .listRowBackground(Color.clear)
                }
                if !model.recents.isEmpty {
                    Section("Recent") {
                        ForEach(model.recents, id: \.id) { folder in
                            row(folder.name, .init(id: folder.id, recent: true))
                        }
                    }
                }
                Section("Folders") {
                    row(ShareModel.rootName, .init(id: nil))
                    ForEach(model.folders, id: \.id) { folder in
                        row(folder.displayName, .init(id: folder.id))
                    }
                }
            }
            .navigationTitle("Save to Beebeeb Drive")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { model.cancel() } }
            }
            .safeAreaInset(edge: .bottom) {
                PrimaryButton(title: "Save") { model.save() }.padding()
            }
        }
    }

    private func row(_ name: String, _ choice: ShareModel.Choice) -> some View {
        Button {
            model.choice = choice
        } label: {
            HStack(spacing: 10) {
                Image(systemName: "folder.fill")
                    .font(.subheadline).foregroundStyle(.secondary)
                    .frame(width: folderTile, height: folderTile)
                    .background(Color(.tertiarySystemFill), in: RoundedRectangle(cornerRadius: 7, style: .continuous))
                    .accessibilityHidden(true)
                Text(name).foregroundStyle(.primary)
                Spacer()
                if model.choice == choice {
                    Image(systemName: "checkmark").fontWeight(.semibold)
                        .foregroundStyle(Theme.make(dark: scheme == .dark).accentDeep)
                        .accessibilityHidden(true)
                }
            }
        }
        .accessibilityAddTraits(model.choice == choice ? .isSelected : [])
    }

    private var thumbnail: some View {
        Group {
            if model.items.count == 1, let image = model.items[0].thumbnail {
                Image(uiImage: image).resizable().scaledToFill()
            } else {
                Image(systemName: model.items.count == 1 ? "doc.text.fill" : "doc.on.doc.fill")
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(Color(.tertiarySystemFill))
            }
        }
        .frame(width: 38, height: 38)
        .clipShape(RoundedRectangle(cornerRadius: 9, style: .continuous))
        .accessibilityHidden(true)
    }

    // MARK: - Saving, saved, problems

    private func saving(_ step: String, _ fraction: Double) -> some View {
        centred {
            thumbnail
            Text("Saving to \(model.folderName)").font(.title3.bold())
            Text(step).font(.subheadline).foregroundStyle(.secondary).monospacedDigit()
            ProgressView(value: fraction).accessibilityHidden(true)
            Button("Cancel") { model.cancel() }.foregroundStyle(.secondary).controlSize(.large).padding(.top, 8)
        }
    }

    private func state(symbol: String, tile: CGFloat, title: String, text: String,
                       @ViewBuilder action: @escaping () -> some View) -> some View {
        centred {
            Image(systemName: symbol).font(tile > 40 ? .title : .title3).foregroundStyle(.secondary)
                .frame(width: tile, height: tile)
                .background(Color(.tertiarySystemFill), in: RoundedRectangle(cornerRadius: tile / 4, style: .continuous))
                .accessibilityHidden(true)
            Text(title).font(.title3.bold())
            Text(text).font(.subheadline).foregroundStyle(.secondary)
            action().padding(.top, 8)
        }
    }

    private func centred(@ViewBuilder content: @escaping () -> some View) -> some View {
        GeometryReader { space in
            ScrollView {
                VStack(spacing: 10, content: content)
                    .multilineTextAlignment(.center)
                    .padding(24)
                    .frame(maxWidth: .infinity, minHeight: space.size.height)
            }
            .scrollBounceBehavior(.basedOnSize)
        }
    }

    /// The title is said when the sheet changes to another state.
    private func announce(_ old: ShareModel.Phase, _ new: ShareModel.Phase) {
        let text: String
        switch new {
        case .saving:
            if case .saving = old { return }
            text = "Saving to \(model.folderName)"
        case .saved: text = "Saved. \(model.savedText)"
        case let .failed(problem): text = problem.title
        case .loading, .picking: return
        }
        AccessibilityNotification.Announcement(text).post()
    }
}
