package com.openminis.app.ui.chat

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.openminis.app.ui.theme.ChatColors

/** Paint only. Keep the inset, touch targets and controls owned by the stock composer. */
internal object ChatFinish {
    val radius = 24.dp
    private val card = RoundedCornerShape(radius)
    val bubble = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomStart = 22.dp, bottomEnd = 4.dp)
    @Composable fun accent() = if (ChatColors.isDark) Color(0xFF277AF7) else Color(0xFF2575EB)
    @Composable fun ink() = if (ChatColors.isDark) Color(0xFFF2F2F2) else Color(0xFF191B20)
    @Composable fun hint() = if (ChatColors.isDark) Color(0xFFA9AAAF) else Color(0xFF696C74)
    @Composable fun bubbleFill() = if (ChatColors.isDark) Color(0xFF292A2D) else Color(0xFFEDEEF0)
    @Composable fun controlFill() = ink().copy(alpha = if (ChatColors.isDark) 0.065f else 0.045f)
    @Composable fun panel() = if (ChatColors.isDark) Color(0xFF242426) else Color.White

    @Composable fun surface(backdrop: ChatBackdrop?, focused: Boolean, recording: Boolean): Modifier {
        val dark = ChatColors.isDark
        val glass = backdrop != null && LocalGlassPolicy.current.glassy
        val normal = if (dark) Color(0x8049494D) else Color(0x80D4D6DB)
        val edge by animateColorAsState(
            when {
                recording -> accent().copy(alpha = .52f)
                focused -> accent().copy(alpha = if (dark) .39f else .30f)
                glass -> Color.Transparent
                else -> normal
            }, animationSpec = tween(150), label = "composerEdge",
        )
        val shadow = remember(dark) {
            Shadow(radius = 16.dp, color = Color(0xFF151A26), offset = DpOffset(0.dp, 3.dp), alpha = if (dark) .18f else .085f)
        }
        val fill = panel()
        val surface = if (glass) Modifier.chatGlass(backdrop, card, GLASS_COMPOSER, tintColor = fill)
            else Modifier.dropShadow(card, shadow).background(fill, card)
        return surface.border(if (recording) 1.dp else .5.dp, edge, card)
    }

    /** A 32dp disk within the existing 38dp button, not a smaller gesture region. */
    @Composable fun action(enabled: Boolean): Modifier {
        val color = animateColorAsState(
            if (enabled) accent() else ink().copy(alpha = if (ChatColors.isDark) .08f else .06f),
            animationSpec = tween(140), label = "composerAction",
        )
        return Modifier.drawBehind { drawCircle(color.value, radius = minOf(16.dp.toPx(), size.minDimension / 2f)) }
    }
}
