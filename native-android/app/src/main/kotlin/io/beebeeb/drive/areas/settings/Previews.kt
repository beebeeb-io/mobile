package io.beebeeb.drive.areas.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.setup.canMakeHeic
import io.beebeeb.drive.areas.setup.comparePair
import io.beebeeb.drive.areas.setup.newestPhoto
import io.beebeeb.drive.areas.setup.setupMessage
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.PreviewSettings
import io.beebeeb.drive.core.PreviewUsage
import io.beebeeb.drive.core.RebuildState
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AEmpty
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.ASwitchRow
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import java.text.NumberFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun PreviewsScreen(services: Services, router: Router) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val canHeic = remember { canMakeHeic() }
    val onMobile by services.system.onMobileData.collectAsState()
    val rebuild by services.photos.rebuildState.collectAsState()
    val numbers = remember { NumberFormat.getIntegerInstance() }

    var saved by remember { mutableStateOf<PreviewSettings?>(null) }
    var chosen by remember { mutableStateOf<PreviewSettings?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var loadTick by remember { mutableIntStateOf(0) }

    var usage by remember { mutableStateOf<PreviewUsage?>(null) }
    var usageError by remember { mutableStateOf<String?>(null) }
    var usageLoading by remember { mutableStateOf(false) }
    var usageTick by remember { mutableIntStateOf(0) }

    var sample by remember { mutableStateOf<FileItem?>(null) }
    var previewBytes by remember { mutableStateOf<ByteArray?>(null) }
    var originalBytes by remember { mutableStateOf<Long?>(null) }
    var sampleError by remember { mutableStateOf<String?>(null) }

    var saving by remember { mutableStateOf(false) }
    var pendingApply by remember { mutableStateOf<PreviewSettings?>(null) }
    var pendingUsage by remember { mutableStateOf<PreviewUsage?>(null) }
    var askRebuild by remember { mutableStateOf(false) }
    var askTurnOff by remember { mutableStateOf(false) }

    val loadFailed = stringResource(R.string.previews_load_failed)
    val saveFailed = stringResource(R.string.previews_save_failed)
    val usageFailed = stringResource(R.string.previews_usage_failed)
    val compared by router.comparedPreviews.collectAsState()

    LaunchedEffect(loadTick) {
        loadError = null
        try {
            val loaded = services.photos.previewSettings()
            val usable = if (canHeic) loaded else loaded.copy(format = PreviewSettings.Format.Jpeg)
            saved = usable
            chosen = usable
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            loadError = e.setupMessage(loadFailed)
        }
    }

    LaunchedEffect(chosen?.pixels, usageTick) {
        val current = chosen ?: return@LaunchedEffect
        usageLoading = true
        usageError = null
        try {
            usage = services.photos.usage(current)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            usageError = e.setupMessage(usageFailed)
        } finally {
            usageLoading = false
        }
    }

    LaunchedEffect(chosen, usageTick) {
        val current = chosen ?: return@LaunchedEffect
        sampleError = null
        try {
            val photo = sample ?: withContext(Dispatchers.IO) { newestPhoto(services) }?.also { sample = it }
            if (photo == null) {
                previewBytes = null
                return@LaunchedEffect
            }
            val pair = comparePair(services, photo.id, current)
            previewBytes = pair.preview
            originalBytes = photo.size.takeIf { it > 0 } ?: pair.original.size.toLong()
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            previewBytes = null
            sampleError = e.setupMessage(context.getString(R.string.previews_sample_failed))
        }
    }

    fun save(settings: PreviewSettings, message: Int) {
        scope.launch {
            saving = true
            try {
                services.photos.apply(settings)
                saved = settings
                chosen = settings
                router.toast(context.getString(message))
                usageTick++
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                router.toast(e.setupMessage(saveFailed))
            } finally {
                saving = false
            }
        }
    }

    fun askApply(candidate: PreviewSettings) {
        if (candidate == saved) {
            chosen = candidate
            return
        }
        chosen = candidate
        pendingApply = candidate
        pendingUsage = null
        scope.launch {
            try {
                val read = services.photos.usage(candidate)
                if (pendingApply == candidate) pendingUsage = read
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
            }
        }
    }

    LaunchedEffect(compared) {
        val picked = compared ?: return@LaunchedEffect
        router.setComparedPreviews(null)
        val usable = if (canHeic) picked else picked.copy(format = PreviewSettings.Format.Jpeg)
        val withPreviews = usable.copy(enabled = true)
        if (withPreviews == saved) {
            chosen = saved
        } else {
            askApply(withPreviews)
        }
    }

    val current = chosen
    AScreen(
        modifier = Modifier.fillMaxSize(),
        bar = {
            ABar(
                title = stringResource(R.string.previews_title),
                onBack = { router.dismiss() },
            )
        },
        scroll = null,
    ) {
        when {
            loadError != null -> {
                AEmpty(
                    icon = AkIcon.Warn,
                    title = loadFailed,
                    text = loadError?.takeIf { it != loadFailed },
                    modifier = Modifier.padding(top = 48.dp),
                    action = {
                        ABtn(
                            label = stringResource(R.string.storage_try_again),
                            onClick = { loadTick++ },
                            kind = ABtnKind.Tonal,
                        )
                    },
                )
            }
            current == null -> {
                Spacer(Modifier.height(48.dp))
                ASkeleton(rows = 6, modifier = Modifier.padding(horizontal = AkSize.gutter))
            }
            else -> {
                val enabled = current.enabled
                val busy = saving || rebuild.phase == RebuildState.Phase.Running
                LazyColumn(Modifier.fillMaxSize()) {
                    item {
                        AGroup(first = true) {
                            item {
                                ASwitchRow(
                                    title = stringResource(R.string.previews_toggle),
                                    sub = stringResource(R.string.previews_toggle_sub),
                                    checked = enabled,
                                    enabled = !saving && !busy,
                                    onCheckedChange = { on ->
                                        if (on) {
                                            save(current.copy(enabled = true), R.string.previews_saved)
                                        } else {
                                            askTurnOff = true
                                        }
                                    },
                                )
                            }
                            item {
                                SamplePhoto(
                                    image = previewBytes,
                                    empty = sample == null && sampleError == null && previewBytes == null,
                                    error = sampleError,
                                    hint = sampleHint(
                                        current = current,
                                        usage = usage,
                                        original = originalBytes,
                                        size = previewBytes?.size?.toLong(),
                                    ),
                                    compareEnabled = !saving,
                                    onCompare = {
                                        router.setComparedPreviews(current)
                                        router.push(Route.PhotoCompare)
                                    },
                                )
                            }
                            item {
                                ChoiceSegs(
                                    current = current,
                                    enabled = enabled && !busy,
                                    canHeic = canHeic,
                                    onPick = { askApply(it) },
                                )
                            }
                            item {
                                Text(
                                    stringResource(R.string.previews_format_note),
                                    modifier = Modifier.padding(
                                        start = AkSize.gutter,
                                        end = AkSize.gutter,
                                        top = 8.dp,
                                    ),
                                    style = Ak.type.sub,
                                    color = Ak.colors.sub,
                                )
                            }
                        }
                    }
                    item { UsesGroup(usage = usage, usageError = usageError, loading = usageLoading, current = current, numbers = numbers, onRetry = { usageTick++ }) }
                    item {
                        OnPhoneGroup(
                            usage = usage,
                            numbers = numbers,
                            onStorage = { router.push(Route.Storage) },
                        )
                    }
                    item {
                        AGroup(
                            title = stringResource(R.string.previews_auto_group),
                            footer = stringResource(R.string.previews_auto_footer),
                        ) {
                            item {
                                ARow(
                                    title = stringResource(R.string.previews_auto_grid),
                                    sub = stringResource(R.string.previews_auto_grid_sub),
                                )
                            }
                            item {
                                ARow(
                                    title = stringResource(R.string.previews_auto_fallback),
                                    sub = stringResource(R.string.previews_auto_fallback_sub),
                                )
                            }
                        }
                    }
                    item {
                        AGroup(
                            title = stringResource(R.string.previews_rebuild_group),
                            footer = stringResource(R.string.previews_rebuild_footer),
                        ) {
                            item {
                                ARow(
                                    title = stringResource(R.string.previews_rebuild),
                                    enabled = enabled && !busy && rebuild.phase != RebuildState.Phase.Running,
                                    onClick = { askRebuild = true },
                                )
                            }
                            if (rebuild.phase != RebuildState.Phase.Idle) {
                                item {
                                    RebuildStatus(
                                        state = rebuild,
                                        numbers = numbers,
                                        onStop = { services.photos.stopRebuild() },
                                        onRest = {
                                            scope.launch {
                                                try {
                                                    services.photos.rebuild()
                                                } catch (e: Throwable) {
                                                    if (e is CancellationException) throw e
                                                    router.toast(e.setupMessage(saveFailed))
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                    item { Spacer(Modifier.height(24.dp)) }
                }
            }
        }
    }

    val applySettings = pendingApply
    if (applySettings != null) {
        val photoCount = pendingUsage?.photos ?: usage?.photos ?: 0
        ApplyPreviewsDialog(
            settings = applySettings,
            photoCount = photoCount,
            newEstimate = pendingUsage?.estimatedBytes,
            oldEstimate = usage?.estimatedBytes,
            skipped = pendingUsage?.skipped ?: usage?.skipped ?: 0,
            onMobile = onMobile,
            saving = saving,
            onCancel = { pendingApply = null; chosen = saved },
            onConfirm = {
                pendingApply = null
                save(applySettings, R.string.previews_saved)
            },
        )
    }

    if (askRebuild) {
        val photoCount = usage?.photos ?: 0
        val estimate = usage?.estimatedBytes
        RebuildPreviewsDialog(
            photoCount = photoCount,
            estimate = estimate,
            saving = saving,
            onCancel = { askRebuild = false },
            onConfirm = {
                askRebuild = false
                scope.launch {
                    saving = true
                    try {
                        services.photos.rebuild()
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        router.toast(e.setupMessage(saveFailed))
                    } finally {
                        saving = false
                    }
                }
            },
        )
    }

    if (askTurnOff) {
        TurnOffPreviewsDialog(
            saving = saving,
            onCancel = { askTurnOff = false },
            onConfirm = {
                askTurnOff = false
                val off = current?.copy(enabled = false)
                if (off != null) save(off, R.string.previews_off_saved)
            },
        )
    }

}
