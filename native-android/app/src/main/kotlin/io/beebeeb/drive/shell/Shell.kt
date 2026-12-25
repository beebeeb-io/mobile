package io.beebeeb.drive.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavGraphBuilder
import io.beebeeb.drive.R
import io.beebeeb.drive.account.TrialEndHost
import io.beebeeb.drive.core.AppTab
import io.beebeeb.drive.core.LocalPageBack
import io.beebeeb.drive.core.PageBack
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction

/** What the account layer is showing outside the tabs. */
sealed interface ShellAccount {
    data object Loading : ShellAccount
    data object FirstStart : ShellAccount
    data class SignedIn(val email: String) : ShellAccount
}

/**
 * The account layer P11's AccountGate draws. The shell puts these over the tabs in this order:
 * first start, needs a plan, app lock. The lock wraps the signed-in content, so it stays on top.
 */
interface DriveLayers {
    val account: ShellAccount
    val locked: Boolean

    @Composable
    fun Splash()

    @Composable
    fun FirstStart()

    @Composable
    fun NeedsPlan(email: String, onChoosePlan: () -> Unit)

    @Composable
    fun Lock(content: @Composable () -> Unit)
}

/**
 * The frame around Drive's screens: first start, a plan when one is needed, the lock, then the
 * four tabs with their own stacks. P11's DriveApp supplies the account screens in [layers].
 * [extraRoutes] is where the account pages (paywall, account settings) add their destinations.
 */
@Composable
fun DriveShell(
    services: Services,
    router: Router,
    layers: DriveLayers,
    modifier: Modifier = Modifier,
    extraRoutes: NavGraphBuilder.() -> Unit = {},
) {
    val plan by services.plan.collectAsState()
    val overTabs = layers.account is ShellAccount.SignedIn && !layers.locked && plan?.needsPlan != true
    val left by router.leftBehind.collectAsState()
    // Signed out: the next account starts clean. What stayed behind (router.leftBehind) is still told.
    LaunchedEffect(layers.account) {
        if (layers.account == ShellAccount.FirstStart) {
            router.clearPresented()
            router.clearPaths()
            router.setTab(AppTab.Files)
            router.setMessage(null)
        }
    }

    Box(modifier.fillMaxSize()) {
        when (val account = layers.account) {
            ShellAccount.Loading -> layers.Splash()
            ShellAccount.FirstStart -> layers.FirstStart()
            is ShellAccount.SignedIn -> {
                val body: @Composable () -> Unit = {
                    if (plan?.needsPlan == true) {
                        Box(Modifier.fillMaxSize()) {
                            val open by router.presented.collectAsState()
                            Box(Modifier.fillMaxSize().behind(open.isNotEmpty())) {
                                layers.NeedsPlan(account.email) {
                                    router.present(Route.Paywall)
                                }
                            }
                            CompositionLocalProvider(LocalPageBack provides PageBack(open.isNotEmpty()) { router.dismiss() }) {
                                PresentedHost(services, router, extraRoutes)
                            }
                        }
                    } else {
                        DriveTabs(services, router, Modifier.fillMaxSize(), extraRoutes)
                        TrialEndHost(router)
                    }
                }
                // Always around the content: it covers the window while the app is away and keeps the pages' state through a lock.
                layers.Lock { body() }
            }
        }
        if (!layers.locked) {
            MessageHost(
                router = router,
                overTabs = overTabs,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
        if (left.isNotEmpty()) {
            ADialog(
                title = stringResource(R.string.shell_left_behind_title),
                onDismiss = { router.setLeftBehind(emptyList()) },
                actions = listOf(
                    ADialogAction(label = stringResource(R.string.actions_ok), onClick = { router.setLeftBehind(emptyList()) }),
                ),
                text = left.distinct().joinToString("\n"),
            )
        }
    }
}
