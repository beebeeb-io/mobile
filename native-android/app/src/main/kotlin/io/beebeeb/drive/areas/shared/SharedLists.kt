package io.beebeeb.drive.areas.shared

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.Invite
import io.beebeeb.drive.core.ShareLink
import io.beebeeb.drive.core.SharedWithMe
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.kit.AEmpty
import io.beebeeb.kit.AHeading
import io.beebeeb.kit.APullToRefresh
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.LocalAScreenEnd
import java.time.ZoneId

/** DA-0501 and DA-0508 to DA-0510: what other people shared with me, and the invites that still wait for me. */
@Composable
internal fun WithMePage(
    controller: SharedController,
    waiting: List<Invite>,
    myRows: List<SharedWithMe>,
    nothing: Boolean,
    zone: ZoneId,
    modifier: Modifier = Modifier,
) {
    val err = controller.withMeError ?: controller.invitesError
    when {
        err != null -> StatePage(
            icon = AkIcon.CloudOff,
            title = stringResource(R.string.shared_could_not_load),
            modifier = modifier.fillMaxSize(),
            text = errorLine(err, controller.res.getString(R.string.shared_could_not_load)),
            actions = {
                StateButton(
                    title = stringResource(R.string.shared_try_again),
                    style = StateButtonStyle.Amber,
                    onClick = { controller.refresh() },
                )
            },
        )
        nothing -> Box(
            modifier = modifier.fillMaxSize().padding(bottom = 104.dp),
            contentAlignment = Alignment.Center,
        ) {
            AEmpty(
                icon = AkIcon.People,
                title = stringResource(R.string.shared_empty_with_title),
                text = stringResource(R.string.shared_empty_with_text),
            )
        }
        controller.withMe == null -> Box(modifier = modifier.fillMaxSize().padding(top = 16.dp)) {
            ASkeleton(rows = 6, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        }
        else -> APullToRefresh(
            refreshing = controller.refreshing,
            onRefresh = { controller.refresh() },
            modifier = modifier,
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
            ) {
                if (waiting.isNotEmpty()) {
                    item(key = "head-wait") {
                        AHeading(title = stringResource(R.string.shared_waiting), first = true)
                    }
                    items(waiting, key = { "inv:" + it.id }) { invite ->
                        RequestCard(
                            invite = invite,
                            busy = ("inv:" + invite.id) in controller.busy,
                            onAccept = { controller.accept(invite) },
                            onDecline = { controller.declining = invite },
                        )
                    }
                }
                if (myRows.isNotEmpty()) {
                    item(key = "head-with") {
                        AHeading(
                            title = stringResource(R.string.shared_with_you),
                            first = waiting.isEmpty(),
                        )
                    }
                    items(myRows, key = { it.id }) { shared ->
                        WithMeRow(
                            shared = shared,
                            now = controller.now,
                            zone = zone,
                            onOpen = { controller.open(shared) },
                            onMore = { controller.itemSheet = shared },
                        )
                    }
                }
                if (controller.withMeNext != null) {
                    item(key = "more") {
                        MoreRow(
                            label = stringResource(
                                if (controller.withMeMoreFailed) R.string.shared_could_not_load else R.string.shared_more,
                            ),
                            onClick = { controller.moreWithMe() },
                        )
                    }
                }
            }
        }
    }
}

/** DA-0502 and DA-0509: what I shared with people and the links I made. */
@Composable
internal fun ByMePage(
    controller: SharedController,
    approvals: List<Invite>,
    groups: List<SharedGroup>,
    links: List<ShareLink>,
    nothing: Boolean,
    zone: ZoneId,
    modifier: Modifier = Modifier,
) {
    val err = controller.linksError ?: controller.invitesError
    when {
        err != null -> StatePage(
            icon = AkIcon.CloudOff,
            title = stringResource(R.string.shared_could_not_load),
            modifier = modifier.fillMaxSize(),
            text = errorLine(err, controller.res.getString(R.string.shared_could_not_load)),
            actions = {
                StateButton(
                    title = stringResource(R.string.shared_try_again),
                    style = StateButtonStyle.Amber,
                    onClick = { controller.refresh() },
                )
            },
        )
        nothing -> Box(
            modifier = modifier.fillMaxSize().padding(bottom = 104.dp),
            contentAlignment = Alignment.Center,
        ) {
            EmptyByMe()
        }
        controller.links == null -> Box(modifier = modifier.fillMaxSize().padding(top = 16.dp)) {
            ASkeleton(rows = 6, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        }
        else -> APullToRefresh(
            refreshing = controller.refreshing,
            onRefresh = { controller.refresh() },
            modifier = modifier,
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
            ) {
                if (approvals.isNotEmpty()) {
                    item(key = "head-approve") {
                        AHeading(title = stringResource(R.string.shared_waiting), first = true)
                    }
                    items(approvals, key = { "inv:" + it.id }) { invite ->
                        ApprovalRow(
                            invite = invite,
                            busy = ("inv:" + invite.id) in controller.busy,
                            onApprove = { controller.approveInvite(invite) },
                            onDecline = { controller.declining = invite },
                        )
                    }
                }
                if (groups.isNotEmpty()) {
                    item(key = "head-people") {
                        AHeading(
                            title = stringResource(R.string.shared_with_people),
                            first = approvals.isEmpty(),
                        )
                    }
                    items(groups, key = { groupKey(it) }) { group ->
                        GroupRow(
                            group = group,
                            onOpen = if (group.itemID != null) ({ controller.openGroup(group) }) else null,
                            onMore = { controller.groupSheet = group },
                        )
                    }
                }
                if (links.isNotEmpty()) {
                    item(key = "head-links") {
                        AHeading(
                            title = stringResource(R.string.shared_links),
                            first = approvals.isEmpty() && groups.isEmpty(),
                        )
                    }
                    items(links, key = { it.id }) { link ->
                        LinkRow(
                            link = link,
                            now = controller.now,
                            zone = zone,
                            onOpen = if (link.item != null) ({ controller.openLink(link) }) else null,
                            onMore = { controller.linkSheet = link },
                        )
                    }
                }
                if (controller.linksNext != null) {
                    item(key = "more") {
                        MoreRow(
                            label = stringResource(
                                if (controller.linksMoreFailed) R.string.shared_could_not_load else R.string.shared_more,
                            ),
                            onClick = { controller.moreLinks() },
                        )
                    }
                }
            }
        }
    }
}
