package com.helltar.vusan.config.llm

import com.helltar.vusan.llm.LlmModel
import com.helltar.vusan.llm.ReasoningEffort
import com.helltar.vusan.llm.RequestOptions
import com.helltar.vusan.llm.RetryingLlmClient
import com.helltar.vusan.llm.anthropic.ANTHROPIC_EFFORTS
import com.helltar.vusan.llm.anthropic.AnthropicClient
import com.helltar.vusan.llm.llmHttpClient
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.*
import io.ktor.client.request.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

private const val ANTHROPIC_MODELS_URL = "${AnthropicClient.DEFAULT_BASE_URL}/v1/models"
private const val ANTHROPIC_MODELS_PAGE = "https://platform.claude.com/docs/en/about-claude/models/overview"

private val log = KotlinLogging.logger("ModelPreflight")

// what every claude model since opus 4.7 lists, confirmed by the model list at startup
private const val ANTHROPIC_CONTEXT_WINDOW = 1_000_000L
internal const val ANTHROPIC_MAX_OUTPUT = 128_000

/**
 * Anthropic's Messages API on a model with adaptive thinking and efforts: every Claude from 4.6 on. Its
 * efforts come from the model list at startup.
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
            offersToolsMidConversation = claudeOffersToolsMidConversation(config.model),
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
 * the runtime's assumptions. A model without adaptive thinking, or a configured effort the list does not
 * offer, stops startup instead of failing every turn.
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
        "${config.envPrefix}_MODEL=[${config.model}] does not think adaptively or take an effort; Vusan needs a Claude model from 4.6 on"
    }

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

// the claude models from before mid-conversation tool offers: each answers a `tool_addition` with a 400
// naming the feature (via OpenRouter, 2026-10-24); every later model takes it
private val CLAUDE_WITHOUT_TOOL_OFFERS = setOf("claude-opus-4-6", "claude-sonnet-4-6", "claude-opus-4-7", "claude-sonnet-5")
private val CLAUDE_SNAPSHOT_DATE = Regex("""-\d{8}$""")

/**
 * Whether [model] takes tools offered mid-conversation, under Anthropic's id or a gateway's
 * (`anthropic/claude-opus-4.7:nitro`); a dated snapshot counts as its model.
 */
internal fun claudeOffersToolsMidConversation(model: String): Boolean {
    val id =
        model.trim().lowercase()
            .removePrefix("anthropic/")
            .substringBefore(':')
            .replace('.', '-')
            .replace(CLAUDE_SNAPSHOT_DATE, "")

    return id !in CLAUDE_WITHOUT_TOOL_OFFERS
}
