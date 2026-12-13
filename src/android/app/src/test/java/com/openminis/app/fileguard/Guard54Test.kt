package com.openminis.app.fileguard

import com.openminis.app.sandbox.StoragePlan
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream

class Guard54Test {
    private val dir="/storage/emulated/0/Documents/2Agent/测试"
    private fun decode(b:ByteArray):List<String> {
        val i=DataInputStream(b.inputStream())
        val paths=List(i.readUnsignedByte()) { ByteArray(i.readUnsignedShort()).also { i.readFully(it) }.toString(Charsets.UTF_8) }
        assertEquals(-1,i.read());return paths
    }
    @Test fun workspaceOffAndOn() {
        assertEquals(emptyList<String>(),decode(StoragePlan.encode(null,emptyList())))
        assertEquals(listOf(dir),decode(StoragePlan.encode(dir,emptyList())))
    }
    @Test fun nestedAndSiblings() {
        val b=StoragePlan.encode(dir,listOf("$dir/sub",dir,"${dir}b","$dir/文件/资料"))
        assertEquals(listOf(dir,"${dir}b"),decode(b))
    }
    @Test fun unsafePathRejected() {
        for (p in listOf("/data/system","/storage/../etc","/storage/X\\u0000/abc".replace("\\u0000","\u0000"),"/storage/a/./b","/storage/a//b",dir+"A".repeat(4096))) {
            assertTrue(runCatching { StoragePlan.encode(p,emptyList()) }.isFailure)
        }
    }
    @Test fun externalReplaceConfirmationAndPreservation() {
        val c=FileGuardCenter();var prompts=0;var snapshots=0;var active="one"
        var answer=FileGuardAnswer.DENY
        c.setConfiguration(FileGuardConfiguration(workspaceProtected=true,trashEnabled=true))
        c.setEnvironment(FileGuardEnvironment(canonical={ it },exists={ true },
            runningCommands={ listOf(FileGuardRunningCommand(active,0,0.0)) },
            trashCommit={ snapshots++;FileGuardTrashOutcome.Copied("ok") }))
        c.onPromptChange={ prompt -> if(prompt!=null) {
            prompts++;assertEquals(FileGuardOperation.REPLACE,prompt.operation)
            assertEquals(FileGuardRootID.Workspace("session"),prompt.rootID)
            assertEquals("/var/minis/workspace/doc.txt",prompt.samplePaths.first());c.answer(prompt.id,answer)
        }}
        fun attempt()=c.evaluate(FileGuardRequest(FileGuardOperation.REPLACE,"$dir/doc.txt",false,"session",canFakeRemoval=true,workspacePath=dir,toolCommand=active))
        assertFalse(attempt().verdict.isProceed);assertEquals(0,snapshots);c.commandDidEnd(active)
        active="two";answer=FileGuardAnswer.ALLOW_ONCE
        assertTrue(attempt().verdict.isProceed);assertEquals(1,snapshots);c.commandDidEnd(active)
        active="three";answer=FileGuardAnswer.DENY
        assertFalse(attempt().verdict.isProceed);assertEquals(1,snapshots);assertEquals(3,prompts)
        val outside=c.evaluate(FileGuardRequest(FileGuardOperation.REPLACE,"${dir}2/doc.txt",false,"session",workspacePath=dir,toolCommand=active))
        assertEquals(FileGuardPass.UNPROTECTED,outside.pass);assertEquals(3,prompts)
    }
}
