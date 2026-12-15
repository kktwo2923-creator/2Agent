package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM source-level UI guards for the two composer regressions reported in 60. */
class ComposerLayoutRegressionTest {
    @Test fun goalStripOnlyRendersWhenTheGoalIsActive() {
        val src = ProductionSources.read("ui/chat/TaskPanel.kt")
        assertTrue(src.contains("val goal = activeTaskGoal(state)"))
        assertTrue(src.contains("goal?.takeIf { it.status == \"active\" }"))
    }

    @Test fun tokenMeterStaysOnOneLineInsteadOfWrapping() {
        val src = ProductionSources.read("ui/chat/ComposerTokenBar.kt")
        assertFalse(src.contains("FlowRow("))
        assertTrue(src.contains("sizes.firstOrNull"))
        assertTrue(src.contains("horizontalScroll(scroll)"))
        assertTrue(src.contains("softWrap = false"))
    }
}
