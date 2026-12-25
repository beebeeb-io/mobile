package io.beebeeb.drive.areas.shared

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FolderEvent
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.clockTime
import io.beebeeb.drive.kit.dayText
import io.beebeeb.kit.ABar
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.APullToRefresh
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.LocalAScreenEnd
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** The activity of one shared folder, or of all of them: who added, renamed, moved or deleted items. */
@Composable
internal fun FolderActivityScreen(services: Services, router: Router, folder: FileID?) {
    val res = LocalContext.current.resources
    val scope = rememberCoroutineScope()
    val zone = remember { ZoneId.systemDefault() }

    var items by remember { mutableStateOf<List<FolderEvent>?>(null) }
    var next by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<Throwable?>(null) }
    var moreFailed by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var tick by remember { mutableStateOf(0) }
    var now by remember { mutableStateOf(Instant.now()) }

    LaunchedEffect(folder, tick) {
        refreshing = true
        now = Instant.now()
        try {
            val page = services.sharing.activity(folder, null)
            items = page.items
            next = page.next
            error = null
            moreFailed = false
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            items = null
            next = null
            error = e
        }
        refreshing = false
    }

    fun more() {
        val cursor = next ?: return
        scope.launch {
            try {
                val page = services.sharing.activity(folder, cursor)
                items = items.orEmpty() + page.items
                next = page.next
                moreFailed = false
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                moreFailed = true
            }
        }
    }

    AScreen(
        modifier = Modifier.fillMaxSize(),
        bar = { ABar(title = stringResource(R.string.shared_activity_title), onBack = { router.dismiss() }) },
        scroll = null,
    ) {
        val err = error
        val list = items
        when {
            err != null -> StatePage(
                icon = AkIcon.Warn,
                title = stringResource(R.string.shared_could_not_load),
                modifier = Modifier.fillMaxSize(),
                text = errorLine(err, res.getString(R.string.shared_could_not_load)),
                actions = {
                    StateButton(
                        title = stringResource(R.string.shared_try_again),
                        style = StateButtonStyle.Amber,
                        onClick = { tick += 1 },
                    )
                },
            )
            list == null -> Box(Modifier.fillMaxSize().padding(top = 16.dp)) {
                ASkeleton(rows = 6, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            }
            list.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                StatePage(
                    icon = AkIcon.Clock,
                    title = stringResource(R.string.shared_no_activity),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            else -> APullToRefresh(
                refreshing = refreshing,
                onRefresh = { tick += 1 },
                modifier = Modifier.fillMaxSize(),
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
                ) {
                    items(list, key = { it.id }) { event ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                        ) {
                            Text(
                                text = activityText(event, res),
                                color = Ak.colors.ink,
                                style = Ak.type.body,
                            )
                            val name = event.folder
                            if (!name.isNullOrBlank()) {
                                Row(
                                    modifier = Modifier.padding(top = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    AIcon(AkIcon.Folder, size = 16.dp, tint = Ak.colors.sub)
                                    Text(text = name, color = Ak.colors.sub, style = Ak.type.sub)
                                }
                            }
                            Text(
                                text = event.last.dayText(now, zone) + " " + event.last.clockTime(zone),
                                modifier = Modifier.padding(top = 4.dp),
                                color = Ak.colors.sub,
                                style = Ak.type.sub,
                            )
                        }
                    }
                    if (next != null) {
                        item(key = "more") {
                            MoreRow(
                                label = res.getString(
                                    if (moreFailed) R.string.shared_could_not_load else R.string.shared_more,
                                ),
                                onClick = { more() },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** One activity event in words, the same as the iPhone app says it. */
internal fun activityText(event: FolderEvent, res: Resources): String {
    val n = event.count
    val who = event.who.ifEmpty { res.getString(R.string.shared_someone) }
    return when (event.kind) {
        FolderEvent.Kind.Added -> if (event.who.isEmpty()) {
            res.getQuantityString(R.plurals.shared_activity_added, n, n)
        } else {
            res.getQuantityString(R.plurals.shared_activity_added_via, n, n, event.who)
        }
        FolderEvent.Kind.Renamed -> res.getQuantityString(R.plurals.shared_activity_renamed, n, n, who)
        FolderEvent.Kind.Deleted -> res.getQuantityString(R.plurals.shared_activity_deleted, n, n, who)
        FolderEvent.Kind.Moved -> res.getQuantityString(R.plurals.shared_activity_moved, n, who)
    }
}
