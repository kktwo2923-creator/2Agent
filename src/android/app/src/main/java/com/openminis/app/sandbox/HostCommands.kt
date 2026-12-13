package com.openminis.app.sandbox

import android.content.Context
import android.system.Os
import java.io.File
import java.util.UUID
import java.nio.file.Files

/** Install no executable in the writable data tree. Links point only to the
 * package manager's read-only native libraries. Script interpreters are
 * invoked explicitly to support Android's W^X policy. */
internal object HostCommands {
    @Volatile private var cache:File? = null
    fun directory(ctx:Context):File = cache ?: synchronized(this) {
        cache ?: prepare(ctx).also {cache=it}
    }
    private fun prepare(ctx:Context):File {
        val lib=File(ctx.applicationInfo.nativeLibraryDir,"libphonecli.so")
        check(lib.isFile && !lib.canWrite()) { "2Agent: native CLI not installed" }
        val parent = File(ctx.filesDir,"host-tools")
        val dir = File(parent,"cli-${com.openminis.app.BuildConfig.VERSION_CODE}-${Integer.toHexString(lib.path.hashCode())}")
        val names = NativeOffloadServer.registeredHandlers + setOf("minis-open","xdg-open","minis-mcp-cli")
        val bin=File(dir,"bin")
        if (File(dir,"ready").isFile && names.all { n -> runCatching { Files.readSymbolicLink(File(bin,n).toPath()).toString()==lib.path }.getOrDefault(false) }) return bin
        val tmp=File(parent,".cli-${UUID.randomUUID()}")
        check(tmp.mkdir())
        val tmpBin=File(tmp,"bin");check(tmpBin.mkdir())
        names.forEach { n ->
            require(n.matches(Regex("[A-Za-z0-9_-]+")))
            Os.symlink(lib.path,File(tmpBin,n).absolutePath)
        }
        for (asset in listOf("mcp.zip","open.sh","ca.pem")) {
            val f=File(tmp,asset)
            ctx.assets.open("phone/$asset").use { input -> f.outputStream().use { input.copyTo(it,65536) } }
            check(f.setReadOnly())
        }
        check(File(tmp,"ready").createNewFile())
        if(dir.exists()) check(dir.renameTo(File(parent,".superseded-${UUID.randomUUID()}")))
        check(tmp.renameTo(dir))
        return bin
    }
}
