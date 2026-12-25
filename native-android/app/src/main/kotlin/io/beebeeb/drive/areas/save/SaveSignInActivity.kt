package io.beebeeb.drive.areas.save

import android.os.Bundle
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.setContent
import io.beebeeb.account.BeebeebFirstStart
import io.beebeeb.account.FirstStart
import io.beebeeb.account.FirstStartResult
import io.beebeeb.drive.DriveApp
import io.beebeeb.kit.ASecureWindow

/**
 * Sign-in on top of "Save to Beebeeb" (DA-0906). It runs in the same task, on top of the share activity, and hands back
 * RESULT_OK when someone is signed in and their keys are on this phone. Closing it halfway hands back RESULT_CANCELED.
 */
class SaveSignInActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as DriveApp
        val account = app.account
        setContent {
            ASecureWindow()
            BeebeebFirstStart(
                account = account,
                start = FirstStart.SignIn,
                onClose = {
                    setResult(RESULT_CANCELED)
                    finish()
                },
                onDone = { result ->
                    when (result) {
                        is FirstStartResult.SignedIn -> {
                            // The live layer takes its own session; this one is not kept here.
                            runCatching { result.session.masterKey.close() }
                            setResult(RESULT_OK)
                        }
                        FirstStartResult.WithoutAccount -> setResult(RESULT_CANCELED)
                    }
                    finish()
                },
            )
        }
    }
}
