package com.helltar.vusan.infra

import io.ktor.client.*
import io.ktor.client.engine.*
import io.ktor.client.engine.cio.*
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.statement.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.json.Json
import java.io.IOException

object Http {

    private val json =
        Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }

    fun createClient(): HttpClient =
        HttpClient(CIO) {
            configure()
        }

    fun createClient(engine: HttpClientEngine): HttpClient =
        HttpClient(engine) {
            configure()
        }

    private fun HttpClientConfig<*>.configure() {
        expectSuccess = true

        // expectSuccess already turns every non-2xx into a ResponseException; remap it to one
        // host-plus-capped-body message that never echoes the URL, which may carry keys.
        HttpResponseValidator {
            handleResponseExceptionWithRequest { cause, request ->
                when (cause) {
                    is ResponseException ->
                        throw HttpStatusException(cause.response.status.value, request.url.host, cause.response.bodyAsTextSafe())

                    // ktor puts the whole URL, query and keys included, in these, and a tool's guard hands
                    // the message to the model
                    is HttpRequestTimeoutException, is ConnectTimeoutException, is SocketTimeoutException ->
                        throw HttpTimedOutException(request.url.host)
                }
            }
        }

        install(ContentNegotiation) { json(json) }

        install(HttpTimeout) {
            requestTimeoutMillis = 20_000
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 20_000
        }
    }
}

private const val ERROR_BODY_PREVIEW_LIMIT = 1_000

/**
 * A request to a configured service that timed out, named by host alone. It carries no cause: the client's own
 * exception spells the whole URL, and a logged stack trace prints every message on the chain.
 */
internal class HttpTimedOutException(host: String) : IOException("request to $host timed out")

/**
 * A non-2xx response from a configured service. The raw [body] is kept beside the capped message, so a caller
 * knowing the provider's error shape can read it structurally.
 */
internal class HttpStatusException(val status: Int, host: String, val body: String?) :
    IllegalStateException(buildMessage(status, host, body)) {

    companion object {
        private fun buildMessage(status: Int, host: String, body: String?): String {
            val base = "HTTP $status from $host"
            val preview = body?.trim().orEmpty()

            if (preview.isEmpty())
                return base

            val capped =
                if (preview.length > ERROR_BODY_PREVIEW_LIMIT)
                    preview.take(ERROR_BODY_PREVIEW_LIMIT) + "…"
                else
                    preview

            return "$base: $capped"
        }
    }
}

private suspend fun HttpResponse.bodyAsTextSafe(): String? =
    runCatching { bodyAsText() }.getOrNull()
