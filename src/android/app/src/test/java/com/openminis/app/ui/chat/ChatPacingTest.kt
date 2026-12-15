package com.openminis.app.ui.chat

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class ChatPacingTest {
    private fun legacy(t:String) = if (t.count { it in 'a'..'z' || it in 'A'..'Z' } > t.length / 2)
        t.split(' ','\t','\r','\n').count { it.isNotEmpty() } > 1000 else t.length > 1200

    @Test fun splitFreeWordCountPreservesThresholds() {
        val chars = "abZ_9\t\n 你😀\r\u3000"
        val random = Random(57)
        for (n in listOf(0,1,1199,1200,1201,2000,2001,4000,15000,15001)) {
            for (s in listOf("中".repeat(n),"a ".repeat(n),"word\n".repeat(n),"b".repeat(n),
                buildString { repeat(n) { append(chars.random(random)) } })) {
                assertEquals(legacy(s),ChatPacing.longPaste(s))
            }
        }
        repeat(240) {
            val s=buildString { repeat(random.nextInt(1,6000)) { append(chars.random(random)) } }
            assertEquals(legacy(s),ChatPacing.longPaste(s))
        }
    }
    @Test fun neverShortcutALargeMiddleEdit() {
        val draft="a".repeat(32000)
        assertTrue(ChatPacing.noFold(draft,draft+"拼音"))
        assertTrue(ChatPacing.noFold(draft,draft.dropLast(1)))
        assertFalse(ChatPacing.noFold(draft,draft+"字".repeat(1201)))
        assertFalse(ChatPacing.noFold(draft,"字".repeat(32001)))
        assertFalse(ChatPacing.noFold(draft,draft.take(25)+"字".repeat(1201)+draft.drop(25)))
    }
    @Test fun enterOnlyWhenOneNewlineWasInserted() {
        val old = "文\n🌳abc/＠\n尾部"
        for(i in 0..old.length) {
            val before = old.take(i); val after = old.drop(i)
            assertTrue(ChatPacing.insertedEnter(old,before+"\n"+after,i+1))
            assertFalse(ChatPacing.insertedEnter(old,before+"\n\n"+after,i+1))
            assertFalse(ChatPacing.insertedEnter(old,before+"字"+after,i+1))
        }
        assertFalse(ChatPacing.insertedEnter("a","b\n",2))
        assertFalse(ChatPacing.insertedEnter("a","a\n",-2))
        assertFalse(ChatPacing.insertedEnter("a","a\n",3))
    }
    @Test fun singlePacingClockWithBoundedFastPath() {
        for (len in listOf(1,500,2000,8000,16000,32000,64000,128000)) {
            val t=ChatPacing.interval(len)
            assertTrue(ChatPacing.ready(len,"字",0,1,true))
            assertFalse(ChatPacing.ready(len,"字",t-1,1,false))
            assertTrue(ChatPacing.ready(len,"字",t,1,false))
        }
        assertFalse(ChatPacing.ready(100,"\n",31,80,false))
        assertTrue(ChatPacing.ready(100,"\n",32,80,false))
        assertFalse(ChatPacing.ready(6000,"\n",40,80,false))
    }
    @Test fun syntheticBurstsPreserveTailAcrossTurnsAndToolBoundaries() {
        val random=Random(448)
        repeat(12) {
            var draft="";var last=0;var now=0L;var stamp=0L
            val full=StringBuilder(); val visible=StringBuilder()
            fun flush(){if(last<full.length)visible.append(full,last,full.length);last=full.length;stamp=now}
            repeat(2400) { i ->
                val delta=listOf("\n","😀","字","code", "```").random(random)
                now+=random.nextLong(1,35);full.append(delta)
                if (ChatPacing.ready(draft.length+full.length,delta,now-stamp,full.length-last,last==0)) flush()
                if (i%437==0) { flush();assertEquals(full.toString(),visible.toString());draft+=full.toString() }
            }
            flush(); assertEquals(full.toString(),visible.toString())
        }
    }
}
