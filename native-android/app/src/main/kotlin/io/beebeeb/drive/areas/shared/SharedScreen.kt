package io.beebeeb.drive.areas.shared

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.sharing.PeopleScreen
import io.beebeeb.drive.areas.sharing.SafetyNumberScreen
import io.beebeeb.drive.areas.sharing.shortNameOf
import io.beebeeb.drive.core.AppTab
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.BannerPage
import io.beebeeb.drive.kit.BannerStack
import io.beebeeb.drive.kit.NameDialog
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.AFab
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASeg
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * The Shared tab (DA-0501, 0502, 0503, 0505 to 0510, 0515): three segments over one pager, the sort menu in the bar,
 * the add button on Requests, and every sheet and dialog the controller can open.
 */
@Composable
internal fun SharedScreen(services: Services, router: Router, start: Int = 0) {
    val context = LocalContext.current
    val res = context.resources
    val scope = rememberCoroutineScope()
    val zone = remember { ZoneId.systemDefault() }
    val controller = remember(services, router) { SharedController(services, router, scope, res) }

    var sort by remember { mutableStateOf(SharedSort.Modified) }
    var order by remember { mutableStateOf(defaultOrder(SharedSort.Modified)) }
    var foldersFirst by remember { mutableStateOf(true) }
    val pagerState = rememberPagerState(initialPage = start.coerceIn(0, 2)) { 3 }

    val people = controller.people
    if (people != null) {
        PeopleScreen(
            services = services,
            router = router,
            thing = people,
            onBack = { controller.closePeople() },
            onChanged = { controller.changed() },
        )
        return
    }

    val found = controller.comparing
    if (found != null) {
        SafetyNumberScreen(
            services = services,
            email = found.email,
            title = found.name?.trim()?.takeIf { it.isNotEmpty() } ?: found.email,
            shortName = shortNameOf(found.name, found.email),
            onBack = { controller.comparing = null },
            matched = { controller.markMatched(found) },
        )
        return
    }

    var sortOpen by remember { mutableStateOf(false) }
    var hasFolders by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        hasFolders = try {
            services.sharing.folderSharing()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            false
        }
    }

    val page = pagerState.currentPage
    val presented by router.presented.collectAsState()
    var wasCount by remember { mutableStateOf(presented.size) }

    // Back from a screen over the tab, or a new request made or dismissed: read the lists again.
    LaunchedEffect(presented) {
        val n = presented.size
        if (n < wasCount) controller.tick += 1
        wasCount = n
    }

    LaunchedEffect(controller.tick) {
        controller.load()
        controller.requests.reload()
    }

    // Another order needs all of the list, not the pages scrolled to.
    LaunchedEffect(page, sort, controller.loaded) {
        controller.readRest(page, sort)
    }

    val waiting = waitingIncoming(controller.invites)
    val approvals = approvalsSent(controller.invites)
    val groups = remember(controller.invites, sort, order, foldersFirst) {
        sortGroups(buildGroups(controller.invites), sort, order, foldersFirst)
    }
    val shownLinks = remember(controller.links, controller.now, sort, order, foldersFirst) {
        sortLinks(visibleLinks(controller.links.orEmpty(), controller.now), sort, order, foldersFirst)
    }
    val myRows = remember(controller.withMe, sort, order, foldersFirst) {
        controller.withMe?.let { sortWithMe(it, sort, order, foldersFirst) }.orEmpty()
    }

    val withLoaded = controller.withMe != null && controller.invitesLoaded
    val nothingWith = withLoaded &&
        waiting.isEmpty() &&
        controller.withMe.isNullOrEmpty() &&
        controller.withMeNext == null &&
        controller.withMeError == null
    val byLoaded = controller.links != null && controller.invitesLoaded
    val nothingBy = byLoaded &&
        approvals.isEmpty() &&
        groups.isEmpty() &&
        shownLinks.isEmpty() &&
        controller.linksNext == null &&
        controller.linksError == null
    val requestsReady = controller.requests.items?.isNotEmpty() == true && controller.requests.error == null

    val sortShown = when (page) {
        0 -> withLoaded && !nothingWith && controller.withMeError == null && controller.invitesError == null
        1 -> byLoaded && !nothingBy && controller.linksError == null && controller.invitesError == null
        else -> requestsReady
    }
    val addShown = page == 2 && requestsReady

    val bar: @Composable () -> Unit = {
        val actions = buildList {
            if (sortShown) {
                add(ABarAction(AkIcon.Sort, stringResource(R.string.shared_sort)) { sortOpen = !sortOpen })
            }
            add(ABarAction(AkIcon.Search, stringResource(R.string.shared_search)) { router.setTab(AppTab.Search) })
        }
        ABar(
            title = stringResource(R.string.shared_title),
            root = true,
            actions = actions,
        )
    }

    val fab: (@Composable () -> Unit)? = if (addShown) {
        {
            AFab(
                icon = AkIcon.Plus,
                label = stringResource(R.string.shared_new_request),
                onClick = { router.present(Route.NewRequest) },
            )
        }
    } else {
        null
    }

    AScreen(modifier = Modifier.fillMaxSize(), bar = bar, fab = fab, scroll = null) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                BannerStack(page = BannerPage.List, services = services, router = router)
                ASeg(
                    items = listOf(
                        stringResource(R.string.shared_seg_with_me),
                        stringResource(R.string.shared_seg_by_me),
                        stringResource(R.string.shared_seg_requests),
                    ),
                    selected = page,
                    onSelect = { i -> scope.launch { pagerState.animateScrollToPage(i) } },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AkSize.gutter, vertical = 8.dp),
                )
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) { p ->
                    when (p) {
                        0 -> WithMePage(
                            controller = controller,
                            waiting = waiting,
                            myRows = myRows,
                            nothing = nothingWith,
                            zone = zone,
                            modifier = Modifier.fillMaxSize(),
                        )
                        1 -> ByMePage(
                            controller = controller,
                            approvals = approvals,
                            groups = groups,
                            links = shownLinks,
                            nothing = nothingBy,
                            zone = zone,
                            modifier = Modifier.fillMaxSize(),
                        )
                        else -> RequestsPage(
                            services = services,
                            router = router,
                            state = controller.requests,
                            sort = sort,
                            order = order,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
            SharedSortAnchor(
                open = sortOpen,
                sort = sort,
                order = order,
                foldersFirst = foldersFirst,
                onPick = { s, o, f ->
                    sort = s
                    order = o
                    foldersFirst = f
                },
                onDismiss = { sortOpen = false },
                onFolderActivity = if (hasFolders) {
                    {
                        sortOpen = false
                        router.push(Route.FolderActivity(null))
                    }
                } else {
                    null
                },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .fillMaxWidth()
                    .height(0.dp),
            )
        }
    }

    val itemSheet = controller.itemSheet
    if (itemSheet != null) ItemSheet(itemSheet, controller, controller.now, zone)
    val linkSheet = controller.linkSheet
    if (linkSheet != null) LinkSheet(linkSheet, controller, controller.now, zone)
    val groupSheet = controller.groupSheet
    if (groupSheet != null) GroupSheet(groupSheet, controller)

    val renaming = controller.renaming
    if (renaming != null) {
        NameDialog(
            title = stringResource(R.string.shared_rename),
            action = stringResource(R.string.actions_save),
            initial = renaming.name,
            folder = renaming.parent,
            isFolder = renaming.isFolder,
            transfers = services.transfers,
            onDismiss = { controller.stopRename() },
            onDone = { controller.renamed() },
            original = renaming.name,
            contextItem = renaming,
            onSave = { name -> services.files.rename(renaming.id, name) },
        )
    }

    val expiring = controller.expiring
    if (expiring != null) {
        LinkExpiryDialog(
            now = controller.now,
            expires = expiring.expires,
            onDismiss = { controller.expiring = null },
            onPick = { hours -> controller.pickExpiry(expiring, hours) },
        )
    }

    val stopLink = controller.stoppingLink
    if (stopLink != null) {
        ADialog(
            title = stringResource(R.string.shared_stop_title),
            text = stringResource(
                if (linkIsFolder(stopLink)) R.string.shared_stop_folder_text else R.string.shared_stop_link_text,
            ),
            onDismiss = { controller.stoppingLink = null },
            actions = listOf(
                ADialogAction(label = stringResource(R.string.shared_cancel)) { controller.stoppingLink = null },
                ADialogAction(
                    label = stringResource(R.string.shared_stop_sharing),
                    danger = true,
                    busy = ("stop:" + stopLink.id) in controller.busy,
                    onClick = { controller.stopLink(stopLink) },
                ),
            ),
        )
    }

    val decliningInvite = controller.declining
    if (decliningInvite != null) {
        val who = inviteWho(decliningInvite)
        ADialog(
            title = stringResource(R.string.shared_decline_title),
            text = if (decliningInvite.incoming) {
                stringResource(R.string.shared_decline_incoming, who)
            } else {
                stringResource(R.string.shared_decline_outgoing, who, decliningInvite.name)
            },
            onDismiss = { controller.declining = null },
            actions = listOf(
                ADialogAction(label = stringResource(R.string.shared_cancel)) { controller.declining = null },
                ADialogAction(
                    label = stringResource(R.string.shared_decline),
                    danger = true,
                    busy = ("inv:" + decliningInvite.id) in controller.busy,
                    onClick = { controller.decline(decliningInvite) },
                ),
            ),
        )
    }

    val stopGroup = controller.stoppingGroup
    if (stopGroup != null) {
        ADialog(
            title = stringResource(R.string.shared_stop_title),
            text = stringResource(R.string.shared_stop_people_text, stopGroup.name),
            onDismiss = { controller.stoppingGroup = null },
            actions = listOf(
                ADialogAction(label = stringResource(R.string.shared_cancel)) { controller.stoppingGroup = null },
                ADialogAction(
                    label = stringResource(R.string.shared_stop_sharing),
                    danger = true,
                    busy = ("grp:" + groupKey(stopGroup)) in controller.busy,
                    onClick = { controller.stopPeople(stopGroup) },
                ),
            ),
        )
    }

    val warnedInvite = controller.warned
    val warning = controller.warning
    if (warnedInvite != null && warning != null) {
        KeyWarningDialog(
            contact = inviteWho(warnedInvite),
            busy = ("inv:" + warnedInvite.id) in controller.busy,
            onCompare = { controller.startComparing(warning) },
            onShareAnyway = { controller.trustAndAccept(warning) },
            onCancel = { controller.keepWarning() },
        )
    }
}
