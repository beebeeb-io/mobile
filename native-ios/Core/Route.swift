import Foundation

public enum AppTab: Hashable, Sendable { case files, shared, photos, settings, search }

public enum SettingsPage: Hashable, Sendable { case backups, notifications, appearance }

/// One row of the + menu (DI-1520).
public enum AddChoice: Hashable, Sendable, CaseIterable {
    case newFolder, newFile, uploadPhotos, uploadFiles, uploadFolder, scanDocument, takePhoto
}

public enum Route: Hashable, Sendable, Identifiable {
    /// `trail`: the folders the person tapped their way through to this one, itself last. Left out for a folder opened
    /// any other way: a jump, search, a pin, a link.
    case folder(FileID?, trail: [FileID] = []), trash, preview([FileItem], start: FileID),
         /// `edit` opens a text file straight in the editor (one that was just made).
         document(FileItem, edit: Bool = false),
         folderPicker(title: String, id: UUID), details(FileItem),
         addMenu(FileID?),
         /// The picker or card of one + menu row, opened directly.
         add(FileID?, AddChoice),
         newFile(FileID?), scan(FileID?), uploads, conflicts,
         /// The Two versions card for one chosen `SyncProblem.id`.
         conflict(String),
        
         share(FileItem), sharedTab, receivedLink(token: String, secret: String?), folderActivity(FileID?), requests, newRequest,
         photosTab, photoSources, photoPreviews, photoCompare, backupInsights, backupGuides,
         settingsTab, settingsPage(SettingsPage), storage, thumbnails, speedTest, account, security, twoStepSetup, devices, words,
         privacy, export, deleteAccount,
         firstRun, paywall, entry, lock,
         /// The Search tab's root, drawn by Files; also what the search quick action sends.
         search,
         backups, backupDevice(FileID), mailBackup, backupFailures, syncProblems, availableOffline, checkup, activity,
         /// `code` is nil until the person types or scans.
         approveSignIn, about,
         /// The App lock page (DI-0716).
         appLock,
         /// Settings of Beebeeb in the Files app.
         filesApp,
         /// "Getting your files ready" (DI-1107).
         gettingReady

    public var id: Self { self }

    /// Of a folder: the ones tapped on the way to it, itself last. Opened any other way it stands alone.
    public var trail: [FileID] {
        guard case .folder(let id?, let trail) = self else { return [] }
        return trail.last == id ? trail : [id]
    }
}
