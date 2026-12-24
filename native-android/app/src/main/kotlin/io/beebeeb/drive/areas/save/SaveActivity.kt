package io.beebeeb.drive.areas.save

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.setContent
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import io.beebeeb.kit.ASecureWindow
import io.beebeeb.kit.BeebeebTheme

/**
 * "Save to Beebeeb" from another app (DA-0901): a see-through activity behind the choose-a-folder sheet.
 * It sees only the shared content and the folder list; unlock, sign-in and the upload go through the app's own
 * interfaces of [io.beebeeb.drive.DriveApp].
 */
class SaveActivity : FragmentActivity() {
    private val vm: SaveViewModel by lazy { ViewModelProvider(this)[SaveViewModel::class.java] }

    private val signIn = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        vm.onSignInResult(result.resultCode == RESULT_OK)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The other app stays in sight around the sheet.
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        enableEdgeToEdge()
        vm.onFinish = { finish() }
        vm.start(this, intent, savedInstanceState?.getString(SaveViewModel.KEY_PHASE))
        setContent {
            BeebeebTheme {
                ASecureWindow()
                SaveHost(
                    vm = vm,
                    onStartSignIn = {
                        signIn.launch(Intent(this, SaveSignInActivity::class.java))
                    },
                    onOpenSettings = { openLockSettings() },
                    onUnlock = { vm.unlockAgain(this) },
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(SaveViewModel.KEY_PHASE, vm.phaseKey())
    }

    /** Android's screen lock settings, as for the app lock (DA-0716). */
    private fun openLockSettings() {
        val intent = Intent(Settings.ACTION_SECURITY_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val started = runCatching { startActivity(intent) }.isSuccess
        if (!started) runCatching { startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}

@Composable
private fun SaveHost(
    vm: SaveViewModel,
    onStartSignIn: () -> Unit,
    onOpenSettings: () -> Unit,
    onUnlock: () -> Unit,
) {
    val ui by vm.ui.collectAsState()
    when (ui.phase) {
        SavePhase.Checking -> {
            // A brief plain ground until the first answer; the sheet follows at once.
        }
        SavePhase.Locked -> UnlockDialog(
            busy = ui.busy,
            onCancel = { vm.closedDialog() },
            onUnlock = onUnlock,
        )
        SavePhase.NoLock -> NoLockDialog(
            onCancel = { vm.closedDialog() },
            onSettings = onOpenSettings,
        )
        SavePhase.SignIn -> SignInDialog(
            onCancel = { vm.closedDialog() },
            onSignIn = onStartSignIn,
        )
        SavePhase.Unreadable -> UnreadableDialog(onOk = { vm.closedDialog() })
        SavePhase.Picker -> SavePickerSheet(vm = vm, onClose = { vm.closeFromPicker() })
        SavePhase.Saving -> SaveSavingSheet(vm = vm, ui = ui, onDismiss = { vm.onFinish?.invoke() })
        SavePhase.Saved -> SaveSavedSheet(ui = ui, onClose = { vm.onFinish?.invoke() })
        SavePhase.Failed -> FailedDialog(
            onCancel = { vm.cancelFailed() },
            onRetry = { vm.retry() },
        )
        SavePhase.StorageFull -> StorageFullDialog(onOk = { vm.closedDialog() })
    }
}
