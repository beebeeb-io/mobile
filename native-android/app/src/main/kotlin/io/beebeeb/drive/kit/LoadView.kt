package io.beebeeb.drive.kit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.beebeeb.drive.R
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FilesService
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.ASkeleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow

/** What a failed load can say to a person; cancellation is not a failure. */
val Throwable.words: String?
    get() = when (this) {
        is CancellationException -> null
        is DriveError -> text.takeIf { it.isNotBlank() }
        else -> message?.takeIf { it.isNotBlank() } ?: localizedMessage?.takeIf { it.isNotBlank() }
    }

/**
 * Runs a read that may hit a locked file: on Locked, asks for the unlock once
 * and reads again; any other failure, or a refused unlock, keeps the error.
 */
suspend fun <Value> FilesService.unlocking(id: FileID?, read: suspend () -> Value): Value {
    return try {
        read()
    } catch (error: DriveError) {
        if (error.kind != DriveError.Kind.Locked) throw error
        val unlocked = if (id != null) {
            try {
                unlock(id)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }
        if (unlocked) read() else throw error
    }
}

/**
 * Loads a value and shows its content, a skeleton while it runs, and a state
 * page when it fails. Offline failures clear themselves when the phone comes
 * back online; Try again clears the failure and runs the read once more.
 */
@Composable
fun <Value : Any> LoadView(
    online: StateFlow<Boolean>? = null,
    modifier: Modifier = Modifier,
    rows: Int = 6,
    load: suspend () -> Value,
    content: @Composable (Value) -> Unit,
) {
    var value by remember { mutableStateOf<Value?>(null) }
    var failure by remember { mutableStateOf<Throwable?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    val watch = online
    val isOnline = if (watch != null) watch.collectAsState().value else true

    LaunchedEffect(attempt) {
        if (value != null || failure != null) return@LaunchedEffect
        try {
            value = load()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            failure = t
        }
    }

    LaunchedEffect(isOnline) {
        val current = (failure as? DriveError)
        if (isOnline && current != null && current.kind == DriveError.Kind.Offline) {
            failure = null
            attempt++
        }
    }

    val loaded = value
    val error = failure
    when {
        loaded != null -> content(loaded)
        error != null -> {
            val kind = (error as? DriveError)?.kind
            val icon = when (kind) {
                DriveError.Kind.Locked -> AkIcon.Lock
                DriveError.Kind.Offline -> AkIcon.CloudOff
                else -> AkIcon.Warn
            }
            val title = when (kind) {
                DriveError.Kind.Locked -> stringResource(R.string.kit_locked)
                DriveError.Kind.Offline -> stringResource(R.string.kit_needs_connection)
                else -> stringResource(R.string.kit_could_not_load)
            }
            StatePage(
                icon = icon,
                title = title,
                modifier = modifier,
                text = error.words ?: "",
            ) {
                StateButton(
                    title = stringResource(R.string.kit_try_again),
                    style = StateButtonStyle.Glass,
                    onClick = {
                        failure = null
                        attempt++
                    },
                )
            }
        }
        else -> ASkeleton(rows = rows, modifier = modifier)
    }
}
