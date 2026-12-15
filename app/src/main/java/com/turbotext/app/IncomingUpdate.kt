package com.turbotext.app

/**
 * Puts a just-arrived text straight into what's already in memory, so an open screen shows it
 * at once instead of after a fresh read of the message store (seconds on these phones). The
 * fresh read still follows and has the last word. Plain Kotlin, unit-tested (IncomingUpdateTest).
 */
object IncomingUpdate {
    /** [messages] (a thread, oldest first) with [incoming] added in date order, or the same
     *  list when it's already there. */
    fun addMessage(messages: List<Message>, incoming: Message): List<Message> {
        if (messages.any { it.id == incoming.id && it.isMms == incoming.isMms }) return messages
        val index = messages.indexOfLast { it.date <= incoming.date } + 1
        return messages.subList(0, index) + incoming + messages.subList(index, messages.size)
    }

    /** The conversation list (newest first) with thread [threadId] moved up to where its new
     *  [date] belongs, showing [snippet] and marked unread. A thread that isn't in the list
     *  is left for the fresh read (it may be one the list doesn't show). */
    fun moveConversation(
        list: List<Conversation>, threadId: Long, snippet: String, date: Long
    ): List<Conversation> {
        val old = list.firstOrNull { it.threadId == threadId } ?: return list
        val updated = old.copy(snippet = snippet, date = maxOf(date, old.date), unread = true)
        val rest = list.filter { it.threadId != threadId }
        val index = rest.indexOfFirst { it.date <= updated.date }.let { if (it < 0) rest.size else it }
        return rest.subList(0, index) + updated + rest.subList(index, rest.size)
    }
}
