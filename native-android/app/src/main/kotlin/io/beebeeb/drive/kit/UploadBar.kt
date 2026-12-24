package io.beebeeb.drive.kit

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.UploadState
import io.beebeeb.drive.live.transfers.UploadNotifications
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.ARing

/**
 * DA-0426 and DA-0426b: the upload bar. It floats like the navigation bar and has its height: a ring and
 * "Uploading 3 of 5" with "53 MB left", or "Two versions, choose one" while a file waits for an answer.
 * A tap opens Uploads. It goes away when everything is done.
 */
@Composable
fun UploadBar(services: Services, router: Router, modifier: Modifier = Modifier) {
    val items by services.transfers.items.collectAsState()
    val conflicts by services.transfers.conflicts.collectAsState()
    val live = items.any { it.state !is UploadState.Done }
    val visible = live || conflicts.isNotEmpty()
    val sending = UploadNotifications.progressOf(items)
    val shape = CircleShape

    AnimatedVisibility(visible = visible, modifier = modifier) {
        val title = when {
            conflicts.isNotEmpty() -> stringResource(R.string.kit_two_versions)
            sending != null -> stringResource(R.string.uploads_notify_title, sending.step, sending.total)
            else -> stringResource(R.string.add_uploads_title)
        }
        val sub = if (sending != null && sending.leftBytes > 0L) {
            stringResource(R.string.uploads_notify_left, formatSize(sending.leftBytes))
        } else {
            null
        }
        val spoken = listOfNotNull(title, sub).joinToString(", ")
        val open = { router.present(Route.Uploads) }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .dropShadow(shape, Shadow(radius = 24.dp, color = Ak.colors.shadow, offset = DpOffset(0.dp, 6.dp)))
                .background(Ak.colors.raise, shape)
                .border(AkSize.line, Ak.colors.line, shape)
                .clickable(role = Role.Button, onClick = open)
                .clearAndSetSemantics {
                    contentDescription = spoken
                    role = Role.Button
                    onClick {
                        open()
                        true
                    }
                }
                .padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val progress = sending?.let { (it.percent / 100f).coerceIn(0f, 1f) }
            ARing(value = progress, size = 24.dp)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = Ak.type.body.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp),
                    color = Ak.colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (sub != null) {
                    Text(
                        text = sub,
                        style = Ak.type.sub.copy(fontSize = 13.sp, lineHeight = 16.sp),
                        color = Ak.colors.sub,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
