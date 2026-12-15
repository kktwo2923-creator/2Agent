package com.openminis.app.ui.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Replay
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.R

/** Stable one-line meter below the input card. It is purely derived from the
 * full in-memory conversation plus one low-frequency usage snapshot. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ComposerTokenBar(vm: ChatViewModel, hidden: Boolean, onDetails: () -> Unit) {
    val counts by vm.composerCounts.collectAsState()
    val meter by vm.composerMeterUsage.collectAsState()
    val used by vm.lastTurnContextTokens.collectAsState()
    val window by vm.meterWindow.collectAsState()
    val progress = ContextUsage.from(used, window)?.fraction?.coerceIn(0.0, 1.0)
    val accent = ChatFinish.hint()
    val title = stringResource(R.string.settings_token_usage)
    val roundWord = stringResource(R.string.composer_rounds_59)
    val stepWord = stringResource(R.string.composer_steps_59)
    val cacheWord = stringResource(R.string.composer_cache_59_label)
    val contextWord = stringResource(R.string.composer_context_59_label)
    val left = "${counts.rounds} $roundWord ${counts.steps} $stepWord · ${MeterText.speed(meter.lastSpeed)} tok/s"
    val middle = "${if (meter.hasTotals) MeterText.tokens(meter.total) else "—"} tok · $cacheWord ${MeterText.percent(meter.hitPercent)}"
    val percent = MeterText.percent(progress?.times(100.0))
    val spoken = "$left, $middle, $contextWord $percent"
    val measurer = rememberTextMeasurer(cacheSize = 16)
    val base = MaterialTheme.typography.bodySmall.copy(color = accent, fontFeatureSettings = "tnum", letterSpacing = 0.sp)
    val action = if (hidden) Modifier.alpha(0f).clearAndSetSemantics {}
    else Modifier.clickable(role = Role.Button, onClickLabel = title, onClick = onDetails)
        .clearAndSetSemantics { contentDescription = spoken }
    BoxWithConstraints(Modifier.fillMaxWidth().then(action).padding(horizontal = 3.dp, vertical = 5.dp)) {
        val density = androidx.compose.ui.platform.LocalDensity.current
        val font = remember(left, middle, percent, maxWidth, density.density, density.fontScale, base, measurer) {
            fun fits(size: Float): Boolean {
                val style = base.copy(fontSize = size.sp)
                fun w(text: String) = measurer.measure(text, style, softWrap = false, maxLines = 1).size.width
                return w(left) + w(middle) + w(percent) + with(density) { 65.dp.roundToPx() } <= constraints.maxWidth
            }
            when { fits(13f) -> 13.sp; fits(12f) -> 12.sp; else -> 11.5.sp }
        }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(3.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(end = 5.dp)) {
                Icon(Icons.Outlined.Replay, null, Modifier.size(14.dp), tint = accent)
                Spacer(Modifier.width(3.dp)); Text(left, style = base.copy(fontSize = font, lineHeight = (font.value+4f).sp))
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(end = 5.dp)) {
                Canvas(Modifier.size(12.dp)) {
                    for (i in 0..2) { val x = size.width * (.15f + i * .35f); drawLine(accent, Offset(x, size.height * .9f), Offset(x, size.height * (.67f - i * .27f)), size.width * .095f, StrokeCap.Round) }
                }
                Spacer(Modifier.width(4.dp)); Text(middle, style = base.copy(fontSize = font, lineHeight = (font.value+4f).sp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.size(13.dp).padding(1.dp)) {
                    val stroke = size.minDimension * .135f; drawCircle(accent.copy(alpha = .2f), style = Stroke(width = stroke))
                    progress?.let { drawArc(accent, -90f, 360f * it.toFloat(), false, style = Stroke(width = stroke, cap = StrokeCap.Round)) }
                }
                Spacer(Modifier.width(4.dp)); Text(percent, style = base.copy(fontSize = font, lineHeight = (font.value+4f).sp))
            }
        }
    }
}
