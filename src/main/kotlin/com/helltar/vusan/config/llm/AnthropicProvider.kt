package com.helltar.vusan.config.llm

import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.llm.LlmModel
import com.helltar.vusan.llm.ReasoningEffort
import com.helltar.vusan.llm.RequestOptions
import com.helltar.vusan.llm.RetryingLlmClient
import com.helltar.vusan.llm.anthropic.ANTHROPIC_EFFORTS
import com.helltar.vusan.llm.anthropic.AnthropicClient
import com.helltar.vusan.llm.llmHttpClient
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

private const val ANTHROPIC_MODELS_URL = "${AnthropicClient.DEFAULT_BASE_URL}/v1/models"
private const val ANTHROPIC_COUNT_TOKENS_URL = "${AnthropicClient.DEFAULT_BASE_URL}/v1/messages/count_tokens"
private const val ANTHROPIC_MODELS_PAGE = "https://platform.claude.com/docs/en/about-claude/models/overview"

private val log = KotlinLogging.logger("ModelPreflight")

private const val PROBE_ERROR_CHARS = 300

// what every current claude model lists, confirmed by the model list at startup
private const val ANTHROPIC_CONTEXT_WINDOW = 1_000_000L
internal const val ANTHROPIC_MAX_OUTPUT = 128_000

/**
 * Anthropic's Messages API on a current Claude model: adaptive thinking, efforts and tools offered
 * mid-conversation, which the preflight checks. Its efforts come from the model list at startup.
 */
internal fun anthropicRuntime(config: LlmProviderConfig.Anthropic, http: HttpClient?): LlmRuntime {
    val effort = config.reasoningEffort

    require(effort == null || effort in ANTHROPIC_EFFORTS) {
        "${config.envPrefix}_REASONING_EFFORT=[${effort?.requestValue}] is not an effort Anthropic takes. Supported values: " +
                ANTHROPIC_EFFORTS.joinToString { it.requestValue }
    }

    val model =
        LlmModel(
            id = config.model.trim(),
            contextWindowTokens = config.contextWindowTokens ?: ANTHROPIC_CONTEXT_WINDOW,
            maxOutputTokens = config.maxOutputTokens ?: ANTHROPIC_MAX_OUTPUT,
            seesImages = config.seesImages ?: true,
            efforts = config.efforts,
            offersToolsMidConversation = true,
        )

    return LlmRuntime(
        providerLabel = "Anthropic",
        client = RetryingLlmClient(AnthropicClient(http ?: llmHttpClient(config.requestTimeout), config.apiKey)),
        model = model,
        chatOptions = RequestOptions(reasoningEffort = effort),
    )
}

/**
 * Anthropic's model list states the window, output ceiling, adaptive thinking, efforts and vision, replacing
 * the runtime's assumptions. A model without adaptive thinking, one that takes no tool offered
 * mid-conversation, or a configured effort the list does not offer, stops startup instead of failing turns.
 */
internal suspend fun anthropicPreflight(http: HttpClient, config: LlmProviderConfig.Anthropic): LlmProviderConfig.Anthropic {
    val facts =
        verifyModel(http, "Anthropic", config, ANTHROPIC_MODELS_PAGE, ANTHROPIC_MODELS_URL) {
            header("x-api-key", config.apiKey)
            header("anthropic-version", AnthropicClient.API_VERSION)
        } ?: return config

    claudeRetirementNotice(facts)?.let { notice -> log.warn { "Anthropic: model=[${config.model}] $notice; pick its successor at $ANTHROPIC_MODELS_PAGE" } }

    val capabilities = facts["capabilities"] as? JsonObject
    val thinking = ((capabilities?.get("thinking") as? JsonObject)?.get("types") as? JsonObject)
    val effort = capabilities?.get("effort") as? JsonObject

    val adaptive = (thinking?.get("adaptive") as? JsonObject)?.supported
    val efforts = effort?.let { listed -> ReasoningEffort.entries.filter { (listed[it.requestValue] as? JsonObject)?.supported == true }.toSet() }

    check(adaptive != false && effort?.supported != false) {
        "${config.envPrefix}_MODEL=[${config.model}] does not think adaptively or take an effort; Vusan needs a current Claude model"
    }

    checkToolOffers(http, config)

    config.reasoningEffort?.let { configured ->
        val offered = (effort?.get(configured.requestValue) as? JsonObject)?.supported

        check(offered != false) {
            "${config.envPrefix}_REASONING_EFFORT=[${configured.requestValue}] is not an effort ${config.model} takes. " +
                    "Supported values: ${efforts.orEmpty().joinToString { it.requestValue }.ifEmpty { "none" }}"
        }
    }

    return config.copy(
        contextWindowTokens = config.contextWindowTokens ?: (facts["max_input_tokens"] as? JsonPrimitive)?.longOrNull,
        maxOutputTokens = (facts["max_tokens"] as? JsonPrimitive)?.intOrNull,
        seesImages = (capabilities?.get("image_input") as? JsonObject)?.supported,
        efforts = efforts,
    )
}

/**
 * What the model list says about the model's end, or `null` while it is active with no retirement set: a
 * deprecated model still answers, so this warns at startup instead of failing.
 */
internal fun claudeRetirementNotice(facts: JsonObject): String? {
    val lifecycle = (facts["lifecycle"] as? JsonPrimitive)?.contentOrNull
    val retiresAt = (facts["retires_at"] as? JsonPrimitive)?.contentOrNull

    return when {
        lifecycle != null && lifecycle != "active" -> "is $lifecycle" + (retiresAt?.let { ", retiring at $it" } ?: "")
        retiresAt != null -> "retires at $retiresAt"
        else -> null
    }
}

private val JsonObject.supported: Boolean?
    get() = (this["supported"] as? JsonPrimitive)?.booleanOrNull

/**
 * The model list names no mid-conversation tool change, so the model is asked to count a request that offers
 * one, which costs nothing: a model that cannot take it answers 400 (Opus 4.7 and Sonnet 5, measured
 * 2026-12-17), and every turn that loads a tool group would fail the same way.
 */
private suspend fun checkToolOffers(http: HttpClient, config: LlmProviderConfig.Anthropic) {
    val response =
        runCatching {
            http.post(ANTHROPIC_COUNT_TOKENS_URL) {
                header("x-api-key", config.apiKey)
                header("anthropic-version", AnthropicClient.API_VERSION)
                header("anthropic-beta", AnthropicClient.MID_CONVERSATION_TOOLS_BETA)
                contentType(ContentType.Application.Json)
                setBody(toolOfferProbe(config.model.trim()).toString())
                expectSuccess = false
            }
        }.getOrElse { e ->
            e.rethrowIfCancellation()
            log.warn { "Anthropic: could not check tool offers for model=[${config.model}] (${e.message}); assuming it takes them" }
            return
        }

    check(response.status != HttpStatusCode.BadRequest) {
        "${config.envPrefix}_MODEL=[${config.model}] takes no tool offered mid-conversation (${response.bodyAsText().take(PROBE_ERROR_CHARS)}); " +
                "Vusan needs a current Claude model, see $ANTHROPIC_MODELS_PAGE"
    }

    if (!response.status.isSuccess()) {
        log.warn { "Anthropic: the tool offer check answered HTTP ${response.status.value} for model=[${config.model}]; assuming it takes them" }
    }
}

private fun toolOfferProbe(model: String): JsonObject =
    buildJsonObject {
        put("model", model)
        putJsonArray("tools") {
            listOf("ping" to false, "pong" to true).forEach { (name, deferred) ->
                add(
                    buildJsonObject {
                        put("name", name)
                        put("description", "Unused.")
                        putJsonObject("input_schema") { put("type", "object") }
                        if (deferred) put("defer_loading", true)
                    },
                )
            }
        }
        putJsonArray("messages") {
            add(buildJsonObject { put("role", "user"); put("content", "hi") })
            add(
                buildJsonObject {
                    put("role", "system")
                    putJsonArray("content") {
                        add(
                            buildJsonObject {
                                put("type", "tool_addition")
                                putJsonObject("tool") { put("type", "tool_reference"); put("name", "pong") }
                            },
                        )
                    }
                },
            )
        }
    }
