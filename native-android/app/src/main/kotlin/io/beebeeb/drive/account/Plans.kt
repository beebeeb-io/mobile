package io.beebeeb.drive.account

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.beebeeb.account.AccountPage
import io.beebeeb.account.backend.PlanState
import io.beebeeb.drive.R
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.UploadState
import io.beebeeb.drive.kit.dayText
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone
import io.beebeeb.kit.ALead
import io.beebeeb.kit.AList
import io.beebeeb.kit.AMeter
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASheet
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
    if (state.trialOver()) {
        present(Route.PlanEnded)
    } else {
        openPlans()
    }
}

/** A trial that ran out, without a plan after it. */
fun PlanState?.trialOver(): Boolean =
    this != null && ended && source == PlanState.Source.None && trialEndsAt != null

/** Once per start of the app (DA-D06): "Your trial has ended" stands before the files. */
private var trialEndShown = false

/** Opens "Your trial has ended" the first time in this run of the app that the plan says so. */
@Composable
fun TrialEndHost(router: Router) {
    val state = rememberPlanState()
    LaunchedEffect(state) {
        if (state.trialOver() && !trialEndShown) {
            trialEndShown = true
            router.present(Route.PlanEnded)
        }
    }
}

/** Whether this app sells a plan here (the kit's `BeebeebProduct.planStore` is set). False: nothing can be bought here (DA-D05c). */
fun planSellsHere(): Boolean =
    runCatching { DriveLive.context.account.product.planStore != null }.getOrDefault(false)

/** The account's plan as the account package reads it, or null while it is not known. */
@Composable
fun rememberPlanState(): PlanState? {
    val state by DriveLive.accountPlan.collectAsState()
    return state
}

/**
 * DA-0712: the "Need more space?" row with "See plans" in Storage stands only for a trial (also after it ended) and for Starter or Basic
 * bought here through Google Play. Not there for Pro, web, iPhone, Beebeeb Pass, or where nothing can be bought (DA-D05c). An open
 * payment, a frozen account or a scheduled deletion still show the row; the plan page then says why and offers no picker (PL_SEE_ONCE).
 */
fun showsSeePlans(state: PlanState?, sells: Boolean = planSellsHere(), now: Instant = Instant.now()): Boolean {
    if (!sells || state == null || state.locked) return false
    val trialEnd = state.trialEndsAt
    val trial = state.source == PlanState.Source.None && trialEnd != null && (trialEnd.isAfter(now) || state.ended)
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
            formatSize(free), deleteAt.dayText(),
        )
        deleteAt != null -> stringResource(R.string.plan_ended_delete_plain, deleteAt.dayText())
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

/** Which full-storage sheet opens (DA-D07, DA-D07b, DA-D04c). */
enum class FullSheetKind {
    /** DA-D07: the plan can be bought here ("See plans" and "Not now"). */
    Plans,

    /** DA-D07b: a trial or our Google Play plan, but nothing is sold here ("See what takes space"). */
    FreeUp,

    /** DA-D04c: the plan was bought elsewhere (web, iPhone, Beebeeb Pass); just "OK". */
    CannotBuy,
}

/**
 * The full-storage sheet: DA-D07 (a plan is sold here), DA-D07b (not sold here, but a trial or our own plan) and DA-D04c (the plan was
 * bought on the web, on an iPhone or in Beebeeb Pass). Shown once per start of the app, at the first upload that stops because the storage
 * is full; the plan name and the numbers come from the plan state.
 */
fun fullSheetKind(state: PlanState?, sells: Boolean): FullSheetKind {
    val trial = state != null && state.source == PlanState.Source.None && state.trialEndsAt != null
    val ourPlan = state != null && state.source == PlanState.Source.GooglePlay && soldByDrive(state) && state.plan.lowercase() in setOf("starter", "basic")
    return when {
        trial || ourPlan -> if (sells) FullSheetKind.Plans else FullSheetKind.FreeUp
        else -> FullSheetKind.CannotBuy
    }
}

/**
 * DA-D07, DA-D07b and DA-D04c: the sheet that stands over the app when the storage is full. It shows the used space, the plan's name and
 * the buttons of [kind]; [onSeePlans] opens the plan page (which itself says why when a payment is open or an account is frozen).
 */
@Composable
fun FullStorageSheet(
    state: PlanState?,
    sells: Boolean,
    used: Long,
    limit: Long,
    planName: String,
    onSeePlans: () -> Unit,
    onSeeSpace: () -> Unit,
    onDismiss: () -> Unit,
) {
    val kind = fullSheetKind(state, sells)
    val body = when (kind) {
        FullSheetKind.Plans -> stringResource(R.string.plan_stopped_text_plan)
        FullSheetKind.FreeUp -> stringResource(R.string.plan_stopped_text_free)
        FullSheetKind.CannotBuy -> stringResource(
            when (state?.source) {
                PlanState.Source.Web -> R.string.plan_stopped_text_web
                PlanState.Source.AppStore -> R.string.plan_stopped_text_iphone
                PlanState.Source.GooglePlay -> if (soldByPass(state)) R.string.plan_stopped_text_pass else R.string.plan_stopped_text_other
                else -> R.string.plan_stopped_text_other
            },
        )
    }
    val usedText = stringResource(R.string.plan_stopped_used, formatSize(used), formatSize(limit))
    ASheet(
        onDismiss = onDismiss,
        title = stringResource(R.string.plan_stopped_title),
        lead = ALead.Tile(AkIcon.Cloud, AkTone.Red),
        actions = {
            when (kind) {
                FullSheetKind.Plans -> {
                    ABtn(label = stringResource(R.string.storage_see_plans), onClick = onSeePlans, full = true)
                    ABtn(label = stringResource(R.string.plan_ended_not_now), onClick = onDismiss, kind = ABtnKind.Text, full = true)
                }
                FullSheetKind.FreeUp -> ABtn(label = stringResource(R.string.plan_ended_free_up), onClick = onSeeSpace, full = true)
                FullSheetKind.CannotBuy -> ABtn(label = stringResource(R.string.plan_stopped_ok), onClick = onDismiss, full = true)
            }
        },
    ) {
        Text(
            text = body,
            style = Ak.type.body,
            color = Ak.colors.ink2,
            modifier = Modifier.fillMaxWidth().padding(start = AkSize.gutter, end = AkSize.gutter, bottom = 12.dp),
        )
        AMeter(
            value = 1f,
            label = usedText,
            tone = AkTone.Red,
            modifier = Modifier.fillMaxWidth().padding(start = AkSize.gutter, end = AkSize.gutter),
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = AkSize.gutter, end = AkSize.gutter, top = 8.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = usedText, style = Ak.type.sub, color = Ak.colors.sub)
            Text(text = planName, style = Ak.type.sub, color = Ak.colors.sub)
        }
    }
}

/** The server says a plan was bought in Beebeeb Pass. */
private fun soldByPass(state: PlanState): Boolean =
    state.soldBy?.substringBefore('-') == "pass"

/** The plan's own name for the full-storage sheet: "Trial" while it is a trial, else the server's name. */
@Composable
fun fullSheetPlanName(state: PlanState?, fallback: String): String {
    if (state == null) return fallback
    val trial = state.source == PlanState.Source.None && state.trialEndsAt != null && !state.ended
    return if (trial) stringResource(R.string.plan_stopped_trial) else state.name
}

/** Once per start of the app (DA-D07, DA-D07b, DA-D04c): the sheet opens at the first upload that stops for a full storage. */
private var fullSheetShown = false

/**
 * Watches the transfers for an upload that stopped because the storage is full and opens [FullStorageSheet] the first time in this run of
 * the app. Put in the Files tab and the Photos tab; [fullSheetShown] keeps it to once.
 */
@Composable
fun FullStorageSheetHost(services: Services, router: Router) {
    val uploads by services.transfers.items.collectAsState()
    val state = rememberPlanState()
    val plan by services.plan.collectAsState()
    var open by remember { mutableStateOf(false) }
    val stopped = uploads.any { (it.state as? UploadState.Failed)?.error?.kind == DriveError.Kind.StorageFull }
    LaunchedEffect(stopped) {
        if (stopped && !fullSheetShown) {
            fullSheetShown = true
            open = true
        }
    }
    if (open) {
        val used = plan?.used ?: state?.usedBytes ?: 0L
        val limit = plan?.limit ?: state?.storageBytes ?: 0L
        FullStorageSheet(
            state = state,
            sells = planSellsHere(),
            used = used,
            limit = limit,
            planName = fullSheetPlanName(state, plan?.name.orEmpty()),
            onSeePlans = {
                open = false
                router.openPlans()
            },
            onSeeSpace = {
                open = false
                router.push(Route.Storage)
            },
            onDismiss = { open = false },
        )
    }
}
