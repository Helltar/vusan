package com.helltar.vusan.tools

import com.helltar.vusan.tools.exa.ExaTools
import com.helltar.vusan.tools.searxng.SearxngTools
import com.helltar.vusan.tools.tavily.TavilyTools
import kotlin.reflect.full.findAnnotation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private class BusyAndQuickTools : ToolSet {

    @Tool("Searches.")
    @Activity(ToolActivity.SEARCHING_WEB)
    fun search(@Arg("What.") query: String): String = "found $query"

    @Tool("Reacts.")
    fun react(@Arg("Which.") emoji: String): String = "reacted $emoji"
}

class ToolActivityTest {

    @Test
    fun `a tool shows the activity it declares, and a quick one shows none`() {
        val catalog = toolCatalog { tools(BusyAndQuickTools()) }

        assertEquals(ToolActivity.SEARCHING_WEB, catalog.find("search")?.activity)
        assertNull(catalog.find("react")?.activity)
    }

    // the providers share tool names, and each must say what it is doing on its own
    @Test
    fun `every web search provider declares the same activity for the same tool`() {
        listOf(TavilyTools::webSearch, ExaTools::webSearch, SearxngTools::webSearch).forEach {
            assertEquals(ToolActivity.SEARCHING_WEB, it.findAnnotation<Activity>()?.value, it.name)
        }

        listOf(TavilyTools::searchImages, ExaTools::searchImages, SearxngTools::searchImages).forEach {
            assertEquals(ToolActivity.SEARCHING_IMAGES, it.findAnnotation<Activity>()?.value, it.name)
        }
    }
}
