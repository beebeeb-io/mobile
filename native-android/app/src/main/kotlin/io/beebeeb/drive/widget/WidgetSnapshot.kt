package io.beebeeb.drive.widget

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.glance.color.ColorProvider
import io.beebeeb.drive.R
import io.beebeeb.drive.kit.formatSize
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The same colours as the kit, which keeps its own to itself. Day first, night second. */
internal object WidgetPalette {
    val surface = ColorProvider(day = Color(0xFFFFFFFF), night = Color(0xFF100D09))
    val ink = ColorProvider(day = Color(0xFF14110D), night = Color(0xFFF5F3F0))
    val sub = ColorProvider(day = Color(0xFF6C6863), night = Color(0xFF9E9B97))
    val track = ColorProvider(day = Color(0xFFDEDEDE), night = Color(0xFF322D27))
    val line = ColorProvider(day = Color(0xFFDEDEDE), night = Color(0xFF322D27))
    val amber = ColorProvider(day = Color(0xFFF7B900), night = Color(0xFFF7B900))
}

/** What the Backup widget and the backup part of the medium widget can say (DA-1005 to DA-1011). */
enum class BackupState { SignedOut, Off, BackedUp, BackingUp, WaitingForWifi, Paused, NeedsAppOpen, Failed, StorageFull, Ready }

/** What a widget shows: counts, sizes and one time. Nothing about the account is kept here. */
data class WidgetSnapshot(
    val signedIn: Boolean = false,
    val photosOn: Boolean = false,
    val storageUsed: Long = 0L,
    val storageTotal: Long = 0L,
    val done: Int = 0,
    val total: Int = 0,
    val failed: Int = 0,
    val lastBackupMs: Long = 0L,
    val state: BackupState = BackupState.SignedOut,
)

/** The choice of a small widget: Storage or Backup (DA-1001b). */
enum class WidgetChoice(val key: String, val label: Int, val text: Int) {
    Storage("storage", R.string.widget_storage_name, R.string.widget_storage_text),
    Backup("backup", R.string.widget_backup_name, R.string.widget_backup_text),
    ;

    companion object {
        fun of(key: String?): WidgetChoice = entries.firstOrNull { it.key == key } ?: Storage
    }
}

/** Where a tap goes. [WidgetRouteActivity] turns each one into a page of the app. */
enum class WidgetRoute(val key: String) {
    Storage("storage"),
    Backups("backups"),
    Failures("failures"),
    Continue("continue"),
    SignIn("signin"),
}

/** One part of a widget: what it says, its bar and where a tap goes. */
data class WidgetPart(
    val title: String,
    val lines: List<String>,
    /** 0 to 1, null for no bar. */
    val fraction: Float?,
    /** What TalkBack reads for this part as one button. */
    val description: String,
    val route: WidgetRoute,
)

/** The words of every state, from the snapshot alone (never a file name or an account detail). */
object WidgetContent {
    fun signedOut(context: Context): WidgetPart {
        val title = context.getString(R.string.widget_needs_app_title)
        val sub = context.getString(R.string.widget_sign_in_sub)
        return WidgetPart(
            title = title,
            lines = listOf(sub),
            fraction = null,
            description = context.getString(R.string.widget_brand) + ". " + title + ", " + sub,
            route = WidgetRoute.SignIn,
        )
    }

    fun storage(context: Context, s: WidgetSnapshot, medium: Boolean): WidgetPart {
        if (!s.signedIn) return signedOut(context)
        val used = formatSize(s.storageUsed)
        val total = formatSize(s.storageTotal)
        val fraction = if (s.storageTotal > 0L) {
            (s.storageUsed.toDouble() / s.storageTotal.toDouble()).coerceIn(0.0, 1.0).toFloat()
        } else {
            null
        }
        val hasTotal = s.storageTotal > 0L
        val sub = if (hasTotal) {
            context.getString(if (medium) R.string.widget_storage_of_used else R.string.widget_storage_of, total)
        } else {
            ""
        }
        val lines = if (hasTotal) listOf(sub) else emptyList()
        val description = if (medium) {
            context.getString(R.string.widget_storage_a11y, used, total)
        } else {
            context.getString(R.string.widget_brand) + ". " + if (hasTotal) used + ", " + sub else used
        }
        return WidgetPart(
            title = used,
            lines = lines,
            fraction = fraction,
            description = description,
            route = WidgetRoute.Storage,
        )
    }

    fun backup(context: Context, s: WidgetSnapshot, small: Boolean): WidgetPart {
        if (s.state == BackupState.SignedOut || !s.signedIn) return signedOut(context)
        val prefix = if (small) context.getString(R.string.widget_brand) + ". " else ""
        fun part(title: String, lines: List<String>, fraction: Float?, route: WidgetRoute): WidgetPart = WidgetPart(
            title = title,
            lines = lines,
            fraction = fraction,
            description = prefix + title + ", " + lines.joinToString(", "),
            route = route,
        )
        val fraction = if (s.total > 0) (s.done.toFloat() / s.total.toFloat()).coerceIn(0f, 1f) else 0f
        return when (s.state) {
            BackupState.SignedOut -> signedOut(context)
            BackupState.Off -> part(
                context.getString(R.string.widget_backup_off_title),
                listOf(context.getString(R.string.widget_backup_off_sub)),
                null,
                WidgetRoute.Backups,
            )
            BackupState.BackedUp -> part(
                context.getString(R.string.widget_backed_up),
                listOf(lastBackup(context, s.lastBackupMs)),
                1f,
                WidgetRoute.Backups,
            )
            BackupState.BackingUp -> part(
                context.getString(R.string.widget_backing_up),
                listOf(context.getString(R.string.widget_count_photos, s.done, s.total)),
                fraction,
                WidgetRoute.Backups,
            )
            BackupState.WaitingForWifi -> part(
                context.getString(R.string.widget_waiting),
                listOf(
                    context.getString(R.string.widget_for_wifi),
                    context.getString(R.string.widget_count, s.done, s.total),
                ),
                fraction,
                WidgetRoute.Backups,
            )
            BackupState.Paused -> part(
                context.getString(R.string.widget_paused),
                listOf(context.getString(R.string.widget_count_photos, s.done, s.total)),
                fraction,
                WidgetRoute.Backups,
            )
            BackupState.NeedsAppOpen -> part(
                context.getString(R.string.widget_needs_app_title),
                listOf(context.getString(R.string.widget_needs_app_sub)),
                null,
                WidgetRoute.Continue,
            )
            BackupState.Failed -> part(
                context.resources.getQuantityString(R.plurals.widget_items_failed, s.failed, s.failed),
                listOf(context.getString(R.string.widget_failed_open)),
                null,
                WidgetRoute.Failures,
            )
            BackupState.StorageFull -> part(
                context.getString(R.string.widget_storage_full),
                listOf(context.getString(R.string.widget_storage_full_sub)),
                null,
                WidgetRoute.Storage,
            )
            BackupState.Ready -> part(
                context.getString(R.string.widget_backup_ready),
                listOf(context.getString(R.string.widget_count_photos, s.done, s.total)),
                fraction,
                WidgetRoute.Backups,
            )
        }
    }

    /** "Today, 09:12" or "12 Dec, 09:12": the time the last backup finished (DA-1005). */
    private fun lastBackup(context: Context, ms: Long): String {
        if (ms <= 0L) return context.getString(R.string.backup_never)
        val zone = ZoneId.systemDefault()
        val at = Instant.ofEpochMilli(ms).atZone(zone)
        val clock = at.format(DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault()))
        return if (at.toLocalDate() == LocalDate.now(zone)) {
            context.getString(R.string.widget_today, clock)
        } else {
            at.format(DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.getDefault()))
        }
    }
}
