package io.beebeeb.drive.account

import android.app.Application
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.beebeeb.account.AccountClient
import io.beebeeb.account.AccountPage
import io.beebeeb.account.AccountServer
import io.beebeeb.account.AccountState
import io.beebeeb.account.BeebeebAccount
import io.beebeeb.account.BeebeebAccountPage
import io.beebeeb.account.BeebeebFirstStart
import io.beebeeb.account.BeebeebLock
import io.beebeeb.account.BeebeebProduct
import io.beebeeb.account.BeebeebSplash
import io.beebeeb.account.FirstStartResult
import io.beebeeb.account.ProductSetup
import io.beebeeb.billing.GooglePlayStore
import io.beebeeb.drive.BuildConfig
import io.beebeeb.drive.R
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.shell.DriveLayers
import io.beebeeb.drive.shell.ShellAccount
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.BeebeebTheme
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The door to the shared account package: signing in, the account's pages, the needs-a-plan page and the app lock. No other file of this app
 * knows the account package.
 *
 * Areas 01 to 05, the lock (DA-0009) and the app lock page (DA-0716) are the kit's screens; this file calls them. The product tells the kit
 * that this app is Drive. Signing out runs the lists the live layer (P17) keeps, and so does a phone that another device signed out. A link
 * about the account opens its page.
 */
class AccountGate(app: Application, private val router: Router) {
    val account: AccountClient = BeebeebAccount.create(
        context = app,
        server = AccountServer(
            apiOrigin = BuildConfig.API_ORIGIN,
            // Never in the real app: its two addresses are https.
            allowLocalhost = listOf(BuildConfig.API_ORIGIN, BuildConfig.ACCOUNT_ORIGIN).any { it.startsWith("http://") },
            accountOrigin = BuildConfig.ACCOUNT_ORIGIN,
        ),
        product = BeebeebProduct(
            id = PRODUCT,
            name = "Drive",
            icon = R.drawable.app_mark,
            version = BuildConfig.VERSION_NAME,
            welcomeText = WELCOME,
            // Drive is a public app on its own: the account comes from another Beebeeb app on this phone or is made here. No "Use without
            // an account".
            accountIsOptional = false,
            // "Your account is ready" offers the first setup on this phone; the shell shows it until setup is done (P36).
            setup = ProductSetup(
                icon = AkIcon.Folder,
                title = "Set up Drive on this phone",
                text = "A passkey, the app lock, photo backup and the Files app. About a minute.",
                action = "Set up Drive",
            ),
            // Google Play sells Drive's plans; the account package asks it for prices and sends every purchase to our server (P50).
            planStore = GooglePlayStore(app),
            // Before signing out, while the session still works: clear what the live layer can. What stays is shown by the shell.
            beforeSignOut = {
                val stayed = DriveLive.signOut()
                if (stayed.isNotEmpty()) router.setLeftBehind(stayed)
            },
            // The account package's own key handle is copied into core by the live layer; the one it hands over is closed here.
            afterSignIn = { session -> session.masterKey.close() },
            // Another device signed this phone out: the live layer removes what belongs to this account.
            onDeviceRevoked = { userId -> DriveLive.revoked(userId) },
        ),
    )

    /** The splash while the account package reads what it kept; the app's mark. */
    @Composable
    fun Splash() = BeebeebSplash(account.product)

    /** Welcome, signing in, creating an account and recovering: areas 01 to 05, all of the kit. */
    @Composable
    fun FirstStart() = BeebeebFirstStart(
        account,
        onDone = { result -> result.wipe() },
    )

    /** The live layer takes its own key from `account.session()`; the one that came along is closed here. */
    private fun FirstStartResult.wipe() {
        if (this is FirstStartResult.SignedIn) session.masterKey.close()
    }

    /**
     * Somebody is signed in whose account has no plan yet: choose one. "Choose a plan" opens the plan page; "Check again" reads the plan
     * once more from the server; "Sign out" opens the account page, where signing out lives.
     */
    @Composable
    fun NeedsPlan(email: String, onChoosePlan: () -> Unit) = BeebeebTheme {
        NeedsPlanPage(
            email = email,
            onChoosePlan = onChoosePlan,
            onCheckAgain = { DriveLive.refreshPlan() },
            onOpenAccount = { router.present(Route.Account(AccountPage.Home)) },
        )
    }

    /** The lock over the signed-in app (DA-0009), of the kit. */
    @Composable
    fun Lock(content: @Composable () -> Unit) = BeebeebLock(account, content = content)

    /**
     * What the account layer shows, for the shell: loading, the first start, or who is signed in, and whether the lock stands over the app.
     * Collects the account and the lock, so the shell redraws when either changes.
     */
    @Composable
    fun layers(): DriveLayers {
        val state by account.state.collectAsState()
        val locked by account.lock.locked.collectAsState()
        val shell = when (val s = state) {
            AccountState.Loading -> ShellAccount.Loading
            is AccountState.SignedOut -> ShellAccount.FirstStart
            is AccountState.SignedIn -> ShellAccount.SignedIn(s.profile.email)
        }
        return GateLayers(this, shell, locked)
    }

    /**
     * A link about the account opens its page: `pendingPage` names it. While nobody is signed in the first start shows it itself, so only a
     * signed-in state presents it here, and `account.takeLink()` inside the page marks it shown.
     */
    @Composable
    fun FollowPendingPage() {
        LaunchedEffect(account, router) {
            combine(account.state, account.pendingPage) { state, page ->
                if (state is AccountState.SignedIn) page else null
            }.collect { page ->
                if (page == null) return@collect
                // An account page that is on the screen takes the link itself: what lies over it goes away, and it is never opened twice.
                val layers = router.presented.value
                // The page that asks for a plan stands instead of the tabs.
                val tabs = DriveLive.plan.value?.needsPlan != true
                val over = when (val open = layers.indexOfLast { (it.path.lastOrNull() ?: it.route) is Route.Account }) {
                    -1 -> if (tabs && router.paths.value[router.tab.value]?.lastOrNull() is Route.Account) layers else null
                    else -> layers.drop(open + 1)
                }
                if (over == null) {
                    router.present(Route.Account(page))
                } else {
                    val stay = layers.size - over.size
                    while (router.presented.value.size > stay) router.dismiss()
                }
            }
        }
    }

    /** True when [intent] is a link about the account (delete, undo, approve a device); [FollowPendingPage] opens its page. */
    fun open(intent: Intent): Boolean = account.open(intent)

    private companion object {
        const val PRODUCT = "drive"
        const val WELCOME = "Your files, encrypted on your devices."
    }
}

/** The shell's [DriveLayers] for one state of the account and the lock. */
private class GateLayers(
    private val gate: AccountGate,
    override val account: ShellAccount,
    override val locked: Boolean,
) : DriveLayers {
    @Composable
    override fun Splash() {
        gate.Splash()
    }

    @Composable
    override fun FirstStart() {
        gate.FirstStart()
    }

    @Composable
    override fun NeedsPlan(email: String, onChoosePlan: () -> Unit) {
        gate.NeedsPlan(email, onChoosePlan)
    }

    @Composable
    override fun Lock(content: @Composable () -> Unit) {
        gate.Lock(content)
    }
}

/** One account page of the kit, opened as a route: by a link, or by Settings (DA-0716 is the page in the account package). */
@Composable
fun AccountPageRoute(page: AccountPage, gate: AccountGate, onClose: () -> Unit) {
    BeebeebAccountPage(
        account = gate.account,
        start = page,
        onClose = onClose,
    )
}

/** The needs-a-plan page: shown while the account has no plan yet, before the tabs. */
@Composable
private fun NeedsPlanPage(
    email: String,
    onChoosePlan: () -> Unit,
    onCheckAgain: suspend () -> Unit,
    onOpenAccount: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    Surface(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize().systemBarsPadding().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = "Choose a plan",
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Your account is ready. Choose a plan, including the free trial. Beebeeb continues here by itself.",
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Signed in as $email",
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(28.dp))
            Button(onClick = onChoosePlan, modifier = Modifier.fillMaxWidth()) {
                Text("Choose a plan")
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = {
                    if (!checking) {
                        checking = true
                        scope.launch {
                            try {
                                onCheckAgain()
                            } finally {
                                checking = false
                            }
                        }
                    }
                },
                enabled = !checking,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Check again")
            }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onOpenAccount, modifier = Modifier.fillMaxWidth()) {
                Text("Sign out")
            }
        }
    }
}
