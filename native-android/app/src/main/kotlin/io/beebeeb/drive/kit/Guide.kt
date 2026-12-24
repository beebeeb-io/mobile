package io.beebeeb.drive.kit

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.beebeeb.drive.R
import kotlin.math.roundToInt
import io.beebeeb.drive.areas.setup.SetupMemory
import io.beebeeb.drive.core.AppTab
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.Ak

/** What the guide can point at; pages report where their control is with [guideAnchor]. */
enum class GuideTarget { Add, FirstRowMore }

/** Where the pages put the controls the guide points at, in window pixels. */
object GuideAnchors {
    val bounds = mutableStateMapOf<GuideTarget, Rect>()
}

/** Marks a control as the spot the guide points at for [target]. */
fun Modifier.guideAnchor(target: GuideTarget): Modifier = this.onGloballyPositioned { coords ->
    GuideAnchors.bounds[target] = coords.boundsInWindow()
}

private const val FRAME_W = 412f
private const val FRAME_H = 915f
private const val GUIDE_STEPS = 5

/** One guide step in the design frame: where the spot is, where the tip goes, and where its arrow points. */
private data class GuideStep(
    val tab: AppTab,
    val text: Int,
    val anchor: GuideTarget?,
    val spot: Rect,
    val corner: Float,
    val tipX: Float,
    val tipY: Float,
    val arrowX: Float,
    val arrowBelow: Boolean,
)

private fun tabSpot(index: Int): Rect {
    val x = 20f + index * 92.5f
    return Rect(x, 826f, x + 92.5f, 826f + 56f)
}

private val GuideSteps = listOf(
    GuideStep(
        tab = AppTab.Files,
        text = R.string.guide_step1_text,
        anchor = GuideTarget.Add,
        spot = Rect(327f, 819f, 397f, 889f),
        corner = 35f,
        tipX = 132f,
        tipY = 669f,
        arrowX = 230f,
        arrowBelow = true,
    ),
    GuideStep(
        tab = AppTab.Files,
        text = R.string.guide_step2_text,
        anchor = GuideTarget.FirstRowMore,
        spot = Rect(366f, 186f, 406f, 226f),
        corner = 20f,
        tipX = 142f,
        tipY = 240f,
        arrowX = 240f,
        arrowBelow = false,
    ),
    GuideStep(
        tab = AppTab.Shared,
        text = R.string.guide_step3_text,
        anchor = null,
        spot = tabSpot(1),
        corner = 28f,
        tipX = 27f,
        tipY = 697f,
        arrowX = 132f,
        arrowBelow = true,
    ),
    GuideStep(
        tab = AppTab.Photos,
        text = R.string.guide_step4_text,
        anchor = null,
        spot = tabSpot(2),
        corner = 28f,
        tipX = 120f,
        tipY = 697f,
        arrowX = 132f,
        arrowBelow = true,
    ),
    GuideStep(
        tab = AppTab.Settings,
        text = R.string.guide_step5_text,
        anchor = null,
        spot = tabSpot(3),
        corner = 28f,
        tipX = 132f,
        tipY = 677f,
        arrowX = 213f,
        arrowBelow = true,
    ),
)

/**
 * DA-0301 to DA-0305: the five-step guide over the real tabs, in one Popup that takes every tap.
 * Mount it once in the shell, over the tabs. It starts when [Router.startGuide] sets the request,
 * and once after first-time setup when the person left on step DA-0208.
 */
@Composable
fun GuideHost(services: Services, router: Router, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val requested by router.guideRequested.collectAsState()
    val firstRun by services.settings.firstRun.collectAsState()
    var step by remember { mutableStateOf(-1) }

    LaunchedEffect(firstRun.done) {
        if (firstRun.done && SetupMemory.takeGuidePending(context)) {
            router.startGuide()
        }
    }
    LaunchedEffect(requested) {
        if (requested) {
            step = 0
            router.setTab(GuideSteps[0].tab)
        } else {
            step = -1
        }
    }

    fun finish() {
        step = -1
        router.setGuideRequested(false)
    }

    fun next() {
        val nextIndex = step + 1
        if (nextIndex >= GUIDE_STEPS) {
            finish()
        } else {
            step = nextIndex
            router.setTab(GuideSteps[nextIndex].tab)
        }
    }

    BackHandler(enabled = step in 0 until GUIDE_STEPS) { finish() }

    if (step in 0 until GUIDE_STEPS) {
        GuideOverlay(
            index = step,
            onNext = ::next,
            onSkip = ::finish,
            onDone = ::finish,
            modifier = modifier,
        )
    }
}

@Composable
private fun GuideOverlay(
    index: Int,
    onNext: () -> Unit,
    onSkip: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val step = GuideSteps[index]
    val last = index == GUIDE_STEPS - 1
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var tipHeight by remember { mutableStateOf(0) }
    val focus = remember { FocusRequester() }
    val text = stringResource(step.text)
    val stepLabel = stringResource(R.string.guide_step, index + 1)
    val skipLabel = stringResource(R.string.guide_skip)
    val nextLabel = stringResource(R.string.guide_next)
    val doneLabel = stringResource(R.string.guide_done)
    val spoken = "$text. $stepLabel" + if (last) " and $doneLabel" else ", $skipLabel and $nextLabel"
    val scrim = Ak.colors.scrim
    val density = LocalDensity.current

    LaunchedEffect(index) { runCatching { focus.requestFocus() } }

    val provider = remember {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize,
            ): IntOffset = IntOffset.Zero
        }
    }
    val properties = remember {
        PopupProperties(
            focusable = true,
            dismissOnClickOutside = false,
            dismissOnBackPress = true,
            clippingEnabled = false,
            usePlatformDefaultWidth = false,
        )
    }

    Popup(popupPositionProvider = provider, onDismissRequest = onSkip, properties = properties) {
        Box(
            modifier
                .fillMaxSize()
                .onSizeChanged { boxSize = it }
                .pointerInput(Unit) { detectTapGestures { } },
        ) {
            val sx = if (boxSize.width > 0) boxSize.width / FRAME_W else 1f
            val sy = if (boxSize.height > 0) boxSize.height / FRAME_H else 1f
            val anchored = step.anchor?.let { GuideAnchors.bounds[it] }
            val spot = anchored ?: Rect(
                step.spot.left * sx,
                step.spot.top * sy,
                step.spot.right * sx,
                step.spot.bottom * sy,
            )
            val radius = if (anchored != null) {
                minOf(spot.width, spot.height) / 2f
            } else {
                step.corner * sy
            }

            Canvas(
                Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen },
            ) {
                drawRect(color = scrim)
                drawRoundRect(
                    color = Color.Transparent,
                    topLeft = Offset(spot.left, spot.top),
                    size = Size(spot.width, spot.height),
                    cornerRadius = CornerRadius(radius, radius),
                    blendMode = BlendMode.Clear,
                )
                drawRoundRect(
                    color = Color.White,
                    topLeft = Offset(spot.left, spot.top),
                    size = Size(spot.width, spot.height),
                    cornerRadius = CornerRadius(radius, radius),
                    style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
                )
            }

            val tipLeftPx = step.tipX * sx
            val tipTopPx = step.tipY * sy
            val tipWidthPx = minOf(358f * sx, boxSize.width - tipLeftPx - 12f * sx).coerceAtLeast(1f)
            val tipWidthDp = with(density) { tipWidthPx.toDp() }
            val tipLeftDp = with(density) { tipLeftPx.toDp() }
            val tipTopDp = with(density) { tipTopPx.toDp() }
            val arrowCenterPx = (step.tipX + step.arrowX) * sx
            val arrowW = 16.dp
            val arrowH = 10.dp
            val arrowTopPx = if (step.arrowBelow) {
                tipTopPx + tipHeight
            } else {
                tipTopPx - with(density) { arrowH.toPx() }
            }
            val arrowLeftPx = arrowCenterPx - with(density) { arrowW.toPx() } / 2f

            GuideArrow(
                up = !step.arrowBelow,
                modifier = Modifier.offset { IntOffset(arrowLeftPx.roundToInt(), arrowTopPx.roundToInt()) },
            )

            Box(
                Modifier
                    .offset { IntOffset(tipLeftPx.roundToInt(), tipTopPx.roundToInt()) }
                    .width(tipWidthDp)
                    .onSizeChanged { tipHeight = it.height }
                    .clip(RoundedCornerShape(16.dp))
                    .background(Ak.colors.sheet)
                    .semantics { contentDescription = spoken }
                    .focusRequester(focus)
                    .focusable(),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(text, style = Ak.type.body, color = Ak.colors.ink)
                    Spacer(Modifier.height(12.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            stepLabel,
                            Modifier.weight(1f),
                            style = Ak.type.cap,
                            color = Ak.colors.sub,
                        )
                        if (!last) {
                            ABtn(
                                label = skipLabel,
                                onClick = onSkip,
                                kind = ABtnKind.Text,
                                size = ABtnSize.Small,
                            )
                        }
                        ABtn(
                            label = if (last) doneLabel else nextLabel,
                            onClick = if (last) onDone else onNext,
                            kind = ABtnKind.Main,
                            size = ABtnSize.Small,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideArrow(up: Boolean, modifier: Modifier = Modifier) {
    val color = Ak.colors.sheet
    Canvas(modifier.size(width = 16.dp, height = 10.dp)) {
        val path = Path().apply {
            if (up) {
                moveTo(size.width / 2f, 0f)
                lineTo(size.width, size.height)
                lineTo(0f, size.height)
            } else {
                moveTo(0f, 0f)
                lineTo(size.width, 0f)
                lineTo(size.width / 2f, size.height)
            }
            close()
        }
        drawPath(path, color)
    }
}
