package com.helltar.vusan.tools.youtube

import com.helltar.vusan.common.loadingFile
import com.helltar.vusan.request.TelegramLimits
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.roundToInt

class YtDlpClient(
    private val runner: YtDlpRunner,
    // the most the chat takes in one message: nothing larger is downloaded, since it could never be sent
    uploadMb: Int = TelegramLimits.TELEGRAM.uploadMb,
) {

    private data class DownloadAttempt<out T>(val result: YtDlpResult<T>, val retryable: Boolean = false)

    val videoMaxFileSizeMb = uploadMb

    // yt-dlp sizes a track before the container is written, so leave headroom under the cap
    val audioMaxFileSizeMb = uploadMb - AUDIO_HEADROOM_MB

    init {
        require(audioMaxFileSizeMb > 0) { "uploadMb must leave room for a track" }
    }

    suspend fun downloadTrack(query: String): YtDlpResult<YtDlpTrack> =
        withContext(Dispatchers.IO) {
            require(query.isNotBlank()) { "Query must not be blank" }

            val workDir = Files.createTempDirectory("ytdlp-audio-")

            try {
                runAudioDownload(workDir, query, audioMaxFileSizeMb)
            } finally {
                workDir.toFile().deleteRecursively()
            }
        }

    suspend fun downloadVideo(query: String): YtDlpResult<YtDlpVideo> =
        withContext(Dispatchers.IO) {
            require(query.isNotBlank()) { "Query must not be blank" }

            val workDir = Files.createTempDirectory("ytdlp-video-")

            try {
                runVideoDownload(workDir, query, videoMaxFileSizeMb)
            } finally {
                workDir.toFile().deleteRecursively()
            }
        }

    private suspend fun runAudioDownload(workDir: Path, query: String, maxFileSizeMb: Int): YtDlpResult<YtDlpTrack> =
        downloadFromCandidates(
            kind = "audio",
            workDir = workDir,
            query = query,
            maxFileSizeMb = maxFileSizeMb,
            resolveCandidates = { runner.videoCandidates(query) },
            describeSuccess = { "title=[${it.title}] performer=[${it.performer}]" },
            downloadCandidate = { attemptDir, url -> downloadAudioCandidate(attemptDir, url, query, maxFileSizeMb) },
        )

    private suspend fun <T> downloadFromCandidates(
        kind: String,
        workDir: Path,
        query: String,
        maxFileSizeMb: Int,
        resolveCandidates: suspend () -> List<YtDlpSearchCandidate>,
        describeSuccess: (T) -> String,
        downloadCandidate: suspend (attemptDir: Path, url: String) -> DownloadAttempt<T>,
    ): YtDlpResult<T> {
        val diagnostics = runner.runtimeDiagnostics()

        log.info {
            "yt-dlp $kind download start query=[${query.take(120)}] " +
                    "maxFileSizeMb=$maxFileSizeMb $diagnostics ${runner.authDiagnostics()}"
        }

        val candidates = resolveCandidates()

        log.info { "yt-dlp $kind resolved ${candidates.size} candidate(s) for query=[${query.take(120)}]" }

        if (candidates.isEmpty()) {
            log.warn { "yt-dlp found no YouTube candidates for query=[${query.take(120)}]" }
            return YtDlpResult.NotFound
        }

        val retryableFailures = mutableListOf<YtDlpResult.Failure>()
        var lastTooLarge: YtDlpResult.TooLarge? = null

        candidates.forEachIndexed { index, candidate ->
            val label = "$kind candidate ${index + 1}/${candidates.size}"
            log.info { "yt-dlp trying $label url=[${candidate.url}] query=[${query.take(120)}]" }

            val attemptDir = Files.createDirectory(workDir.resolve("candidate-$index"))
            val attempt = downloadCandidate(attemptDir, candidate.url)

            when (val result = attempt.result) {
                is YtDlpResult.Success -> {
                    log.info { "yt-dlp $label succeeded ${describeSuccess(result.value)}" }
                    return result
                }

                is YtDlpResult.AuthRequired -> {
                    log.warn { "yt-dlp $label requires auth url=[${candidate.url}] ${runner.authDiagnostics()}" }
                    return result
                }

                is YtDlpResult.TooLarge -> {
                    log.warn {
                        "yt-dlp $label is too large url=[${candidate.url}] sizeBytes=${result.sizeBytes}, " +
                                "trying next candidate"
                    }
                    lastTooLarge = result
                }

                is YtDlpResult.NotFound -> {
                    log.info { "yt-dlp $label was not usable url=[${candidate.url}], trying next candidate" }
                }

                is YtDlpResult.Failure -> {
                    log.warn {
                        "yt-dlp $label failed retryable=${attempt.retryable} url=[${candidate.url}]: ${
                            result.reason.take(
                                300,
                            )
                        }"
                    }
                    if (!attempt.retryable) return result
                    retryableFailures += result
                }
            }
        }

        val allFormatUnavailable =
            retryableFailures.size == candidates.size &&
                    retryableFailures.all { it.reason.contains(FORMAT_UNAVAILABLE_MARKER, ignoreCase = true) }

        if (allFormatUnavailable) {
            return YtDlpResult.Failure(
                "yt-dlp found no available formats for any of ${candidates.size} " +
                        "YouTube candidates on this server. Check the server yt-dlp version and YouTube cookies.",
            )
        }

        return lastTooLarge ?: retryableFailures.lastOrNull() ?: YtDlpResult.NotFound
    }

    private suspend fun <T> runMediaDownload(
        command: List<String>,
        outputFile: Path,
        url: String,
        query: String,
        maxFileSizeMb: Int,
        buildPayload: (bytes: ByteArray, info: YtDlpInfo) -> T,
    ): DownloadAttempt<T> {
        val commandResult = runner.runCommand(command)

        if (commandResult.timedOut) {
            log.warn {
                "yt-dlp download timed out after ${runner.timeoutSeconds}s url=[$url] query=[${query.take(120)}]"
            }

            return DownloadAttempt(YtDlpResult.Failure("yt-dlp timed out after ${runner.timeoutSeconds}s"))
        }

        if (commandResult.exitCode != 0) {
            return classifyDownloadError(commandResult, url, query, maxFileSizeMb)
        }

        val info = runner.parseInfoJson(commandResult.stdout)
            ?: return DownloadAttempt(YtDlpResult.Failure("yt-dlp produced no metadata"))

        if (!Files.exists(outputFile)) {
            // with --max-filesize yt-dlp skips an oversized download and still exits 0
            if (commandResult.stdout.saysTooLarge()) {
                log.warn { "yt-dlp download rejected by max-filesize url=[$url] maxFileSizeMb=$maxFileSizeMb" }
                return DownloadAttempt(YtDlpResult.TooLarge(sizeBytes = maxFileSizeMb.toLong() * 1024 * 1024))
            }

            return DownloadAttempt(YtDlpResult.Failure("yt-dlp finished but no output file at $outputFile"))
        }

        // sized where it lies: a file over the limit is turned away without being read into the heap first
        val sizeBytes = withContext(Dispatchers.IO) { Files.size(outputFile) }

        if (sizeBytes > maxFileSizeMb.toLong() * 1024 * 1024) {
            log.warn {
                "yt-dlp download exceeds the upload limit url=[$url] bytes=$sizeBytes maxFileSizeMb=$maxFileSizeMb"
            }

            return DownloadAttempt(YtDlpResult.TooLarge(sizeBytes = sizeBytes))
        }

        val bytes = loadingFile(sizeBytes) { withContext(Dispatchers.IO) { Files.readAllBytes(outputFile) } }

        return DownloadAttempt(YtDlpResult.Success(buildPayload(bytes, info)))
    }

    private suspend fun downloadAudioCandidate(
        workDir: Path,
        url: String,
        query: String,
        maxFileSizeMb: Int,
    ): DownloadAttempt<YtDlpTrack> {
        val command =
            buildList {
                add(YT_DLP_BINARY)
                add("--ignore-config")
                addAll(listOf("-x", "--audio-format", "m4a"))
                // datacenter IPs get 403 on DASH googlevideo audio and the tv-downgraded HLS manifest has no
                // audio-only rendition, so take a low-res muxed HLS (toward 360p) and extract its audio.
                addAll(
                    listOf(
                        "--format",
                        "ba[protocol^=m3u8]/b[protocol^=m3u8][height<=480]/b[protocol^=m3u8]/bestaudio/best",
                    ),
                )
                addAll(listOf("--format-sort", "proto:m3u8,res:360,acodec:m4a"))
                addAll(listOf("--no-playlist", "--no-warnings"))
                addAll(listOf("--max-filesize", "${maxFileSizeMb}M"))
                addAll(PRINT_JSON_ARGS)
                addAll(runner.authArgs())
                addAll(runner.youtubeArgs())
                addAll(listOf("-o", workDir.resolve("audio.%(ext)s").toString()))
                add("--")
                add(url)
            }

        return runMediaDownload(command, workDir.resolve("audio.m4a"), url, query, maxFileSizeMb) { bytes, info ->
            YtDlpTrack(
                bytes = bytes,
                title = info.track ?: info.title ?: "Unknown",
                performer = info.artist ?: info.uploader ?: info.channel ?: "Unknown",
                durationSeconds = info.duration?.toInt(),
                sourceUrl = info.webpageUrl,
            )
        }
    }

    private suspend fun runVideoDownload(workDir: Path, query: String, maxFileSizeMb: Int): YtDlpResult<YtDlpVideo> =
        downloadFromCandidates(
            kind = "video",
            workDir = workDir,
            query = query,
            maxFileSizeMb = maxFileSizeMb,
            resolveCandidates = { runner.videoCandidates(query) },
            describeSuccess = { "title=[${it.title}] height=${it.height}" },
            downloadCandidate = { attemptDir, url -> downloadVideoCandidate(attemptDir, url, query, maxFileSizeMb) },
        )

    private suspend fun downloadVideoCandidate(
        workDir: Path,
        url: String,
        query: String,
        maxFileSizeMb: Int,
    ): DownloadAttempt<YtDlpVideo> {
        var lastTooLarge: YtDlpResult.TooLarge? = null

        VIDEO_HEIGHT_CAPS.forEach { cap ->
            val capDir = Files.createDirectory(workDir.resolve("h$cap"))
            val attempt = downloadVideoAtHeight(capDir, url, query, maxFileSizeMb, cap)
            val result = attempt.result

            if (result is YtDlpResult.TooLarge) {
                lastTooLarge = result

                log.info {
                    "yt-dlp video too large at height<=$cap url=[$url] sizeBytes=${result.sizeBytes}, " +
                            "stepping resolution down"
                }
            } else {
                // success, or a non-size error (auth, extract, format) a lower resolution would not fix.
                return attempt
            }
        }

        return DownloadAttempt(lastTooLarge ?: YtDlpResult.TooLarge(sizeBytes = maxFileSizeMb.toLong() * 1024 * 1024))
    }

    private suspend fun downloadVideoAtHeight(
        workDir: Path,
        url: String,
        query: String,
        maxFileSizeMb: Int,
        heightCap: Int,
    ): DownloadAttempt<YtDlpVideo> {
        val command =
            buildList {
                add(YT_DLP_BINARY)
                add("--ignore-config")
                // prefer HLS (proto:m3u8): from datacenter IPs the tv-downgraded player's DASH streams 403,
                // its HLS streams work.
                addAll(listOf("--format", "b[height<=$heightCap]/bv*[height<=$heightCap]+ba/b"))
                addAll(listOf("--format-sort", "proto:m3u8,res:$heightCap,vcodec:h264"))
                addAll(listOf("--merge-output-format", "mp4", "--remux-video", "mp4"))
                addAll(listOf("--write-thumbnail", "--convert-thumbnails", "jpg"))
                addAll(listOf("--no-playlist", "--no-warnings"))
                addAll(listOf("--max-filesize", "${maxFileSizeMb}M"))
                addAll(PRINT_JSON_ARGS)
                addAll(runner.authArgs())
                addAll(runner.youtubeArgs())
                addAll(listOf("-o", workDir.resolve("video.%(ext)s").toString()))
                add("--")
                add(url)
            }

        return runMediaDownload(command, workDir.resolve("video.mp4"), url, query, maxFileSizeMb) { bytes, info ->
            YtDlpVideo(
                bytes = bytes,
                title = info.title ?: "Unknown",
                uploader = info.uploader ?: info.channel,
                durationSeconds = info.duration?.toInt(),
                width = info.width,
                height = info.height,
                thumbnailBytes = loadThumbnail(workDir.resolve("video.jpg"), url),
                sourceUrl = info.webpageUrl,
            )
        }
    }

    // telegram shows a black placeholder for a bot upload without a preview, so a missing thumbnail is not
    // fatal
    private fun loadThumbnail(path: Path, url: String): ByteArray? =
        runCatching { Files.readAllBytes(path).asTelegramVideoThumbnail() }
            .getOrNull()
            .also { if (it == null) log.info { "yt-dlp video thumbnail unavailable at $path url=[$url]" } }

    private suspend fun classifyDownloadError(
        commandResult: YtDlpCommandResult,
        url: String,
        query: String,
        maxFileSizeMb: Int,
    ): DownloadAttempt<Nothing> {
        val output = commandResult.stdout

        return when {
            output.saysTooLarge() -> {
                log.warn { "yt-dlp download rejected by max-filesize url=[$url] maxFileSizeMb=$maxFileSizeMb" }
                DownloadAttempt(YtDlpResult.TooLarge(sizeBytes = maxFileSizeMb.toLong() * 1024 * 1024))
            }

            output.containsAny("Sign in to confirm you", "confirm your age", "cookies-from-browser") -> {
                log.warn {
                    "yt-dlp download requires auth url=[$url] query=[${query.take(120)}] " +
                            "${runner.authDiagnostics()}: ${output.take(500)}"
                }

                DownloadAttempt(YtDlpResult.AuthRequired)
            }

            output.containsAny("No video results", "Unable to extract") -> {
                log.warn {
                    "yt-dlp download could not extract candidate url=[$url] " +
                            "query=[${query.take(120)}]: ${output.take(500)}"
                }

                DownloadAttempt(YtDlpResult.NotFound, retryable = true)
            }

            else -> {
                val retryable = output.contains(FORMAT_UNAVAILABLE_MARKER, ignoreCase = true)

                log.warn {
                    "yt-dlp download exit ${commandResult.exitCode} retryable=$retryable " +
                            "query=[${query.take(120)}] url=[$url]: ${output.take(500)}"
                }

                if (retryable) logUnavailableFormatsDiagnostics(url, query)

                DownloadAttempt(
                    YtDlpResult.Failure("yt-dlp exit ${commandResult.exitCode}: ${output.take(200)}"),
                    retryable = retryable,
                )
            }
        }
    }

    private suspend fun logUnavailableFormatsDiagnostics(url: String, query: String) {
        val command =
            buildList {
                add(YT_DLP_BINARY)
                add("--ignore-config")
                add("--no-warnings")
                add("--list-formats")
                addAll(runner.authArgs())
                addAll(runner.youtubeArgs())
                add("--")
                add(url)
            }

        log.info { "yt-dlp list-formats start url=[$url] query=[${query.take(120)}] ${runner.authDiagnostics()}" }

        val result = runner.runCommand(command)
        val output = result.stdout.trim()

        when {
            result.timedOut -> log.warn { "yt-dlp list-formats timed out url=[$url] query=[${query.take(120)}]" }

            result.exitCode != 0 -> log.warn {
                "yt-dlp list-formats exit ${result.exitCode} url=[$url] " +
                        "query=[${query.take(120)}]: ${output.take(2000)}"
            }

            else -> log.warn {
                "yt-dlp list-formats output url=[$url] query=[${query.take(120)}]: ${output.take(3000)}"
            }
        }
    }

    companion object {
        private const val FORMAT_UNAVAILABLE_MARKER = "Requested format is not available"
        private const val AUDIO_HEADROOM_MB = 5
        private val VIDEO_HEIGHT_CAPS = listOf(720, 480, 360)

        // --print-json implies --quiet, which hides the max-filesize rejection runMediaDownload reads for
        // TooLarge; without --no-quiet the height ladder never steps down.
        private val PRINT_JSON_ARGS = listOf("--print-json", "--no-quiet")
        private val log = KotlinLogging.logger {}
    }
}

private const val THUMBNAIL_MAX_SIDE = 320
private const val THUMBNAIL_MAX_BYTES = 200 * 1024

/**
 * Converts image bytes into a telegram-compliant video thumbnail: JPEG, at most [THUMBNAIL_MAX_SIDE] px per
 * side, under [THUMBNAIL_MAX_BYTES]. Null for undecodable input.
 */
internal fun ByteArray.asTelegramVideoThumbnail(): ByteArray? {
    val source = runCatching { ImageIO.read(inputStream()) }.getOrNull() ?: return null
    val scale = (THUMBNAIL_MAX_SIDE.toDouble() / maxOf(source.width, source.height)).coerceAtMost(1.0)
    val width = (source.width * scale).roundToInt().coerceAtLeast(1)
    val height = (source.height * scale).roundToInt().coerceAtLeast(1)

    // redraw onto an alpha-free canvas so the jpeg writer accepts any color model
    val canvas = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)

    canvas.createGraphics().apply {
        setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        drawImage(source, 0, 0, width, height, null)
        dispose()
    }

    val output = ByteArrayOutputStream()

    if (!ImageIO.write(canvas, "jpg", output)) return null

    return output.toByteArray().takeIf { it.size <= THUMBNAIL_MAX_BYTES }
}

// with --max-filesize yt-dlp skips an oversized download, says so, and still exits 0
private fun String.saysTooLarge(): Boolean = containsAny("File is larger than max-filesize")
