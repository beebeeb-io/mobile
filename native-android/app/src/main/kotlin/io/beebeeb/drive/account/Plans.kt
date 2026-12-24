package io.beebeeb.drive.account

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.beebeeb.account.AccountClient
import io.beebeeb.account.AccountPage
import io.beebeeb.account.backend.PlanState
import io.beebeeb.drive.R
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.kit.dayText
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone
import io.beebeeb.kit.AList
import io.beebeeb.kit.AMeter
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import java.time.Instant

/**
 * Buying a plan (DA-D01 to DA-D07b).
 *
 * The plan screens live in the account package of android-kit; this file only opens them and says when a plan can be bought here. [AccountGate]
 * hands the kit the Google Play store of android-kit's `billing` module through `BeebeebProduct.planStore`, so the kit asks Google Play for
 * the prices and the purchase and sends every purchase to our server. The app grants nothing itself and shows no plan figure of its own.
 *
 * The plan page is opened from "needs a plan" (the shell presents [Route.Paywall]), the first-time setup, Storage full ("See plans",
 * DA-D07 and DA-0712) and the plus while the plan does not allow uploading (DA-D06, DA-D06b): they call [openPlans] or [openPlanStopped].
 */
fun NavGraphBuilder.plansPages(gate: AccountGate, router: Router) {
    composable<Route.Paywall> {
        PlansRoute(gate = gate, onClose = { router.dismiss(); DriveLive.planChanged() })
    }
    composable<Route.PlanEnded> {
        PlanEndedScreen(
            state = rememberPlanState(),
            sells = planSellsHere(),
            onSeePlans = { router.present(Route.Paywall) },
            onSeeSpace = { router.push(Route.Storage) },
            onClose = { router.dismiss(); DriveLive.planChanged() },
        )
    }
}

/**
 * The plan page: the account page of the account package opened at its plan (DA-D01c, DA-D04, DA-D04b, DA-D05, DA-D05b). The account page
 * shows the plan and, when a plan can be bought here, "Choose a plan" or "Change plan", which opens the picker of android-kit over it.
 * While a payment is open, an account is frozen or going to be deleted, or a purchase is not on the account yet, the account page itself
 * says why and offers no picker (DA-D03).
 */
@Composable
fun PlansRoute(gate: AccountGate, onClose: () -> Unit) {
    AccountPageRoute(page = AccountPage.Plan, gate = gate, onClose = onClose)
}

/** Opens the plan page over the current screen: from Storage full, from the setup and from "needs a plan". */
fun Router.openPlans() {
    present(Route.Paywall)
}

/**
 * The plus while the plan does not allow uploading (DA-D06, DA-D06b): an ended trial opens "Your trial has ended"; anything else that stops
 * uploading opens the plan page.
 */
fun Router.openPlanStopped(state: PlanState?) {
    if (state != null && state.ended && state.source == PlanState.Source.None && state.trialEndsAt != null) {
        present(Route.PlanEnded)
    } else {
        openPlans()
    }
}

/** Whether this app sells a plan here (the kit's `BeebeebProduct.planStore` is set). False: nothing can be bought here (DA-D05c). */
fun planSellsHere(): Boolean =
    runCatching { DriveLive.context.account.product.planStore != null }.getOrDefault(false)

/** The account's plan as the kit keeps it, or null while there is none. */
@Composable
fun rememberPlanState(): PlanState? {
    val account: AccountClient? = remember { runCatching { DriveLive.context.account }.getOrNull() }
    if (account == null) return null
    val state by account.planState.collectAsState()
    return state
}

/**
 * DA-0712: the "Need more space?" row with "See plans" in Storage stands only for a trial (also after it ended) and for Starter or Basic
 * bought here through Google Play. Not there for Pro, web, iPhone, Beebeeb Pass, or where nothing can be bought (DA-D05c). An open
 * payment, a frozen account or a scheduled deletion still show the row; the plan page then says why and offers no picker (PL_SEE_ONCE).
 */
fun showsSeePlans(state: PlanState?, sells: Boolean = planSellsHere(), now: Instant = Instant.now()): Boolean {
    if (!sells || state == null || state.locked) return false
    val trial = state.source == PlanState.Source.None && state.trialEndsAt != null && (state.trialEndsAt.isAfter(now) || state.ended)
    val ours = state.source == PlanState.Source.GooglePlay && soldByDrive(state) && state.plan.lowercase() in setOf("starter", "basic")
    return trial || ours
}

/** True while nothing can be added: a trial that was cancelled, a plan that is over, or files waiting to be deleted. */
fun PlanState.uploadsOff(): Boolean = addingStopped || ended || deletesAt != null

/** The server names a product (`drive`) or one of its apps (`drive-android`, older `mobile-android`). */
private fun soldByDrive(state: PlanState): Boolean {
    val name = state.soldBy?.substringBefore('-')?.let { if (it == "mobile") "drive" else it }
    return name == "drive" || state.soldBy == "com.beebeeb.drive"
}

/**
 * DA-D06 (a plan can be bought here) and DA-D06b (nothing can be bought here): "Your trial has ended". Shown from the plus while uploads
 * are off; "Not now" and back go to Files, "See plans" opens the plan page, "See what takes space" opens Storage on top of Files so back
 * returns to Files. All numbers and the date come from the plan state the server sent.
 */
@Composable
fun PlanEndedScreen(state: PlanState?, sells: Boolean, onSeePlans: () -> Unit, onSeeSpace: () -> Unit, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    AScreen(
        bottom = {
            Column(Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 12.dp)) {
                if (sells) {
                    ABtn(label = stringResource(R.string.storage_see_plans), onClick = onSeePlans, full = true)
                } else {
                    ABtn(label = stringResource(R.string.plan_ended_free_up), onClick = onSeeSpace, full = true)
                }
                Spacer(Modifier.height(8.dp))
                ABtn(label = stringResource(R.string.plan_ended_not_now), onClick = onClose, kind = ABtnKind.Text, full = true)
            }
        },
    ) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = AkSize.gutter),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(32.dp))
            Text(
                text = stringResource(R.string.plan_ended_brand),
                style = Ak.type.title,
                color = Ak.colors.ink,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.plan_ended_title),
                style = Ak.type.title,
                color = Ak.colors.ink,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(if (sells) R.string.plan_ended_text else R.string.plan_ended_text_free),
                style = Ak.type.body,
                color = Ak.colors.sub,
                textAlign = TextAlign.Center,
            )
            if (!sells) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.plan_ended_no_buy),
                    style = Ak.type.body,
                    color = Ak.colors.sub,
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(Modifier.height(24.dp))
            if (state != null) StorageCard(state, sells)
        }
    }
}

/** The storage card of DA-D06 and DA-D06b: used of free, a red meter when over, and when what is above free is deleted. */
@Composable
private fun StorageCard(state: PlanState, sells: Boolean) {
    val used = state.usedBytes ?: 0L
    val free = state.storageBytes ?: 0L
    val over = used > free
    val deleteAt = state.deletesAt
    val line = when {
        deleteAt != null && over -> stringResource(
            if (sells) R.string.plan_ended_delete_with_plan else R.string.plan_ended_delete_free,
            formatSize(free), dayText(deleteAt),
        )
        deleteAt != null -> stringResource(R.string.plan_ended_delete_plain, dayText(deleteAt))
        over -> stringResource(R.string.plan_ended_over, formatSize(used), formatSize(free))
        else -> stringResource(R.string.plan_ended_used, formatSize(used), formatSize(free))
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AList {
            AGroup {
                item {
                    ARow(
                        title = stringResource(R.string.plan_ended_storage),
                        value = stringResource(R.string.plan_ended_used, formatSize(used), formatSize(free)),
                    )
                }
            }
        }
        AMeter(
            value = if (free > 0) used.toFloat() / free else 1f,
            label = stringResource(R.string.plan_ended_storage),
            tone = if (over) AkTone.Red else AkTone.Neutral,
        )
        Text(text = line, style = Ak.type.sub, color = Ak.colors.sub)
    }
}
