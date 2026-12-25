import BeebeebUIKit
import DriveCore
import SwiftUI

public enum AddScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? {
        switch route {
        case .addMenu(let folder): AnyView(AddMenu(folder: folder))
        case .add(let folder, let choice): AnyView(AddMenu(folder: folder, choice: choice))
        case .newFile(let folder): AnyView(NewFile(folder: folder).addSheet())
        case .uploads: AnyView(Uploads().addSheet("Done", .confirmationAction))
        case .conflicts: AnyView(Conflicts().addSheet())
        case .conflict(let id): AnyView(Conflicts(problem: id).addSheet())
        case .scan(let folder): AnyView(Scan(folder: folder))
        default: nil
        }
    }
}

extension Services {
    /// What a folder is called on screen.
    @MainActor func placeName(_ folder: FileID?) async -> String {
        guard let folder else { return "Files" }
        return (try? await files.item(folder))?.name ?? "this folder"
    }
}

extension Router {
    /// For after an await: closes `sheet`, the one the work began on, unless the person or the lock already did.
    /// False = leave the screens as they are.
    @discardableResult func close(_ sheet: UUID?) -> Bool {
        guard presented.last?.id == sheet else { return false }
        dismiss()
        return true
    }
    /// Closes `sheet` wherever it stands, also when something else came on top of it meanwhile.
    func remove(_ sheet: UUID?) {
        presented.removeAll { $0.id == sheet }
    }
}

struct AddSheet: ViewModifier {
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    let close: LocalizedStringKey
    let placement: ToolbarItemPlacement
    let detents: Set<PresentationDetent>
    /// The + menu is groups on grey; the frames draw the cards on the plain screen.
    let grouped: Bool

    func body(content: Content) -> some View {
        let fill = grouped ? t.bg : t.surface
        content
            .listStyle(.insetGrouped)
            .scrollContentBackground(.hidden)
            .background(fill)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: placement) { Button(close) { router.dismiss() } } }
            .presentationDetents(detents)
            .presentationBackground(fill)
    }
}

extension View {
    func addSheet(_ close: LocalizedStringKey = "Cancel", _ placement: ToolbarItemPlacement = .cancellationAction,
                  detents: Set<PresentationDetent> = [.medium, .large], grouped: Bool = false) -> some View {
        modifier(AddSheet(close: close, placement: placement, detents: detents, grouped: grouped))
    }
}
