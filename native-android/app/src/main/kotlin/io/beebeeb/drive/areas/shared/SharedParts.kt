package io.beebeeb.drive.areas.shared

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.sharing.initialsOf
import io.beebeeb.drive.core.ShareLink
import io.beebeeb.drive.core.SharedWithMe
import io.beebeeb.drive.kit.symbol
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ATag
import io.beebeeb.kit.ATile
import io.beebeeb.kit.AkTone
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import java.time.Instant
import java.time.ZoneId

/** DA-0501: the card of an invite that waits for you: who wants to share what, with Decline and Accept. */
@Composable
internal fun RequestCard(
    invite: io.beebeeb.drive.core.Invite,
    busy: Boolean,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    val who = inviteWho(invite)
    val sub = stringResource(if (invite.isFolder) R.string.shared_want_folder else R.string.shared_want_file, who)
    val acceptLabel = stringResource(R.string.shared_accept_named, invite.name)
    val declineLabel = stringResource(R.string.shared_decline_named, invite.name)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AkSize.gutter, vertical = 8.dp)
            .background(Ak.colors.raise, RoundedCornerShape(AkSize.cornerBlock))
            .padding(16.dp),
    ) {
        Text(
            text = invite.name.ifBlank { who },
            color = Ak.colors.ink,
            style = Ak.type.body.copy(fontWeight = FontWeight.SemiBold),
        )
        Text(
            text = sub,
            modifier = Modifier.padding(top = 4.dp),
            color = Ak.colors.sub,
            style = Ak.type.sub,
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ABtn(
                label = stringResource(R.string.shared_decline),
                onClick = onDecline,
                modifier = Modifier.semantics { contentDescription = declineLabel },
                kind = ABtnKind.Tonal,
                size = ABtnSize.Medium,
                enabled = !busy,
            )
            Spacer(Modifier.width(8.dp))
            ABtn(
                label = stringResource(R.string.shared_accept),
                onClick = onAccept,
                modifier = Modifier.semantics { contentDescription = acceptLabel },
                kind = ABtnKind.Main,
                size = ABtnSize.Medium,
                enabled = !busy,
            )
        }
    }
}

/** A sent invite the other person accepted and that waits for my approval. Folders are approved on the web. */
@Composable
internal fun ApprovalRow(
    invite: io.beebeeb.drive.core.Invite,
    busy: Boolean,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
) {
    val who = inviteWho(invite)
    val subRes = if (invite.isFolder) R.string.shared_accepted_approve_folder else R.string.shared_accepted_approve_file
    ARow(
        title = who,
        lead = ALead.Letter(initialsOf(who)),
        sub = stringResource(subRes, who),
        trailing = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ABtn(
                    label = stringResource(R.string.shared_decline),
                    onClick = onDecline,
                    kind = ABtnKind.Text,
                    size = ABtnSize.Small,
                    enabled = !busy,
                )
                if (!invite.isFolder) {
                    ABtn(
                        label = stringResource(R.string.shared_approve),
                        onClick = onApprove,
                        kind = ABtnKind.Tonal,
                        size = ABtnSize.Small,
                        enabled = !busy,
                    )
                }
            }
        },
    )
}

/** DA-0502: one item I shared with people, with the names of the people. */
@Composable
internal fun GroupRow(
    group: SharedGroup,
    onOpen: (() -> Unit)?,
    onMore: () -> Unit,
) {
    val pendingTag: (@Composable () -> Unit)? = if (group.pending) {
        { ATag(text = stringResource(R.string.shared_pending), tone = AkTone.Amber) }
    } else {
        null
    }
    ARow(
        title = group.name,
        lead = ALead.Tile(icon = if (group.isFolder) AkIcon.Folder else AkIcon.File),
        sub = group.people.joinToString(", "),
        tag = pendingTag,
        onMore = onMore,
        onClick = onOpen,
    )
}

/** DA-0502: one link I shared. */
@Composable
internal fun LinkRow(
    link: ShareLink,
    now: Instant,
    zone: ZoneId,
    onOpen: (() -> Unit)?,
    onMore: () -> Unit,
) {
    val res = LocalContext.current.resources
    val tag: (@Composable () -> Unit)? = when {
        linkExpired(link) -> {
            { ATag(text = stringResource(R.string.shared_tag_expired)) }
        }
        link.paused -> {
            { ATag(text = stringResource(R.string.shared_tag_paused)) }
        }
        else -> null
    }
    ARow(
        title = linkName(link, res),
        lead = ALead.Tile(icon = linkIcon(link)),
        sub = lineLink(link, res, now, zone),
        tag = tag,
        onMore = onMore,
        onClick = onOpen,
    )
}

/** DA-0501: one item someone shared with me. */
@Composable
internal fun WithMeRow(
    shared: SharedWithMe,
    now: Instant,
    zone: ZoneId,
    onOpen: () -> Unit,
    onMore: () -> Unit,
) {
    val res = LocalContext.current.resources
    ARow(
        title = shared.item.name,
        lead = ALead.Tile(icon = shared.item.symbol),
        sub = lineWithMe(shared, res, now, zone),
        onMore = onMore,
        onClick = onOpen,
    )
}

/** DA-0509: nothing shared by me: the sentence with the three-dot icon inside it. */
@Composable
internal fun EmptyByMe(modifier: Modifier = Modifier) {
    val dotsLabel = stringResource(R.string.shared_three_dots)
    val sentence = buildAnnotatedString {
        append(stringResource(R.string.shared_empty_by_pre))
        appendInlineContent("dots", dotsLabel)
        append(stringResource(R.string.shared_empty_by_post))
    }
    val dots = InlineTextContent(
        Placeholder(width = 18.sp, height = 18.sp, placeholderVerticalAlign = PlaceholderVerticalAlign.Center),
    ) {
        AIcon(AkIcon.MoreH, size = 18.dp, tint = Ak.colors.sub)
    }
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ATile(icon = AkIcon.Share, size = 64.dp)
        Text(
            text = stringResource(R.string.shared_empty_by_title),
            modifier = Modifier.padding(top = 16.dp),
            color = Ak.colors.ink,
            style = Ak.type.head,
            textAlign = TextAlign.Center,
        )
        Text(
            text = sentence,
            modifier = Modifier.padding(top = 8.dp),
            color = Ak.colors.sub,
            style = Ak.type.sub,
            textAlign = TextAlign.Center,
            inlineContent = mapOf("dots" to dots),
        )
    }
}

/** The row at the end of a paged list that reads the next page. */
@Composable
internal fun MoreRow(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            color = Ak.colors.ink2,
            style = Ak.type.body,
        )
    }
}
