package com.helltar.vusan.tools

import com.helltar.vusan.llm.ToolDefinition
import com.helltar.vusan.tools.catalog.CatalogTools

/**
 * A capability whose tool schemas are withheld until the model asks for them.
 *
 * Every schema is re-sent on every step and charged to the budget in `ContextWindowPolicy`: all of them at
 * once cost more than a small model's whole window, and most turns call none. [summary] is all the model
 * reads before loading, so it names the capability as a person would ask for it.
 */
enum class ToolGroup(val summary: String) {

    VOICE_REPLIES("answer out loud with a voice message, or with a round video message of the bot's own face"),
    YOUTUBE("find a video by name or link, send the video or its audio track, or answer from its subtitles"),
    SCHEDULED_TASKS("run something later, once or on a repeating schedule, and list, pause, edit or cancel what is scheduled"),
    SANDBOX_MANAGEMENT("save the sandbox as a snapshot to go back to, restore or delete one, see how long its files are kept, restart it, or wipe it clean for good"),
    WEB_PUBLISHING("put a page, game or small app built in the sandbox on the internet at its own address, and keep it online longer"),
    POLLS("create a poll or a quiz in the chat and follow who answered what"),
    GIFS("find and send a ready-made GIF and, where the deployment has them, a meme picture or a short clip"),
    DRAWN_GIFS("draw a new animated GIF from a description or from pictures, with the bot in it if asked"),
    TELEGRAM_CHANNELS("recap a public channel by day or week, search its posts, and read the pictures in them"),
    FILE_TRANSFERS("download what a link points to as a file, or send text you wrote as a file; not needed to send a file from the sandbox"),
    VIDEOS("make a short video with sound from a description or a picture, with the bot in it if asked, or edit or extend a video"),
    CHAT_PHOTO("get this group's current photo, to show it, look at it, or edit or redraw it"),
    CHAT_SETTINGS("change this group's photo, title or description"),
    FORUM_TOPICS("open a new forum topic in this group, with a first message if wanted, and rename, close or reopen one"),
    GROUP_LOG_SEARCH("search everything this group has said for words: who mentioned something, when, or the message someone means"),
    WIDGETS("put a live card, chart, calculator, game or self-counting poll right in the chat as a small HTML page, and change what it shows later");

    val groupName: String = name.lowercase()
}

/** What one [ToolCatalog.load] call did, as reported back to the model. */
data class ToolLoadResult(
    val groups: List<ToolGroup>,
    val toolNames: List<String>,
    val unknown: List<String>,
)

/**
 * One turn's tools, split into what the model is shown and what it can ask for.
 *
 * Everything registered runs from the first step: a call resolves against [tools], not the request's
 * definitions, so a tool named before its group is loaded still runs. The model is shown
 * [visibleDefinitions], which widens with [load]. A request declares [requestDefinitions], the same every
 * step, with group tools deferred; the turn offers those as [loadedToolNames] lists them, which an endpoint
 * taking tools mid-conversation does without touching its cached tool list.
 *
 * [preloaded] is what this conversation loaded on an earlier turn, offered from the first request (see
 * [LoadedToolGroups]). A group no longer registered at all is dropped.
 */
class ToolCatalog internal constructor(
    entries: List<CatalogEntry>,
    preloaded: Set<ToolGroup> = emptySet(),
    private val onLoad: (List<ToolGroup>) -> Unit = {},
) {

    private val alwaysVisible: List<ToolFunction> = entries.filter { it.group == null }.flatMap { it.tools }

    private val deferred: Map<ToolGroup, List<ToolFunction>> =
        entries.filter { it.group != null }
            .groupBy({ checkNotNull(it.group) }, { it.tools })
            .mapValues { (_, sets) -> sets.flatten() }

    private val loaded: MutableSet<ToolGroup> = deferred.keys.filterTo(mutableSetOf()) { it in preloaded }

    // no loader when every registered group is gone with its optional service or already loaded: an empty
    // menu is one more schema for nothing.
    private val loader: List<ToolFunction> =
        if (deferred.keys.all { it in loaded }) emptyList() else CatalogTools(this).toolFunctions()

    private val byGroupName: Map<String, ToolGroup> = deferred.keys.associateBy { it.groupName }

    /** Every tool this turn may run, offered or not. */
    val tools: List<ToolFunction> = alwaysVisible + deferred.values.flatten() + loader

    private val byName: Map<String, ToolFunction> = tools.associateBy { it.name }

    /** Bumped whenever [load] widens the visible set, so a run knows to re-send its tool list. */
    var revision: Int = 0
        private set

    /** The tool a call names, loaded or not, or `null` when nothing answers to it. */
    fun find(name: String): ToolFunction? = byName[name]

    // registration order, not load order: the tool array is part of the cached prefix, so the same groups
    // loaded in another order must produce the same request.
    fun visibleDefinitions(): List<ToolDefinition> =
        (alwaysVisible + loader.takeIf { loadableGroups().isNotEmpty() }.orEmpty() + deferred.filterKeys { it in loaded }.values.flatten())
            .map { it.definition }

    /**
     * Every tool this turn may offer, in registration order, with all group tools deferred whether loaded or
     * not, so the list never changes.
     */
    fun requestDefinitions(): List<ToolDefinition> =
        (alwaysVisible + loader).map { it.definition } + deferred.values.flatten().map { it.definition.copy(deferred = true) }

    /** The tools of groups loaded by now, in registration order: what the turn must have offered. */
    fun loadedToolNames(): List<String> = deferred.filterKeys { it in loaded }.values.flatten().map { it.name }

    /** The menu of what is still loadable, or null when nothing is left. */
    fun menu(): String? =
        loadableGroups()
            .takeIf { it.isNotEmpty() }
            ?.joinToString("\n") { "- `${it.groupName}` — ${it.summary}" }

    fun load(names: List<String>): ToolLoadResult {
        val requested = names.mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }.distinct()
        val groups = requested.mapNotNull { byGroupName[it] }

        if (loaded.addAll(groups)) revision++
        if (groups.isNotEmpty()) onLoad(groups)

        return ToolLoadResult(
            groups = groups,
            toolNames = groups.flatMap { group -> deferred[group].orEmpty().map { it.name } },
            unknown = requested.filterNot { it in byGroupName },
        )
    }

    /** Everything still to load, in menu order. */
    fun groupNames(): List<String> = loadableGroups().map { it.groupName }

    private fun loadableGroups(): List<ToolGroup> = deferred.keys.filterNot { it in loaded }
}

/** One registered tool set and the group, if any, it is behind. */
class CatalogEntry internal constructor(val group: ToolGroup?, val tools: List<ToolFunction>)

class ToolCatalogBuilder internal constructor() {

    private val entries = mutableListOf<CatalogEntry>()

    /** Registers [set] as always visible. */
    fun tools(set: ToolSet) {
        entries += CatalogEntry(null, set.toolFunctions())
    }

    /** Registers [set] behind [group]: runnable from the start, in the request once loaded. */
    fun tools(group: ToolGroup, set: ToolSet) {
        entries += CatalogEntry(group, set.toolFunctions())
    }

    internal fun build(preloaded: Set<ToolGroup>, onLoad: (List<ToolGroup>) -> Unit): ToolCatalog =
        ToolCatalog(entries, preloaded, onLoad)
}

fun toolCatalog(
    preloaded: Set<ToolGroup> = emptySet(),
    onLoad: (List<ToolGroup>) -> Unit = {},
    build: ToolCatalogBuilder.() -> Unit,
): ToolCatalog = ToolCatalogBuilder().apply(build).build(preloaded, onLoad)
