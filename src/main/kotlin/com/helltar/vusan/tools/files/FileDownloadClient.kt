package com.helltar.vusan.tools.files

import com.helltar.vusan.common.FileMemory
import com.helltar.vusan.common.loadingFile
import com.helltar.vusan.request.TelegramLimits
import com.helltar.vusan.common.extensionOfMime
import com.helltar.vusan.common.sanitizeFilename
import com.helltar.vusan.infra.isPublicDestination
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val MAX_REDIRECTS = 5
private const val READ_CHUNK_BYTES = 64 * 1024
private const val INITIAL_BUFFER_BYTES = 64 * 1024
private const val DEFAULT_DOWNLOAD_NAME = "download"
private const val MAX_EXTENSION_CHARS = 5

private val DOWNLOAD_TIMEOUT = 3.minutes
private val SOCKET_TIMEOUT = 30.seconds
private val ALLOWED_PROTOCOLS = setOf("http", "https")

// many CDNs, wikis and file hosts answer ktor's default user agent with 403
private const val USER_AGENT =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

sealed class FileDownloadResult {

    /** [contentType] is the bare media type; [charset] the one declared beside it, if any. */
    class Success(
        val bytes: ByteArray,
        val filename: String,
        val url: Url,
        val contentType: String?,
        val charset: String? = null,
    ) : FileDownloadResult()

    /** [sizeBytes] is the declared `Content-Length`, or `null` when the cap tripped mid-stream. */
    class TooLarge(val sizeBytes: Long?) : FileDownloadResult()
}

/** Uses the public-only connection engine supplied at startup, never the internal-service client. */
class FileDownloadClient(
    http: HttpClient,
    /** The most the chat takes in one upload: a larger download could never be delivered, so it is not finished. */
    val maxBytes: Long = TelegramLimits.TELEGRAM.uploadBytes,
) {

    // redirects are followed by hand so every hop is checked against the local-address guard; a public URL
    // 302ing to 127.0.0.1 or 169.254.169.254 would otherwise walk past it. statuses are checked here too, so
    // expectSuccess is off.
    private val http =
        http.config {
            followRedirects = false
            expectSuccess = false
        }

    suspend fun download(
        url: String,
        requestedFilename: String = "",
        maxBytes: Long = this.maxBytes,
    ): FileDownloadResult {
        require(maxBytes in 1..this.maxBytes) { "Invalid download size limit" }
        var target = parseDownloadUrl(url)

        repeat(MAX_REDIRECTS + 1) {
            requirePublicLiteral(target)

            when (val hop = fetch(target, requestedFilename, maxBytes)) {
                is Hop.Done -> return hop.result
                is Hop.Redirect -> target = parseDownloadUrl(URLBuilder(target).takeFrom(hop.location).buildString())
            }
        }

        error("Gave up after $MAX_REDIRECTS redirects")
    }

    private sealed interface Hop {
        class Done(val result: FileDownloadResult) : Hop
        class Redirect(val location: String) : Hop
    }

    private suspend fun fetch(target: Url, requestedFilename: String, maxBytes: Long): Hop =
        http.prepareGet {
            url(target)
            header(HttpHeaders.UserAgent, USER_AGENT)
            header(HttpHeaders.Accept, "*/*")

            timeout {
                requestTimeoutMillis = DOWNLOAD_TIMEOUT.inWholeMilliseconds
                socketTimeoutMillis = SOCKET_TIMEOUT.inWholeMilliseconds
            }
        }.execute { response ->
            when {
                response.status.isRedirect -> {
                    val location = response.headers[HttpHeaders.Location]

                    require(!location.isNullOrBlank()) {
                        "HTTP ${response.status.value} from ${target.host} without a Location header"
                    }

                    log.info { "download redirect ${response.status.value} host=[${target.host}]" }

                    Hop.Redirect(location)
                }

                !response.status.isSuccess() -> error("HTTP ${response.status.value} from ${target.host}")

                else -> Hop.Done(readCapped(response, target, requestedFilename, maxBytes))
            }
        }

    private suspend fun readCapped(
        response: HttpResponse,
        target: Url,
        requestedFilename: String,
        maxBytes: Long,
    ): FileDownloadResult {
        val declared = response.contentLength()

        if (declared != null && declared > maxBytes) {
            log.info { "download rejected by content-length host=[${target.host}] bytes=$declared max=$maxBytes" }
            return FileDownloadResult.TooLarge(declared)
        }

        val channel = response.bodyAsChannel()
        val buffer = ByteArrayOutputStream(declared?.toInt() ?: INITIAL_BUFFER_BYTES)

        // most answers that state no length are small pages, so room is taken only once one proves large
        var ended = declared == null && channel.readInto(buffer, FileMemory.UNCOUNTED_BYTES.coerceAtMost(maxBytes))

        val bytes =
            if (ended) {
                buffer.toByteArray()
            } else {
                loadingFile(declared ?: maxBytes) {
                    ended = channel.readInto(buffer, maxBytes)
                    if (ended) buffer.toByteArray() else ByteArray(0)
                }
            }

        // a missing or lying Content-Length shows up only here, so the cap applies to the stream too
        if (!ended) {
            channel.cancel()
            log.info { "download exceeded cap mid-stream host=[${target.host}] max=$maxBytes" }
            return FileDownloadResult.TooLarge(null)
        }

        require(bytes.isNotEmpty()) { "Downloaded file from ${target.host} is empty" }

        val filename = resolveFilename(requestedFilename, target, response)

        log.info { "download ok host=[${target.host}] filename=[$filename] bytes=${bytes.size}" }

        val contentType = response.contentType()

        return FileDownloadResult.Success(
            bytes,
            filename,
            target,
            contentType?.withoutParameters()?.toString(),
            contentType?.charset()?.name(),
        )
    }

    // reads on into [buffer] and answers whether the stream ended within [limit]
    private suspend fun ByteReadChannel.readInto(buffer: ByteArrayOutputStream, limit: Long): Boolean {
        val chunk = ByteArray(READ_CHUNK_BYTES)

        while (buffer.size() <= limit) {
            val read = readAvailable(chunk)
            if (read < 0) return true

            buffer.write(chunk, 0, read)
        }

        return false
    }

    private fun resolveFilename(requested: String, target: Url, response: HttpResponse): String {
        val candidates =
            sequenceOf(
                requested.sanitizeFilename(),
                response.contentDispositionFilename(),
                target.segments.lastOrNull().orEmpty().sanitizeFilename(),
                target.host.replace('.', '-').sanitizeFilename(),
            )

        val name = candidates.firstOrNull { it.isNotBlank() } ?: DEFAULT_DOWNLOAD_NAME

        return name.withExtensionFor(response.contentType())
    }

    private fun requirePublicLiteral(target: Url) {
        val host = target.host
        // names are resolved and checked at connection time by PublicDns, with no check/use race.
        if (!host.contains(':') && !host.all { it.isDigit() || it == '.' }) return
        require(InetAddress.getByName(host).isPublicDestination) {
            "Refusing to download from a private or local address: [${target.host}]"
        }
    }

    private companion object {
        val log = KotlinLogging.logger {}
    }
}

private fun parseDownloadUrl(url: String): Url {
    val trimmed = url.trim()

    require(trimmed.isNotEmpty()) { "Download URL must not be empty" }

    // models often drop the scheme ("example.com/report.pdf"); assume https rather than fail
    val text = if (trimmed.contains("://")) trimmed else "https://$trimmed"
    val parsed = runCatching { Url(text) }.getOrNull()

    requireNotNull(parsed) { "Not a valid URL: [$trimmed]" }

    require(parsed.protocol.name in ALLOWED_PROTOCOLS) {
        "Only http and https URLs can be downloaded, got [${parsed.protocol.name}]"
    }

    require(parsed.host.isNotBlank()) { "URL has no host: [$trimmed]" }
    require(parsed.user.isNullOrEmpty() && parsed.password.isNullOrEmpty()) { "Download URLs must not contain credentials" }

    return parsed
}

private val HttpStatusCode.isRedirect: Boolean
    get() = value in 300..399

private fun HttpResponse.contentDispositionFilename(): String =
    headers[HttpHeaders.ContentDisposition]
        ?.let { runCatching { ContentDisposition.parse(it) }.getOrNull() }
        ?.parameter(ContentDisposition.Parameters.FileName)
        ?.sanitizeFilename()
        .orEmpty()

private fun String.withExtensionFor(contentType: ContentType?): String {
    if (hasFileExtension || contentType == null) return this

    val mime = "${contentType.contentType}/${contentType.contentSubtype}".lowercase()
    // an unnamed type falls back to its subtype when that looks like an extension: pdf, zip, json, but not
    // octet-stream
    val extension = extensionOfMime(mime) ?: contentType.contentSubtype.lowercase().takeIf { it.looksLikeExtension }

    return if (extension == null) this else "$this.$extension"
}

private val String.looksLikeExtension: Boolean
    get() = isNotEmpty() && length <= MAX_EXTENSION_CHARS && all(Char::isLetterOrDigit)

internal val String.hasFileExtension: Boolean
    get() = substringAfterLast('.', "").looksLikeExtension
