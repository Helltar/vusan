package com.helltar.vusan.agent

import com.helltar.vusan.conversation.CompactedConversation
import com.helltar.vusan.conversation.ConversationCompactor
import com.helltar.vusan.conversation.ConversationInteraction
import com.helltar.vusan.conversation.ConversationRepository
import com.helltar.vusan.memory.MemoryRepository
import com.helltar.vusan.presence.LeaveAloneRepository
import com.helltar.vusan.config.testConfig
import com.helltar.vusan.infra.Db
import com.helltar.vusan.llm.ChatRequest
import com.helltar.vusan.llm.LlmClient
import com.helltar.vusan.llm.LlmModel
import com.helltar.vusan.llm.Message
import com.helltar.vusan.llm.Reply
import com.helltar.vusan.llm.StopReason
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.tasks.TasksRepository
import com.helltar.vusan.tools.ToolCatalogFactory
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking

// wide enough that the system prompt and the tools leave history its room
private val RUNNER_MODEL = LlmModel("test", contextWindowTokens = 200_000)

/**
 * The production runner over a model the test scripts, with every optional feature off: no tool makes a call
 * outside the process, and history goes to a fresh database the block owns.
 */
internal fun withAgentRunner(
    client: LlmClient,
    floor: ChatFloor = ChatFloor(),
    maxConcurrentTurns: Int = 4,
    block: suspend (AgentRunner, ConversationRepository) -> Unit,
) {
    val dir = Files.createTempDirectory("vusan-agent-runner-test")
    val config = testConfig(dir.resolve("vusan.db").toString())
    val http = HttpClient(MockEngine { error("a runner test makes no http calls") })
    val conversation = ConversationRepository()

    val tools =
        ToolCatalogFactory(
            http = http,
            publicHttp = http,
            botApiTools = { _, _ -> emptyList() },
            config = config,
            conversation = conversation,
            memory = MemoryRepository(),
            tasks = TasksRepository(),
            leaveAlone = LeaveAloneRepository(),
            vision = null,
            imageVisionClient = null,
            whisper = null,
            sandboxClient = null,
            groupLog = null,
            diary = null,
            toolResultMaxChars = 100_000,
        )

    val runner =
        AgentRunner(
            agentFactory = AgentFactory(client, RUNNER_MODEL, maxModelCalls = config.agentMaxModelCalls),
            toolCatalogFactory = tools,
            conversation = conversation,
            memory = MemoryRepository(),
            conversationCompactor = NoCompaction,
            maxConcurrentTurns = maxConcurrentTurns,
            floor = floor,
        )

    try {
        runBlocking {
            Db.connect(config.databasePath)

            try {
                block(runner, conversation)
            } finally {
                Db.disconnect()
            }
        }
    } finally {
        http.close()
        dir.toFile().deleteRecursively()
    }
}

internal fun agentRequest(context: RequestContext, text: String = "hello"): AgentRequest =
    AgentRequest(context = context, input = TurnInput.Said(TurnInput.Body.Text(text)))

/**
 * A model that answers each call only once the test lets it, so a turn can be held mid-run while the test
 * queues, stops or clears around it.
 */
internal class GatedLlmClient(private val answer: String = "answered") : LlmClient {

    private val gates = Channel<CompletableDeferred<Unit>>(Channel.UNLIMITED)

    val requests = mutableListOf<ChatRequest>()

    /** Suspends until a call is waiting at the gate, and returns its key. */
    suspend fun awaitCall(): CompletableDeferred<Unit> = gates.receive()

    override suspend fun complete(model: LlmModel, request: ChatRequest): Reply {
        val gate = CompletableDeferred<Unit>()
        synchronized(requests) { requests += request }
        gates.send(gate)
        gate.await()

        return Reply(Message.Assistant(answer), StopReason.END)
    }
}

private object NoCompaction : ConversationCompactor {

    override suspend fun compact(previousSummary: String?, interactions: List<ConversationInteraction>): CompactedConversation? = null
}
