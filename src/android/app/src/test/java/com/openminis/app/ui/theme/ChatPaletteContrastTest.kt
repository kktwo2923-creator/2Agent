package com.openminis.app.ui.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [UI-contrast] The chat palette's text tiers must stay readable on the surface they are
 * drawn on. iOS's system label alphas (60% / 30%) were copied verbatim and measured
 * 3.44:1 and 1.74:1 on white — below WCAG AA's 4.5:1 for the 10–13sp labels they are used
 * for (tool rows, helper clocks, timestamps, inline-code chips, links, warnings).
 *
 * Pure arithmetic on the palette values, so it needs no device, no Compose runtime and no
 * rendering: a future palette tweak that drops a tier back under the bar fails here.
 */
class ChatPaletteContrastTest {

    private fun channel(c: Float): Double {
        val v = c.toDouble()
        return if (v <= 0.04045) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
    }

    private fun luminance(c: Color): Double =
        0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)

    /** [fg] composited over [bg], both possibly translucent. */
    private fun over(fg: Color, bg: Color): Color = Color(
        red = fg.red * fg.alpha + bg.red * (1 - fg.alpha),
        green = fg.green * fg.alpha + bg.green * (1 - fg.alpha),
        blue = fg.blue * fg.alpha + bg.blue * (1 - fg.alpha),
        alpha = 1f,
    )

    private fun ratio(fg: Color, bg: Color): Double {
        val a = luminance(over(fg, bg))
        val b = luminance(bg)
        val hi = maxOf(a, b)
        val lo = minOf(a, b)
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun assertAtLeast(what: String, value: Double, bar: Double) =
        assertTrue("$what is ${"%.2f".format(value)}:1, below $bar:1", value >= bar)

    @Test fun `light text tiers meet AA on the surfaces they sit on`() {
        val p = LightChatPalette
        assertAtLeast("light secondaryText on background", ratio(p.secondaryText, p.background), 4.5)
        assertAtLeast("light secondaryText on secondaryBg", ratio(p.secondaryText, p.secondaryBg), 4.5)
        // The quietest tier stays subordinate; 3:1 is the large-text/UI floor, not AA.
        assertAtLeast("light tertiaryText on background", ratio(p.tertiaryText, p.background), 3.0)
        assertAtLeast("light inlineCodeText on inlineCodeBg", ratio(p.inlineCodeText, p.inlineCodeBg), 4.5)
        assertAtLeast("light link on background", ratio(p.link, p.background), 4.5)
        assertAtLeast("light warningText on warningBg", ratio(p.warningText, over(p.warningBg, p.background)), 4.5)
        assertAtLeast("light codeBlockText on codeBlockBg", ratio(p.codeBlockText, p.codeBlockBg), 4.5)
    }

    @Test fun `dark text tiers meet AA on the surfaces they sit on`() {
        val p = DarkChatPalette
        assertAtLeast("dark secondaryText on background", ratio(p.secondaryText, p.background), 4.5)
        assertAtLeast("dark tertiaryText on background", ratio(p.tertiaryText, p.background), 4.5)
        assertAtLeast("dark inlineCodeText on inlineCodeBg", ratio(p.inlineCodeText, p.inlineCodeBg), 4.5)
        assertAtLeast("dark link on background", ratio(p.link, p.background), 4.5)
        assertAtLeast("dark warningText on warningBg", ratio(p.warningText, over(p.warningBg, p.background)), 4.5)
        assertAtLeast("dark primaryText on userBubble", ratio(p.primaryText, p.userBubble), 4.5)
    }

    @Test fun `the tiers keep their order`() {
        val light = LightChatPalette
        assertTrue(
            "light: primaryText must stay clearly above secondaryText",
            ratio(light.primaryText, light.background) > ratio(light.secondaryText, light.background),
        )
        assertTrue(
            "light: secondaryText must stay above tertiaryText",
            ratio(light.secondaryText, light.background) > ratio(light.tertiaryText, light.background),
        )
        val dark = DarkChatPalette
        assertTrue(
            "dark: secondaryText must stay above tertiaryText",
            ratio(dark.secondaryText, dark.background) > ratio(dark.tertiaryText, dark.background),
        )
    }
}
