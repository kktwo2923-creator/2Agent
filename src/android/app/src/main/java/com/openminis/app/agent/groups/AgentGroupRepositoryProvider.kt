package com.openminis.app.agent.groups

import android.content.Context
import java.io.File

/** Process-wide file store for Agent Groups under app filesDir. */
object AgentGroupRepositoryProvider {
    @Volatile
    private var instance: AgentGroupFileStore? = null

    fun get(context: Context): AgentGroupStore {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: AgentGroupFileStore(File(context.applicationContext.filesDir, "agent-groups"))
                .also { instance = it }
        }
    }
}
