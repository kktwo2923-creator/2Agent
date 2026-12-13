package com.openminis.app.sandbox

import android.content.Context
import android.net.LinkProperties
import java.io.File

/** Compatibility name used by 1.16's file navigator and older deep links.
 * Not a root filesystem: no image, package installer, loader or DNS rewriting. */
class RootfsManager private constructor(private val context: Context) {
    val rootfsDir: File = File(context.filesDir, "host-tools")
    init {
        HostPaths.init(context)
        for (name in listOf("tmp", "home", "var/minis/mounts")) File(rootfsDir,name).mkdirs()
        // Empty navigation entries; files live exclusively at the real target.
        for(name in SessionMounts.GLOBAL_SUBDIRS + SessionMounts.SESSION_SUBDIRS)
            File(rootfsDir,"var/minis/$name").mkdirs()
    }
    fun ensureSessionDirs(sessionId:String) { SessionMounts.build(context.filesDir,sessionId) }
    @Suppress("UNUSED_PARAMETER")
    fun refreshDns(linkProperties: LinkProperties? = null, noNetwork:Boolean = false) = Unit
    companion object {
        @Volatile private var instance:RootfsManager? = null
        fun getInstance(context:Context) = instance ?: synchronized(this) {
            instance ?: RootfsManager(context.applicationContext).also { instance = it }
        }
    }
}
