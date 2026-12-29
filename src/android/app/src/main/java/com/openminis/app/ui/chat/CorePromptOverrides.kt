package com.openminis.app.ui.chat

import android.content.Context

/**
 * Per-kernel edits of the built-in prompt (Settings → Agent Runtime → 内置提示词).
 *
 * The three kernels Minis / FreeHand / Pi each keep their own entry. The editable
 * text is the whole built-in prompt of that kernel: its execution profile plus the
 * shared Android host prompt from [CorePrompts.builtIn]. An absent or blank entry
 * means the project default ([CorePrompts.defaultFor]), so an untouched install
 * sends exactly the prompt it sent before. Only a main-chat turn uses an override:
 * sub-agent helpers keep the project prompt, matching [CorePrompts.section].
 */
internal object CorePromptOverrides {
    private const val PREFS = "minis_core_prompts"
    private const val KEY_PREFIX = "prompt:"

    /** Longest override accepted. The shipped default is ~26k characters. */
    const val MAX_CHARS = 60_000

    /** The project's default built-in prompt for [core] in the main chat. */
    fun defaultFor(core: ChatCore): String = CorePrompts.defaultFor(core)

    /** The stored override for [core], or null when the project default is in use. */
    fun saved(context: Context, core: ChatCore): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PREFIX + core.name, null)

    /** True when the user has stored their own prompt for [core]. */
    fun isCustomized(context: Context, core: ChatCore): Boolean = saved(context, core) != null

    /** The built-in prompt the system prompt uses: the user's override, else [default]. */
    fun builtIn(context: Context, core: ChatCore, helper: Boolean, default: String): String =
        resolve(saved(context, core), default, helper)

    /**
     * Store [text] for [core]; blank clears the entry so the project default applies.
     * Returns false when the text is longer than [MAX_CHARS] (nothing is written).
     */
    fun save(context: Context, core: ChatCore, text: String): Boolean {
        if (text.length > MAX_CHARS) return false
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        val trimmed = text.trim()
        if (trimmed.isEmpty()) editor.remove(KEY_PREFIX + core.name)
        else editor.putString(KEY_PREFIX + core.name, trimmed)
        editor.apply()
        return true
    }

    /** Drop the override of [core]; the project default applies again. */
    fun reset(context: Context, core: ChatCore) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_PREFIX + core.name)
            .apply()
    }

    /**
     * Pure rule behind [builtIn], separated so it can be unit tested without Android:
     * helpers and blank/missing overrides keep [default]; a custom prompt replaces it
     * and ends with a blank line so the next prompt section still starts a paragraph.
     */
    internal fun resolve(custom: String?, default: String, helper: Boolean): String {
        if (helper) return default
        val trimmed = custom?.trim().orEmpty()
        return if (trimmed.isEmpty()) default else trimmed + "\n\n"
    }
}
