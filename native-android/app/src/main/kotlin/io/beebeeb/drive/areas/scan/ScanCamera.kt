package io.beebeeb.drive.areas.scan

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import androidx.activity.compose.BackHandler
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview as CameraPreview
import androidx.camera.core.SurfaceRequest
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.viewfinder.core.ImplementationMode
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.beebeeb.drive.R
import io.beebeeb.drive.core.Permission
import io.beebeeb.drive.core.PermissionState
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AEmpty
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.BeebeebTheme
import io.beebeeb.kit.R as KitR
import java.util.concurrent.Executor
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch

/** One scanned page: the picture cut to A4, held in memory only. */
internal data class ScanPage(val bitmap: Bitmap, val image: ImageBitmap)

/** The camera behind [ScanCameraPage]. */
@Stable
internal class ScanCamera {
    var surface by mutableStateOf<SurfaceRequest?>(null)
    var missing by mutableStateOf(false)
    var held by mutableStateOf(false)
    var failed by mutableStateOf(false)
    var busy by mutableStateOf(false)
        internal set
    var attempt by mutableIntStateOf(0)
        private set
    var capture: ImageCapture? = null

    fun tryAgain() {
        held = false
        attempt++
    }

    /** Takes one page off the main thread, turns it upright and cuts it to the frame on the screen. */
    fun take(executor: Executor, viewW: Int, viewH: Int, frame: RectF?, onPage: (ScanPage) -> Unit) {
        val capture = capture ?: return
        if (busy) return
        busy = true
        failed = false
        capture.takePicture(
            executor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val rotation = image.imageInfo.rotationDegrees
                    val raw = try {
                        image.toBitmap()
                    } catch (_: Exception) {
                        null
                    } finally {
                        image.close()
                    }
                    busy = false
                    if (raw == null) {
                        failed = true
                        return
                    }
                    val upright = if (rotation != 0) {
                        val m = Matrix().apply { postRotate(rotation.toFloat()) }
                        Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                    } else {
                        raw
                    }
                    if (upright !== raw) raw.recycle()
                    val page = try {
                        cropToFrame(upright, viewW, viewH, frame)
                    } catch (_: Exception) {
                        null
                    }
                    if (page != null) {
                        if (page !== upright) upright.recycle()
                        val fit = minOf(1f, 1654f / page.width)
                        val small = if (fit < 1f) {
                            Bitmap.createScaledBitmap(
                                page,
                                (page.width * fit).toInt().coerceAtLeast(1),
                                (page.height * fit).toInt().coerceAtLeast(1),
                                true,
                            ).also { if (it !== page) page.recycle() }
                        } else {
                            page
                        }
                        onPage(ScanPage(small, small.asImageBitmap()))
                    } else {
                        upright.recycle()
                        failed = true
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    busy = false
                    failed = true
                }
            },
        )
    }
}

/** The back camera while this is on the screen and the app is in front, once [allowed]. */
@Composable
internal fun rememberScanCamera(allowed: Boolean): ScanCamera {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val camera = remember { ScanCamera() }
    // A preview may be bound again after a retry or a refusal turned into a grant; only bind once per attempt.
    LaunchedEffect(owner, allowed, camera.attempt) {
        if (!allowed) return@LaunchedEffect
        val preview = CameraPreview.Builder().build()
        val image = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
        val watchState = Observer<CameraState> { now ->
            val error = now.error
            if (error == null) {
                if (now.type == CameraState.Type.OPEN) camera.held = false
            } else if (error.code != CameraState.ERROR_OTHER_RECOVERABLE_ERROR) {
                camera.held = true
            }
        }
        var bound: Camera? = null
        var provider: ProcessCameraProvider? = null
        try {
            val cameras = ProcessCameraProvider.awaitInstance(context.applicationContext)
            provider = cameras
            if (!cameras.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                camera.missing = true
                return@LaunchedEffect
            }
            camera.missing = false
            // The back lens only: a scan never flips to the one in front.
            preview.setSurfaceProvider { camera.surface = it }
            bound = cameras.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, image)
            camera.capture = image
            bound.cameraInfo.cameraState.observe(owner, watchState)
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            camera.held = true
        } finally {
            bound?.cameraInfo?.cameraState?.removeObserver(watchState)
            camera.capture = null
            camera.busy = false
            provider?.unbind(preview, image)
            camera.surface = null
        }
    }
    return camera
}

/**
 * DA-0419: the scan camera page. Android asks for the camera when the page opens; without it the page says why,
 * with the button to ask again or for the good refusal to open the settings. Coming back from the settings with
 * the camera allowed starts it at once. The frame, the hint and the shutter are only there with the camera;
 * Cancel stays.
 */
@Composable
internal fun ScanCameraPage(services: Services, onPage: (ScanPage) -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val report by rememberUpdatedState(onPage)
    val main = remember(context) { ContextCompat.getMainExecutor(context.applicationContext) }
    var state by remember { mutableStateOf<PermissionState?>(null) }
    var blocked by remember { mutableStateOf(false) }
    val currentState by rememberUpdatedState(state)

    if (LocalInspectionMode.current) {
        BeebeebTheme(dark = true) {
            ScanCaptureView(
                camera = ScanCamera(),
                onCancel = onCancel,
                onShoot = { _, _, _ -> },
            )
        }
        return
    }

    LaunchedEffect(Unit) {
        val now = services.system.permission(Permission.Camera)
        when (now) {
            PermissionState.Granted -> {
                state = now
                blocked = false
            }
            PermissionState.NotAsked -> {
                val asked = services.system.ask(Permission.Camera)
                state = asked
                blocked = asked == PermissionState.Denied && !shouldShowAgain(context)
            }
            else -> {
                state = now
                blocked = !shouldShowAgain(context)
            }
        }
    }

    // Coming back from Android's settings with the camera allowed starts it at once.
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && currentState != null && currentState != PermissionState.Granted) {
                scope.launch {
                    val now = services.system.permission(Permission.Camera)
                    if (now.allows) {
                        state = now
                        blocked = false
                    }
                }
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    BackHandler { onCancel() }

    val allowed = state?.allows == true
    val camera = rememberScanCamera(allowed)
    val live = allowed && !camera.missing && !camera.held

    BeebeebTheme(dark = live || Ak.colors.dark) {
        when {
            state == null -> Box(Modifier.fillMaxSize().background(Color.Black))
            live -> {
                ScanDarkBars()
                ScanCaptureView(
                    camera = camera,
                    onCancel = onCancel,
                    onShoot = { w, h, frame -> camera.take(main, w, h, frame) { report(it) } },
                )
            }
            else -> {
                val message = when {
                    camera.missing -> ScanMessage.None
                    camera.held -> ScanMessage.Busy
                    blocked -> ScanMessage.Blocked
                    else -> ScanMessage.Ask
                }
                val press: () -> Unit = when (message) {
                    ScanMessage.Busy -> camera::tryAgain
                    ScanMessage.Blocked -> { { services.system.openSettings() } }
                    ScanMessage.Ask -> {
                        {
                            scope.launch {
                                val now = services.system.ask(Permission.Camera)
                                state = now
                                blocked = now == PermissionState.Denied && !shouldShowAgain(context)
                            }
                        }
                    }
                    ScanMessage.None -> onCancel
                }
                ScanNoCamera(message, press, onCancel)
            }
        }
    }
}

private enum class ScanMessage(val title: Int, val text: Int, val button: Int?) {
    Ask(R.string.scan_camera_title, R.string.scan_camera_text, R.string.scan_allow_camera),
    Blocked(R.string.scan_camera_title, R.string.scan_camera_text, R.string.scan_open_settings),
    None(KitR.string.ak_capture_none_title, KitR.string.ak_capture_none_text, null),
    Busy(KitR.string.ak_capture_busy_title, KitR.string.ak_capture_busy_text, KitR.string.ak_capture_busy_button),
}

/** What a camera shows is dark with white marks, in both themes. */
private val ScanCameraGround = Color(0xFF2B2B2B)

/** A sheet of A4 stands tall: 332 by 470, the frame of the drawing. */
private const val FrameAspect = 332f / 470f

@Composable
private fun ScanCaptureView(
    camera: ScanCamera,
    onCancel: () -> Unit,
    onShoot: (Int, Int, RectF?) -> Unit,
) {
    val hint = stringResource(R.string.scan_hint)
    val takeLabel = stringResource(R.string.scan_take)
    val cancel = stringResource(R.string.scan_cancel)
    val failedText = stringResource(R.string.scan_failed)
    var viewW by remember { mutableIntStateOf(0) }
    var viewH by remember { mutableIntStateOf(0) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    var framePos by remember { mutableStateOf(Offset.Zero) }
    var frameSize by remember { mutableStateOf(IntSize.Zero) }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth().padding(top = 40.dp).background(ScanCameraGround)) {
                val surface = camera.surface
                if (surface != null && !LocalInspectionMode.current) {
                    CameraXViewfinder(
                        surfaceRequest = surface,
                        modifier = Modifier
                            .fillMaxSize()
                            .onGloballyPositioned {
                                viewW = it.size.width
                                viewH = it.size.height
                            }
                            .semantics { contentDescription = hint },
                        // Embedded: the other way does not follow the frame.
                        implementationMode = ImplementationMode.EMBEDDED,
                    )
                }
                Box(
                    Modifier
                        .fillMaxSize()
                        .onGloballyPositioned { origin = it.positionInRoot() }
                        .padding(start = 40.dp, end = 40.dp, top = 48.dp, bottom = 64.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .aspectRatio(FrameAspect)
                            .onGloballyPositioned {
                                framePos = it.positionInRoot()
                                frameSize = it.size
                            }
                            .border(1.dp, Color.White.copy(alpha = 0.5f)),
                    ) {
                        ScanCorners(Modifier.fillMaxSize())
                    }
                }
                Text(
                    text = if (camera.failed) failedText else hint,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                        .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    style = Ak.type.cap.copy(fontWeight = FontWeight.Medium),
                    color = Color.White,
                    textAlign = TextAlign.Center,
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(start = 32.dp, end = 32.dp, bottom = 24.dp)
                    .heightIn(min = 120.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier.width(72.dp).heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onCancel),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(cancel, style = Ak.type.button.copy(fontWeight = FontWeight.SemiBold), color = Color.White)
                }
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .then(if (camera.busy) Modifier.alpha(0.5f) else Modifier)
                        .clickable(enabled = !camera.busy, role = Role.Button) {
                            val frame = if (frameSize.width > 0 && frameSize.height > 0) {
                                val left = framePos.x - origin.x
                                val top = framePos.y - origin.y
                                RectF(left, top, left + frameSize.width, top + frameSize.height)
                            } else {
                                null
                            }
                            onShoot(viewW, viewH, frame)
                        }
                        .semantics { contentDescription = takeLabel }
                        .border(4.dp, Color.White, CircleShape)
                        .padding(4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.fillMaxSize().clip(CircleShape).background(Color.White))
                }
                Spacer(Modifier.width(72.dp))
            }
        }
    }
}

@Composable
private fun ScanNoCamera(message: ScanMessage, onPress: () -> Unit, onCancel: () -> Unit) {
    AScreen(Modifier, bar = { ABar(onClose = onCancel) }) {
        Spacer(Modifier.weight(1f))
        AEmpty(
            icon = AkIcon.Camera,
            title = stringResource(message.title),
            text = stringResource(message.text),
            action = {
                if (message.button != null) {
                    ABtn(stringResource(message.button), onPress, size = ABtnSize.Medium)
                }
            },
        )
        Spacer(Modifier.weight(1f))
    }
}

/** The four corners of the frame, as a camera page of the kit draws them: white arms with a round turn. */
@Composable
private fun ScanCorners(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val arm = 28.dp.toPx()
        val round = 12.dp.toPx()
        val stroke = Stroke(width = 3.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round)
        val w = size.width
        val h = size.height
        val inset = 1.5f
        val color = Color.White
        // Each corner: the vertical arm, a quarter circle around the corner point, then the horizontal arm.
        fun verticalTopLeft(x: Float, y: Float): Path = Path().apply {
            moveTo(x, y + arm)
            lineTo(x, y + round)
            lineTo(x + round, y)
            lineTo(x + arm, y)
        }
        fun verticalTopRight(x: Float, y: Float): Path = Path().apply {
            moveTo(x, y + arm)
            lineTo(x, y + round)
            lineTo(x - round, y)
            lineTo(x - arm, y)
        }
        fun verticalBottomLeft(x: Float, y: Float): Path = Path().apply {
            moveTo(x, y - arm)
            lineTo(x, y - round)
            lineTo(x + round, y)
            lineTo(x + arm, y)
        }
        fun verticalBottomRight(x: Float, y: Float): Path = Path().apply {
            moveTo(x, y - arm)
            lineTo(x, y - round)
            lineTo(x - round, y)
            lineTo(x - arm, y)
        }
        drawPath(verticalTopLeft(inset, inset), color, style = stroke)
        drawPath(verticalTopRight(w - inset, inset), color, style = stroke)
        drawPath(verticalBottomLeft(inset, h - inset), color, style = stroke)
        drawPath(verticalBottomRight(w - inset, h - inset), color, style = stroke)
    }
}

/** Light marks on the phone's bars over a black page, like the viewer; the marks go back when the page closes. */
@Composable
internal fun ScanDarkBars() {
    if (LocalInspectionMode.current) return
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.context as? Activity)?.window ?: view.context.findActivity()?.window ?: return@DisposableEffect onDispose {}
        val bars = WindowCompat.getInsetsController(window, view)
        val status = bars.isAppearanceLightStatusBars
        val navigation = bars.isAppearanceLightNavigationBars
        bars.isAppearanceLightStatusBars = false
        bars.isAppearanceLightNavigationBars = false
        onDispose {
            bars.isAppearanceLightStatusBars = status
            bars.isAppearanceLightNavigationBars = navigation
        }
    }
}

/** Turns the picture upright, then cuts the place of the frame out of what the viewfinder showed (FILL_CENTER). */
private fun cropToFrame(source: Bitmap, viewW: Int, viewH: Int, frame: RectF?): Bitmap? {
    if (source.width <= 0 || source.height <= 0) return null
    val bw = source.width.toFloat()
    val bh = source.height.toFloat()
    if (frame != null && viewW > 0 && viewH > 0 && frame.width() > 1f && frame.height() > 1f) {
        val vw = viewW.toFloat()
        val vh = viewH.toFloat()
        val scale = minOf(bw / vw, bh / vh)
        val offX = (bw - vw * scale) / 2f
        val offY = (bh - vh * scale) / 2f
        val left = (frame.left * scale + offX).coerceIn(0f, bw - 1f)
        val top = (frame.top * scale + offY).coerceIn(0f, bh - 1f)
        val right = (frame.right * scale + offX).coerceIn(left + 1f, bw)
        val bottom = (frame.bottom * scale + offY).coerceIn(top + 1f, bh)
        val x = left.toInt()
        val y = top.toInt()
        val w = (right - left).toInt().coerceIn(1, source.width - x)
        val h = (bottom - top).toInt().coerceIn(1, source.height - y)
        return Bitmap.createBitmap(source, x, y, w, h)
    }
    // Without the frame's place (the view not measured yet): the A4 middle of the picture.
    val cw: Float
    val ch: Float
    if (bw / bh > FrameAspect) {
        ch = bh
        cw = bh * FrameAspect
    } else {
        cw = bw
        ch = bw / FrameAspect
    }
    val x = ((bw - cw) / 2f).toInt().coerceIn(0, source.width - 1)
    val y = ((bh - ch) / 2f).toInt().coerceIn(0, source.height - 1)
    return Bitmap.createBitmap(
        source, x, y,
        cw.toInt().coerceIn(1, source.width - x),
        ch.toInt().coerceIn(1, source.height - y),
    )
}

/** Whether Android will show our own question again after a refusal, false = refused for good. */
private fun shouldShowAgain(context: Context): Boolean {
    val activity = context.findActivity() ?: return true
    return ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.CAMERA)
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
