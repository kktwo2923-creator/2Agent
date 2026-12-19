package com.openminis.app.agent.groups

import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.ModelEntry
import com.openminis.app.data.model.effectiveInputModalities
import com.openminis.app.data.repository.ProviderRepository

/** The room and runner use exactly the same text capability rules. */
internal object GroupTextRoute {
    fun accepts(model: LLMModel): Boolean =
        model.isTextOutput && model.effectiveInputModalities?.contains("text") != false &&
            !model.voiceRole.equals("stt", ignoreCase = true) && !model.voiceRole.equals("tts", ignoreCase = true)

    fun eligible(entry: ModelEntry): Boolean = !entry.isHidden && accepts(entry.model)

    /** Only Auto without any configured group may use a global entry. In particular,
     * an empty/deleted explicit group never falls through, even for identical model IDs. */
    fun choose(
        room: String?,
        agent: String?,
        primary: String?,
        members: (String) -> List<ModelEntry>,
        unbound: () -> List<ModelEntry>,
    ): ModelEntry? {
        val id = room ?: agent ?: primary
        if (id != null && id.isBlank()) return null
        return (if (id != null) members(id) else unbound()).firstOrNull(::eligible)
    }

    fun resolve(repo: ProviderRepository, room: String?, agent: String?): ModelEntry? =
        choose(room, agent, repo.defaultPrimaryGroupId,
            members = { id -> repo.group(id)?.let { repo.availableMemberEntries(it) }.orEmpty() },
            unbound = {
                repo.allVisibleEntries().firstOrNull { entry ->
                    eligible(entry) && repo.instance(entry.providerInstanceId)?.let {
                        it.isEnabled && repo.hasAnyCredential(it)
                    } == true
                }?.let { listOf(it) }.orEmpty()
            },
        )
}
