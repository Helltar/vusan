package com.helltar.vusan.tools

import com.helltar.vusan.agent.TurnNarrator
import com.helltar.vusan.agent.TurnShelf
import com.helltar.vusan.agent.TurnToolBudget
import com.helltar.vusan.agent.conversation.ConversationRepository
import com.helltar.vusan.agent.grouplog.RememberedDays
import com.helltar.vusan.agent.grouplog.GroupLogReader
import com.helltar.vusan.agent.grouplog.GroupLogRepository
import com.helltar.vusan.agent.memory.MemoryRepository
import com.helltar.vusan.agent.presence.DiaryRepository
import com.helltar.vusan.agent.presence.LeaveAloneRepository
import com.helltar.vusan.agent.presence.OwnJournal
import com.helltar.vusan.config.AppConfig
import com.helltar.vusan.config.ImageProviderConfig
import com.helltar.vusan.config.WebSearchConfig
import com.helltar.vusan.config.llm.VisionRuntime
import com.helltar.vusan.llm.codex.CodexAuthStore
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.request.ChatContext
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.request.SenderContext
import com.helltar.vusan.request.personKeyOrNull
import com.helltar.vusan.stt.OpenAiWhisperClient
import com.helltar.vusan.tasks.TasksRepository
import com.helltar.vusan.tools.choice.InlineChoiceTools
import com.helltar.vusan.tools.codexsearch.CodexSearchClient
import com.helltar.vusan.tools.codexsearch.CodexSearchTools
import com.helltar.vusan.tools.context.ContextTools
import com.helltar.vusan.tools.diary.DiaryTools
import com.helltar.vusan.tools.exa.ExaClient
import com.helltar.vusan.tools.exa.ExaTools
import com.helltar.vusan.tools.files.FileDownloadClient
import com.helltar.vusan.tools.files.FileTools
import com.helltar.vusan.tools.giphy.GiphyClient
import com.helltar.vusan.tools.giphy.GiphyTools
import com.helltar.vusan.tools.grouplog.GroupLogTools
import com.helltar.vusan.tools.imagegen.AnimationTools
import com.helltar.vusan.tools.imagegen.ImageAuth
import com.helltar.vusan.tools.imagegen.ImageClient
import com.helltar.vusan.tools.imagegen.ImageGenTools
import com.helltar.vusan.tools.imagegen.OpenAiImageClient
import com.helltar.vusan.tools.imagegen.SelfImage
import com.helltar.vusan.tools.images.ImageDownloadClient
import com.helltar.vusan.tools.klipy.KlipyClient
import com.helltar.vusan.tools.klipy.KlipyTools
import com.helltar.vusan.tools.leavealone.LeaveAloneTools
import com.helltar.vusan.tools.memory.MemoryTools
import com.helltar.vusan.tools.message.MessageTools
import com.helltar.vusan.tools.page.PageReader
import com.helltar.vusan.tools.page.PageTools
import com.helltar.vusan.tools.poll.PollTools
import com.helltar.vusan.tools.quiz.QuizTools
import com.helltar.vusan.tools.reaction.ReactionTools
import com.helltar.vusan.tools.sandbox.SandboxClient
import com.helltar.vusan.tools.sandbox.SandboxManagementTools
import com.helltar.vusan.tools.sandbox.SandboxServer
import com.helltar.vusan.tools.sandbox.SandboxTools
import com.helltar.vusan.tools.searxng.SearxngClient
import com.helltar.vusan.tools.searxng.SearxngTools
import com.helltar.vusan.tools.sites.SiteTools
import com.helltar.vusan.tools.speech.SpeechTools
import com.helltar.vusan.tools.tasks.FollowUpTools
import com.helltar.vusan.tools.tasks.TaskTools
import com.helltar.vusan.tools.tavily.TavilyClient
import com.helltar.vusan.tools.tavily.TavilyTools
import com.helltar.vusan.tools.tgchannel.TelegramChannelClient
import com.helltar.vusan.tools.tgchannel.TelegramChannelImageDescriber
import com.helltar.vusan.tools.tgchannel.TelegramChannelReader
import com.helltar.vusan.tools.tgchannel.TelegramChannelTools
import com.helltar.vusan.tools.videogen.VideoGenTools
import com.helltar.vusan.tools.videogen.XaiVideoClient
import com.helltar.vusan.tools.vision.FfmpegVideoSampler
import com.helltar.vusan.tools.vision.ImageVisionClient
import com.helltar.vusan.tools.vision.VideoVisionClient
import com.helltar.vusan.tools.vision.VisionTools
import com.helltar.vusan.tools.vision.WhisperVideoAudioTranscriber
import com.helltar.vusan.tools.voice.ElevenLabsTtsClient
import com.helltar.vusan.tools.voice.VideoNoteTools
import com.helltar.vusan.tools.voice.VoiceTools
import com.helltar.vusan.tools.youtube.*
import com.helltar.vusan.tools.journal.JournalReadTools
import com.helltar.vusan.tools.journal.JournalTools
import io.ktor.client.*

class ToolCatalogFactory(
    http: HttpClient,
    publicHttp: HttpClient,
    // the tools that need the Bot API client, built per turn
    private val platformTools: PlatformToolSets,
    private val config: AppConfig,
    private val conversation: ConversationRepository,
    private val memory: MemoryRepository,
    private val tasks: TasksRepository,
    private val leaveAlone: LeaveAloneRepository,
    vision: VisionRuntime?,
    private val groupLog: GroupLogRepository?,
    // only where the deployment keeps a diary
    private val diary: DiaryRepository?,
    toolResultMaxChars: Int,
    // the ChatGPT sign-in wherever a model role or the pictures run on the plan: web search and image
    // generation ride it instead of a second paid key.
    codexAuth: CodexAuthStore? = null,
    private val selfImage: SelfImage? = null,
    // only where the bot takes turns of its own
    private val ownJournal: OwnJournal? = null,
) {

    // what each conversation already loaded, offered from the start of its next turn: no reload needed, and
    // an endpoint listing tools up front keeps the same cached tool array.
    private val loadedGroups = LoadedToolGroups()

    val availableToolNames: List<String> by lazy {
        buildCatalog(TOOL_NAME_PROBE_CONTEXT, BotOutbox(), TurnToolBudget(0), TurnShelf()).tools.map { it.name }.sorted()
    }

    // one chat log or diary read must leave room in the tool budget for the answer and other tools alongside.
    private val chatReadBudgetChars = (toolResultMaxChars / 2).coerceIn(4_000, 24_000)

    // a window too wide to quote gives its closed days as their diary entries
    private val groupLogReader =
        groupLog?.let { log ->
            val remembered =
                diary?.let { repository ->
                    RememberedDays { chat, from, to -> repository.between(chat, from, to).associate { it.day to it.content } }
                }

            GroupLogReader(log, remembered, chatReadBudgetChars)
        }

    private val fileDownloadClient = FileDownloadClient(publicHttp, config.platformLimits.uploadBytes)
    private val pageReader = PageReader(fileDownloadClient)
    private val imageDownloadClient = ImageDownloadClient(fileDownloadClient)
    private val elevenLabsTts = config.elevenLabsTts
    private val image = config.image
    private val xaiVideo = config.xaiVideo
    private val imageVisionClient = vision?.let { ImageVisionClient(it.client, it.model, it.options) }
    private val telegramChannelClient = TelegramChannelClient(fileDownloadClient)
    private val ytDlpRunner = YtDlpRunner(config.ytDlpCookiesFile)
    private val ytDlpClient = YtDlpClient(ytDlpRunner, config.platformLimits.uploadMb)
    private val youTubeTranscript = YouTubeTranscriptTools(YouTubeTranscriptClient(ytDlpRunner))

    private val telegramChannel =
        TelegramChannelTools(
            TelegramChannelReader(
                telegramChannelClient,
                imageVisionClient?.let { TelegramChannelImageDescriber(it) },
            ),
        )

    // one search provider or none, so at most one of these four is built and only its tools are offered
    private val tavilyClient =
        (config.webSearch as? WebSearchConfig.Tavily)?.let {
            TavilyClient(http, it.apiKey)
        }

    private val searxngClient =
        (config.webSearch as? WebSearchConfig.Searxng)?.let {
            SearxngClient(http, it.url)
        }

    private val exaClient =
        (config.webSearch as? WebSearchConfig.Exa)?.let {
            ExaClient(http, it.apiKey)
        }

    private val codexSearchClient =
        (config.webSearch as? WebSearchConfig.Codex)?.let {
            CodexSearchClient(http, requireNotNull(codexAuth) { "a codex web search needs the plan's sign-in" }, it.model)
        }

    private val giphyClient =
        config.giphyApiKey?.let {
            GiphyClient(http, it)
        }

    private val klipyClient =
        config.klipyApiKey?.let {
            KlipyClient(http, it)
        }

    private val elevenLabsTtsClient =
        config.elevenLabsApiKey?.let {
            ElevenLabsTtsClient(http, it)
        }

    // the round video message is the portrait plus the voice, so without a reference photo the tool is left
    // out.
    private val selfPortrait = selfImage?.reference?.bytes

    private val imageClient: ImageClient? =
        when (image) {
            null -> null
            is ImageProviderConfig.OpenAi -> OpenAiImageClient(http, ImageAuth.ApiKey(image.apiKey), image.model, image.quality)

            // the plan is signed in for the pictures alone when nothing else runs on it
            is ImageProviderConfig.Codex -> {
                val auth = ImageAuth.Codex(requireNotNull(codexAuth) { "a codex image provider needs the plan's sign-in" })

                OpenAiImageClient(http, auth, image.model, image.quality)
            }
        }

    private val videoClient = xaiVideo?.let { XaiVideoClient(http, it, fileDownloadClient) }

    /**
     * The Regolith server's client, or null when none is configured. A telegram command reads a
     * person's sandbox through it, so every reader shares one client and the server limits it keeps.
     */
    val sandboxClient: SandboxClient? =
        config.regolithUrl?.let {
            SandboxClient(http, it, requireNotNull(config.regolithToken))
        }

    // the speech-to-text key also transcribes any recording a turn can name and gives a video's sound to
    // vision; one ffmpeg pass serves both
    private val whisper = config.openAiStt?.let { OpenAiWhisperClient(http, it) }
    private val videoSampler = FfmpegVideoSampler()

    private val videoVisionClient =
        vision?.let {
            VideoVisionClient(
                client = it.client,
                model = it.model,
                options = it.options,
                sampler = videoSampler,
                transcriber =
                    config.openAiStt?.let { stt -> whisper?.let { WhisperVideoAudioTranscriber(it, stt) } },
            )
        }

    /** What the Regolith server runs, for the startup summary; null when none is configured or it did not answer. */
    suspend fun sandboxServer(): SandboxServer? = sandboxClient?.serverOrNull()

    /**
     * A tool that makes something is registered whatever the chat accepts: with `send` it is a producer
     * first, and a refused picture or voice is still what the next call or the sandbox works on. What the
     * chat refuses is checked at the send, before anything is downloaded, drawn or synthesized. Only tools
     * that do nothing but post (reactions, polls, GIFs by address) are left out here.
     *
     * A [ToolGroup] only decides whether a set's schemas ride along in every request or wait for `loadTools`.
     */
    fun buildCatalog(
        context: RequestContext,
        outbox: BotOutbox,
        toolBudget: TurnToolBudget,
        // the shelf the turn runs its tools in, so references resolve against what they kept
        shelf: TurnShelf,
        narrator: TurnNarrator? = null,
        // what the turn's input already calls for, on top of what the conversation loaded before
        preload: Set<ToolGroup> = emptySet(),
    ): ToolCatalog {
        val chat = context.chat.capabilities

        return toolCatalog(
            preloaded = loadedGroups.of(context.scope) + preload,
            onLoad = { groups -> loadedGroups.remember(context.scope, groups) },
        ) {
            tools(MessageTools(outbox, narrator))
            tools(ContextTools(toolBudget))
            // on a turn of its own there is nobody to press a button, and a task it set would fire as a person's:
            // with a memory and a home that follow it from chat to chat
            if (!context.sender.isSelf) tools(InlineChoiceTools(context, outbox, conversation::revision))
            tools(MemoryTools(memory, context))
            ownJournal?.let { journal ->
                // written by a turn of its own alone; read by anyone's turn in the group, since people ask
                if (context.sender.isSelf) tools(JournalTools(journal, context))
                if (!context.chat.isPrivate) tools(JournalReadTools(journal, context, chatReadBudgetChars))
            }
            if (!context.sender.isSelf) tools(FollowUpTools(tasks, context, TasksRepository.MAX_FOLLOW_UPS_PER_USER))
            // a leave-alone request names one person, which a shared account is not
            if (context.sender.isPerson) tools(LeaveAloneTools(leaveAlone, context))
            tools(ToolGroup.TELEGRAM_CHANNELS, telegramChannel)
            tools(ToolGroup.YOUTUBE, youTubeTranscript)

            if (!context.sender.isSelf) tools(ToolGroup.SCHEDULED_TASKS, TaskTools(repo = tasks, context, TasksRepository.MAX_TASKS_PER_USER))

            if (chat.reactions) tools(ReactionTools(context, outbox))
            tools(ToolGroup.YOUTUBE, YouTubeMusicTools(ytDlpClient, outbox))
            tools(ToolGroup.YOUTUBE, YouTubeVideoTools(ytDlpClient, outbox))
            tools(ToolGroup.FILE_TRANSFERS, FileTools(fileDownloadClient, outbox))

            if (chat.polls) {
                tools(ToolGroup.POLLS, QuizTools(outbox))
                tools(ToolGroup.POLLS, PollTools(outbox))
            }

            tavilyClient?.let { tools(TavilyTools(it, imageDownloadClient, outbox)) }
            searxngClient?.let { tools(SearxngTools(it, imageDownloadClient, outbox)) }
            exaClient?.let { tools(ExaTools(it, imageDownloadClient, outbox)) }
            codexSearchClient?.let { tools(CodexSearchTools(it)) }
            tools(PageTools(pageReader, imageDownloadClient, outbox))
            sandboxClient?.let { client ->
                context.personKeyOrNull?.let { person ->
                    // one handle per turn: a site is published from the sandbox the commands ran in, and a
                    // reset by either set is seen by the other.
                    val sandbox = client.sandboxOf(person)
                    shelf.connectSandbox(sandbox)
                    tools(SandboxTools(sandbox, outbox, shelf, config.platformLimits.uploadBytes))
                    tools(ToolGroup.SANDBOX_MANAGEMENT, SandboxManagementTools(sandbox))
                    // publishing is the same server's: without a pages role it answers `not_implemented`,
                    // which the model is told instead of the tool going missing.
                    tools(ToolGroup.WEB_PUBLISHING, SiteTools(sandbox))
                }
            }

            // both answer to the same tool names, so only one is registered: KLIPY where configured, since it
            // also finds memes and clips other tools can use.
            when {
                klipyClient != null -> tools(ToolGroup.GIFS, KlipyTools(klipyClient, fileDownloadClient, outbox))
                chat.stickersAndAnimations -> giphyClient?.let { tools(ToolGroup.GIFS, GiphyTools(it, outbox)) }
            }

            if (groupLog != null && groupLogReader != null) {
                tools(GroupLogTools(groupLogReader, context, groupLog.zone))
            }

            diary?.let { tools(DiaryTools(it, context, chatReadBudgetChars)) }

            if (imageVisionClient != null && videoVisionClient != null) {
                tools(VisionTools(imageVisionClient, videoVisionClient, context.attachedFile, config.platformLimits.downloadBytes))
            }

            whisper?.let { tools(SpeechTools(it, context.attachedFile, videoSampler)) }

            if (elevenLabsTtsClient != null && elevenLabsTts != null) {
                tools(ToolGroup.VOICE_REPLIES, VoiceTools(elevenLabsTtsClient, elevenLabsTts, outbox))
                selfPortrait?.let { tools(ToolGroup.VOICE_REPLIES, VideoNoteTools(elevenLabsTtsClient, elevenLabsTts, it, outbox)) }
            }

            // visible rather than grouped: pictures are used daily, and a group that common gets reloaded
            // after every restart and in every new conversation, rebuilding the cached prefix more often than
            // its two schemas cost to carry.
            if (imageClient != null && image != null) {
                tools(ImageGenTools(imageClient, image, outbox, context.attachedFiles, selfImage))

                if (image.drawsGifs)
                    tools(ToolGroup.DRAWN_GIFS, AnimationTools(imageClient, image, outbox, context.attachedFiles, selfImage))
            }

            videoClient?.let { tools(ToolGroup.VIDEOS, VideoGenTools(it, outbox, context.attachedFiles, selfImage)) }

            platformTools.of(context, outbox).forEach { (set, group) ->
                if (group == null) tools(set) else tools(group, set)
            }
        }
    }

    private companion object {
        // an ordinary person in an ordinary chat, since the startup list is read as what the deployment can
        // do; a shared sender would withhold exactly the tools whose configuration an operator wants
        // confirmed.
        val TOOL_NAME_PROBE_CONTEXT =
            RequestContext(
                chat = ChatContext(id = 1, isPrivate = true),
                sender = SenderContext(id = 1),
            )
    }
}
