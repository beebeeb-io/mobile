package io.beebeeb.drive

import android.app.Application
import io.beebeeb.account.AccountClient
import io.beebeeb.drive.account.AccountGate
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.live.DriveLive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The parts that live as long as the app: the account door, the live services and where the screens are. Screens reach them through
 * [MainActivity]; a kit part that needs the account package's client (the account row, the proof, the lock setup) reads [account].
 */
class DriveApp : Application() {
    /** Work that goes on when a screen goes away. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var router: Router
        private set

    lateinit var gate: AccountGate
        private set

    /** What the screens call. Core's client, the session and the signed-out lists belong to [DriveLive] (P17). */
    val services: Services get() = DriveLive.services

    /** The account package's client, for the kit's shared parts. */
    val account: AccountClient get() = gate.account

    override fun onCreate() {
        super.onCreate()
        router = Router()
        gate = AccountGate(app = this, router = router)
        // P17's live layer takes the session from the account package into core and keeps the lists that sign-out and revocation run.
        DriveLive.start(this, gate.account, scope) { names -> router.setLeftBehind(router.leftBehind.value + names) }
    }
}
