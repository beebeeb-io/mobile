package io.beebeeb.drive.areas.photos

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.BackupSummary
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.PhotoListingNotice
import io.beebeeb.drive.core.PhotoSource
import io.beebeeb.drive.core.PhotoTotals
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.fileSize
import io.beebeeb.drive.kit.listText
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AChip
import io.beebeeb.kit.AEmpty
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToLong

/** One chip over the grid: a device backup or a Drive folder. */
data class PhotoChip(val source: PhotoSource, val label: String, val locked: Boolean = false)

fun formatNumber(value: Int): String = NumberFormat.getIntegerInstance(Locale.getDefault()).format(value)

@Composable
private fun joinDot(parts: List<String>): String {
    if (parts.isEmpty()) return ""
    var out = parts.first()
    for (i in 1 until parts.size) out = stringResource(R.string.photos_dot, out, parts[i])
    return out
}

/** "24,742 photos · 842 videos · 216 GB", with what is zero left out. */
@Composable
fun photoTotalsText(totals: PhotoTotals): String {
    val parts = mutableListOf<String>()
    if (totals.photos > 0) parts.add(pluralStringResource(R.plurals.photos_totals_photos, totals.photos, formatNumber(totals.photos)))
    if (totals.videos > 0) parts.add(pluralStringResource(R.plurals.photos_totals_videos, totals.videos, formatNumber(totals.videos)))
    if (totals.bytes > 0) parts.add(totals.bytes.fileSize())
    return joinDot(parts)
}

/** "3 photos · 42 MB" under the count of the selection bar. */
@Composable
fun photoPickedText(count: Int, bytes: Long): String {
    val words = pluralStringResource(R.plurals.photos_count_plain, count, formatNumber(count))
    return stringResource(R.string.photos_dot, words, bytes.fileSize())
}

private val WeekdayFull: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE", Locale.getDefault())
private val DayMonthFull: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM", Locale.getDefault())
private val DayMonthYearFull: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.getDefault())

/** A day over the grid: Today, Yesterday, the weekday inside the last week, then "12 October". */
@Composable
fun photoDayTitle(day: Instant): String {
    val zone = ZoneId.systemDefault()
    val today = Instant.now().atZone(zone).toLocalDate()
    val date = day.atZone(zone).toLocalDate()
    val days = ChronoUnit.DAYS.between(date, today)
    return when {
        date == today -> stringResource(R.string.photos_today)
        days == 1L -> stringResource(R.string.photos_yesterday)
        days in 2L..6L -> WeekdayFull.format(date)
        date.year == today.year -> DayMonthFull.format(date)
        else -> DayMonthYearFull.format(date)
    }
}

/** A video's length as "0:24" or "1:02:03"; nothing when the length is not known. */
fun durationText(seconds: Double?): String? {
    if (seconds == null || seconds.isNaN() || seconds < 0) return null
    val total = seconds.roundToLong()
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
}

/** What TalkBack reads at a picture: kind, name, length, locked, still uploading. */
@Composable
fun photoSpoken(item: FileItem, length: String?): String {
    val parts = mutableListOf<String>()
    parts.add(stringResource(if (item.kind == FileKind.Video) R.string.photos_video else R.string.photos_photo))
    parts.add(item.name)
    if (length != null) parts.add(length)
    if (item.locked) parts.add(stringResource(R.string.photos_locked))
    if (item.waitingUpload) parts.add(stringResource(R.string.photos_still_uploading))
    return parts.joinToString(", ")
}

/** The chips over the grid: All first when there is a choice. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PhotosChips(chips: List<PhotoChip>, current: PhotoSource, onChoose: (PhotoChip) -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        chips.forEach { chip ->
            AChip(label = chip.label, onClick = { onChoose(chip) }, on = chip.source == current)
        }
    }
}

/** The library is still being listed, or could not be listed whole. */
@Composable
fun PhotosNotice(notice: PhotoListingNotice, onRetry: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = AkSize.gutter, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AIcon(icon = AkIcon.CloudOff, size = 20.dp, tint = Ak.colors.sub)
        Text(notice.text, modifier = Modifier.weight(1f), style = Ak.type.sub, color = Ak.colors.ink2)
        if (notice.canRetry) {
            ABtn(label = stringResource(R.string.photos_retry), onClick = onRetry, kind = ABtnKind.Text, size = ABtnSize.Small)
        } else {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), color = Ak.colors.amber, strokeWidth = 2.dp)
        }
    }
}

/** One line about the backup under the chips; a tap goes to Backups, or to Android settings when access is off. */
@Composable
fun PhotosBackupLine(services: Services, denied: Boolean, limited: Boolean, onOpenBackups: () -> Unit) {
    val settings by services.backup.settings.collectAsState()
    val status by services.backup.status.collectAsState()
    val online by services.system.online.collectAsState()
    val summary = services.backup.summary
    val last = status.lastBackup?.listText()
    val text: String
    val detail: String?
    when {
        !settings.photos -> {
            text = stringResource(R.string.photos_backup_off)
            detail = null
        }
        denied -> {
            text = stringResource(R.string.photos_access_off)
            detail = stringResource(R.string.photos_open_settings)
        }
        !online -> {
            text = stringResource(R.string.photos_paused)
            detail = stringResource(R.string.photos_no_connection)
        }
        else -> when (summary) {
            is BackupSummary.Uploading -> {
                text = if (summary.left > 0) {
                    pluralStringResource(R.plurals.photos_backing_up, summary.left, summary.left)
                } else {
                    stringResource(R.string.photos_backing_up_now)
                }
                detail = if (settings.wifiOnly) stringResource(R.string.photos_wifi) else null
            }
            BackupSummary.NoAccess -> {
                text = stringResource(R.string.photos_access_off)
                detail = stringResource(R.string.photos_open_settings)
            }
            BackupSummary.Scanning -> {
                text = stringResource(R.string.photos_checking_backup)
                detail = null
            }
            BackupSummary.WaitingForWifi -> {
                text = stringResource(R.string.photos_paused)
                detail = stringResource(R.string.photos_waiting_wifi)
            }
            BackupSummary.Paused -> {
                text = stringResource(R.string.photos_paused)
                detail = status.blocked
            }
            BackupSummary.Blocked -> {
                text = stringResource(R.string.photos_paused)
                detail = status.blocked ?: stringResource(R.string.photos_cant_check)
            }
            BackupSummary.Failed -> {
                text = stringResource(R.string.photos_backup_failed)
                detail = null
            }
            BackupSummary.Waiting, BackupSummary.Off -> {
                text = stringResource(R.string.photos_backup_on)
                detail = last
            }
            BackupSummary.Done -> {
                val any = status.total > 0
                val all = if (limited || settings.albums != null) {
                    stringResource(R.string.photos_selected_backed_up)
                } else {
                    stringResource(R.string.photos_all_backed_up)
                }
                text = if (any) all else stringResource(R.string.photos_backup_on)
                detail = last
            }
        }
    }
    val colors = Ak.colors
    val tap = {
        if (denied && settings.photos) services.system.openSettings() else onOpenBackups()
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = tap)
            .heightIn(min = 48.dp)
            .padding(horizontal = AkSize.gutter, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AIcon(icon = AkIcon.Sync, size = 20.dp, tint = colors.sub)
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = colors.ink)) { append(text) }
                if (detail != null) {
                    withStyle(SpanStyle(color = colors.ink2)) {
                        append(" · ")
                        append(detail)
                    }
                }
            },
            style = Ak.type.sub,
        )
    }
}

/** An empty state with a yellow action button when it has one. */
@Composable
fun PhotosEmpty(
    icon: AkIcon,
    title: String,
    text: String?,
    tone: AkTone = AkTone.Neutral,
    action: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val slot: (@Composable () -> Unit)? = if (action != null && onAction != null) {
        { StateButton(title = action, style = StateButtonStyle.Amber, onClick = onAction) }
    } else {
        null
    }
    AEmpty(icon = icon, title = title, text = text, action = slot, tone = tone)
}

/** Plain tiles in the grid's place until the days arrive. */
@Composable
fun PhotosLoading(cols: Int, modifier: Modifier = Modifier) {
    val loading = stringResource(R.string.photos_loading)
    val columns = cols.coerceAtLeast(1)
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        modifier = modifier.fillMaxSize().clearAndSetSemantics { contentDescription = loading },
        contentPadding = PaddingValues(bottom = 80.dp),
    ) {
        items(columns * 8) {
            Box(Modifier.padding(1.dp).aspectRatio(1f).background(Ak.colors.tile))
        }
    }
}
