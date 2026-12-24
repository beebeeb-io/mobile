package io.beebeeb.drive.areas.office

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.text.NewerVersionBanner
import io.beebeeb.drive.areas.text.OlderOfficeScreen
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileVersion
import io.beebeeb.drive.core.PreviewContent
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.FileActionsSheet
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private sealed interface PptxState {
    data object Loading : PptxState
    data class Ready(val slides: List<PptxSlide>) : PptxState
    data object Empty : PptxState
    data object TooLarge : PptxState
    data object Unreadable : PptxState
}

/**
 * PowerPoint, to read (DA-1509, DA-1510): each slide as a white card of at least 16:9 on the grey ground, with its
 * title, its text and its number, and a line that says it is the slides' text and not pictures, shapes or
 * animations. Tapping a slide shows it full width; Back returns to the list. An older .ppt shows the older card.
 */
@Composable
fun PptxScreen(
    item: FileItem,
    services: Services,
    router: Router,
    modifier: Modifier = Modifier,
    newer: FileVersion? = null,
    onShowNewer: () -> Unit = {},
    onBack: () -> Unit = { router.dismiss() },
) {
    if (officeViewOf(item) == OfficeView.OldOffice) {
        OlderOfficeScreen(item, services, router, onBack = onBack)
        return
    }
    var state by remember(item.id) { mutableStateOf<PptxState>(PptxState.Loading) }
    var attempt by remember(item.id) { mutableIntStateOf(0) }
    var askEdit by remember(item.id) { mutableStateOf(false) }
    var askOpen by remember(item.id) { mutableStateOf(false) }
    var openIndex by remember(item.id) { mutableIntStateOf(-1) }
    var actions by remember(item.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(item.id, attempt) {
        state = PptxState.Loading
        state = try {
            val content = services.files.unlocking(item.id) { services.preview.open(item.id) }
            val file = (content as? PreviewContent.File)?.file
            val read = if (file == null) PptxRead.Unreadable else withContext(Dispatchers.IO) { PptxReader.read(file) }
            runCatching { services.preview.close(item.id) }
            when (read) {
                is PptxRead.Ready -> PptxState.Ready(read.slides)
                PptxRead.Empty -> PptxState.Empty
                PptxRead.TooLarge -> PptxState.TooLarge
                PptxRead.Unreadable -> PptxState.Unreadable
            }
        } catch (ce: CancellationException) {
            runCatching { services.preview.close(item.id) }
            throw ce
        } catch (_: Exception) {
            runCatching { services.preview.close(item.id) }
            PptxState.Unreadable
        }
    }

    val ready = state as? PptxState.Ready
    val opened = ready != null && openIndex in ready.slides.indices
    BackHandler(enabled = opened) { openIndex = -1 }

    AScreen(
        modifier = modifier,
        bar = {
            OfficeBar(
                title = item.name,
                onBack = if (opened) ({ openIndex = -1 }) else onBack,
                onEdit = { askEdit = true },
                onShare = { router.present(Route.Share(item.id)) },
                onActions = { actions = true },
            )
        },
        scroll = null,
    ) {
        NewerVersionBanner(version = newer, onShow = onShowNewer)
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when (val s = state) {
                PptxState.Loading -> OfficeSkeleton()
                PptxState.Empty -> OfficeMessage(
                    icon = AkIcon.FilePresentation,
                    title = stringResource(R.string.office_pptx_empty_title),
                    text = stringResource(R.string.office_pptx_empty_text),
                )
                PptxState.TooLarge -> OfficeMessage(
                    icon = AkIcon.Warn,
                    title = stringResource(R.string.office_too_large_title),
                    text = stringResource(R.string.office_too_large_text, item.name),
                    actions = {
                        StateButton(
                            title = stringResource(R.string.text_open_another_app),
                            style = StateButtonStyle.Amber,
                            onClick = { askOpen = true },
                        )
                    },
                )
                PptxState.Unreadable -> OfficeMessage(
                    icon = AkIcon.Warn,
                    title = stringResource(R.string.office_unreadable_title),
                    text = stringResource(R.string.office_unreadable_text),
                    actions = {
                        StateButton(
                            title = stringResource(R.string.text_open_another_app),
                            style = StateButtonStyle.Amber,
                            onClick = { askOpen = true },
                        )
                    },
                )
                is PptxState.Ready -> {
                    val slide = if (openIndex in s.slides.indices) s.slides[openIndex] else null
                    if (slide != null) PptxFocus(slide) else PptxList(s.slides) { openIndex = it }
                }
            }
        }
    }

    OfficeReadDialogs(
        item = item,
        services = services,
        router = router,
        askEdit = askEdit,
        askOpen = askOpen,
        onAskEdit = { askEdit = it },
        onAskOpen = { askOpen = it },
    )

    if (actions) {
        FileActionsSheet(
            item = item,
            services = services,
            router = router,
            onDismiss = { actions = false },
            scope = scope,
            onOpen = {},
        )
    }
}

/** The list of slides on the grey ground, with the line about what is shown at the end, or at the bottom when short. */
@Composable
private fun PptxList(slides: List<PptxSlide>, onOpen: (Int) -> Unit) {
    val c = Ak.colors
    BoxWithConstraints(Modifier.fillMaxSize().background(c.tile)) {
        val viewport = maxHeight
        Column(
            modifier = Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .heightIn(min = viewport)
                .padding(AkSize.gutter),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(AkSize.gutter)) {
                slides.forEachIndexed { index, slide ->
                    PptxCard(slide = slide, onClick = { onOpen(index) })
                }
            }
            Text(
                text = pluralStringResource(R.plurals.office_pptx_footer, slides.size, slides.size),
                modifier = Modifier.fillMaxWidth().padding(top = AkSize.gutter),
                style = Ak.type.cap,
                color = c.ink2,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** One slide, shown full width on its own, with Back returning to the list. */
@Composable
private fun PptxFocus(slide: PptxSlide) {
    val c = Ak.colors
    Box(
        Modifier.fillMaxSize().background(c.tile).verticalScroll(rememberScrollState()).padding(AkSize.gutter),
    ) {
        PptxCard(slide = slide)
    }
}

/** A white card of at least 16:9, growing with its text; title bold, lines in the second ink, number bottom right. */
@Composable
private fun PptxCard(slide: PptxSlide, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val shape = RoundedCornerShape(2.dp)
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val minHeight = maxWidth * 9f / 16f
        Box(
            Modifier.fillMaxWidth()
                .heightIn(min = minHeight)
                .shadow(6.dp, shape, clip = false, ambientColor = Color(0x1A000000), spotColor = Color(0x1A000000))
                .background(Color.White, shape)
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 20.dp),
        ) {
            Column(Modifier.fillMaxWidth().padding(bottom = 20.dp)) {
                if (slide.title.isNotEmpty()) {
                    Text(
                        text = slide.title,
                        modifier = Modifier.fillMaxWidth(),
                        color = PaperInk,
                        fontSize = 18.sp,
                        lineHeight = 24.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (slide.lines.isNotEmpty()) {
                    if (slide.title.isNotEmpty()) Spacer(Modifier.height(10.dp))
                    slide.lines.forEach { line ->
                        Text(
                            text = line,
                            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                            color = PaperInk2,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                        )
                    }
                }
                if (slide.title.isEmpty() && slide.lines.isEmpty()) {
                    Text(
                        text = stringResource(R.string.office_slide_empty),
                        modifier = Modifier.fillMaxWidth(),
                        color = PaperInk2,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                }
            }
            Text(
                text = stringResource(R.string.office_slide_number, slide.number),
                modifier = Modifier.align(Alignment.BottomEnd),
                style = Ak.type.cap,
                color = PaperInk2,
            )
        }
    }
}
