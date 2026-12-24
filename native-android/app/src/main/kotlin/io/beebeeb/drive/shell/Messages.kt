package io.beebeeb.drive.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.AppTab
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.kit.AkSize
import kotlinx.coroutines.delay

/**
 * The one snackbar host of Drive. It shows Router.message as a pill with Undo; a new message
 * replaces the one on screen, and the pill goes away on its own (Messages.swift's durations).
 */
@Composable
internal fun MessageHost(
    router: Router,
    overTabs: Boolean,
    modifier: Modifier = Modifier,
) {
    val message by router.message.collectAsState()
    val tab by router.tab.collectAsState()
    val paths by router.paths.collectAsState()
    val presented by router.presented.collectAsState()
    var shown by remember { mutableStateOf<Router.Toast?>(null) }
    val accessibility = LocalAccessibilityManager.current

    LaunchedEffect(message?.id) {
        val toast = message
        if (toast == null || toast.text.isBlank()) {
            shown = null
            if (toast != null) router.setMessage(null)
            return@LaunchedEffect
        }
        shown = toast
        val hasAction = toast.undo != null
        val base = if (hasAction) 10_000L else 4_000L
        val millis = accessibility?.calculateRecommendedTimeoutMillis(
            base,
            containsIcons = false,
            containsText = true,
            containsControls = hasAction,
        ) ?: base
        delay(millis)
        if (router.message.value?.id == toast.id) router.setMessage(null)
        if (shown?.id == toast.id) shown = null
    }

    val toast = shown ?: return
    val top = presented.lastOrNull()
    val visible = top?.let { it.path.lastOrNull() ?: it.route }
        ?: paths[tab].orEmpty().lastOrNull()
        ?: rootRoute(tab)
    val lift = when {
        !overTabs -> 0.dp
        visible is Route.Preview -> 100.dp
        top != null -> 16.dp
        tab == AppTab.Search -> 16.dp
        else -> AkSize.nav + 8.dp
    }

    val shape = RoundedCornerShape(20.dp)
    val background = if (isSystemInDarkTheme()) Color(0xFF2C2C2E) else Color(0xFF000000)
    val actionLabel = toast.action ?: stringResource(R.string.actions_undo)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .padding(bottom = lift),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 608.dp)
                .shadow(elevation = 8.dp, shape = shape)
                .background(background, shape)
                .semantics { liveRegion = LiveRegionMode.Polite }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            BasicText(
                text = toast.text,
                modifier = Modifier.weight(1f, fill = false),
                style = TextStyle(
                    color = Color.White,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                ),
            )
            if (toast.undo != null) {
                BasicText(
                    text = actionLabel,
                    modifier = Modifier
                        .clickable {
                            val run = toast.undo
                            shown = null
                            router.setMessage(null)
                            run?.invoke()
                        }
                        .padding(4.dp),
                    style = TextStyle(
                        color = Color(0xFFF5B800),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                )
            }
        }
    }
}
