package io.beebeeb.drive.core

import java.util.UUID
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Where the person is in the app: one back stack per tab, sheets and covers over it, the message at the bottom.
 *
 * Kotlin form of the Swift `Router`: its `@Observable` properties are [StateFlow]s here, changed through the setter
 * and the push/present/cover/dismiss methods. Call it on the main thread.
 */
class Router {
    data class Presented(
        val id: String = UUID.randomUUID().toString(),
        val route: Route,
        val fullScreen: Boolean,
        /** Pushes made while this one is on top. */
        val path: List<Route> = emptyList(),
    )

    data class Toast(
        val id: String = UUID.randomUUID().toString(),
        val text: String,
        val undo: (() -> Unit)? = null,
        /** What the action is called; "Undo" when null. */
        val action: String? = null,
    )

    private val _tab = MutableStateFlow(AppTab.Files)
    val tab: StateFlow<AppTab> = _tab.asStateFlow()

    private val _paths = MutableStateFlow<Map<AppTab, List<Route>>>(emptyMap())
    val paths: StateFlow<Map<AppTab, List<Route>>> = _paths.asStateFlow()

    private val _presented = MutableStateFlow<List<Presented>>(emptyList())

    /** Sheets and covers, bottom first; each one presents the next. */
    val presented: StateFlow<List<Presented>> = _presented.asStateFlow()

    private val _message = MutableStateFlow<Toast?>(null)
    val message: StateFlow<Toast?> = _message.asStateFlow()

    private val _photoSource = MutableStateFlow<PhotoSource?>(null)

    /** The source another screen asked Photos for; the Photos tab takes it and sets it back to null. */
    val photoSource: StateFlow<PhotoSource?> = _photoSource.asStateFlow()

    private val _guideRequested = MutableStateFlow(false)

    /** Set by [startGuide]; whoever runs the guide (DI-0301 to 0305) sets it back to false. */
    val guideRequested: StateFlow<Boolean> = _guideRequested.asStateFlow()

    private val _comparedPreviews = MutableStateFlow<PreviewSettings?>(null)

    /** The preview choice the compare screen's Done writes back. */
    val comparedPreviews: StateFlow<PreviewSettings?> = _comparedPreviews.asStateFlow()

    private val _compareStart = MutableStateFlow<PreviewSettings?>(null)

    /** The preview choice the compare screen opens on; it takes it and sets it back to null. */
    val compareStart: StateFlow<PreviewSettings?> = _compareStart.asStateFlow()

    private val _leftBehind = MutableStateFlow<List<String>>(emptyList())

    /** What stayed on the phone after a sign-out; the shell shows it as an alert and empties it. */
    val leftBehind: StateFlow<List<String>> = _leftBehind.asStateFlow()

    private val picks = mutableMapOf<String, CancellableContinuation<FolderPick?>>()

    // Mutating the properties below goes through these, as Swift code writes the properties directly.

    fun setTab(tab: AppTab) { _tab.value = tab }

    fun setPath(tab: AppTab, path: List<Route>) { _paths.update { it + (tab to path) } }

    fun setPaths(paths: Map<AppTab, List<Route>>) { _paths.value = paths }

    /** Empties the back stack of every tab (`paths = [:]`). */
    fun clearPaths() { _paths.value = emptyMap() }

    fun setPresented(list: List<Presented>) = updatePresented(list)

    /** Closes every sheet and cover. */
    fun clearPresented() = setPresented(emptyList())

    fun removePresented(where: (Presented) -> Boolean) = updatePresented(_presented.value.filterNot(where))

    /** Removes the entry at [index] and everything above it. */
    fun removePresentedFrom(index: Int) = updatePresented(_presented.value.take(index))

    fun setMessage(message: Toast?) { _message.value = message }

    fun setPhotoSource(source: PhotoSource?) { _photoSource.value = source }

    fun setGuideRequested(on: Boolean) { _guideRequested.value = on }

    fun setComparedPreviews(settings: PreviewSettings?) { _comparedPreviews.value = settings }

    fun setCompareStart(settings: PreviewSettings?) { _compareStart.value = settings }

    fun setLeftBehind(lines: List<String>) { _leftBehind.value = lines }

    fun push(route: Route) {
        val top = _presented.value.lastOrNull()
        if (top == null) {
            setPath(_tab.value, (_paths.value[_tab.value] ?: emptyList()) + route)
        } else {
            updatePresented(_presented.value.dropLast(1) + top.copy(path = top.path + route))
        }
    }

    fun present(route: Route) {
        updatePresented(_presented.value + Presented(route = route, fullScreen = false))
    }

    fun cover(route: Route) {
        updatePresented(_presented.value + Presented(route = route, fullScreen = true))
    }

    /** Closes what is on top: a pushed screen, else the sheet or cover. */
    fun dismiss() {
        val list = _presented.value
        val top = list.lastOrNull()
        if (top != null) {
            if (top.path.isEmpty()) {
                updatePresented(list.dropLast(1))
            } else {
                updatePresented(list.dropLast(1) + top.copy(path = top.path.dropLast(1)))
            }
        } else {
            val path = _paths.value[_tab.value]
            if (!path.isNullOrEmpty()) setPath(_tab.value, path.dropLast(1))
        }
    }

    /** The Photos tab on one source; a device's backup is [PhotoSource.Folder]. */
    fun openPhotos(source: PhotoSource) {
        setPresented(emptyList())
        setTab(AppTab.Photos)
        setPath(AppTab.Photos, emptyList())
        setPhotoSource(source)
    }

    /** The first-time guide, over the Files tab's root. */
    fun startGuide() {
        setPresented(emptyList())
        setTab(AppTab.Files)
        setPath(AppTab.Files, emptyList())
        setGuideRequested(true)
    }

    /** Shows the folder picker and waits for its answer; null when it was closed without one. */
    suspend fun pickFolder(title: String): FolderPick? = suspendCancellableCoroutine { cont ->
        val id = UUID.randomUUID().toString()
        picks[id] = cont
        cont.invokeOnCancellation {
            picks.remove(id)
            closePick(id)
        }
        present(Route.FolderPicker(title = title, id = id))
    }

    /** Called by whoever draws `Route.FolderPicker`. */
    fun finishPick(id: String, pick: FolderPick?) {
        val cont = picks.remove(id)
        if (cont != null && cont.isActive) cont.resumeWith(Result.success(pick))
        closePick(id)
    }

    fun toast(text: String, undo: (() -> Unit)? = null, action: String? = null) {
        setMessage(Toast(text = text, undo = undo, action = action))
    }

    private fun closePick(id: String) {
        val index = _presented.value.indexOfFirst { pickId(it.route) == id }
        if (index >= 0) updatePresented(_presented.value.take(index))
    }

    private fun pickId(route: Route): String? = (route as? Route.FolderPicker)?.id

    private fun updatePresented(list: List<Presented>) {
        _presented.value = list
        cancelClosedPicks()
    }

    private fun cancelClosedPicks() {
        val open = _presented.value.mapNotNull { pickId(it.route) }.toSet()
        for (id in picks.keys.toList()) {
            if (id !in open) {
                val cont = picks.remove(id) ?: continue
                if (cont.isActive) cont.resumeWith(Result.success(null))
            }
        }
    }
}
