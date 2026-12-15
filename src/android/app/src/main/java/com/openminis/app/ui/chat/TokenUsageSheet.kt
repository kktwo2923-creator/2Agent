package com.openminis.app.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.R
import com.openminis.app.i18n.uppercaseForDisplay

/**
 * Session Token Usage bottom sheet — mirrors iOS `TokenUsageSheet` and uses
 * the standardized chat sheet shell so its header/dismiss behavior matches
 * every other "⋯" menu sheet.
 *
 * Sections (top to bottom):
 *   - Context: Context Used / Context Window / Max Output
 *   - Thinking (only when the model supports reasoning): On/Off / Level / Supported
 *   - Tokens (Session Total): Input (incl. cache) / Output
 *   - Cache (Session Total): Cache Read / Cache Write
 *   - Agent Loop: Total Loops
 *
 * Data loads asynchronously via [ChatViewModel.loadSessionTokenStats] when the
 * sheet appears; we intentionally don't hold a live subscription — token
 * counters change per API call, not per keystroke, so pull-on-open is enough.
 */
@Composable
fun TokenUsageSheet(
    viewModel: ChatViewModel,
    onDismiss: () -> Unit,
) {
    var stats by remember(viewModel) { mutableStateOf<ChatViewModel.SessionTokenStats?>(null) }
    var failed by remember(viewModel) { mutableStateOf(false) }
    var refresh by remember(viewModel) { mutableStateOf(0) }
    val active by viewModel.isStreaming.collectAsState()
    val contextWindow = remember { viewModel.currentModelContextWindow }
    val maxOutput = remember { viewModel.currentModelMaxOutputTokens }
    val thinking = remember { viewModel.thinkingInfo() }

    // Reload only on open, explicit retry or a stream boundary, never once per token.
    LaunchedEffect(viewModel, active, refresh) {
        failed = false
        try {
            stats = viewModel.loadSessionTokenStats()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }

    StandardChatSheet(
        title = stringResource(R.string.token_usage_sheet_title),
        onDismiss = onDismiss,
        // T148: iOS uses .presentationDetents([.medium]) for the same sheet
        // (AIChatView.swift:508). Match that proportion on Android so the
        // half-screen feel is consistent — the token-usage view holds maybe
        // a screenful of stat rows max and looked overgrown at 90%.
        heightFraction = 0.5f,
        grouped = true,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
        ) {
            val s = stats
            if (failed) {
                androidx.compose.material3.TextButton(onClick = { refresh++ }) {
                    Text(stringResource(R.string.usage_retry_58))
                }
                return@Column
            }
            if (s == null) {
                androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp))
                return@Column
            }
            androidx.compose.material3.Text(
                stringResource(R.string.usage_recent_note_58),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            StatSection(stringResource(R.string.usage_recent_58), listOf(
                stringResource(R.string.token_usage_cache_hit_rate) to (s.recentCachePercent?.let {
                    String.format(java.util.Locale.US, "%.1f%%", it)
                } ?: "—"),
                stringResource(R.string.token_usage_output_speed) to (s.recentSpeed?.let {
                    String.format(java.util.Locale.US, "%.1f tok/s", it)
                } ?: "—"),
            ))
            val onText = stringResource(R.string.common_on)
            val offText = stringResource(R.string.common_off)
            val yesText = stringResource(R.string.common_yes)
            val noText = stringResource(R.string.common_no)
            StatSection(
                stringResource(R.string.token_usage_section_context),
                listOfNotNull(
                    stringResource(R.string.token_usage_context_used) to formatTokens(s?.context ?: 0),
                    contextWindow?.let { stringResource(R.string.token_usage_context_window) to formatTokens(it) },
                    maxOutput?.let { stringResource(R.string.token_usage_max_output) to formatTokens(it) },
                ),
            )

            thinking?.let { t ->
                StatSection(
                    stringResource(R.string.token_usage_section_thinking),
                    listOfNotNull(
                        stringResource(R.string.token_usage_thinking_label) to (if (t.enabled) onText else offText),
                        if (t.enabled) stringResource(R.string.token_usage_thinking_level) to t.level else null,
                        stringResource(R.string.token_usage_thinking_supported) to (if (t.supported) yesText else noText),
                    ),
                )
            }

            val inputTotal = (s?.input ?: 0L) + (s?.cacheRead ?: 0L) + (s?.cacheWrite ?: 0L)
            StatSection(
                stringResource(R.string.token_usage_section_tokens),
                listOf(
                    stringResource(R.string.token_usage_input_with_cache) to formatTokens(inputTotal),
                    stringResource(R.string.token_usage_output) to formatTokens(s?.output ?: 0L),
                ),
            )

            // [T-android-token-usage-cache-hit-rate] iOS parity. Hidden
            // rather than shown as 0.0% when nothing was cached, so a
            // provider that does no caching does not look like a cache
            // miss — see SessionTokenStats.cacheHitRate.
            StatSection(
                stringResource(R.string.token_usage_section_cache),
                listOfNotNull(
                    stringResource(R.string.token_usage_cache_read) to formatTokens(s?.cacheRead ?: 0L),
                    stringResource(R.string.token_usage_cache_write) to formatTokens(s?.cacheWrite ?: 0L),
                    s?.cacheHitRate?.let {
                        stringResource(R.string.token_usage_cache_hit_rate) to String.format(java.util.Locale.US, "%.1f%%", it)
                    },
                ),
            )

            // [T-android-token-usage-output-speed] iOS parity. Always shown,
            // with "—" until a turn has streamed measurably — the row's
            // absence would otherwise read as "this build has no speed".
            val speed = s?.outputTokensPerSecond
            StatSection(
                stringResource(R.string.token_usage_section_speed),
                listOf(
                    stringResource(R.string.token_usage_output_speed) to
                        (if (speed != null) String.format(java.util.Locale.US, "%.1f tok/s", speed) else "—"),
                ),
            )

            StatSection(
                stringResource(R.string.token_usage_section_agent_loop),
                listOf(stringResource(R.string.token_usage_total_loops) to (s?.loopCount ?: 0).toString()),
            )
        }
    }
}

/**
 * [UI-261113-20] A settings-style card per group, on the grouped sheet colour.
 * The rows were bare lines on the chat colour, each with a divider under it,
 * the last one included, so the groups ran into each other.
 */
@Composable
private fun StatSection(title: String, rows: List<Pair<String, String>>) {
    com.openminis.app.ui.settings.SettingsSection(header = title, topGap = 16.dp) {
        rows.forEachIndexed { index, (label, value) ->
            if (index > 0) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 14.dp),
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = label, modifier = Modifier.weight(1f), fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface)
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = value,
                    fontSize = 14.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// iOS formatting: "%.1fM" >= 1M, "%.1fK" >= 1k, raw otherwise.
private fun formatTokens(n: Long): String = when {
    n >= 1_000_000L -> String.format("%.1fM", n / 1_000_000.0)
    n >= 1_000L -> String.format("%.1fK", n / 1_000.0)
    else -> n.toString()
}

private fun formatTokens(n: Int): String = formatTokens(n.toLong())
