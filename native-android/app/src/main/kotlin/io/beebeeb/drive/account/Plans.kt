package io.beebeeb.drive.account

import androidx.compose.runtime.Composable
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.beebeeb.account.AccountPage
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.live.DriveLive

/**
 * Buying a plan (DA-D01 to DA-D07b).
 *
 * The plan screens live in the account package of android-kit; this file only opens them. [AccountGate] hands the kit the Google Play store
 * of android-kit's `billing` module through `BeebeebProduct.planStore`, so the kit asks Google Play for the prices and the purchase and sends
 * every purchase to our server. The app grants nothing itself and shows no plan figure of its own.
 *
 * The three places that open the plan page are "needs a plan" (the shell presents [Route.Paywall]), the first-time setup and Storage full
 * ("See plans", DA-D06, DA-D07 and DA-0712): they call [openPlans].
 */
fun NavGraphBuilder.plansPages(gate: AccountGate, router: Router) {
    composable<Route.Paywall> {
        PlansRoute(gate = gate, onClose = { router.dismiss(); DriveLive.planChanged() })
    }
}

/**
 * The plan page: the account page of the account package opened at its plan (DA-D01c, DA-D04, DA-D04b, DA-D05, DA-D05b). The account page
 * shows the plan and, when a plan can be bought here, "Choose a plan" or "Change plan", which opens the picker of android-kit over it.
 */
@Composable
fun PlansRoute(gate: AccountGate, onClose: () -> Unit) {
    AccountPageRoute(page = AccountPage.Plan, gate = gate, onClose = onClose)
}

/** Opens the plan page over the current screen: from Storage full, from the setup and from "needs a plan". */
fun Router.openPlans() {
    present(Route.Paywall)
}
