package io.beebeeb.drive.core

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContentScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable as navComposable

/** What Back does on a page that has nothing of its own to close first. */
class PageBack(val enabled: Boolean, val go: () -> Unit)

/** Set by the shell; null outside it. */
val LocalPageBack = staticCompositionLocalOf<PageBack?> { null }

/**
 * A page of the app. [Router] alone owns the stacks, but a NavHost takes Back for itself as soon as it holds two
 * pages: it would close a page underneath the one on top, without the router knowing. A page is added after its
 * NavHost, so the page's own Back goes first and always closes what the router has on top.
 */
inline fun <reified T : Any> NavGraphBuilder.composable(
    noinline content: @Composable AnimatedContentScope.(NavBackStackEntry) -> Unit,
) {
    navComposable<T> { entry ->
        TakesBack()
        content(entry)
    }
}

fun NavGraphBuilder.composable(route: String, content: @Composable AnimatedContentScope.(NavBackStackEntry) -> Unit) {
    navComposable(route) { entry ->
        TakesBack()
        content(entry)
    }
}

@Composable
@PublishedApi
internal fun TakesBack() {
    val back = LocalPageBack.current
    BackHandler(enabled = back?.enabled == true) { back?.go?.invoke() }
}
