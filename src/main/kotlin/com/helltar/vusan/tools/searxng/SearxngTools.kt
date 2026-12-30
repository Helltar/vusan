package com.helltar.vusan.tools.searxng

import com.helltar.vusan.tools.Activity
import com.helltar.vusan.tools.ToolActivity
import com.helltar.vusan.tools.Arg
import com.helltar.vusan.tools.Tool
import com.helltar.vusan.tools.ToolSet
import com.helltar.vusan.common.limitTo
import com.helltar.vusan.common.xmlBlock
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.tools.images.FoundImage
import com.helltar.vusan.tools.images.ImageDownloadClient
import com.helltar.vusan.tools.images.MAX_IMAGE_RESULTS
import com.helltar.vusan.tools.images.deliverImageResults
import com.helltar.vusan.tools.images.photosRefusedReply
import com.helltar.vusan.tools.suspendToolGuard
import io.github.oshai.kotlinlogging.KotlinLogging

class SearxngTools(
    private val client: SearxngClient,
    private val imageDownloader: ImageDownloadClient,
    private val outbox: BotOutbox,
) : ToolSet {

    @Tool(SearxngToolDescriptions.WEB_SEARCH, readOnly = true, copiedToSandbox = true)
    @Activity(ToolActivity.SEARCHING_WEB)
    suspend fun webSearch(
        @Arg(SearxngToolDescriptions.WEB_SEARCH_QUERY)
        query: String,
        @Arg(SearxngToolDescriptions.WEB_SEARCH_MAX_RESULTS)
        maxResults: Int = 6,
        @Arg(SearxngToolDescriptions.WEB_SEARCH_CATEGORIES)
        categories: String = "general",
        @Arg(SearxngToolDescriptions.WEB_SEARCH_TIME_RANGE)
        timeRange: String = "",
        @Arg(SearxngToolDescriptions.WEB_SEARCH_LANGUAGE)
        language: String = "",
    ): String = suspendToolGuard {
        val response =
            client.search(
                query = query,
                categories = categories.trim().lowercase().takeIf { it in allowedCategories },
                timeRange = timeRange.trim().lowercase().takeIf { it in allowedTimeRanges },
                language = language.trim().takeIf { it.isNotBlank() },
            )

        val results = response.results.take(maxResults.coerceIn(1, MAX_RESULTS_LIMIT))

        if (results.isEmpty() && response.answers.isEmpty() && response.infoboxes.isEmpty()) {
            val down = response.unresponsiveEngines.mapNotNull { it.firstOrNull() }

            // engines suspend themselves on rate limits and CAPTCHAs, and with all of them out the empty
            // result says nothing about the query; "nothing found" would have the model tell the user the
            // topic has no coverage.
            if (down.isNotEmpty()) {
                log.warn { "webSearch: every engine failed query=[$query] unresponsiveEngines=[${down.joinToString()}]" }

                error(
                    "The search engines behind this lookup are all rate-limited or unreachable, " +
                            """so nothing came back for "$query" — this says nothing about the topic itself. """ +
                            "Tell the user search is temporarily unavailable.",
                )
            }

            return@suspendToolGuard """No results found for "$query"."""
        }

        """Web search results for "$query":""" + "\n" +
            xmlBlock(
                "search_results",
                buildString {
                    response.answers.forEach { answer ->
                        answer.answer.trim().takeIf { it.isNotBlank() }?.let {
                            append("Direct answer: ")
                            appendLine(it.limitTo(MAX_ANSWER_CHARS))
                        }
                    }

                    response.infoboxes.firstOrNull()?.let { infobox ->
                        infobox.content.trim().takeIf { it.isNotBlank() }?.let {
                            append(infobox.infobox.trim().ifBlank { "Summary" })
                            append(": ")
                            appendLine(it.limitTo(MAX_ANSWER_CHARS))
                        }
                    }

                    results.forEachIndexed { i, result ->
                        append(i + 1)
                        append(". ")
                        appendLine(result.title)
                        append("   URL: ")
                        appendLine(result.url)

                        result.publishedDate?.let {
                            append("   Published: ")
                            appendLine(it)
                        }

                        val snippet = result.content.trim().limitTo(MAX_SNIPPET_CHARS)

                        if (snippet.isNotBlank()) {
                            append("   ")
                            appendLine(snippet)
                        }
                    }
                }.trim().limitTo(MAX_SEARCH_OUTPUT_CHARS),
            )
    }

    @Tool(SearxngToolDescriptions.SEARCH_IMAGES)
    @Activity(ToolActivity.SEARCHING_IMAGES)
    suspend fun searchImages(
        @Arg(SearxngToolDescriptions.SEARCH_IMAGES_QUERY)
        query: String,
        @Arg(SearxngToolDescriptions.SEARCH_IMAGES_MAX_RESULTS)
        maxResults: Int = 5,
        @Arg(SearxngToolDescriptions.SEARCH_IMAGES_SEND)
        send: Boolean = true,
        @Arg(SearxngToolDescriptions.SEARCH_IMAGES_SPOILER)
        spoiler: Boolean = false,
    ): String = suspendToolGuard {
        if (send) outbox.photosRefusedReply()?.let { return@suspendToolGuard it }

        val response = client.search(query = query, engines = IMAGE_ENGINES)

        val candidates =
            response.results
                .filter { it.imageUrl.isNotBlank() }
                .map { FoundImage(url = it.imageUrl) }

        imageDownloader.deliverImageResults(
            query = query,
            candidates = candidates,
            limit = maxResults.coerceIn(1, MAX_IMAGE_RESULTS),
            outbox = outbox,
            send = send,
            spoiler = spoiler,
        )
    }

    private companion object {
        const val MAX_SNIPPET_CHARS = 400
        const val MAX_SEARCH_OUTPUT_CHARS = 4_000
        const val MAX_ANSWER_CHARS = 600
        const val MAX_RESULTS_LIMIT = 15

        val allowedCategories =
            setOf("general", "news", "it", "science", "videos", "music", "files", "social media", "map")

        // an unknown time_range is a 400, unlike an unknown category, so this is a hard guard
        val allowedTimeRanges = setOf("day", "week", "month", "year")

        // searxng mixes stock-photo and icon engines (unsplash, pexels, artic, devicons, lucide) into every
        // image query, so `blackpink` returns an 1878 self-portrait. pinning the engines is the only filter
        // that works: `engines` with `categories=images` is ignored, the category re-adding its own.
        const val IMAGE_ENGINES = "duckduckgo images,bing images,google cse images,wikicommons.images,flickr"

        val log = KotlinLogging.logger {}
    }
}
