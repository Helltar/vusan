package com.helltar.vusan

import com.helltar.vusan.common.asFileSize
import com.helltar.vusan.common.workingImageCodecs
import com.helltar.vusan.config.AppConfig
import com.helltar.vusan.config.ImageProviderConfig
import com.helltar.vusan.config.WebSearchConfig
import com.helltar.vusan.config.llm.LlmRuntime
import com.helltar.vusan.config.llm.VisionRuntime
import com.helltar.vusan.config.llm.reasoningEffort
import com.helltar.vusan.config.llm.serviceTier
import com.helltar.vusan.tools.imagegen.SelfImage
import com.helltar.vusan.tools.sandbox.SandboxServer
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * What this deployment can do, written to the log as it starts: one line per capability, in the order an
 * operator reads it. An unconfigured capability is `off (VAR not set)` at info, in the same shape as the ones
 * that are on; warnings are for what is configured and still cannot work.
 */
internal class StartupSummary(
    private val config: AppConfig,
    private val llm: LlmRuntime,
    private val fallback: LlmRuntime?,
    private val vision: VisionRuntime?,
    private val ambientNames: List<String>?,
    private val toolNames: List<String>,
    // the subscription plan behind the pictures, when it serves nothing else
    private val imagePlan: String?,
    // the self-image source, resolved only where something uses it
    private val selfImage: SelfImage?,
    // what the Regolith server said it runs, or null when none is configured or it did not answer
    private val sandboxServer: SandboxServer?,
    private val groupLogOn: Boolean,
    private val contextWindowTokens: Long,
    private val fileMemoryBytes: Long,
) {

    fun log() {
        logAccess()
        logCharacter()
        logModels()
        logDrawing()
        logVoice()
        logSelfPortrait()
        logImageCodecs()
        logInputAndSearch()
        logSandbox()
        logGroups()

        log.info { "Database: [${config.databasePath}]" }
        log.info { "Tools enabled (${toolNames.size}): [${toolNames.joinToString(", ")}]" }
    }

    private fun logAccess() {
        log.info { "Owner: id=[${config.accessPolicy.owner}] allowed=[${config.accessPolicy.allowed.size}] banned=[${config.accessPolicy.banned.size}]" }

        log.info {
            val limits = "upload=[${config.telegramLimits.uploadMb} MB] download=[${config.telegramLimits.downloadMb} MB]"
            config.telegramBotApiUrl?.let { "Bot API: local server url=[$it] $limits" }
                ?: "Bot API: telegram's own (TELEGRAM_BOT_API_URL not set) $limits"
        }

        val fileMemory = "File memory: room=[${fileMemoryBytes.asFileSize()}] heap=[${Runtime.getRuntime().maxMemory().asFileSize()}]"

        if (fileMemoryBytes >= config.telegramLimits.uploadBytes) log.info { fileMemory }
        else log.warn { "$fileMemory — less than the largest file the chat takes, which will be refused; give the JVM a larger heap" }
    }

    private fun logCharacter() {
        when {
            config.personality != null -> log.info { "Personality: file=[${config.personalityFile}] chars=[${config.personality.length}]" }
            config.personalityFile != null -> log.warn { "Personality: built-in — PERSONALITY_FILE=[${config.personalityFile}] is blank" }
            else -> log.info { "Personality: built-in (PERSONALITY_FILE not set)" }
        }

        when {
            config.appearance != null -> log.info { "Appearance: file=[${config.appearanceFile}] chars=[${config.appearance.length}]" }
            config.appearanceFile != null -> log.warn { "Appearance: off — APPEARANCE_FILE=[${config.appearanceFile}] is blank" }
            else -> log.info { "Appearance: off (APPEARANCE_FILE not set)" }
        }
    }

    private fun logModels() {
        log.info {
            "LLM: provider=[${llm.providerLabel}] model=[${llm.model.id}]" +
                    llm.reasoningEffort?.let { " reasoningEffort=[$it]" }.orEmpty() +
                    llm.serviceTier?.let { " serviceTier=[$it]" }.orEmpty()
        }

        log.info {
            fallback?.let { "LLM fallback: provider=[${it.providerLabel}] model=[${it.model.id}]" }
                ?: "LLM fallback: off (LLM_FALLBACK_PROVIDER not set)"
        }

        log.info {
            "Model context window: tokens=$contextWindowTokens" +
                    " (fallback's, the smaller)".takeIf { contextWindowTokens != llm.model.contextWindowTokens }.orEmpty()
        }

        if (vision != null) {
            log.info { "Vision: provider=[${vision.providerLabel}] model=[${vision.model.id}]" }
        } else {
            log.warn { "Vision: off — model=[${llm.model.id}] cannot read images; set VISION_MODEL to run vision on a model of its own" }
        }

        log.info {
            when {
                !config.stickersEnabled -> "Stickers: off (STICKERS_ENABLED=false)"
                vision == null -> "Stickers: off — the catalog describes stickers through vision"
                else -> "Stickers: on"
            }
        }
    }

    private fun logDrawing() {
        log.info {
            config.image?.let { image ->
                val drawing =
                    when (image) {
                        // the plan rewrites whatever is asked to its own model and quality
                        is ImageProviderConfig.Codex -> " model=[the plan's own]"
                        is ImageProviderConfig.OpenAi -> " model=[${image.model}] quality=[${image.quality}]"
                    }

                "Images: provider=[${image.name}]" + imagePlan?.let { " plan=[$it]" }.orEmpty() + drawing +
                        " gifs=[${if (image.drawsGifs) "on" else "off"}]"
            } ?: "Images: off (IMAGE_PROVIDER not set)"
        }

        (config.image as? ImageProviderConfig.Codex)?.ignoredEnv?.takeIf { it.isNotEmpty() }?.let { ignored ->
            log.warn {
                "Images: ${ignored.joinToString(" and ")} ignored: IMAGE_PROVIDER=[codex] draws with the plan's own " +
                        "model and quality"
            }
        }

        log.info {
            config.xaiVideo?.let { video ->
                "Videos: provider=[xai] model=[${video.model}] resolution=[${video.resolution}] voice=[${video.voice ?: "the model's own"}]"
            } ?: "Videos: off (XAI_API_KEY not set)"
        }
    }

    private fun logVoice() {
        log.info {
            config.elevenLabsTts?.let { tts ->
                "Voice: provider=[elevenlabs] model=[${tts.model}] voice=[${tts.voiceId}] " +
                        "roundVideo=[${if (selfImage?.reference != null) "on" else "off — no reference photo"}]"
            } ?: "Voice: off (ELEVENLABS_API_KEY not set)"
        }
    }

    // the face a picture of the bot is held to: the operator's file, else the platform avatar
    private fun logSelfPortrait() {
        val reference = selfImage?.reference

        when {
            reference != null ->
                log.info {
                    val source = config.selfImageFile?.let { "file=[$it]" } ?: "avatar=[${reference.filename}]"

                    "Self-portrait: $source bytes=[${reference.bytes.size}]"
                }

            selfImage != null -> log.info { "Self-portrait: appearance only — no reference photo" }

            config.image != null || config.xaiVideo != null ->
                log.warn { "Self-portrait: off — no reference photo and no APPEARANCE_FILE; a picture or a video of the bot shows a different person every time" }

            else -> log.info { "Self-portrait: off — nothing draws or films it" }
        }
    }

    // a runtime can carry imageio without its native jpeg codec, and then every picture fails to be measured or
    // re-encoded without a word
    private fun logImageCodecs() {
        val codecs = workingImageCodecs()
        val codecLine = "Image codecs: " + codecs.entries.joinToString(" ") { (format, works) -> "$format=[${if (works) "on" else "off"}]" }

        if (codecs.values.all { it }) log.info { codecLine } else log.warn { "$codecLine — pictures in those formats are neither measured, compared nor re-encoded" }
    }

    private fun logInputAndSearch() {
        log.info { config.openAiStt?.let { "Voice input: model=[${it.model}]" } ?: "Voice input: off (OPENAI_STT_API_KEY not set)" }

        log.info {
            config.webSearch?.let { search ->
                "Web search: provider=[${search.name}]" + ((search as? WebSearchConfig.Codex)?.let { " model=[${it.model}]" }.orEmpty())
            } ?: "Web search: off (WEB_SEARCH_PROVIDER not set)"
        }

        log.info {
            when {
                config.klipyApiKey != null -> "GIFs: provider=[klipy]"
                config.giphyApiKey != null -> "GIFs: provider=[giphy]"
                else -> "GIFs: off (KLIPY_API_KEY and GIPHY_API_KEY not set)"
            }
        }
    }

    private fun logSandbox() {
        when {
            config.regolithUrl == null -> log.info { "Sandbox: off (REGOLITH_URL not set)" }

            sandboxServer == null ->
                log.warn { "Sandbox: url=[${config.regolithUrl}] — the Regolith server did not answer; the shell tools fail until it does" }

            // the sdk decodes by its own protocol, so a server speaking another one fails mid-turn instead
            !sandboxServer.compatible ->
                log.warn {
                    "Sandbox: url=[${config.regolithUrl}] server=[${sandboxServer.version}] — it speaks protocol " +
                            "${sandboxServer.protocol}, this build reads ${sandboxServer.expectedProtocol}; see docs/sandbox.md for the release to run"
                }

            else -> log.info {
                "Sandbox: url=[${config.regolithUrl}] server=[${sandboxServer.version}] publishing=[${if (sandboxServer.publishing) "on" else "off"}]"
            }
        }
    }

    private fun logGroups() {
        log.info { if (groupLogOn) "Group log: on, kept without a limit" else "Group log: off (GROUP_LOG_ENABLED=false)" }

        log.info {
            config.addressing?.let { "Ambient addressing: model=[${it.judge.model}] names=[${ambientNames.orEmpty().joinToString(", ")}]" }
                ?: "Ambient addressing: off (ADDRESSING_ENABLED not true)"
        }

        if (!groupLogOn) {
            log.warn { "Diary and initiative: off — both read the group log, and GROUP_LOG_ENABLED=false" }
        } else {
            log.info { "Diary: on — each group's closed day is written up by the chat model" }

            log.info {
                config.initiative?.let {
                    "Initiative: interval=[${it.intervalMinutes}m] maxMessagesPerDay=[${it.maxMessagesPerDay}] " +
                            "quietHours=[${it.quietHours.from}-${it.quietHours.until}]"
                } ?: "Initiative: off (INITIATIVE_ENABLED=false)"
            }
        }
    }

    private companion object {
        val log = KotlinLogging.logger {}
    }
}
