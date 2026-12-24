package io.beebeeb.drive.areas.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.account.openPlans
import io.beebeeb.drive.areas.setup.formatBytes
import io.beebeeb.drive.areas.setup.setupMessage
import io.beebeeb.drive.core.AppTab
import io.beebeeb.drive.core.CacheKind
import io.beebeeb.drive.core.CacheUse
import io.beebeeb.drive.core.DownloadLimit
import io.beebeeb.drive.core.PreviewUsage
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.UsageSlice
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.AEmpty
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ANote
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone
import io.beebeeb.kit.rememberSnackState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun StorageScreen(services: Services, router: Router) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snack = rememberSnackState()
    val plan by services.plan.collectAsState()
    val undoLabel = stringResource(R.string.actions_undo)
    val loadFailed = stringResource(R.string.storage_load_failed)

    var slices by remember { mutableStateOf<List<UsageSlice>>(emptyList()) }
    var caches by remember { mutableStateOf<List<CacheUse>>(emptyList()) }
    var download by remember { mutableStateOf<DownloadLimit?>(null) }
    var previewUsage by remember { mutableStateOf<PreviewUsage?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    var clearing by remember { mutableStateOf<PhoneStore?>(null) }
    var sheet by remember { mutableStateOf<PhoneStore?>(null) }

    LaunchedEffect(tick) {
        loading = true
        error = null
        try {
            slices = services.settings.usage()
            caches = services.settings.cacheUse()
            download = services.settings.downloadLimit()
            val settings = services.photos.previewSettings()
            previewUsage = services.photos.usage(settings)
        } catch (e: Throwable) {
            error = e.setupMessage(loadFailed)
        } finally {
            loading = false
        }
    }

    val ink = Ak.colors.ink
    val ink2 = Ak.colors.ink2
    val ink3 = Ak.colors.ink3
    val ink4 = Ak.colors.ink4
    val partPhotosLabel = stringResource(R.string.storage_part_photos)
    val partFilesLabel = stringResource(R.string.storage_part_files)
    val partPreviewsLabel = stringResource(R.string.storage_part_previews)
    val partVersionsLabel = stringResource(R.string.storage_part_versions)
    val partTrashLabel = stringResource(R.string.storage_part_trash)
    val parts = slices.map { slice ->
        val lower = slice.name.lowercase()
        when {
            "photo" in lower -> Part(partPhotosLabel, slice.bytes, ink, PartTarget.Photos, 0)
            lower == "files" || lower == "file" -> Part(partFilesLabel, slice.bytes, ink2, PartTarget.Files, 1)
            "preview" in lower || "thumbnail" in lower ->
                Part(partPreviewsLabel, slice.bytes, ink3, PartTarget.Previews, 2)
            "version" in lower -> Part(partVersionsLabel, slice.bytes, ink4, PartTarget.None, 3)
            "trash" in lower -> Part(partTrashLabel, slice.bytes, ink4, PartTarget.Trash, 4)
            else -> Part(slice.name, slice.bytes, ink4, PartTarget.None, 5)
        }
    }.sortedBy { it.order }

    val downloadsName = stringResource(R.string.storage_downloaded)
    val previewsName = stringResource(R.string.storage_previews_cache)
    val downloadsBytes = caches.filter { it.kind == CacheKind.Temporary }.sumOf { it.bytes }
    val previewsBytes = caches.filter { it.kind == CacheKind.Thumbnails || it.kind == CacheKind.Previews }
        .sumOf { it.bytes }
    val offlineBytes = caches.filter { it.kind == CacheKind.Offline }.sumOf { it.bytes }

    fun go(target: PartTarget) {
        when (target) {
            PartTarget.Photos -> router.setTab(AppTab.Photos)
            PartTarget.Files -> router.setTab(AppTab.Files)
            PartTarget.Previews -> router.push(Route.Thumbnails)
            PartTarget.Trash -> router.push(Route.Trash)
            PartTarget.None -> Unit
        }
    }

    fun clearStore(store: PhoneStore, title: String, kinds: List<CacheKind>) {
        scope.launch {
            clearing = store
            val clearedText = context.getString(R.string.storage_cleared, title)
            val failedText = context.getString(R.string.storage_clear_failed, title.lowercase())
            try {
                val undone = try {
                    snack.show(clearedText, undoLabel)
                } catch (e: CancellationException) {
                    withContext(NonCancellable) {
                        try {
                            kinds.forEach { services.settings.clear(it) }
                        } catch (e2: Throwable) {
                            router.toast(failedText)
                        }
                    }
                    throw e
                }
                if (!undone) {
                    try {
                        kinds.forEach { services.settings.clear(it) }
                        tick++
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        router.toast(e.setupMessage(failedText))
                    }
                }
            } finally {
                clearing = null
            }
        }
    }

    AScreen(
        modifier = Modifier.fillMaxSize(),
        bar = { ABar(title = stringResource(R.string.storage_title), onBack = { router.dismiss() }) },
        snackbar = snack,
        scroll = null,
    ) {
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            when {
                loading && slices.isEmpty() && caches.isEmpty() -> item {
                    Spacer(Modifier.height(48.dp))
                    ASkeleton(rows = 6, modifier = Modifier.padding(horizontal = AkSize.gutter))
                }
                error != null -> item {
                    AEmpty(
                        icon = AkIcon.Warn,
                        title = loadFailed,
                        text = error?.takeIf { it != loadFailed },
                        modifier = Modifier.padding(top = 48.dp),
                        action = {
                            ABtn(
                                label = stringResource(R.string.storage_try_again),
                                onClick = { tick++ },
                                kind = ABtnKind.Tonal,
                            )
                        },
                    )
                }
                else -> {
                    val p = plan
                    item {
                        AGroup(
                            title = stringResource(R.string.storage_account_group),
                            first = true,
                        ) {
                            item {
                                Column(
                                    Modifier.fillMaxWidth().padding(
                                        horizontal = AkSize.gutter, vertical = 12.dp,
                                    ),
                                ) {
                                    if (p != null) {
                                        Text(
                                            stringResource(R.string.storage_used, formatBytes(p.used)),
                                            style = Ak.type.title,
                                            color = Ak.colors.ink,
                                        )
                                        Text(
                                            stringResource(R.string.storage_of, formatBytes(p.limit)),
                                            style = Ak.type.sub,
                                            color = Ak.colors.sub,
                                        )
                                        Spacer(Modifier.height(12.dp))
                                        PartsMeter(
                                            parts = parts,
                                            total = maxOf(p.limit, parts.sumOf { it.bytes }, 1L),
                                            label = stringResource(
                                                R.string.storage_used_label,
                                                formatBytes(p.used),
                                                formatBytes(p.limit),
                                            ),
                                        )
                                    }
                                    if (p != null && p.readOnly) {
                                        Spacer(Modifier.height(12.dp))
                                        ANote(
                                            stringResource(R.string.storage_plan_read_only),
                                            icon = AkIcon.Warn,
                                            tone = AkTone.Amber,
                                        )
                                    } else if (p != null && !p.mayUpload) {
                                        Spacer(Modifier.height(12.dp))
                                        ANote(
                                            stringResource(R.string.storage_plan_full),
                                            icon = AkIcon.Warn,
                                            tone = AkTone.Amber,
                                        )
                                    }
                                }
                            }
                            parts.forEach { part ->
                                item {
                                    val target = part.target
                                    ARow(
                                        title = part.title,
                                        value = formatBytes(part.bytes),
                                        lead = ALead.Custom {
                                            Box(
                                                Modifier.size(12.dp)
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(part.color),
                                            )
                                        },
                                        onClick = if (target == PartTarget.None) null else {
                                            { go(target) }
                                        },
                                    )
                                }
                            }
                        }
                    }
                    // DA-0712: only for a trial and for Starter or Basic bought in Drive through Google Play. PlanInfo has no trial or
                    // source yet, so the plans that can be in a trial and have the row are all that can be told apart here.
                    val showPlans = p != null && p.name in setOf("Starter", "Basic", "Personal")
                    if (showPlans) {
                        item {
                            AGroup {
                                item {
                                    ARow(
                                        title = stringResource(R.string.storage_more_space),
                                        value = stringResource(R.string.storage_see_plans),
                                        onClick = { router.openPlans() },
                                    )
                                }
                            }
                        }
                    }
                    item {
                        AGroup(
                            title = stringResource(R.string.storage_phone_group),
                            footer = stringResource(R.string.storage_phone_footer),
                        ) {
                            item {
                                CacheBlock(
                                    title = downloadsName,
                                    bytes = downloadsBytes,
                                    limit = download?.limit ?: 0L,
                                    busy = clearing == PhoneStore.Downloads,
                                    onClear = {
                                        clearStore(
                                            PhoneStore.Downloads,
                                            downloadsName,
                                            listOf(CacheKind.Temporary),
                                        )
                                    },
                                    onChangeLimit = { sheet = PhoneStore.Downloads },
                                )
                            }
                            item {
                                CacheBlock(
                                    title = previewsName,
                                    bytes = previewsBytes,
                                    limit = previewUsage?.cacheLimit ?: 0L,
                                    busy = clearing == PhoneStore.Previews,
                                    onClear = {
                                        clearStore(
                                            PhoneStore.Previews,
                                            previewsName,
                                            listOf(CacheKind.Thumbnails, CacheKind.Previews),
                                        )
                                    },
                                    onChangeLimit = { sheet = PhoneStore.Previews },
                                )
                            }
                            item {
                                ARow(
                                    title = stringResource(R.string.storage_offline),
                                    sub = formatBytes(offlineBytes),
                                    onClick = { router.push(Route.AvailableOffline) },
                                )
                            }
                        }
                    }
                    item { Spacer(Modifier.height(24.dp)) }
                }
            }
        }
    }

    val openSheet = sheet
    if (openSheet != null) {
        LimitSheet(
            kind = openSheet,
            services = services,
            download = download,
            previewUsage = previewUsage,
            onDismiss = { sheet = null },
            onSaved = {
                sheet = null
                tick++
            },
        )
    }
}
