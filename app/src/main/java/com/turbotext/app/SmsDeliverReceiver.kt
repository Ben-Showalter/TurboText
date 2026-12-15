package com.turbotext.app

import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.Telephony

/**
 * Fires when a new SMS arrives, ONLY while this app is set as the default SMS app.
 * We're responsible for writing it into the provider ourselves.
 */
class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (messages.isEmpty()) return

        val address = messages[0].originatingAddress ?: "Unknown"
        val body = messages.joinToString("") { it.messageBody ?: "" }
        val timestamp = messages[0].timestampMillis

        // Everything below runs off the main thread, so an open screen can draw the new
        // message right away instead of waiting for the save, the contact look-up and the
        // alert. goAsync keeps the receiver alive until it's done.
        val pending = goAsync()
        val app = context.applicationContext
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Thread {
            try {
                receive(app, main, address, body, timestamp)
            } catch (e: Exception) {
                android.util.Log.w("TurboTextSms", "failed to handle incoming SMS", e)
            } finally {
                pending.finish()
            }
        }.start()
    }

    private fun receive(
        context: Context, main: android.os.Handler, address: String, body: String, timestamp: Long
    ) {
        val values = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, address)
            put(Telephony.Sms.BODY, body)
            put(Telephony.Sms.DATE, timestamp)
            put(Telephony.Sms.READ, 0)
            put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
        }
        val row = context.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)
        // Right after the insert — a conversation-list snapshot taken before it must not be
        // trusted.
        ProviderChangeTracker.bump()

        // A vCard sent as plain SMS (rather than an MMS attachment) is raw vCard syntax in
        // `body` — SmsRepository.getSmsMessages() turns it into a contact-card bubble, but
        // previews need their own friendly text instead of "N:Doe;John;;;" etc.
        val isVcard = VcardTextExtractor.extract(body) != null
        val preview = when {
            isVcard -> "Contact card"
            // A reaction text reads short: "❤️ to “Hi”".
            SettingsHelper.isShowReactions(context) -> ReactionParser.displayText(body, EmojiUsage::drawable)
            else -> body
        }

        var threadId: Long? = null
        try {
            val thread = Telephony.Threads.getOrCreateThreadId(context, address)
            threadId = thread
            // Show it at once from what we already know: the new text goes into the
            // thread's memory copy and its conversation moves up the list, so an open screen
            // redraws without waiting seconds for a fresh read. That fresh read still follows
            // (the open screen's own refresh, or the list's), so nothing can go missing.
            val id = row?.let { android.content.ContentUris.parseId(it) } ?: -1L
            if (id >= 0 && !isVcard) {
                MessageCache.addIncoming(thread, Message(
                    id, address, body, timestamp, isOutgoing = false, sendStatus = "received"
                ))
            }
            ConversationListCache.incoming(thread, preview, timestamp)
            MessageEvents.changed(thread)
            AppLog.event("Sms", "received id=$id thread=$thread")
        } catch (e: Exception) {
            android.util.Log.w("TurboTextCache", "failed to show new SMS from memory", e)
            MessageEvents.changed(null)
        }

        // Then the notification so the user knows a message came in.
        val displayName = ContactHelper.lookupName(context, address) ?: address
        val notifyThread = NotificationHelper.showIncoming(context, address, displayName, preview, threadId = threadId)
        // Sound, vibration and the outer screen on the main thread, as before (MediaPlayer
        // and the cover screen expect it).
        main.post {
            SoundNotificationHelper.notifyNewMessage(
                context, NotificationHelper.conversationKey(notifyThread, address), displayName,
                sender = address, preview = preview
            )
        }
    }
}
