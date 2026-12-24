package io.beebeeb.drive.core

import io.beebeeb.account.AccountPage
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Transient
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** The account package's pages are a plain enum, so routes keep them by name. */
object AccountPageSerializer : KSerializer<AccountPage> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("AccountPage", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: AccountPage) {
        encoder.encodeString(value.name)
    }

    override fun deserialize(decoder: Decoder): AccountPage {
        val name = decoder.decodeString()
        return AccountPage.entries.firstOrNull { it.name == name }
            ?: throw SerializationException("Unknown account page: $name")
    }
}

@Serializable
enum class AppTab { Files, Shared, Photos, Settings, Search }

@Serializable
enum class SettingsPage { Backups, Notifications, Appearance }

/** One row of the + menu (DI-1520). */
@Serializable
enum class AddChoice { NewFolder, NewFile, UploadPhotos, UploadFiles, UploadFolder, ScanDocument, TakePhoto }

/**
 * One screen of Drive. Only ids travel here, because Android writes the routes to its saved state: what is secret
 * (a new file, an opened file, a password, the key after `#` in a received link) goes from screen to screen in memory.
 *
 * The account's own pages are one case, [Account], with the page of the account package.
 */
@Serializable
sealed interface Route {
    /**
     * A folder; null = My files.
     * @param id the folder to open, null for the root.
     */
    @Serializable data class Folder(val id: FileID? = null) : Route

    @Serializable data object Trash : Route

    /** The viewer over a list of files; [start] is the one shown first. */
    @Serializable data class Preview(val items: List<FileID>, val start: FileID) : Route

    /** [edit] opens a text file straight in the editor (one that was just made). */
    @Serializable data class Document(val id: FileID, val edit: Boolean = false) : Route

    /** The folder picker sheet; [id] is the pick's own id, given back to `Router.finishPick`. */
    @Serializable data class FolderPicker(val title: String, val id: String) : Route

    @Serializable data class Details(val id: FileID) : Route

    @Serializable data class AddMenu(val folder: FileID? = null) : Route

    /** The picker or card of one + menu row, opened directly. */
    @Serializable data class Add(val folder: FileID? = null, val choice: AddChoice) : Route

    @Serializable data class NewFile(val folder: FileID? = null) : Route

    @Serializable data class Scan(val folder: FileID? = null) : Route

    @Serializable data object Uploads : Route

    @Serializable data object Conflicts : Route

    /** The Two versions card for one chosen `SyncProblem.id`. */
    @Serializable data class Conflict(val id: String) : Route

    @Serializable data class Share(val id: FileID) : Route

    @Serializable data object SharedTab : Route

    /**
     * A link someone shared; the secret sits after `#` in it. [secret] is never written to saved state or to disk: the
     * screen reads it in memory and, after the app was ended, the link has to be opened again.
     */
    @Serializable data class ReceivedLink(val token: String, @Transient val secret: String? = null) : Route

    @Serializable data class FolderActivity(val folder: FileID? = null) : Route

    @Serializable data object Requests : Route

    @Serializable data object NewRequest : Route

    @Serializable data object PhotosTab : Route

    @Serializable data object PhotoSources : Route

    @Serializable data object PhotoPreviews : Route

    @Serializable data object PhotoCompare : Route

    @Serializable data object BackupInsights : Route

    @Serializable data object BackupGuides : Route

    @Serializable data object SettingsTab : Route

    @Serializable data class SettingsPage(val page: io.beebeeb.drive.core.SettingsPage) : Route

    @Serializable data object Storage : Route

    @Serializable data object Thumbnails : Route

    @Serializable data object SpeedTest : Route

    /** The account's own pages: one case for all of them, with the page of the account package. */
    @Serializable data class Account(@Serializable(with = AccountPageSerializer::class) val page: AccountPage) : Route

    @Serializable data object FirstRun : Route

    @Serializable data object Paywall : Route

    @Serializable data object Entry : Route

    @Serializable data object Lock : Route

    /** The Search tab's root, drawn by Files; also what the search quick action sends. */
    @Serializable data object Search : Route

    @Serializable data object Backups : Route

    @Serializable data class BackupDevice(val id: FileID) : Route

    @Serializable data object MailBackup : Route

    @Serializable data object BackupFailures : Route

    @Serializable data object SyncProblems : Route

    @Serializable data object AvailableOffline : Route

    @Serializable data object About : Route

    /** Settings of Beebeeb in the Files app. */
    @Serializable data object FilesApp : Route

    /** "Getting your files ready" (DI-1107). */
    @Serializable data object GettingReady : Route
}

/** The identity of a route, for lists that key on it (Swift's `Identifiable.id`). */
val Route.id: Route get() = this
