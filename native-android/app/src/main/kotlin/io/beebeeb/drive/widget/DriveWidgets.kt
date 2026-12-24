package io.beebeeb.drive.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.LinearProgressIndicator
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.height
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import io.beebeeb.drive.R

/**
 * The two home-screen widgets (DA-1001, DA-1005 to DA-1011): a small one, 2 by 2, that shows Storage or Backup as chosen
 * on [WidgetConfigActivity], and a medium one, 4 by 2, that shows both side by side. Each part is its own button.
 *
 * The data comes from [WidgetStore], which holds only counts, sizes and one time.
 */
class SmallWidget : GlanceAppWidget() {
    override val sizeMode: SizeMode = SizeMode.Responsive(
        setOf(DpSize(110.dp, 110.dp), DpSize(150.dp, 150.dp), DpSize(200.dp, 130.dp), DpSize(200.dp, 200.dp)),
    )

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val app = context.applicationContext
        val appWidgetId = runCatching { GlanceAppWidgetManager(app).getAppWidgetId(id) }.getOrNull()
        val stored = WidgetStore.choice(app, appWidgetId)
        val snap = WidgetStore.read(app)
        // A signed-out widget has nothing to choose: it shows the one sign-in part (DA-1011).
        val choice = if (snap.signedIn) stored else WidgetChoice.Storage
        provideContent {
            val widget = LocalContext.current
            val part = when (choice) {
                WidgetChoice.Storage -> WidgetContent.storage(widget, snap, medium = false)
                WidgetChoice.Backup -> WidgetContent.backup(widget, snap, small = true)
            }
            SmallFrame(part)
        }
    }
}

class MediumWidget : GlanceAppWidget() {
    override val sizeMode: SizeMode = SizeMode.Responsive(
        setOf(DpSize(250.dp, 110.dp), DpSize(300.dp, 140.dp), DpSize(360.dp, 160.dp), DpSize(250.dp, 160.dp)),
    )

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val app = context.applicationContext
        val snap = WidgetStore.read(app)
        provideContent {
            val widget = LocalContext.current
            val storage = WidgetContent.storage(widget, snap, medium = true)
            val backup = WidgetContent.backup(widget, snap, small = false)
            MediumFrame(storage, backup, photosOff = !snap.photosOn)
        }
    }
}

class SmallWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = SmallWidget()
}

class MediumWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = MediumWidget()
}

/** The corner of a home-screen widget: the system's, or 24 when the phone is older than Android 12. */
@Composable
private fun widgetRadius(): Dp {
    val context = LocalContext.current
    val id = context.resources.getIdentifier("system_app_widget_background_radius", "dimen", "android")
    if (id == 0) return 24.dp
    return (context.resources.getDimensionPixelSize(id) / context.resources.displayMetrics.density).dp
}

private val titleStyle = TextStyle(
    color = WidgetPalette.ink,
    fontSize = 18.sp,
    fontWeight = FontWeight.Bold,
)

private val brandStyle = TextStyle(
    color = WidgetPalette.ink,
    fontSize = 14.sp,
    fontWeight = FontWeight.Bold,
)

private val captionStyle = TextStyle(
    color = WidgetPalette.sub,
    fontSize = 12.sp,
)

@Composable
private fun BrandRow() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Image(
            provider = ImageProvider(R.drawable.app_mark),
            contentDescription = null,
            modifier = GlanceModifier.size(24.dp),
        )
        Spacer(GlanceModifier.width(6.dp))
        Text(text = LocalContext.current.getString(R.string.widget_brand), style = brandStyle, maxLines = 1)
    }
}

/** A rounded bar 0 to 1: amber for the part, line for the rest. */
@Composable
private fun Meter(fraction: Float) {
    LinearProgressIndicator(
        progress = fraction.coerceIn(0f, 1f),
        modifier = GlanceModifier.fillMaxWidth().height(4.dp).cornerRadius(2.dp),
        color = WidgetPalette.amber,
        backgroundColor = WidgetPalette.track,
    )
}

private val routeKey = ActionParameters.Key<String>(WidgetRouteActivity.EXTRA_ROUTE)

private fun routeAction(route: WidgetRoute) =
    actionStartActivity(WidgetRouteActivity::class.java, actionParametersOf(routeKey to route.key))

/** One part of a widget: title, optional bar, lines at the bottom. Its own tap target and its own TalkBack sentence. */
@Composable
private fun Part(
    part: WidgetPart,
    modifier: GlanceModifier,
    titleSize: Int = 18,
) {
    val action = routeAction(part.route)
    Column(
        modifier = modifier
            .clickable(action)
            .semantics { contentDescription = part.description },
    ) {
        Text(
            text = part.title,
            style = if (titleSize == 18) titleStyle else titleStyle.copy(fontSize = titleSize.sp),
            maxLines = 1,
        )
        if (part.fraction != null) {
            Spacer(GlanceModifier.height(6.dp))
            Meter(part.fraction)
        }
        Spacer(GlanceModifier.height(4.dp).defaultWeight())
        part.lines.forEachIndexed { index, line ->
            if (index > 0) Spacer(GlanceModifier.height(2.dp))
            Text(text = line, style = captionStyle, maxLines = 1)
        }
    }
}

@Composable
private fun SmallFrame(part: WidgetPart) {
    val size = LocalSize.current
    val compact = size.height < 120.dp
    val action = routeAction(part.route)
    Box(
        modifier = GlanceModifier.fillMaxSize()
            .appWidgetBackground()
            .background(WidgetPalette.surface)
            .cornerRadius(widgetRadius())
            .clickable(action)
            .semantics { contentDescription = part.description }
            .padding(14.dp),
    ) {
        Column(modifier = GlanceModifier.fillMaxSize()) {
            if (!compact) {
                BrandRow()
                Spacer(GlanceModifier.height(6.dp))
            }
            Text(
                text = part.title,
                style = if (compact) titleStyle.copy(fontSize = 16.sp) else titleStyle,
                maxLines = 1,
            )
            if (part.fraction != null) {
                Spacer(GlanceModifier.height(6.dp))
                Meter(part.fraction)
            }
            Spacer(GlanceModifier.height(4.dp).defaultWeight())
            part.lines.forEachIndexed { index, line ->
                if (index > 0) Spacer(GlanceModifier.height(2.dp))
                Text(text = line, style = captionStyle, maxLines = 1)
            }
        }
    }
}

@Composable
private fun MediumFrame(storage: WidgetPart, backup: WidgetPart, photosOff: Boolean = false) {
    val signedOut = storage.route == WidgetRoute.SignIn && backup.route == WidgetRoute.SignIn
    Column(
        modifier = GlanceModifier.fillMaxSize()
            .appWidgetBackground()
            .background(WidgetPalette.surface)
            .cornerRadius(widgetRadius())
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        if (LocalSize.current.height >= 140.dp) {
            BrandRow()
            Spacer(GlanceModifier.height(6.dp))
        }
        Row(
            modifier = GlanceModifier.fillMaxWidth().defaultWeight(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (signedOut || photosOff) {
                // Signed out (DA-1011) or photo backup off (DA-1001: only storage): one part tells the whole widget.
                Part(part = storage, modifier = GlanceModifier.fillMaxWidth().fillMaxHeight())
            } else {
                Part(part = storage, modifier = GlanceModifier.defaultWeight().fillMaxHeight().padding(end = 10.dp))
                Box(
                    modifier = GlanceModifier.width(1.dp).fillMaxHeight().background(WidgetPalette.line),
                ) {}
                Spacer(GlanceModifier.width(10.dp))
                Part(
                    part = backup,
                    modifier = GlanceModifier.defaultWeight().fillMaxHeight(),
                )
            }
        }
    }
}
