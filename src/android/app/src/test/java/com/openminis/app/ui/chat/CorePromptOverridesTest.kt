package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings › Agent Runtime › 内置提示词: project defaults, per-kernel overrides, helper rule. */
class CorePromptOverridesTest {
    @Test
    fun projectDefaultsAreTheWholeBuiltInPromptPerKernel() {
        // Minis has no dedicated profile: its default is the shared host prompt.
        val minis = CorePrompts.defaultFor(ChatCore.MINIS)
        assertTrue(minis.startsWith("Use the phone's native Android tools proactively."))
        assertTrue(minis.contains("Available tools:"))
        assertTrue(minis.contains("Memory system (currently ENABLED):"))
        assertTrue(minis.contains("android-a11y-cli"))
        // FreeHand / Pi prepend their own execution profile to the same host prompt.
        val freeHand = CorePrompts.defaultFor(ChatCore.FREEHAND)
        assertTrue(freeHand.startsWith("[2Agent execution profile: FreeHand]"))
        assertTrue(freeHand.contains("freehand_context"))
        assertTrue(freeHand.endsWith(minis))
        val pi = CorePrompts.defaultFor(ChatCore.PI)
        assertTrue(pi.startsWith("[2Agent execution profile: Pi]"))
        assertTrue(pi.contains("<rules>"))
        assertTrue(pi.endsWith(minis))
        for (core in ChatCore.entries) {
            assertEquals(CorePrompts.defaultFor(core), CorePromptOverrides.resolve(null, CorePrompts.defaultFor(core), false))
        }
    }

    @Test
    fun hostPromptStillFollowsTheOptionalSwitches() {
        val all = CorePrompts.hostPrompt(browserEnabled = true, memoryOn = true, helper = false, userAsk = true, delegationOffered = true)
        assertTrue(all.contains("browser_use: Web browsing"))
        assertTrue(all.contains("- user_ask: Ask the user questions on an in-chat card."))
        assertTrue(all.contains("Memory system (currently ENABLED):"))
        assertTrue(all.contains("subagent_task"))
        val off = CorePrompts.hostPrompt(browserEnabled = false, memoryOn = false, helper = false, userAsk = false, delegationOffered = false)
        assertTrue(off.contains("Memory system (currently DISABLED):"))
        assertTrue(!off.contains("browser_use: Web browsing"))
        assertTrue(!off.contains("- user_ask:"))
        assertTrue(!off.contains("Do NOT run minis-scheduled to delegate"))
        // A helper gets the lookup-only memory notice and no main-chat profile.
        val child = CorePrompts.builtIn(
            ChatCore.FREEHAND,
            helper = true,
            browserEnabled = true,
            memoryOn = true,
            userAsk = false,
            delegationOffered = false,
        )
        assertTrue(child.contains("memory_get is available for lookup only"))
        assertTrue(!child.contains("[2Agent execution profile: FreeHand]"))
    }

    @Test
    fun missingOrBlankOverrideKeepsTheProjectDefault() {
        for (core in ChatCore.entries) {
            val builtIn = CorePrompts.defaultFor(core)
            assertEquals(builtIn, CorePromptOverrides.resolve(null, builtIn, false))
            assertEquals(builtIn, CorePromptOverrides.resolve("", builtIn, false))
            assertEquals(builtIn, CorePromptOverrides.resolve("   \n\t ", builtIn, false))
        }
    }

    @Test
    fun customPromptReplacesOnlyItsOwnKernelAndEndsWithABlankLine() {
        val custom = "Work as a careful reviewer."
        assertEquals(custom + "\n\n", CorePromptOverrides.resolve("  $custom  \n", "", false))
        assertEquals(custom + "\n\n", CorePromptOverrides.resolve(custom, CorePrompts.defaultFor(ChatCore.FREEHAND), false))
        assertEquals(
            custom + "\n\n",
            CorePromptOverrides.resolve(custom, CorePrompts.defaultFor(ChatCore.PI), false),
        )
        assertEquals(
            custom + "\n\n",
            CorePromptOverrides.resolve(custom, CorePrompts.defaultFor(ChatCore.MINIS), false),
        )
        // Each kernel's project default is its own text; the override only replaces
        // the default handed to resolve(), never another kernel's prompt.
        val defaults = ChatCore.entries.map { CorePrompts.defaultFor(it) }
        assertEquals(3, defaults.toSet().size)
        assertTrue(CorePrompts.defaultFor(ChatCore.MINIS).startsWith("Use the phone's native Android tools proactively."))
        assertTrue(CorePrompts.defaultFor(ChatCore.FREEHAND).startsWith("[2Agent execution profile: FreeHand]"))
        assertTrue(CorePrompts.defaultFor(ChatCore.PI).startsWith("[2Agent execution profile: Pi]"))
    }

    @Test
    fun subAgentHelpersNeverTakeAMainChatOverride() {
        for (core in ChatCore.entries) {
            assertEquals("", CorePromptOverrides.resolve("main chat only", "", true))
            assertEquals(
                CorePrompts.defaultFor(core),
                CorePromptOverrides.resolve("main chat only", CorePrompts.defaultFor(core), true),
            )
        }
    }

    @Test
    fun editorSendPathAndDeepLinkAreWired() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("val builtInPrompt = CorePrompts.builtIn("))
        assertTrue(vm.contains("val base = identitySection + CorePromptOverrides.builtIn("))
        assertTrue(!vm.contains("val base = identitySection + profile +"))

        val prompts = ProductionSources.read("ui/chat/CorePrompts.kt")
        for (marker in listOf(
            "fun section(core: ChatCore, helper: Boolean)",
            "internal fun defaultFor(core: ChatCore): String = builtIn(",
            "fun builtIn(",
            "fun hostPrompt(",
            "\"\"\"Use the phone's native Android tools proactively.",
        )) assertTrue(marker, prompts.contains(marker))

        val screen = ProductionSources.read("ui/settings/CorePromptsScreen.kt")
        for (marker in listOf(
            "CorePromptOverrides.defaultFor(core)",
            "CorePromptOverrides.saved(context, core)",
            "CorePromptOverrides.save(context, core, text)",
            "CorePromptOverrides.reset(context, core)",
            "CorePromptOverrides.MAX_CHARS",
            "ChatCore.MINIS ->",
            "ChatCore.FREEHAND ->",
            "ChatCore.PI ->",
        )) assertTrue(marker, screen.contains(marker))

        val settings = ProductionSources.read("ui/settings/SettingsScreen.kt")
        assertTrue(settings.contains("onCorePromptsClick"))
        assertTrue(settings.contains("selected = selectedRow == \"CorePrompts\""))

        val nav = ProductionSources.read("ui/navigation/AppNavigation.kt")
        assertTrue(nav.contains("const val CORE_PROMPTS = \"core_prompts\""))
        assertTrue(nav.contains("composable(Routes.CORE_PROMPTS)"))

        val split = ProductionSources.read("ui/navigation/SettingsSplit.kt")
        assertTrue(split.contains("\"CorePrompts\" to Routes.CORE_PROMPTS"))
        assertTrue(split.contains("onCorePromptsClick = row(\"CorePrompts\")"))

        val deepLink = ProductionSources.read("deeplink/DeepLinkHandler.kt")
        assertTrue(deepLink.contains("\"core-prompts\", \"core_prompts\", \"prompts\" -> DeepLinkAction.OpenSettingsScreen(Routes.CORE_PROMPTS)"))
    }
}
