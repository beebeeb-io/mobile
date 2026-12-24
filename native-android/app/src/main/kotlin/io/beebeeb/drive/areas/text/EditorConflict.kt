package io.beebeeb.drive.areas.text

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.beebeeb.drive.R
import io.beebeeb.drive.core.ConflictChoice
import io.beebeeb.drive.core.FileVersion
import io.beebeeb.drive.kit.TwoVersionsSheet
import io.beebeeb.drive.kit.clockTime
import io.beebeeb.drive.kit.dayText
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs

/**
 * DA-1526: the file changed somewhere else while it was edited here. The same sheet as for two versions of a
 * synced file (DA-0429): what is here (not saved, and how many lines changed) and what came from the other device.
 * There is no Cancel: swipe down, back or a tap outside returns to the editor and saves nothing.
 */
@Composable
internal fun EditorConflictSheet(
    name: String,
    mineText: String,
    theirsText: String,
    version: FileVersion?,
    onDismiss: () -> Unit,
    choose: (ConflictChoice) -> Unit,
) {
    val otherDevice = stringResource(R.string.text_editor_other_device)
    val device = version?.device ?: otherDevice
    val note = stringResource(R.string.text_editor_conflict_note, device)
    val mineLabel = stringResource(R.string.text_editor_your_edit)
    val whenText = if (version != null) {
        val time = if (isToday(version.date)) version.date.clockTime() else version.date.dayText()
        time + " · " + stringResource(R.string.text_editor_version_n, version.number)
    } else {
        stringResource(R.string.text_editor_newer)
    }
    val added = lineCountOf(mineText) - lineCountOf(theirsText)
    val delta = if (added == 0) {
        ""
    } else {
        val count = abs(added)
        val part = if (added > 0) {
            if (count == 1) stringResource(R.string.text_editor_lines_added_one, count)
            else stringResource(R.string.text_editor_lines_added_many, count)
        } else {
            if (count == 1) stringResource(R.string.text_editor_lines_removed_one, count)
            else stringResource(R.string.text_editor_lines_removed_many, count)
        }
        " · $part"
    }
    val mineValue = stringResource(R.string.text_editor_not_saved) + delta
    val deviceForSheet = version?.device ?: stringResource(R.string.actions_another_device)
    TwoVersionsSheet(
        name = name,
        mineValue = mineValue,
        theirsValue = whenText,
        onDismiss = onDismiss,
        choose = choose,
        note = note,
        mineLabel = mineLabel,
        device = deviceForSheet,
    )
}

/** The lines as the conflict count takes them: every new line starts another, also at the end. */
internal fun lineCountOf(text: String): Int = text.count { it == '\n' } + 1

private fun isToday(date: Instant): Boolean {
    val zone = ZoneId.systemDefault()
    return date.atZone(zone).toLocalDate() == Instant.now().atZone(zone).toLocalDate()
}
