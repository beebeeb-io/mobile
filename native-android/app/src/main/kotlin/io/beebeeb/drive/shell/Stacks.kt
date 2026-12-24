package io.beebeeb.drive.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import io.beebeeb.drive.core.AppTab
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services

/** The root of each tab's own back stack. */
internal fun rootRoute(tab: AppTab): Route = when (tab) {
    AppTab.Files -> Route.Folder(null)
    AppTab.Shared -> Route.SharedTab
    AppTab.Photos -> Route.PhotosTab
    AppTab.Settings -> Route.SettingsTab
    AppTab.Search -> Route.Search
}

/**
 * The one host for everything Router.presented holds: each sheet or cover has its own NavHost so
 * a pushed route inside it has a stack of its own, and later layers stay on top of earlier ones.
 */
@Composable
internal fun PresentedHost(
    services: Services,
    router: Router,
    extraRoutes: NavGraphBuilder.() -> Unit,
) {
    val presented by router.presented.collectAsState()
    presented.forEach { layer ->
        key(layer.id) {
            // Takes every touch: an empty spot on a page would otherwise press what lies behind it.
            Box(Modifier.fillMaxSize().pointerInput(Unit) {}.behind(layer != presented.last())) {
                PresentedLayer(
                    presented = layer,
                    services = services,
                    router = router,
                    extraRoutes = extraRoutes,
                )
            }
        }
    }
}

/** Something lies over it: TalkBack does not read it. */
internal fun Modifier.behind(covered: Boolean): Modifier = if (covered) clearAndSetSemantics {} else this

/**
 * A NavHost for one tab. Router.paths is the stack; when the tab is shown again its saved routes
 * are put back on a fresh controller.
 */
@Composable
internal fun TabHost(
    tab: AppTab,
    services: Services,
    router: Router,
    extraRoutes: NavGraphBuilder.() -> Unit,
) {
    val path = router.paths.collectAsState().value[tab].orEmpty()
    val root = rootRoute(tab)
    val nav = rememberNavController()
    val stack = remember(tab) { mutableStateOf(listOf(root)) }

    // Router is the only owner of the back stack, so system back must not pop NavController alone.
    DisposableEffect(nav) {
        nav.enableOnBackPressed(false)
        onDispose {}
    }

    NavHost(
        navController = nav,
        startDestination = root,
        modifier = Modifier.fillMaxSize(),
    ) {
        driveGraph(services, router, extraRoutes)
    }

    LaunchedEffect(path) {
        syncStack(nav, stack, listOf(root) + path.filterNot { it == root })
    }
}

/** A sheet or cover from Router.presented, with its own pushed path. */
@Composable
internal fun PresentedLayer(
    presented: Router.Presented,
    services: Services,
    router: Router,
    extraRoutes: NavGraphBuilder.() -> Unit,
) {
    val nav = rememberNavController()
    val stack = remember(presented.id) { mutableStateOf(listOf(presented.route)) }

    DisposableEffect(nav) {
        nav.enableOnBackPressed(false)
        onDispose {}
    }

    NavHost(
        navController = nav,
        startDestination = presented.route,
        modifier = Modifier.fillMaxSize(),
    ) {
        driveGraph(services, router, extraRoutes)
    }

    LaunchedEffect(presented.path) {
        syncStack(
            nav = nav,
            stack = stack,
            want = listOf(presented.route) + presented.path.filterNot { it == presented.route },
        )
    }
}

/** Brings the NavController's stack to [want], keeping the common prefix in place. */
internal fun syncStack(
    nav: NavHostController,
    stack: MutableState<List<Route>>,
    want: List<Route>,
) {
    if (stack.value.size == 1) while (nav.previousBackStackEntry != null) nav.popBackStack()
    val have = stack.value
    var common = 0
    while (common < have.size && common < want.size && have[common] == want[common]) {
        common++
    }
    var pops = have.size - common
    while (pops > 0) {
        nav.popBackStack()
        stack.value = stack.value.dropLast(1)
        pops--
    }
    for (index in common until want.size) {
        nav.navigate(want[index])
        stack.value = stack.value + want[index]
    }
}
