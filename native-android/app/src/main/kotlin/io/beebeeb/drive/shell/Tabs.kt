package io.beebeeb.drive.shell

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraphBuilder
import io.beebeeb.drive.R
import io.beebeeb.drive.core.AppTab
import io.beebeeb.drive.core.LocalPageBack
import io.beebeeb.drive.core.PageBack
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.GuideHost
import io.beebeeb.drive.kit.UploadBar
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.ANav
import io.beebeeb.kit.ANavItem

/**
 * The tabs and everything over them. One back stack per tab lives in [Router.paths]; Search is a
 * page over the tab it was opened from and closes back to that tab.
 */
@Composable
fun DriveTabs(
    services: Services,
    router: Router,
    modifier: Modifier = Modifier,
    extraRoutes: NavGraphBuilder.() -> Unit = {},
) {
    val tab by router.tab.collectAsState()
    val paths by router.paths.collectAsState()
    val presented by router.presented.collectAsState()
    val firstRun by services.settings.firstRun.collectAsState()

    var lastTab by remember { mutableStateOf(AppTab.Files) }
    var searchOpen by remember { mutableStateOf(false) }
    var searchSeen by remember { mutableStateOf(false) }
    val searchPath = paths[AppTab.Search].orEmpty()

    LaunchedEffect(tab) {
        if (tab != AppTab.Search) lastTab = tab
    }

    // Search is not one of the four tabs: give it its own root route and close it when that root
    // is popped, returning to the tab it was opened from.
    LaunchedEffect(tab, searchPath) {
        if (tab != AppTab.Search) {
            searchOpen = false
            searchSeen = false
            if (searchPath.isNotEmpty()) router.setPath(AppTab.Search, emptyList())
            return@LaunchedEffect
        }
        if (!searchOpen) {
            searchOpen = true
            if (searchPath.isEmpty()) {
                searchSeen = false
                router.setPath(AppTab.Search, listOf(Route.Search))
            } else {
                searchSeen = true
            }
        } else if (searchPath.isNotEmpty()) {
            searchSeen = true
        } else if (searchSeen) {
            searchOpen = false
            searchSeen = false
            router.setTab(if (lastTab == AppTab.Search) AppTab.Files else lastTab)
        } else {
            router.setPath(AppTab.Search, listOf(Route.Search))
        }
    }

    // First-time setup sits over the tabs until its state says it is done (same as ShellView.swift).
    LaunchedEffect(firstRun.done, presented) {
        val top = presented.lastOrNull()
        if (!firstRun.done) {
            if (presented.isEmpty()) router.cover(Route.FirstRun)
        } else if (top?.route == Route.FirstRun && top.path.isEmpty()) {
            router.dismiss()
        }
    }

    val activePath = paths[tab].orEmpty()
    val atRoot = activePath.all { it == rootRoute(tab) }
    // FolderScreen draws the Files root's own nav bar (with Add); the shell draws the other three.
    val showNav = tab != AppTab.Search && atRoot && tab != AppTab.Files
    val canGoBack = presented.isNotEmpty() ||
        tab == AppTab.Search ||
        activePath.any { it != rootRoute(tab) } ||
        tab != AppTab.Files

    val goBack = {
        when {
            presented.isNotEmpty() -> router.dismiss()
            tab == AppTab.Search -> {
                if (searchPath.isEmpty()) {
                    router.setTab(if (lastTab == AppTab.Search) AppTab.Files else lastTab)
                } else {
                    router.dismiss()
                }
            }
            activePath.any { it != rootRoute(tab) } -> router.dismiss()
            else -> router.setTab(AppTab.Files)
        }
    }
    BackHandler(enabled = canGoBack) { goBack() }

    CompositionLocalProvider(LocalPageBack provides PageBack(canGoBack, goBack)) {
        Box(modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().behind(presented.isNotEmpty())) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    key(tab) {
                        TabHost(
                            tab = tab,
                            services = services,
                            router = router,
                            extraRoutes = extraRoutes,
                        )
                    }
                }
                if (showNav) {
                    UploadBar(
                        services = services,
                        router = router,
                        modifier = Modifier.padding(start = AkSize.gutter, end = AkSize.gutter, bottom = 8.dp),
                    )
                    DriveNav(tab = tab, router = router)
                }
            }
            PresentedHost(services, router, extraRoutes)
            GuideHost(services, router)
        }
    }
}

@Composable
private fun DriveNav(tab: AppTab, router: Router) {
    val selected = if (tab == AppTab.Search) AppTab.Files else tab
    val items = listOf(
        ANavItem(
            icon = AkIcon.Folder,
            label = stringResource(R.string.files_title),
            selected = selected == AppTab.Files,
        ) { router.setTab(AppTab.Files) },
        ANavItem(
            icon = AkIcon.People,
            label = stringResource(R.string.files_tab_shared),
            selected = selected == AppTab.Shared,
        ) { router.setTab(AppTab.Shared) },
        ANavItem(
            icon = AkIcon.Photo,
            label = stringResource(R.string.photos_title),
            selected = selected == AppTab.Photos,
        ) { router.setTab(AppTab.Photos) },
        ANavItem(
            icon = AkIcon.Gear,
            label = stringResource(R.string.files_tab_settings),
            selected = selected == AppTab.Settings,
        ) { router.setTab(AppTab.Settings) },
    )
    ANav(items = items)
}
