package com.openminis.app.provider

import com.openminis.app.provider.openai.PromptCacheKeys
import org.junit.Assert.*
import org.junit.Test

class AgentToolSetsTest {
    private val cache = AgentToolSets()
    private fun tools(roster: List<String> = listOf("A"), images: Boolean = true,
                      memory: Boolean = true, helper: Boolean = false, delegate: Boolean = true,
                      browser: Boolean = true, ask: Boolean = true) =
        cache.resolve(images, memory, helper, delegate, browser, roster, ask)

    @Test fun `every gate and roster order invalidates the snapshot`() {
        val roster = mutableListOf("A", "B")
        val old = tools(roster)
        assertSame(old, tools(roster.toList()))
        roster.reverse()
        val next = tools(roster)
        assertNotSame(old, next)
        assertEquals(listOf("A", "B"), old.single { it.name == "subagent_task" }.parameters.getValue("agent").enumValues)
        assertEquals(roster, next.single { it.name == "subagent_task" }.parameters.getValue("agent").enumValues)
        assertTrue(tools(images = false).none { it.name == "read_image" })
        assertTrue(tools(memory = false).none { it.name.startsWith("memory_") })
        assertTrue(tools(helper = true).none { it.name in listOf("memory_write", "subagent_task", "user_ask") })
        assertTrue(tools(delegate = false).none { it.name == "subagent_task" })
        assertTrue(tools(browser = false).none { it.name == "browser_use" })
        assertTrue(tools(ask = false).none { it.name == "user_ask" })
    }

    @Test fun `fresh public JSON and dialect-specific private cache never mix`() {
        val t = tools()
        for (dialect in ToolDialect.entries) {
            val rendered = t.wireTools(dialect)
            assertSame(rendered, tools().wireTools(dialect))
            assertEquals(t.toList().wireTools(dialect).toString(), rendered.toString())
        }
        val normal = t.wireTools(ToolDialect.ANTHROPIC)
        val hour = t.wireTools(ToolDialect.ANTHROPIC_HOUR)
        assertTrue(normal.getJSONObject(0).getBoolean("eager_input_streaming"))
        assertFalse(normal.getJSONObject(0).has("cache_control"))
        assertFalse(normal.getJSONObject(t.lastIndex).getJSONObject("cache_control").has("ttl"))
        assertEquals("1h", hour.getJSONObject(t.lastIndex).getJSONObject("cache_control").getString("ttl"))
        t.first().toAnthropicJson().getJSONObject("input_schema").remove("type")
        assertEquals("object", normal.getJSONObject(0).getJSONObject("input_schema").getString("type"))
        assertTrue(t.wireTools(ToolDialect.CHAT).getJSONObject(0).has("function"))
        assertFalse(t.wireTools(ToolDialect.RESPONSES).getJSONObject(0).has("function"))
        assertEquals("OBJECT", t.wireTools(ToolDialect.GEMINI).getJSONObject(0).getJSONObject("parameters").getString("type"))
        assertTrue(t.first().description.contains("/system/bin/sh"))
    }

    @Test fun `stable digests exclude drafts`() {
        assertNull(PromptCacheKeys.sessionKey(" __new__1"))
        assertNull(PromptCacheKeys.sessionKey(" "))
        assertEquals(PromptCacheKeys.sessionKey("one"), PromptCacheKeys.sessionKey(" one "))
        assertNotEquals(PromptCacheKeys.sessionKey("one"), PromptCacheKeys.sessionKey("two"))
        assertEquals("minis-ba7816bf8f01cfea414140de5dae2223", PromptCacheKeys.hashed("abc"))
    }
}
