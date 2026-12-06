package com.helltar.vusan.delivery

import com.helltar.vusan.request.ChatRef
import java.util.concurrent.ConcurrentHashMap

/** The latest posting rights reported by the adapter. Each report supersedes any delivery already in flight. */
class ChatPosting {

    class Change(val canPost: Boolean)

    private val changes = ConcurrentHashMap<ChatRef, Change>()

    operator fun get(chat: ChatRef): Change? = changes[chat]

    fun update(chat: ChatRef, canPost: Boolean) {
        changes[chat] = Change(canPost)
    }
}
