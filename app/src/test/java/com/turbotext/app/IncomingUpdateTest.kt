package com.turbotext.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomingUpdateTest {
    private fun m(id: Long, date: Long, mms: Boolean = false) =
        Message(id = id, address = "5551234", body = "m$id", date = date, isOutgoing = false, isMms = mms)

    private fun c(thread: Long, date: Long, unread: Boolean = false) =
        Conversation(thread, "555$thread", "Name $thread", "old $thread", date, unread)

    @Test
    fun newestTextGoesLast() {
        val result = IncomingUpdate.addMessage(listOf(m(1, 100), m(2, 200)), m(3, 300))
        assertEquals(listOf(1L, 2L, 3L), result.map { it.id })
    }

    @Test
    fun olderTimestampGoesInDateOrder() {
        // The sender's clock can be behind: it still lands in date order.
        val result = IncomingUpdate.addMessage(listOf(m(1, 100), m(2, 300)), m(3, 200))
        assertEquals(listOf(1L, 3L, 2L), result.map { it.id })
    }

    @Test
    fun alreadyThereIsNotDoubled() {
        val list = listOf(m(1, 100), m(2, 200))
        assertSame(list, IncomingUpdate.addMessage(list, m(2, 200)))
        // A picture message with the same number is a different message.
        assertEquals(3, IncomingUpdate.addMessage(list, m(2, 250, mms = true)).size)
    }

    @Test
    fun conversationMovesToTopWithNewPreviewAndUnread() {
        val list = listOf(c(1, 300), c(2, 200), c(3, 100))
        val result = IncomingUpdate.moveConversation(list, 3, "Hi there", 400)
        assertEquals(listOf(3L, 1L, 2L), result.map { it.threadId })
        assertEquals("Hi there", result[0].snippet)
        assertTrue(result[0].unread)
        assertEquals(400L, result[0].date)
    }

    @Test
    fun unknownThreadLeftForTheFreshRead() {
        val list = listOf(c(1, 300))
        assertSame(list, IncomingUpdate.moveConversation(list, 9, "x", 500))
    }
}
