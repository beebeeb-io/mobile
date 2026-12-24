package io.beebeeb.drive.kit

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.beebeeb.drive.R
import io.beebeeb.drive.account.openPlans
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.SyncState
import io.beebeeb.drive.core.UploadState
import io.beebeeb.drive.live.transfers.UploadNotifications
import io.beebeeb.kit.ABanner
import io.beebeeb.kit.ATextAction
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkTone
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Where the banner stands. Offline is not shown on a page that is not a list. */
enum class BannerPage { List, Other, Outside }

/** "18,240" with the commas of the phone's own language group. */
internal fun countText(value: Int): String = NumberFormat.getIntegerInstance(Locale.getDefault()).format(value)

/**
 * What the person closed, and at what number, so that it stays closed until the number goes up (DA-0102, DA-0103).
 */
@Stable
class BannerMemory internal constructor(private val store: SharedPreferences?) {
    var sync: Int by mutableIntStateOf(store?.getInt(KEY_SYNC, 0) ?: 0)
    var backup: Int by mutableIntStateOf(store?.getInt(KEY_BACKUP, 0) ?: 0)
    var almost: Long by mutableLongStateOf(store?.getLong(KEY_ALMOST, 0L) ?: 0L)
    var news: String? by mutableStateOf(store?.getString(KEY_NEWS, null))
    var problems: Int? by mutableStateOf(store?.getInt(KEY_PROBLEMS, NOT_SET)?.takeIf { it != NOT_SET })
    var updated: Instant? by mutableStateOf(store?.getLong(KEY_UPDATED, 0L)?.takeIf { it > 0L }?.let { Instant.ofEpochMilli(it) })

    fun dismissSync(count: Int) {
        sync = count
        store?.edit()?.putInt(KEY_SYNC, count)?.apply()
    }

    fun rememberProblems(count: Int) {
        problems = count
        store?.edit()?.putInt(KEY_PROBLEMS, count)?.apply()
    }

    fun rememberUpdated(at: Instant) {
        updated = at
        store?.edit()?.putLong(KEY_UPDATED, at.toEpochMilli())?.apply()
    }

    fun dismissBackup(count: Int) {
        backup = count
        store?.edit()?.putInt(KEY_BACKUP, count)?.apply()
    }

    /** From 0 to 100: the fill of the plan the almost-full banner was closed at. */
    fun dismissAlmost(percent: Long) {
        almost = percent
        store?.edit()?.putLong(KEY_ALMOST, percent)?.apply()
    }

    fun dismissNews(id: String) {
        news = id
        store?.edit()?.putString(KEY_NEWS, id)?.apply()
    }

    /** What one account closed says nothing about the next. */
    fun forget() {
        sync = 0
        backup = 0
        almost = 0L
        news = null
        problems = null
        updated = null
        store?.edit()?.clear()?.apply()
    }

    private companion object {
        const val KEY_SYNC = "sync"
        const val KEY_BACKUP = "backup"
        const val KEY_ALMOST = "almost"
        const val KEY_NEWS = "news"
        const val KEY_PROBLEMS = "problems"
        const val KEY_UPDATED = "updated"
        const val NOT_SET = -1
    }
}

@Composable
fun rememberBannerMemory(): BannerMemory {
    val context = LocalContext.current
    return remember(context) {
        BannerMemory(context.applicationContext.getSharedPreferences("banners", Context.MODE_PRIVATE))
    }
}

/**
 * One banner at a time, in the order of the drawing (DA-0101 to 0106): signed out, storage full, offline, sync
 * problem, backup problem, storage almost full, the plan's notice, then what the server announces. Put it as the
 * first item of the list. [signedOut] comes from the session of the account package, which is not part of [Services].
 */
@Composable
fun BannerStack(
    page: BannerPage,
    services: Services,
    router: Router,
    modifier: Modifier = Modifier,
    signedOut: Boolean = false,
    onSignIn: () -> Unit = {},
    memory: BannerMemory? = null,
) {
    val mem = memory ?: rememberBannerMemory()
    val inside = page != BannerPage.Outside
    val plan by services.plan.collectAsState()
    val online by services.system.online.collectAsState()
    val syncState by services.files.syncState.collectAsState()
    val backup by services.backup.status.collectAsState()
    val announcement by services.system.announcement.collectAsState()
    val filesLocation by services.system.filesLocation.collectAsState()
    val uploads by services.transfers.items.collectAsState()
    val clashes by services.transfers.conflicts.collectAsState()
    val context = LocalContext.current

    LaunchedEffect(syncState, inside) {
        val state = syncState
        if (state is SyncState.Idle && state.updated != null) mem.rememberUpdated(state.updated)
    }

    LaunchedEffect(services.files, inside) {
        if (!inside) return@LaunchedEffect
        launch {
            services.files.changes.collect { readProblems(services, mem) }
        }
        readProblems(services, mem)
    }

    val failedUploads = if (inside) uploads.count { it.state is UploadState.Failed } else 0
    val sending = if (inside) UploadNotifications.progressOf(uploads) else null
    val stuck = if (inside) mem.problems ?: failedUploads else 0
    val unsaved = if (inside) backup.failed else 0
    LaunchedEffect(stuck, inside) { if (inside && stuck < mem.sync) mem.dismissSync(stuck) }
    LaunchedEffect(unsaved, inside) { if (inside && unsaved < mem.backup) mem.dismissBackup(unsaved) }

    val limit = if (inside) plan?.limit ?: 0L else 0L
    val used = if (inside) plan?.used ?: 0L else 0L
    val pct = if (limit > 0L) (used * 100L / limit).toInt() else 0
    val full = limit > 0L && used >= limit
    val almost = limit > 0L && !full && pct >= 90
    val showAlmost = almost && (mem.almost == 0L || pct >= mem.almost + 2)
    LaunchedEffect(limit, pct) { if (limit > 0L && pct < 90 && mem.almost != 0L) mem.dismissAlmost(0L) }

    val ended = inside && signedOut
    val news = announcement?.takeIf { it.id != mem.news }
    val notice = if (inside) plan?.notice else null
    // DA-0712: the full-storage banner leads to the plans only where a plan can be bought here (the same condition as Storage).
    val p = plan
    val showPlans = p != null && p.name in setOf("Starter", "Basic", "Personal")

    when {
        ended -> ABanner(
            title = stringResource(R.string.status_signed_out_title),
            modifier = modifier,
            text = if (filesLocation) {
                stringResource(R.string.status_signed_out_text_files)
            } else {
                stringResource(R.string.status_signed_out_text)
            },
            tone = AkTone.Amber,
            icon = AkIcon.Warn,
            action = ATextAction(label = stringResource(R.string.status_sign_in), onClick = onSignIn),
        )
        full -> ABanner(
            title = stringResource(R.string.status_full_title),
            modifier = modifier,
            text = stringResource(R.string.status_full_text),
            tone = AkTone.Red,
            icon = AkIcon.Warn,
            action = ATextAction(label = stringResource(R.string.status_storage_action), onClick = {
                if (showPlans) router.openPlans() else router.push(Route.Storage)
            }),
        )
        page != BannerPage.Other && !online -> OfflineBanner(
            updated = mem.updated ?: (syncState as? SyncState.Idle)?.updated,
            modifier = modifier,
        )
        inside && clashes.isNotEmpty() -> ABanner(
            title = stringResource(R.string.add_conflicts_link),
            modifier = modifier,
            tone = AkTone.Amber,
            icon = AkIcon.Warn,
            action = ATextAction(label = stringResource(R.string.status_view), onClick = { router.present(Route.Conflict(clashes.first().id)) }),
        )
        stuck > mem.sync -> ABanner(
            title = pluralStringResource(R.plurals.status_sync_title, stuck, countText(stuck)),
            modifier = modifier,
            text = stringResource(R.string.status_sync_text),
            tone = AkTone.Amber,
            icon = AkIcon.Warn,
            action = ATextAction(
                label = stringResource(R.string.status_view),
                onClick = {
                    if (mem.problems == null) router.present(Route.Uploads) else router.push(Route.SyncProblems)
                },
            ),
            onClose = { mem.dismissSync(stuck) },
            announce = true,
        )
        unsaved > mem.backup -> ABanner(
            title = pluralStringResource(R.plurals.status_backup_title, unsaved, countText(unsaved)),
            modifier = modifier,
            text = if (services.backup.restIsBackedUp) stringResource(R.string.status_backup_text) else null,
            tone = AkTone.Amber,
            icon = AkIcon.Warn,
            action = ATextAction(
                label = stringResource(R.string.status_view),
                onClick = { router.push(Route.BackupFailures) },
            ),
            onClose = { mem.dismissBackup(unsaved) },
            announce = true,
        )
        sending != null -> ABanner(
            title = stringResource(R.string.uploads_notify_title, sending.step, sending.total),
            modifier = modifier,
            tone = AkTone.Neutral,
            icon = AkIcon.Upload,
            action = ATextAction(label = stringResource(R.string.status_view), onClick = { router.present(Route.Uploads) }),
        )
        showAlmost -> ABanner(
            title = stringResource(R.string.status_almost_title),
            modifier = modifier,
            text = stringResource(R.string.status_almost_text, formatSize(used), formatSize(limit)),
            tone = AkTone.Amber,
            icon = AkIcon.Warn,
            action = ATextAction(label = stringResource(R.string.status_storage_action), onClick = { router.push(Route.Storage) }),
            onClose = { mem.dismissAlmost(pct.toLong()) },
            announce = true,
        )
        notice != null -> ABanner(
            title = notice,
            modifier = modifier,
            tone = AkTone.Amber,
            icon = AkIcon.Warn,
        )
        news != null -> ABanner(
            title = news.text,
            modifier = modifier,
            tone = AkTone.Neutral,
            action = news.url?.let { url ->
                ATextAction(
                    label = stringResource(R.string.status_read_more),
                    onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url)) } },
                )
            },
            onClose = { mem.dismissNews(news.id) },
            announce = true,
        )
        else -> Unit
    }
}

private suspend fun readProblems(services: Services, mem: BannerMemory) {
    try {
        mem.rememberProblems(services.files.syncProblems().size)
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        // No list this time: the failed uploads stand in for the count, and View shows them.
    }
}

/** DA-0101: quiet grey, no button and no X; it goes away when the connection returns. */
@Composable
private fun OfflineBanner(updated: Instant?, modifier: Modifier) {
    val text = if (updated == null) {
        stringResource(R.string.status_offline_unknown)
    } else {
        stringResource(R.string.status_offline_from, whenText(updated))
    }
    ABanner(
        title = stringResource(R.string.status_offline_title),
        modifier = modifier,
        text = text,
        tone = AkTone.Neutral,
        icon = AkIcon.CloudOff,
    )
}

/** "today at 09:12", "yesterday at 09:12", or "2 Nov at 09:12". */
@Composable
private fun whenText(instant: Instant): String {
    val zone = ZoneId.systemDefault()
    val now = Instant.now()
    val date = instant.atZone(zone).toLocalDate()
    val today = now.atZone(zone).toLocalDate()
    return when (date) {
        today -> stringResource(R.string.status_offline_today, instant.clockTime(zone))
        today.minusDays(1) -> stringResource(R.string.status_offline_yesterday, instant.clockTime(zone))
        else -> stringResource(R.string.status_offline_day, instant.dayText(now, zone), instant.clockTime(zone))
    }
}

/** DA-0107: "Link copied", unless Android 13 and later shows that something was copied itself. */
fun linkCopied(router: Router, text: String) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) router.toast(text)
}

/** DA-0108: "Moved to Trash" with Undo; the move has already happened and Undo puts it back. */
fun movedWithUndo(router: Router, text: String, undo: () -> Unit) {
    router.toast(text, undo)
}

/** DA-0109: what failed and how to fix it, with Try again. */
fun failedWithRetry(router: Router, text: String, retry: () -> Unit) {
    router.toast(text, retry)
}
