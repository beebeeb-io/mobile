package io.beebeeb.drive.areas.audio

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraphBuilder
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.AProgress
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.AkIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * The audio area's routes. The preview route belongs to the viewer's pages; that page
 * calls [AudioRoute] when the file it opens is audio.
 */
fun NavGraphBuilder.audioPages(services: Services, router: Router) {
}

/**
 * The audio player for a list of opened files: keeps the audio files among them and
 * starts at [start]. The list and the start come from the preview route.
 */
@Composable
fun AudioRoute(items: List<FileID>, start: FileID, services: Services, router: Router) {
    val context = LocalContext.current
    var files by remember(items, start) { mutableStateOf<List<FileItem>?>(null) }
    var failure by remember(items, start) { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }

    LaunchedEffect(items, start, attempt) {
        files = null
        failure = null
        try {
            val loaded = coroutineScope {
                items.map { id ->
                    async {
                        try {
                            services.files.unlocking(id) { services.files.item(id) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        }
                    }
                }.awaitAll()
            }.filterNotNull().filter { it.kind == FileKind.Audio }
            if (loaded.isEmpty()) {
                failure = context.getString(R.string.audio_could_not_load)
            } else {
                files = loaded
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failure = e.words ?: context.getString(R.string.audio_could_not_load)
        }
    }

    val loaded = files
    when {
        failure != null -> StatePage(
            icon = AkIcon.FileAudio,
            title = context.getString(R.string.audio_could_not_load),
            text = failure ?: "",
            actions = {
                StateButton(
                    title = context.getString(R.string.audio_try_again),
                    style = StateButtonStyle.Plain,
                    onClick = { attempt++ },
                )
                StateButton(
                    title = context.getString(R.string.audio_back),
                    style = StateButtonStyle.Plain,
                    onClick = { router.dismiss() },
                )
            },
        )
        loaded == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            AProgress(Modifier.padding(horizontal = 48.dp))
        }
        else -> AudioScreen(loaded, start, services, router)
    }
}
