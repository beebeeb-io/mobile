package io.beebeeb.drive.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.appwidget.GlanceAppWidgetManager
import io.beebeeb.drive.R
import io.beebeeb.kit.AActions
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.Ak
import io.beebeeb.kit.BeebeebTheme
import kotlinx.coroutines.launch

/**
 * The configuration page of the small widget (DA-1001b): pick Storage or Backup. Each card shows the widget as it will
 * look with the data of now. The button says Add for a new widget and Save when a placed widget is changed.
 */
class WidgetConfigActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val widgetId = intent?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?: AppWidgetManager.INVALID_APPWIDGET_ID
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        // An answer is ready from the start: closing this page leaves no widget behind.
        setResult(RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        val app = applicationContext
        setContent {
            BeebeebTheme {
                val scope = rememberCoroutineScope()
                ConfigPage(
                    startChoice = WidgetStore.choice(app, widgetId),
                    startPlaced = WidgetStore.hasChoice(app, widgetId),
                    snapshot = WidgetStore.read(app),
                    onCancel = { finish() },
                    onConfirm = { choice ->
                        // The id is saved before the launcher is told, so the first draw shows the choice at once.
                        WidgetStore.setChoice(app, widgetId, choice)
                        scope.launch {
                            runCatching {
                                val glanceId = GlanceAppWidgetManager(app).getGlanceIdBy(widgetId)
                                SmallWidget().update(app, glanceId)
                            }
                            setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
                            finish()
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun ConfigPage(
    startChoice: WidgetChoice,
    startPlaced: Boolean,
    snapshot: WidgetSnapshot,
    onCancel: () -> Unit,
    onConfirm: (WidgetChoice) -> Unit,
) {
    val context = LocalContext.current
    var choice by remember { mutableStateOf(startChoice) }
    val storagePart = WidgetContent.storage(context, snapshot, medium = false)
    val backupPart = WidgetContent.backup(context, snapshot, small = true)
    AScreen(
        bar = { ABar(title = context.getString(R.string.widget_choose), onClose = onCancel) },
        bottom = {
            AActions {
                ABtn(
                    label = context.getString(if (startPlaced) R.string.widget_save else R.string.widget_add),
                    onClick = { onConfirm(choice) },
                    full = true,
                )
            }
        },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ChoiceCard(
                choice = WidgetChoice.Storage,
                selected = choice == WidgetChoice.Storage,
                part = storagePart,
                onClick = { choice = WidgetChoice.Storage },
                modifier = Modifier.weight(1f),
            )
            ChoiceCard(
                choice = WidgetChoice.Backup,
                selected = choice == WidgetChoice.Backup,
                part = backupPart,
                onClick = { choice = WidgetChoice.Backup },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ChoiceCard(
    choice: WidgetChoice,
    selected: Boolean,
    part: WidgetPart,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(Ak.colors.surface)
            .border(
                BorderStroke(if (selected) 2.dp else 1.dp, if (selected) Ak.colors.amber else Ak.colors.line),
                shape,
            )
            .selectable(selected = selected, onClick = onClick, role = Role.RadioButton)
            .padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        WidgetPicture(part = part, modifier = Modifier.clearAndSetSemantics { })
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                colors = RadioButtonDefaults.colors(
                    selectedColor = Ak.colors.amber,
                    unselectedColor = Ak.colors.line,
                ),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(text = context.getString(choice.label), style = Ak.type.head, color = Ak.colors.ink)
                Text(text = context.getString(choice.text), style = Ak.type.sub, color = Ak.colors.sub)
            }
        }
    }
}

/** The small widget as it will look, 2 by 2: the same pieces, drawn in Compose. */
@Composable
private fun WidgetPicture(part: WidgetPart, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(24.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(shape)
            .background(Ak.colors.surface)
            .border(BorderStroke(1.dp, Ak.colors.line), shape)
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(
                painter = painterResource(R.drawable.app_mark),
                contentDescription = null,
                modifier = Modifier.size(24.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = androidx.compose.ui.res.stringResource(R.string.widget_brand),
                color = Ak.colors.ink,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = part.title,
            color = Ak.colors.ink,
            fontSize = 18.sp,
            lineHeight = 24.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.18).sp,
            maxLines = 1,
        )
        if (part.fraction != null) {
            Spacer(Modifier.height(6.dp))
            Box(
                modifier = Modifier.fillMaxWidth().height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Ak.colors.track),
            ) {
                val f = part.fraction.coerceIn(0f, 1f)
                if (f > 0f) {
                    Box(
                        modifier = Modifier.fillMaxWidth(f).height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(Ak.colors.amber),
                    )
                }
            }
        }
        Spacer(Modifier.weight(1f))
        part.lines.forEach { line ->
            Text(text = line, color = Ak.colors.sub, style = Ak.type.cap, maxLines = 1)
        }
    }
}
