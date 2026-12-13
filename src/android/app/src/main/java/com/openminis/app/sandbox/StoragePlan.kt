package com.openminis.app.sandbox

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** Fixed framing; user paths never enter su argv. Decode failures are fatal.
 * Pin parents first; a covered child is already protected recursively. */
internal object StoragePlan {
    fun encode(workspace: String?, mounted: List<String>): ByteArray {
        val roots = mutableListOf<String>()
        val sorted = (listOfNotNull(workspace) + mounted).distinct().sortedBy { it.toByteArray().size }
        for (p in sorted) {
            val path=p.trimEnd('/')
            require(path.startsWith("/storage/") && path.split('/').drop(1).none { it.isEmpty() || it==".." || it=="." } && '\u0000' !in path)
            if(roots.none { it==path || path.startsWith("$it/") }) roots.add(path)
        }
        require(roots.size<=11)
        val sink=ByteArrayOutputStream()
        val out=DataOutputStream(sink)
        out.writeByte(roots.size)
        for (path in roots.sortedBy { it.toByteArray().size }) {
            val bytes=path.toByteArray(Charsets.UTF_8)
            require(bytes.size in 10..4095)
            out.writeShort(bytes.size)
            out.write(bytes)
        }
        return sink.toByteArray()
    }
}
