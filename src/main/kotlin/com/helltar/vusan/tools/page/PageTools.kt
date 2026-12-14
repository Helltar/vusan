package com.helltar.vusan.tools.page

import com.helltar.vusan.tools.Activity
import com.helltar.vusan.tools.ToolActivity
import com.helltar.vusan.tools.Arg
import com.helltar.vusan.tools.Tool
import com.helltar.vusan.tools.ToolSet
import com.helltar.vusan.common.xmlBlock
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.tools.images.FoundImage
import com.helltar.vusan.tools.images.ImageDownloadClient
import com.helltar.vusan.tools.images.MAX_IMAGE_RESULTS
import com.helltar.vusan.tools.images.MIN_PAGE_PHOTO_SIDE
import com.helltar.vusan.tools.images.deliverImageResults
import com.helltar.vusan.tools.images.pagePhotoCandidates
import com.helltar.vusan.tools.images.photosRefusedReply
import com.helltar.vusan.tools.requireToolText
import com.helltar.vusan.tools.suspendToolGuard

internal const val MAX_PAGE_TEXT_CHARS = 16_000
private const val MAX_URL_CHARS = 2_048

class PageTools(
    private val reader: PageReader,
    private val imageDownloader: ImageDownloadClient,
    private val outbox: BotOutbox,
) : ToolSet {

    @Tool(PageToolDescriptions.READ_PAGE, readOnly = true, copiedToSandbox = true)
    @Activity(ToolActivity.READING_PAGE)
    suspend fun readPage(
        @Arg(PageToolDescriptions.URL)
        url: String,
        @Arg(PageToolDescriptions.OFFSET)
        offset: Int = 0,
    ): String = suspendToolGuard {
        val target = url.requireToolText("URL", MAX_URL_CHARS)
        require(offset >= 0) { "offset must not be negative" }

        val page =
            when (val content = reader.read(target)) {
                is PageContent.Text -> content
                is PageContent.NotReadable ->
                    error("Cannot read $target: ${content.reason}. `downloadFile` sends it to the user as a file instead.")
            }

        check(page.text.isNotBlank()) {
            "The page at $target has no readable text — it may draw its content with scripts, or need a login."
        }

        val total = page.text.length

        require(offset < total) { "offset=$offset is past the end of the page, which has $total characters" }

        // the page is refetched for every part: cheap, and the tool keeps no state to lose between turns. the
        // cut is by character so offsets line up exactly.
        val end = minOf(offset + MAX_PAGE_TEXT_CHARS, total)
        val text = page.text.substring(offset, end)

        buildString {
            appendLine("Use this page as evidence for the answer.")

            append(
                xmlBlock(
                    "page",
                    buildString {
                        appendLine("url: $target")
                        page.title?.let { appendLine("title: $it") }
                        appendLine("characters: $offset to $end of $total")
                        appendLine()
                        append(text)
                    },
                ),
            )

            if (end < total) {
                appendLine()
                append("The page goes on. Continue reading with offset=$end.")
            }
        }
    }

    @Tool(PageToolDescriptions.PAGE_IMAGES)
    @Activity(ToolActivity.SEARCHING_IMAGES)
    suspend fun pageImages(
        @Arg(PageToolDescriptions.PAGE_IMAGES_URL)
        url: String,
        @Arg(PageToolDescriptions.PAGE_IMAGES_MAX_RESULTS)
        maxResults: Int = 5,
        @Arg(PageToolDescriptions.PAGE_IMAGES_SEND)
        send: Boolean = true,
        @Arg(PageToolDescriptions.PAGE_IMAGES_SPOILER)
        spoiler: Boolean = false,
    ): String = suspendToolGuard {
        val target = url.requireToolText("URL", MAX_URL_CHARS)

        if (send) outbox.photosRefusedReply()?.let { return@suspendToolGuard it }

        val page =
            when (val found = reader.images(target)) {
                is PageImages.Found -> found
                is PageImages.NotReadable -> error("Cannot read $target: ${found.reason}.")
            }

        val candidates = pagePhotoCandidates(page.urls)

        if (candidates.isEmpty()) {
            return@suspendToolGuard "No pictures found on $target. A page that loads them with scripts shows none here."
        }

        imageDownloader.deliverImageResults(
            query = page.title ?: target,
            candidates = candidates.map { FoundImage(url = it) },
            limit = maxResults.coerceIn(1, MAX_IMAGE_RESULTS),
            outbox = outbox,
            send = send,
            spoiler = spoiler,
            minShortSide = MIN_PAGE_PHOTO_SIDE,
            skipLookalikes = true,
        )
    }
}
