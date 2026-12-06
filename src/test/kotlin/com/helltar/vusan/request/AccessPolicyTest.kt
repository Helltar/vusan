package com.helltar.vusan.request

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccessPolicyTest {

    private val group = testChat(-100)
    private val user = testUser(1)
    private val stranger = testUser(2)

    @Test
    fun `an allowlisted chat admits its members and a message without a sender`() {
        val policy = AccessPolicy(allowed = setOf(group.id))

        assertTrue(policy.allows(group, stranger))
        assertTrue(policy.allows(group, null))
    }

    @Test
    fun `an allowlisted user is admitted in a chat that is not allowlisted`() {
        val policy = AccessPolicy(allowed = setOf(user.id))

        assertTrue(policy.allows(group, user))
        assertFalse(policy.allows(group, stranger))
    }

    @Test
    fun `an empty allowlist admits nobody`() {
        assertFalse(AccessPolicy().allows(group, user))
    }

    @Test
    fun `a banned user stays banned inside an allowlisted chat`() {
        val policy = AccessPolicy(allowed = setOf(group.id), banned = setOf(user.id))

        assertFalse(policy.allows(group, user))
        assertTrue(policy.allows(group, stranger))
    }

    @Test
    fun `the ban list wins over the allowlist for the same id`() {
        val ownChat = testChat(1)

        assertFalse(AccessPolicy(allowed = setOf(user.id), banned = setOf(user.id)).allows(ownChat, user))
        assertFalse(
            AccessPolicy(allowed = setOf(group.id, user.id), banned = setOf(group.id)).allows(group, user),
        )
    }

    @Test
    fun `a banned chat bans every message in it, sender or not`() {
        val policy = AccessPolicy(banned = setOf(group.id))

        assertTrue(policy.bans(group, user))
        assertTrue(policy.bans(group, null))
        assertFalse(AccessPolicy().bans(group, user))
    }

    @Test
    fun `the owner is admitted everywhere without being listed`() {
        val policy = AccessPolicy(allowed = setOf(group.id), owner = user)

        assertTrue(policy.isOwner(user))
        assertFalse(policy.isOwner(stranger))
        assertTrue(policy.allows(testChat(1), user))
        assertFalse(policy.allows(testChat(1), stranger))
        assertTrue(AccessPolicy(owner = user).allows(group, user))
    }

    @Test
    fun `a banned owner is a contradiction, and the ban wins`() {
        val policy = AccessPolicy(owner = user, banned = setOf(user.id))

        assertFalse(policy.allows(group, user))
        assertEquals(setOf(user.id), policy.contradictory)
    }
}
