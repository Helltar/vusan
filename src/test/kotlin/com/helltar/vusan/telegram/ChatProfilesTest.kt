package com.helltar.vusan.telegram

import com.helltar.vusan.request.ChatCapabilities
import org.telegram.telegrambots.meta.generics.TelegramClient
import org.telegram.telegrambots.meta.api.methods.groupadministration.GetChat
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CompletableFuture
import java.lang.reflect.Proxy
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.telegram.telegrambots.meta.api.objects.ChatPermissions
import org.telegram.telegrambots.meta.api.objects.User
import org.telegram.telegrambots.meta.api.objects.chat.ChatFullInfo
import org.telegram.telegrambots.meta.api.objects.chatmember.ChatMemberAdministrator
import org.telegram.telegrambots.meta.api.objects.chatmember.ChatMemberMember
import org.telegram.telegrambots.meta.api.objects.chatmember.ChatMemberRestricted

class ChatProfilesTest {

    private val botUser: User = User.builder().id(42L).isBot(true).firstName("Vusan").build()

    @Test
    fun `a chat nobody restricted allows everything`() {
        val capabilities = capabilitiesOf(member(), chat(permissions = allowing()))

        assertEquals(ChatCapabilities.UNRESTRICTED, capabilities)
        assertTrue(capabilities.restrictedKinds.isEmpty())
    }

    @Test
    fun `a plain member is bound by the chat's default permissions`() {
        val capabilities = capabilitiesOf(member(), chat(permissions = allowing(photos = false, polls = false)))

        assertFalse(capabilities.photos)
        assertFalse(capabilities.polls)
        assertTrue(capabilities.videos)
        assertEquals(listOf("photos", "polls"), capabilities.restrictedKinds)
    }

    @Test
    fun `an administrator is bound by neither permissions nor slow mode`() {
        val capabilities =
            capabilitiesOf(
                ChatMemberAdministrator.builder().user(botUser).build(),
                chat(permissions = ChatPermissions.builder().build(), slowModeDelay = 30),
            )

        assertEquals(ChatCapabilities.UNRESTRICTED, capabilities)
        assertEquals(0, capabilities.slowModeSeconds)
    }

    @Test
    fun `a restriction on the bot itself replaces the chat's defaults`() {
        // everyone may post pictures; only this bot was silenced on them.
        val member =
            ChatMemberRestricted.builder()
                .user(botUser)
                .isMember(true)
                .canSendMessages(true)
                .canSendPhotos(false)
                .canSendVideos(true)
                .untilDate(0)
                .build()

        val capabilities = capabilitiesOf(member, chat(permissions = allowing()))

        assertFalse(capabilities.photos)
        assertTrue(capabilities.videos)
    }

    @Test
    fun `slow mode is carried through for anyone it applies to`() {
        val capabilities = capabilitiesOf(member(), chat(permissions = allowing(), slowModeDelay = 30))

        assertEquals(30, capabilities.slowModeSeconds)
    }

    // a blip must not stand for ten minutes: the next turn asks again, and only an answer is kept
    @Test
    fun `a lookup that failed is asked again, and one that answered is kept`() = runBlocking {
        var getChatCalls = 0
        var failing = true

        val client =
            Proxy.newProxyInstance(TelegramClient::class.java.classLoader, arrayOf(TelegramClient::class.java)) { _, method, args ->
                check(method.name in FAKE_CLIENT_CALLS) { "unexpected client call: ${method.name}" }

                val answer: CompletableFuture<Any> =
                    when (args.single()) {
                        is GetChat -> {
                            getChatCalls++
                            if (failing) CompletableFuture.failedFuture(IOException("timeout")) else CompletableFuture.completedFuture(chat(allowing()))
                        }

                        else -> CompletableFuture.completedFuture(member())
                    }

                answer.answering(method)
            } as TelegramClient

        val profiles = ChatProfiles(client, botId = 42L)

        profiles.of(-100L)
        failing = false
        profiles.of(-100L)
        profiles.of(-100L)

        assertEquals(2, getChatCalls)
    }

    @Test
    fun `a lookup that answered nothing leaves the chat unrestricted`() {
        // guessing "forbidden" from a failed call would strip tools the agent has.
        assertEquals(ChatCapabilities.UNRESTRICTED, capabilitiesOf(membership = null, chat = null))
        assertEquals(ChatCapabilities.UNRESTRICTED, capabilitiesOf(member(), chat(permissions = null)))
    }

    @Test
    fun `an omitted reaction permission follows the messages permission`() {
        val silenced = allowing(messages = false, reactions = null)

        assertFalse(capabilitiesOf(member(), chat(permissions = silenced)).reactions)
        assertTrue(capabilitiesOf(member(), chat(permissions = allowing(reactions = null))).reactions)
    }

    @Test
    fun `an administrator's rights decide which settings it may change`() {
        val admin = ChatMemberAdministrator.builder().user(botUser).canChangeInfo(true).canManageTopics(true).build()

        assertEquals(ChatCapabilities(chatInfo = true, topics = true), capabilitiesOf(admin, chat(permissions = null, forum = true)))
    }

    // the right to manage topics outlives a chat turning topics off, and means nothing there
    @Test
    fun `topics need a forum as well as the right`() {
        val admin = ChatMemberAdministrator.builder().user(botUser).canManageTopics(true).build()

        assertFalse(capabilitiesOf(admin, chat(permissions = null)).topics)
    }

    @Test
    fun `a plain member gets no admin rights whatever the chat lets members do`() {
        val capabilities = capabilitiesOf(member(), chat(ChatPermissions.builder().canChangeInfo(true).canManageTopics(true).build(), forum = true))

        assertFalse(capabilities.chatInfo)
        assertFalse(capabilities.topics)
    }

    private fun member() = ChatMemberMember.builder().user(botUser).build()

    private fun chat(permissions: ChatPermissions?, slowModeDelay: Int? = null, forum: Boolean = false): ChatFullInfo =
        ChatFullInfo.builder()
            .id(-100L)
            .type("supergroup")
            .accentColorId(0)
            .permissions(permissions)
            .slowModeDelay(slowModeDelay)
            .isForum(forum)
            .build()

    private fun allowing(
        messages: Boolean = true,
        photos: Boolean = true,
        polls: Boolean = true,
        reactions: Boolean? = true,
    ): ChatPermissions =
        ChatPermissions.builder()
            .canSendMessages(messages)
            .canSendPhotos(photos)
            .canSendVideos(true)
            .canSendAudios(true)
            .canSendDocuments(true)
            .canSendVoiceNotes(true)
            .canSendVideoNotes(true)
            .canSendPolls(polls)
            .canSendOtherMessages(true)
            .canReactToMessages(reactions)
            .build()
}
