package com.turbotext.app

import com.turbotext.app.voice.VoiceSettings
import com.turbotext.app.voice.VoiceSetupOffer
import com.turbotext.app.voice.WhisperVoiceInputHelper
import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

class ConversationActivity : AppCompatActivity() {

    companion object {
        /** New Message opening this thread: text and attachments
         *  (OutgoingAttachment.toHandoff) to put in the compose box. */
        const val EXTRA_PREFILL_TEXT = "prefill_text"
        const val EXTRA_PREFILL_ATTACHMENTS = "prefill_attachments"
    }

    private lateinit var repo: SmsRepository
    private lateinit var engine: T9Engine
    private lateinit var inputController: T9InputController
    private lateinit var voiceHelper: WhisperVoiceInputHelper
    private lateinit var messageAdapter: MessageAdapter
    private lateinit var messageList: RecyclerView
    private lateinit var composeText: EditText
    private lateinit var softLeftLabel: TextView
    private lateinit var suggestionsBar: TextView
    private lateinit var attachmentIndicator: TextView
    private lateinit var listeningIndicator: TextView

    private var threadId: Long = -1
    private var address: String = ""
    private lateinit var attachments: PendingAttachments
    private lateinit var picker: AttachmentPicker
    private lateinit var audioMemoRecorder: AudioMemoRecorder
    private var isRecordingMemo = false
    private var selectedMessageIndex: Int? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_conversation)

        ThemeHelper.apply(this)
        threadId = intent.getLongExtra("threadId", -1)
        address = intent.getStringExtra("address") ?: ""
        val displayName = intent.getStringExtra("displayName") ?: address
        clearAlerts()
        // Alerts posted before they were keyed by thread used the address.
        // Clearing those once here stops one left over from the previous
        // version from sticking around forever.
        NotificationHelper.cancelForConversation(this, address)
        SoundNotificationHelper.acknowledge(this, address)

        findViewById<TextView>(R.id.contactName).text = displayName
        repo = SmsRepository(this)
        shownLimit = SettingsHelper.getMessagesShown(this)
        // A reaction whose message wasn't found: logged once each (no text).
        MessageReactions.onNoMatch = { line -> if (loggedNoMatch.add(line)) AppLog.event("Reaction", line) }
        bindTitleAvatar(displayName)
        showWallpaper()
        engine = T9EngineHolder.get(this)

        messageList = findViewById(R.id.messageList)
        messageList.layoutManager = LinearLayoutManager(this).apply {
            // Without this, scrolling to the last message aligns its TOP
            // with the top of the screen — fine for short messages, but
            // for anything taller than the screen (a big photo, a long
            // text) that shows the wrong part of it, looking like the
            // thread jumped to the middle. Anchoring from the end means
            // the last message's actual bottom is what lands at the
            // bottom of the screen, regardless of its height.
            stackFromEnd = true
        }
        // Non-touch: this list is scrolled programmatically via D-pad, never
        // by taking focus, so it should never intercept key events itself.
        messageList.isFocusable = false
        messageList.isFocusableInTouchMode = false
        // New messages at the bottom slide up into place; nothing else
        // animates (a refresh or Sending → Sent stays instant).
        messageList.itemAnimator = SlideUpItemAnimator(resources.displayMetrics.density)
        messageList.setItemViewCacheSize(6)
        messageAdapter = MessageAdapter(emptyList())
        messageList.adapter = messageAdapter
        messageList.addFocusScrollbar { messageAdapter.scrollbarPosition() }

        composeText = findViewById(R.id.composeText)
        composeText.movementMethod = android.text.method.ScrollingMovementMethod()
        composeText.setShowSoftInputOnFocus(false)
        composeText.hint = HintHelper.dictateHint(composeText)
        composeText.post { composeText.requestFocus() }
        softLeftLabel = findViewById(R.id.softLeftLabel)
        suggestionsBar = findViewById(R.id.suggestionsBar)
        attachmentIndicator = findViewById(R.id.attachmentIndicator)
        listeningIndicator = findViewById(R.id.listeningIndicator)

        inputController = T9InputController(
            engine = engine,
            outputView = composeText,
            initialMode = SettingsHelper.getLastTypingMode(this),
            // While a message is selected this softkey is Search instead.
            onModeChanged = { label -> if (selectedMessageIndex == null) softLeftLabel.text = label },
            onSuggestionsChanged = { candidates, selected, windowSize -> renderSuggestions(candidates, selected, windowSize) },
            suggestionsBarView = suggestionsBar
        )
        inputController.startCursorBlink()
        // onModeChanged only fires on a change — without this the XML
        // layout's static placeholder text would show until the first
        // keypress, which no longer matches the real initial label now
        // that it's lowercase ("t9word") rather than the old fixed
        // "T9Word" the layout happened to hardcode.
        softLeftLabel.text = inputController.currentLabel()
        val draft = DraftHelper.getDraft(this, address)
        android.util.Log.i("TurboTextDraft", "onCreate restore: address=\"$address\" draft=${draft?.let { "${it.length} chars" } ?: "none"}")
        draft?.let { inputController.setText(it) }
        // Started from New Message for someone with a conversation already.
        intent.getStringExtra(EXTRA_PREFILL_TEXT)?.takeIf { it.isNotBlank() }?.let { text ->
            inputController.setText(if (draft.isNullOrBlank()) text else "$draft $text")
        }

        voiceHelper = WhisperVoiceInputHelper(this)
        audioMemoRecorder = AudioMemoRecorder(this)
        attachments = PendingAttachments(this, attachmentIndicator)
        picker = AttachmentPicker(this, onRecordAudio = { startAudioMemoRecording() }) { attachments.add(it) }
        OutgoingAttachment.fromHandoff(intent.getStringArrayListExtra(EXTRA_PREFILL_ATTACHMENTS))
            .takeIf { it.isNotEmpty() }?.let { attachments.add(it) }

        // Not loaded here — onResume() always fires immediately after
        // onCreate() and handles the initial load itself, since it also
        // needs to reload on every later resume (see onResume() below).
        // Clear the cached list's unread flag immediately (cheap, in-memory)
        // so backing out to the conversation list reflects it right away
        // instead of waiting on a live re-query. The actual DB write still
        // happens off the main thread below.
        ConversationListCache.markThreadRead(threadId)
        Thread { repo.markThreadRead(threadId) }.start()
    }

    private fun renderSuggestions(candidates: List<String>, selected: Int, windowSize: Int = 5) {
        if (candidates.isEmpty()) {
            suggestionsBar.visibility = View.GONE
            return
        }
        suggestionsBar.visibility = View.VISIBLE
        suggestionsBar.text = SuggestionRenderer.build(candidates, selected, this, windowSize)
    }

    // All SMS/MMS content-provider access happens off the main thread —
    // these queries were the main cause of the app feeling slow/freezing,
    // especially switching between screens.

    /** Only the newest of overlapping loads/refreshes is shown. */
    private val loadGate = RefreshGate()

    /**
     * A message arrived or changed (sent, delivered…): read only the
     * thread's newest messages and merge them in (MessageCache.refreshRecent)
     * — under a second, where re-reading the whole history took up to
     * 19 s on a long thread and the new message waited for it. A thread
     * not loaded yet gets the full load.
     */
    private fun refreshLatest() {
        if (MessageCache.get(threadId) == null) {
            loadMessages()
            return
        }
        val ticket = loadGate.start()
        val started = System.currentTimeMillis()
        val app = applicationContext
        Thread {
            val merged = MessageCache.refreshRecent(app, threadId) ?: return@Thread
            runOnUiThread {
                if (isFinishing || isDestroyed || !loadGate.isLatest(ticket)) return@runOnUiThread
                showMessages(merged)
                android.util.Log.i("TurboTextPerf", "live refresh: ${merged.size} messages in ${System.currentTimeMillis() - started}ms")
            }
        }.start()
    }

    private fun loadMessages() {
        val ticket = loadGate.start()
        val openedAt = System.currentTimeMillis()
        android.util.Log.i("TurboTextPerf", "loadMessages() started, threadId=$threadId")

        // Instant if we've already loaded this thread this session — no
        // query at all, just what's already in memory.
        val cached = MessageCache.get(threadId)
        if (cached != null) {
            showMessages(cached)
            val newest = cached.maxByOrNull { it.date }
            android.util.Log.i("TurboTextPerf", "shown from cache instantly: ${System.currentTimeMillis() - openedAt}ms, ${cached.size} messages, newest hasImage=${newest?.imageUri != null}")
        }

        Thread {
            // Fast path: show the most recent messages immediately — but
            // only when nothing is on screen yet. If the cache was already
            // shown, swapping in a 12-message list and then the full list
            // again would remove and re-add the whole history twice.
            if (cached == null) {
                val recent = repo.getRecentMessages(threadId, 12)
                android.util.Log.i("TurboTextPerf", "fast query done: ${System.currentTimeMillis() - openedAt}ms, got ${recent.size} messages")
                runOnUiThread {
                    if (isFinishing || isDestroyed || !loadGate.isLatest(ticket)) return@runOnUiThread
                    showMessages(recent)
                }
            }

            // ...then quietly fill in the rest behind it: the newest
            // Messages Shown (plus one, to know if there are older ones),
            // or the whole history for "All". Reading the whole history
            // made long threads sluggish: every new message re-checked it.
            val cap = SettingsHelper.getMessagesShown(this)
            val read = if (cap > 0) repo.getRecentMessages(threadId, cap + 1) else repo.getMessages(threadId)
            android.util.Log.i("TurboTextPerf", "full query done: ${System.currentTimeMillis() - openedAt}ms, got ${read.size} messages")
            // A long read can miss what arrived while it ran: fold the
            // newest messages in again before showing it.
            // Older messages already brought in with Load More are kept.
            val base = if (cap > 0) MessageMerge.merge(MessageCache.get(threadId).orEmpty(), read) else read
            val full = MessageMerge.merge(base, repo.getRecentMessages(threadId, 30))
            if (!loadGate.isLatest(ticket)) {
                // A live refresh ran meanwhile; keep its newest messages too.
                MessageCache.get(threadId)?.let { newer ->
                    MessageCache.put(threadId, MessageMerge.merge(full, newer.takeLast(30)))
                } ?: MessageCache.put(threadId, full)
                return@Thread
            }
            MessageCache.put(threadId, full)
            runOnUiThread {
                if (isFinishing || isDestroyed || !loadGate.isLatest(ticket)) return@runOnUiThread
                showMessages(full)
                android.util.Log.i("TurboTextPerf", "rendered: ${System.currentTimeMillis() - openedAt}ms")
            }
        }.start()
    }

    /** How many messages are shown (Messages Shown, growing with each
     *  Load More); 0 shows all. */
    private var shownLimit = 0
    private val loggedNoMatch = java.util.Collections.synchronizedSet(HashSet<String>())
    private var loadingOlder = false

    /** Load More: reads the next batch of older messages and shows them
     *  above, keeping the selection on the message it was on. */
    private fun loadOlder() {
        if (loadingOlder) return
        loadingOlder = true
        val step = SettingsHelper.getMessagesShown(this).takeIf { it > 0 } ?: ThreadWindow.DEFAULT
        val known = MessageCache.get(threadId)
        val have = known?.size ?: messageAdapter.currentItems().count { it.id >= 0 }
        // The message at the top now (under the Load More row), to stay on it.
        val keepKey = messageAdapter.currentItems().firstOrNull()?.let { it.id to it.isMms }
        listeningIndicator.text = "Loading older messages…"
        listeningIndicator.visibility = View.VISIBLE
        Thread {
            // One more than shown, to know whether there's still more.
            val older = try {
                repo.getMessagesPage(threadId, have, step + 1)
            } catch (e: Exception) {
                emptyList()
            }
            runOnUiThread {
                loadingOlder = false
                listeningIndicator.visibility = View.GONE
                if (isFinishing || isDestroyed) return@runOnUiThread
                val base = MessageCache.get(threadId) ?: known ?: messageAdapter.currentItems().filter { it.id >= 0 }
                val all = MessageMerge.merge(older, base)
                MessageCache.put(threadId, all)
                // Shown so far plus the new batch (never fewer than now).
                val shownNow = messageAdapter.currentItems().count { it.id >= 0 }
                shownLimit = if (shownLimit <= 0) 0 else maxOf(shownLimit, shownNow) + step
                showMessages(all)
                val items = messageAdapter.currentItems()
                val idx = keepKey?.let { k -> items.indexOfFirst { it.id == k.first && it.isMms == k.second } } ?: -1
                if (idx >= 0) {
                    val pos = idx + if (messageAdapter.hasLoadMoreRow()) 1 else 0
                    selectedMessageIndex = pos
                    messageAdapter.setSelectedPosition(pos)
                    messageList.scrollToPosition(pos)
                }
            }
        }.start()
    }

    /** Set by a send from this screen, so the next reload brings the new
     *  bubble into view even if the user was reading back. */
    private var stickAfterSend = false

    /** Shows [messages] (plus any still on their way out) and only moves
     *  the list when [ScrollRules] says so — a reload never pulls the
     *  user away from a message they scrolled back to. */
    private fun showMessages(messages: List<Message>) {
        // Only the newest [shownLimit] (Messages Shown); Load More for the rest.
        val (window, hasOlder) = ThreadWindow.trim(messages, shownLimit)
        // Messages set to send later go last, in time order.
        val all = PendingSends.merge(threadId, window) +
            ScheduledSends.bubblesFor(this, threadId).sortedBy { it.date }
        // Reaction texts become reactions on the message they point at.
        val merged = if (SettingsHelper.isShowReactions(this)) MessageReactions.apply(all) else all
        if (merged == messageAdapter.currentItems() && hasOlder == messageAdapter.hasLoadMoreRow()) return
        val wasEmpty = messageAdapter.currentItems().isEmpty()
        val wasAtBottom = !messageList.canScrollVertically(1)
        val stick = ScrollRules.shouldStickToBottom(
            wasEmpty = wasEmpty,
            wasAtBottom = wasAtBottom,
            browsing = selectedMessageIndex != null,
            justSent = stickAfterSend
        )
        messageAdapter.update(merged, hasOlder, context = this)
        if (stick) {
            stickAfterSend = false
            scrollToBottom()
        }
    }

    /** Pins the *bottom* of the newest message to the bottom of the list.
     *  scrollToPosition(last) alone doesn't do this when that message is
     *  taller than the screen — RecyclerView settles for bringing its top
     *  into view, which leaves the thread parked in the middle of a long
     *  final message with older messages showing above it. Re-running the
     *  scroll after layout, using the row's real measured height, lands its
     *  actual end at the bottom of the screen. */
    private fun scrollToBottom() {
        val lastIndex = messageAdapter.itemCount - 1
        if (lastIndex < 0) return
        messageList.scrollToPosition(lastIndex)
        messageList.post {
            if (isFinishing || isDestroyed) return@post
            val lm = messageList.layoutManager as? LinearLayoutManager ?: return@post
            val last = messageAdapter.itemCount - 1
            if (last < 0) return@post
            val child = lm.findViewByPosition(last)
            if (child == null) {
                lm.scrollToPositionWithOffset(last, 0)
            } else {
                val overhang = child.bottom - (messageList.height - messageList.paddingBottom)
                if (overhang > 0) messageList.scrollBy(0, overhang)
            }
        }
    }

    private fun startVoiceRecording() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 200)
            return
        }
        if (!VoiceSettings.hasApiKey(this)) {
            setupOffer.offer()
            return
        }
        if (voiceHelper.startRecording()) {
            listeningIndicator.text = "Recording…"
            listeningIndicator.visibility = View.VISIBLE
        }
    }

    private fun stopVoiceRecordingAndSend() {
        // Nothing to send: e.g. the release after "No voice key…" was offered.
        if (!voiceHelper.isRecording) return
        listeningIndicator.text = "Transcribing…"
        voiceHelper.stopRecordingAndTranscribe(
            onResult = { text ->
                listeningIndicator.visibility = View.GONE
                if (text.isNotEmpty()) inputController.appendVoiceResult(text)
            },
            onError = { message ->
                listeningIndicator.visibility = View.GONE
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
        )
    }

    /** Left softkey — jumps straight to a top-level typing mode instead of
     *  cycling '*' through it. Only wired up while actually composing (not
     *  in message-selection mode — see handleSelectionModeKey). */
    private fun showModeMenu() {
        val options = arrayOf("T9 Word", "ABC", "123")
        AlertDialog.Builder(this)
            .setTitle("Typing Mode")
            .setItems(options) { _, which ->
                val newMode = when (which) {
                    0 -> InputMode.WORD
                    1 -> InputMode.MULTITAP
                    else -> InputMode.NUMBER
                }
                inputController.selectMode(newMode)
                SettingsHelper.setLastTypingMode(this, newMode)
            }
            .show()
    }

    /** Right softkey opens this instead of sending directly — Send now lives
     *  on the phone's dedicated call/send key, which is more standard.
     *  When a message is selected (via the Up/Down selection mode), this
     *  shows message-specific actions instead. */
    private fun showOptions() {
        val selected = selectedMessageIndex
        if (selected != null) {
            val realIndex = if (messageAdapter.hasLoadMoreRow()) selected - 1 else selected
            val message = messageAdapter.currentItems().getOrNull(realIndex) ?: return
            showMessageOptions(message)
            return
        }
        val options = (if (!attachments.isEmpty()) {
            arrayOf("Attach", "Remove Attachment", "Paste")
        } else {
            arrayOf("Attach", "Paste")
        }) + arrayOf("Schedule Send") + (if (address.contains(',')) arrayOf("Show Members") else emptyArray())
        AlertDialog.Builder(this)
            .setTitle("Options")
            .setItems(options) { _, which ->
                when (options[which]) {
                    "Schedule Send" -> scheduleCurrentMessage()
                    "Show Members" -> GroupMembers.show(
                        this, threadId, findViewById<TextView>(R.id.contactName).text.toString()
                    )
                    "Attach" -> picker.pickFromGallery()
                    "Remove Attachment" -> {
                        attachments.clear()
                        Toast.makeText(this, "Attachment removed", Toast.LENGTH_SHORT).show()
                    }
                    "Paste" -> pasteFromClipboard()
                }
            }
            .show()
    }

    private fun startAudioMemoRecording() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 402)
            return
        }
        if (audioMemoRecorder.startRecording()) {
            isRecordingMemo = true
            listeningIndicator.text = "Recording audio… Press OK to finish"
            listeningIndicator.visibility = View.VISIBLE
        } else {
            Toast.makeText(this, "Couldn't start recording", Toast.LENGTH_SHORT).show()
        }
    }

    private fun finishAudioMemoRecording() {
        val uri = audioMemoRecorder.stopRecording()
        isRecordingMemo = false
        listeningIndicator.visibility = View.GONE
        if (uri != null) {
            attachments.add(listOf(OutgoingAttachment("audio/mp4", "audio_${System.currentTimeMillis()}.m4a", uri = uri)))
        } else {
            Toast.makeText(this, "Recording failed", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showMessageOptions(message: Message) {
        ScheduledSends.idForBubble(message)?.let { id ->
            showScheduledOptions(message, id)
            return
        }
        val options = mutableListOf("Copy Text to Clipboard", "Forward Message", "Translate to English")
        // Any message of ours that's done sending, sent or failed.
        if (message.isOutgoing && message.id >= 0 && message.sendStatus !in setOf("sending", "waiting")) {
            options.add(0, "Resend")
        }
        if (canReact(message)) options.add(0, "React")
        if (message.imageUri != null) options.add("Save to Gallery")
        if (message.videoUri != null) options.add("Play Video")
        if (message.videoUri != null || message.fileUri != null || message.audioUri != null) options.add("Save to Phone")
        if (message.fileUri != null) options.add("Open File")
        if (message.mmsDownloadPending) options.add("Download")
        if (message.vcardUri != null) options.add("Import Contact")
        if (message.audioUri != null) options.add("Play Audio")
        options.add("View Details")
        options.add("Move to Trash")

        AlertDialog.Builder(this)
            .setTitle("Message Options")
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Resend" -> resendMessage(message)
                    "React" -> showReactionPicker(message)
                    "Copy Text to Clipboard" -> copyMessageText(message)
                    "Forward Message" -> forwardMessage(message)
                    "Translate to English" -> translateMessage(message)
                    "Save to Gallery" -> saveImageToGallery(message)
                    "Import Contact" -> importVcard(message)
                    "Play Audio" -> playVoiceMessage(message)
                    "Play Video" -> message.videoUri?.let { openMediaViewer(it, "video/*", message) }
                    "Save to Phone" -> saveAttachmentToPhone(message)
                    "Open File" -> openFile(message)
                    "Download" -> downloadPendingMms(message)
                    "View Details" -> showMessageDetails(message)
                    "Move to Trash" -> moveMessageToTrash(message)
                }
            }
            .show()
    }

    /** Copies the original pictures (all of them, for a multi-photo
     *  MMS) into Pictures/TurboText — no decode/re-encode, so full
     *  quality and no memory spike. */
    private fun saveImageToGallery(message: Message) {
        val uris = message.imageUris.map { Uri.parse(it) }
        if (uris.isEmpty()) return
        Thread {
            val saved = uris.count { MediaSaver.save(this, it, contentResolver.getType(it) ?: "image/jpeg") }
            runOnUiThread {
                val text = when {
                    saved == 0 -> "Couldn't save image"
                    uris.size == 1 -> "Saved to Gallery"
                    else -> "Saved $saved of ${uris.size} pictures to Gallery"
                }
                Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    /** Hands off to Android's own contact-import flow rather than parsing
     *  and inserting the vCard's fields ourselves — the system already
     *  has a reliable, well-tested handler for this exact file type. */
    private fun importVcard(message: Message) {
        val uri = message.vcardUri?.let { android.net.Uri.parse(it) } ?: return
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "text/x-vcard")
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "No app available to import contacts", Toast.LENGTH_SHORT).show()
        }
    }

    private fun translateMessage(message: Message) {
        if (message.body.isBlank()) {
            Toast.makeText(this, "Nothing to translate", Toast.LENGTH_SHORT).show()
            return
        }
        val progress = AlertDialog.Builder(this)
            .setTitle("Translating…")
            .setMessage("Please wait")
            .setCancelable(false)
            .show()
        TranslateHelper.translateToEnglish(
            this,
            message.body,
            onResult = { translated ->
                progress.dismiss()
                AlertDialog.Builder(this)
                    .setTitle("Translation")
                    .setMessage(translated)
                    .setPositiveButton("Copy") { _, _ ->
                        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("translation", translated))
                        Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Close", null)
                    .show()
            },
            onError = { errorMsg ->
                progress.dismiss()
                Toast.makeText(this, errorMsg, Toast.LENGTH_LONG).show()
            }
        )
    }

    /** The left softkey's label while a message is selected: the
     *  magnifying glass (ic_search) and "Search". */
    private fun searchSoftkeyLabel(): CharSequence {
        val label = android.text.SpannableString("  Search")
        androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_search)?.mutate()?.let { icon ->
            val size = (softLeftLabel.textSize * 1.1f).toInt()
            icon.setBounds(0, 0, size, size)
            icon.setTint(softLeftLabel.currentTextColor)
            label.setSpan(
                android.text.style.ImageSpan(icon, android.text.style.DynamicDrawableSpan.ALIGN_BOTTOM),
                0, 1, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return label
    }

    private fun copyMessageText(message: Message) {
        if (message.body.isBlank()) {
            Toast.makeText(this, "No text to copy", Toast.LENGTH_SHORT).show()
            return
        }
        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("message", message.body))
        Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
    }

    /** Waits for this screen to have focus again (ClipboardPaste) —
     *  Android won't hand the clipboard over while the menu is closing. */
    private fun pasteFromClipboard() {
        ClipboardPaste.request(this) { text -> inputController.appendVoiceResult(text) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) ClipboardPaste.onWindowFocus(this)
    }

    /**
     * Sends [message] (text and attachments) again to this conversation,
     * as a new message. The text goes as it was, signature included. A
     * failed message's old copy is removed, so it isn't shown twice.
     */
    private fun resendMessage(message: Message) {
        AlertDialog.Builder(this)
            .setTitle("Resend?")
            .setMessage("Send this message again?")
            .setPositiveButton("Resend") { _, _ ->
                Thread {
                    val attachments = resendAttachments(message)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (message.body.isBlank() && attachments.isEmpty()) {
                            Toast.makeText(this, "Nothing to resend", Toast.LENGTH_SHORT).show()
                            return@runOnUiThread
                        }
                        exitSelectionMode()
                        stickAfterSend = true
                        PendingSends.send(
                            this, threadId, address.split(","), message.body, attachments,
                            onDone = { error ->
                                if (error != null) {
                                    if (!isFinishing && !isDestroyed) Toast.makeText(this, error, Toast.LENGTH_LONG).show()
                                } else if (message.sendStatus == "failed") {
                                    removeRow(message)
                                }
                            }
                        )
                    }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** The attachments [message] carried, ready to send again. */
    private fun resendAttachments(message: Message): List<OutgoingAttachment> {
        val found = LinkedHashMap<String, String>() // uri -> fallback type
        message.imageUris.forEach { found[it] = "image/jpeg" }
        message.imageUri?.let { found.putIfAbsent(it, "image/jpeg") }
        message.videoUri?.let { found[it] = "video/mp4" }
        message.audioUri?.let { found[it] = "audio/mp4" }
        message.vcardUri?.let { found[it] = "text/x-vcard" }
        message.fileUri?.let { found[it] = message.fileMime ?: "application/octet-stream" }
        return found.mapNotNull { (uri, mime) ->
            try {
                OutgoingAttachment.fromUri(this, Uri.parse(uri), mime)
            } catch (e: Exception) {
                android.util.Log.w("TurboTextSend", "couldn't reattach $uri", e)
                null
            }
        }
    }

    /** Deletes a failed message's own row once its resend went out. */
    private fun removeRow(message: Message) {
        Thread {
            try {
                val table = if (message.isMms) "mms" else "sms"
                contentResolver.delete(Uri.parse("content://$table/${message.id}"), null, null)
                MessageCache.remove(threadId)
                MessageEvents.changed(threadId)
            } catch (e: Exception) {
                android.util.Log.w("TurboTextSend", "couldn't remove the failed copy", e)
            }
        }.start()
    }

    private fun forwardMessage(message: Message) {
        val intent = android.content.Intent(this, ComposeActivity::class.java).apply {
            if (message.body.isNotEmpty()) putExtra("prefillText", message.body)
            val (uri, mime) = when {
                message.imageUri != null -> message.imageUri to "image/jpeg"
                message.videoUri != null -> message.videoUri to "video/mp4"
                message.audioUri != null -> message.audioUri to "audio/mp4"
                message.vcardUri != null -> message.vcardUri to "text/x-vcard"
                message.fileUri != null -> message.fileUri to (message.fileMime ?: "application/octet-stream")
                else -> null to null
            }
            if (uri != null) {
                putExtra(ComposeActivity.EXTRA_PREFILL_ATTACHMENT_URI, uri)
                putExtra(ComposeActivity.EXTRA_PREFILL_ATTACHMENT_MIME, mime)
            }
        }
        startActivity(intent)
    }

    private fun showMessageDetails(message: Message) {
        val dateStr = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(message.date))
        val direction = if (message.isOutgoing) "Sent by you" else "Received"
        val type = if (message.isMms) "Picture message (MMS)" else "Text message (SMS)"
        // "Delivered time" isn't shown here — TurboText doesn't currently
        // track SMS delivery confirmation, so there's nothing real to show
        // for it yet.
        val details = "Type: $type\n$direction\nDate: $dateStr"
        AlertDialog.Builder(this)
            .setTitle("Message Details")
            .setMessage(details)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun moveMessageToTrash(message: Message) {
        AlertDialog.Builder(this)
            .setTitle("Move to Trash?")
            .setMessage("This message will be moved to the trash.")
            .setPositiveButton("Move to Trash") { _, _ ->
                TrashHelper.trash(this, message)
                exitSelectionMode()
                loadMessages()
                Toast.makeText(this, "Moved to trash", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** ~3/4 inch of scroll per D-pad press, used only as a fallback for
     *  messages taller than one inch (see below) — regardless of screen
     *  density. 0.75in = 120dp (since 1dp = 1/160in), converted to
     *  pixels here. */
    private fun scrollStepPx(): Int = (120 * resources.displayMetrics.density).toInt()

    private fun oneInchPx(): Int = (160 * resources.displayMetrics.density).toInt()

    /** After a ¾" scroll step (used for tall messages, below), whatever
     *  message lands at/nearest the vertical center becomes selected —
     *  clamped to move at most one message per press, so a cluster of
     *  short messages doesn't get skipped over within a single step. */
    private fun updateSelectionToMiddleVisible() {
        if (messageAdapter.hasLoadMoreRow() && !messageList.canScrollVertically(-1)) {
            selectedMessageIndex = 0
            messageAdapter.setSelectedPosition(0)
            return
        }
        val viewportCenter = messageList.height / 2
        var closestPosition: Int? = null
        var closestDistance = Int.MAX_VALUE
        for (i in 0 until messageList.childCount) {
            val child = messageList.getChildAt(i) ?: continue
            val childCenter = (child.top + child.bottom) / 2
            val distance = kotlin.math.abs(childCenter - viewportCenter)
            if (distance < closestDistance) {
                closestDistance = distance
                closestPosition = messageList.getChildAdapterPosition(child)
            }
        }
        val naturalPos = closestPosition
        if (naturalPos != null && naturalPos != RecyclerView.NO_POSITION) {
            val current = selectedMessageIndex ?: naturalPos
            val pos = when {
                naturalPos > current -> (current + 1).coerceAtMost(naturalPos)
                naturalPos < current -> (current - 1).coerceAtLeast(naturalPos)
                else -> naturalPos
            }
            selectedMessageIndex = pos
            messageAdapter.setSelectedPosition(pos)
        }
    }

    /** Moves selection exactly one message in [direction] (-1 = up/older,
     *  +1 = down/newer) — guaranteed, no skipping. If that next message
     *  is a normal size (one inch or shorter), it jumps straight to
     *  showing it fully in one step. Only a message taller than that
     *  falls back to the old ¾"-at-a-time scroll, so reading through a
     *  long message still takes several presses instead of jumping
     *  straight past it. Returns false if there's nowhere further to go
     *  in that direction. */
    private fun stepSelection(direction: Int): Boolean {
        val maxIndex = messageAdapter.itemCount - 1
        // The list may have shrunk under the selection (a reaction folded
        // away, a Sending bubble replaced): keep it on a real row.
        val current = (selectedMessageIndex ?: return false).coerceAtMost(maxIndex)
        if (current < 0) return false
        val targetIndex = current + direction

        val lm = messageList.layoutManager as LinearLayoutManager

        if (targetIndex < 0 || targetIndex > maxIndex) {
            // No further message in this direction — but if the edge-most
            // message is taller than the screen and still clipped the way
            // we're trying to move, keep scrolling *within* it so its very
            // top (or bottom) can still be reached. This is what lets the
            // first line of a long opening message scroll fully into view.
            val view = lm.findViewByPosition(current) ?: return false
            // Only while the list can still move that way: at the very end
            // a bubble's edge (reaction badge, time line) can sit a few
            // pixels past the bottom, and scrolling by nothing kept Down
            // from ever reaching the compose box.
            if (!messageList.canScrollVertically(direction)) return false
            if (direction < 0 && view.top < 0) {
                messageList.scrollBy(0, maxOf(direction * scrollStepPx(), view.top))
                return true
            }
            if (direction > 0 && view.bottom > messageList.height) {
                messageList.scrollBy(0, minOf(direction * scrollStepPx(), view.bottom - messageList.height))
                return true
            }
            return false
        }

        val targetView = lm.findViewByPosition(targetIndex)

        if (targetView != null && targetView.height <= oneInchPx()) {
            selectedMessageIndex = targetIndex
            messageAdapter.setSelectedPosition(targetIndex)
            messageList.scrollToPosition(targetIndex)
        } else if (!messageList.canScrollVertically(direction)) {
            // Can't scroll any further: go straight to it, so the key
            // always does something.
            selectedMessageIndex = targetIndex
            messageAdapter.setSelectedPosition(targetIndex)
            messageList.scrollToPosition(targetIndex)
        } else {
            // Tall message (or not yet measured, which we treat the same
            // way defensively) — scroll toward it gradually instead of
            // jumping, same as before.
            messageList.scrollBy(0, direction * scrollStepPx())
            updateSelectionToMiddleVisible()
        }
        return true
    }

    private fun exitSelectionMode() {
        endSearch()
        selectedMessageIndex = null
        messageAdapter.setSelectedPosition(null)
        inputController.startCursorBlink()
        setComposeAreaVisible(true)
        composeText.post { composeText.requestFocus() }
    }

    /** Collapsing the compose box while browsing frees up real screen
     *  space for the message list — this phone's screen is small enough
     *  that the compose box was hiding some shorter messages entirely.
     *  suggestionsBar/attachmentIndicator/listeningIndicator aren't
     *  touched here since they already have their own state-driven
     *  visibility that will resolve correctly once compose mode returns. */
    private fun setComposeAreaVisible(visible: Boolean) {
        val vis = if (visible) View.VISIBLE else View.GONE
        composeText.visibility = vis
        // The left softkey: the typing mode while composing, Search while
        // a message is selected.
        softLeftLabel.text = if (visible) inputController.currentLabel() else searchSoftkeyLabel()
    }

    /** While a message (or the Load More row) is selected, only these
     *  specific keys do anything — everything else is swallowed so a
     *  stray keypress can't accidentally start typing into the compose
     *  box while something is visibly selected. */
    private fun handleSelectionModeKey(event: KeyEvent): Boolean {
        val index = selectedMessageIndex ?: return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (searchQuery != null) stepSearch(older = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT)
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                stepSelection(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (!stepSelection(1)) exitSelectionMode()
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                // Acted on at release: a short press opens the message, a
                // long one (held until the key repeats) opens React, or
                // copies the text of one that can't be reacted to.
                if (event.repeatCount == 0) {
                    okLongPressed = false
                } else if (!okLongPressed) {
                    okLongPressed = true
                    selectedMessage(index)?.let { if (canReact(it)) showReactionPicker(it) else copyMessageText(it) }
                }
                return true
            }
            KeyEvent.KEYCODE_SOFT_LEFT -> {
                askSearch()
                return true
            }
            KeyEvent.KEYCODE_SOFT_RIGHT -> {
                showOptions()
                return true
            }
            KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_BACK -> {
                // Clear first ends a search, back to typing.
                if (searchQuery != null) exitSelectionMode() else finish()
                return true
            }
            else -> return true
        }
    }

    /** OK was held long enough to copy (handleSelectionModeKey); its
     *  release then does nothing more. */
    private var okLongPressed = false
    private var pressedOkInSelection = false

    /** OK released on a selected message: open it, unless it was held. */
    private fun onSelectionOkReleased(): Boolean {
        val index = selectedMessageIndex ?: return false
        if (okLongPressed) {
            okLongPressed = false
            return true
        }
        activateSelectedMessage(index)
        return true
    }

    private fun selectedMessage(adapterIndex: Int): Message? {
        val realIndex = if (messageAdapter.hasLoadMoreRow()) adapterIndex - 1 else adapterIndex
        return messageAdapter.currentItems().getOrNull(realIndex)
    }

    /** Center-key ("OK") on a focused message: do the obvious thing for
     *  its type rather than making the user open the Options menu —
     *  play/stop a voice message, open a picture full screen, import a
     *  contact card. A plain text message falls back to the Options menu. */
    private fun activateSelectedMessage(adapterIndex: Int) {
        if (adapterIndex == 0 && messageAdapter.hasLoadMoreRow()) {
            loadOlder()
            return
        }
        val realIndex = if (messageAdapter.hasLoadMoreRow()) adapterIndex - 1 else adapterIndex
        val message = messageAdapter.currentItems().getOrNull(realIndex) ?: return
        when {
            message.audioUri != null -> toggleVoiceMessage(message)
            message.imageUri != null -> openImages(message.imageUris, message)
            message.videoUri != null -> openMediaViewer(message.videoUri, "video/*", message)
            message.fileUri != null -> openFile(message)
            message.mmsDownloadPending -> downloadPendingMms(message)
            message.vcardUri != null -> importVcard(message)
            else -> showMessageOptions(message)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VIEWER) {
            // React from the picture viewer: find the message as it is now
            // (its reactions may have changed) and send.
            val key = reactingTo
            reactingTo = null
            val emoji = data?.getStringExtra(MediaViewerActivity.EXTRA_REACTION)
            if (resultCode == android.app.Activity.RESULT_OK && key != null && emoji != null) {
                messageAdapter.currentItems().firstOrNull { it.id == key.first && it.isMms == key.second }
                    ?.let { sendReaction(it, emoji) }
            }
            return
        }
        picker.handleResult(requestCode, resultCode, data)
    }

    // ---- Search Messages ----

    /** The words being searched for, and the matching messages' ids,
     *  newest first; [searchAt] is the one shown. Null when not searching. */
    private var searchQuery: String? = null
    private var searchMatches: List<Long> = emptyList()
    private var searchAt = 0

    /** The small search box over the conversation (SearchBoxDialog). */
    private fun askSearch() {
        SearchBoxDialog(this, searchQuery ?: "") { query -> startSearch(query) }.show()
    }

    /** Finds [query] in this conversation's messages (any case) and jumps
     *  to the newest one; Left/Right then step to older/newer matches. */
    private fun startSearch(query: String) {
        // The whole history, not only what's on screen: a conversation
        // first shows its newest messages while the rest loads.
        if (MessageCache.get(threadId) == null) {
            Toast.makeText(this, "Searching…", Toast.LENGTH_SHORT).show()
            Thread {
                val full = repo.getMessages(threadId)
                MessageCache.put(threadId, full)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    showMessages(full)
                    if (MessageCache.get(threadId) != null) startSearch(query)
                }
            }.start()
            return
        }
        val items = messageAdapter.currentItems()
        val matches = MessageSearch.matches(items, query)
        if (matches.isEmpty()) {
            endSearch()
            Toast.makeText(this, "No messages with \"$query\"", Toast.LENGTH_SHORT).show()
            return
        }
        searchQuery = query
        searchMatches = matches
        searchAt = 0
        messageAdapter.searchWords = MessageSearch.words(query)
        showSearchMatch()
    }

    /** Selects and scrolls to match [searchAt], and says which it is. */
    private fun showSearchMatch() {
        val id = searchMatches.getOrNull(searchAt) ?: return
        val real = messageAdapter.currentItems().indexOfFirst { it.id == id }
        if (real < 0) return
        val position = if (messageAdapter.hasLoadMoreRow()) real + 1 else real
        inputController.stopCursorBlink()
        setComposeAreaVisible(false)
        selectedMessageIndex = position
        messageAdapter.setSelectedPosition(position)
        messageList.scrollToPosition(position)
        listeningIndicator.text = searchLine()
        listeningIndicator.visibility = View.VISIBLE
    }

    /** Left (older) / Right (newer) while a search is showing. */
    private fun stepSearch(older: Boolean) {
        if (searchMatches.isEmpty()) return
        val next = if (older) searchAt + 1 else searchAt - 1
        if (next !in searchMatches.indices) {
            Toast.makeText(this, if (older) "No older matches" else "No newer matches", Toast.LENGTH_SHORT).show()
            return
        }
        searchAt = next
        showSearchMatch()
    }

    /** The line under the messages: the magnifying glass (ic_search),
     *  then '"dinner"  2 of 5', and '◀ older   newer ▶' under it. */
    private fun searchLine(): CharSequence {
        // Two lines, so the keys' hint never wraps in the middle.
        val text = "  \"$searchQuery\"  ${searchAt + 1} of ${searchMatches.size}\n◀ older      newer ▶"
        val line = android.text.SpannableString(text)
        androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_search)?.mutate()?.let { icon ->
            val size = (listeningIndicator.textSize * 1.1f).toInt()
            icon.setBounds(0, 0, size, size)
            icon.setTint(ThemeHelper.getCurrentTheme(this).accent)
            line.setSpan(
                android.text.style.ImageSpan(icon, android.text.style.DynamicDrawableSpan.ALIGN_BOTTOM),
                0, 1, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return line
    }

    private fun endSearch() {
        if (searchQuery == null) return
        searchQuery = null
        searchMatches = emptyList()
        messageAdapter.searchWords = emptyList()
        listeningIndicator.visibility = View.GONE
    }

    private fun sendCurrentMessage() {
        // A word still showing as a T9 suggestion goes out as shown, as if
        // OK had been pressed first.
        inputController.confirmPending()
        val typed = inputController.currentText().trim()
        val body = SettingsHelper.applySignature(this, typed)
        val toSend = attachments.items

        if (body.isEmpty() && toSend.isEmpty()) {
            Toast.makeText(this, "Nothing to send", Toast.LENGTH_SHORT).show()
            return
        }

        inputController.setText("")
        attachments.clear()
        DraftHelper.clearDraft(this, address)

        // A group thread's address is every member, comma-joined — the
        // reply goes to all of them as one group MMS.
        val recipients = address.split(",")
        if (toSend.isNotEmpty()) {
            listeningIndicator.text = if (toSend.any { it.isVideo }) "Compressing video…" else "Preparing attachment…"
            listeningIndicator.visibility = View.VISIBLE
        }
        stickAfterSend = true
        // Shows a "Sending" bubble straight away; MessageEvents refreshes
        // it to Sent/Delivered (or Failed) as the receivers hear back.
        PendingSends.send(
            this, threadId, recipients, body, toSend,
            onStatus = { status ->
                if (!isFinishing && !isDestroyed) {
                    listeningIndicator.text = status
                    listeningIndicator.visibility = View.VISIBLE
                }
            },
            onDone = { error ->
                if (!isFinishing && !isDestroyed) {
                    if (toSend.isNotEmpty()) listeningIndicator.visibility = View.GONE
                    if (error != null) {
                        // Nothing went out — put the message back so it isn't lost.
                        Toast.makeText(this, error, Toast.LENGTH_LONG).show()
                        restoreFailedSends()
                    }
                }
            }
        )
    }

    /** Options > Schedule Send: the typed message (and attachments) goes out
     *  on a chosen day and time, at most a week ahead (ScheduledSends). */
    private fun scheduleCurrentMessage() {
        inputController.confirmPending()
        val body = SettingsHelper.applySignature(this, inputController.currentText().trim())
        val toSchedule = attachments.items
        if (body.isEmpty() && toSchedule.isEmpty()) {
            Toast.makeText(this, "Write a message first", Toast.LENGTH_SHORT).show()
            return
        }
        pickSendTime(null) { at ->
            inputController.setText("")
            attachments.clear()
            DraftHelper.clearDraft(this, address)
            val app = applicationContext
            Thread {
                val entry = ScheduledSends.schedule(app, threadId, address.split(","), body, toSchedule, at)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (entry == null) {
                        // Couldn't keep an attachment: put it all back.
                        inputController.setText(body)
                        attachments.restore(toSchedule)
                        Toast.makeText(this, "Couldn't schedule that message", Toast.LENGTH_LONG).show()
                    } else {
                        stickAfterSend = true
                        Toast.makeText(this, "Will send ${ScheduleLabels.whenText(at)}", Toast.LENGTH_SHORT).show()
                        loadMessages()
                    }
                }
            }.start()
        }
    }

    /** Day, then time (SendLaterPicker); [current] preselects them. */
    private fun pickSendTime(current: Long?, onPicked: (Long) -> Unit) =
        SendLaterPicker.pick(this, current, onPicked)

    /** A scheduled bubble's options. */
    private fun showScheduledOptions(message: Message, id: Long) {
        val options = arrayOf("Send Now", "Change Time", "Cancel Scheduled Message", "Copy Text to Clipboard")
        AlertDialog.Builder(this)
            .setTitle("Scheduled ${ScheduleLabels.whenText(message.date)}")
            .setItems(options) { _, which ->
                when (options[which]) {
                    "Send Now" -> {
                        exitSelectionMode()
                        stickAfterSend = true
                        ScheduledSends.send(this, id)
                    }
                    "Change Time" -> pickSendTime(message.date) { at ->
                        ScheduledSends.reschedule(this, id, at)
                        Toast.makeText(this, "Will send ${ScheduleLabels.whenText(at)}", Toast.LENGTH_SHORT).show()
                    }
                    "Cancel Scheduled Message" -> {
                        exitSelectionMode()
                        val entry = ScheduledSends.cancel(this, id) ?: return@setItems
                        // Back in the compose box, to edit or send.
                        if (inputController.currentText().isEmpty()) inputController.setText(entry.body)
                        attachments.restore(entry.attachments.map {
                            OutgoingAttachment(it.mime, it.name, uri = Uri.fromFile(java.io.File(it.path)))
                        })
                    }
                    "Copy Text to Clipboard" -> copyMessageText(message)
                }
            }
            .show()
    }

    /** Puts the text (and attachments) of a send that failed — here or
     *  from New Message — back in the compose box to try again. */
    private fun restoreFailedSends() {
        val failed = PendingSends.takeFailed(threadId).lastOrNull() ?: return
        if (inputController.currentText().isEmpty()) inputController.setText(failed.first)
        attachments.restore(failed.second)
    }

    // dispatchKeyEvent gets first crack at every physical key press, before
    // Android's normal focus system decides who handles it. That guarantees
    // typing/scrolling works no matter what view happens to have focus.

    /** "No voice key. Set it up now? OK = yes" on the status line (TurboType's offer). Lazy, so
     *  it's never built before listeningIndicator is found (AGENTS.md §9). */
    private val setupOffer by lazy {
        VoiceSetupOffer(this, { text ->
            listeningIndicator.text = text
            listeningIndicator.visibility = View.VISIBLE
        }, { listeningIndicator.visibility = View.GONE })
    }

    private val micTaps = MicTaps()
    private var cameraPressed = false

    /** Mic press: hold to dictate; a quick second tap starts an audio message. */
    private fun onMicPressed(event: KeyEvent) {
        if (event.repeatCount != 0) return
        if (micTaps.press(event.eventTime)) {
            listeningIndicator.visibility = View.GONE
            startAudioMemoRecording()
        } else {
            startVoiceRecording()
        }
    }

    private fun onMicReleased(event: KeyEvent) {
        when (micTaps.release(event.eventTime)) {
            MicTaps.Release.TRANSCRIBE -> stopVoiceRecordingAndSend()
            MicTaps.Release.DROP -> {
                voiceHelper.cancelRecording()
                listeningIndicator.visibility = View.GONE
            }
            MicTaps.Release.IGNORE -> {}
        }
    }

    /** Camera key released (its press came here): take a picture. */
    private fun onCameraReleased(event: KeyEvent) {
        if (!cameraPressed) return
        cameraPressed = false
        AppLog.event("Camera", "key ${event.keyCode} (${KeyEvent.keyCodeToString(event.keyCode)}): taking a picture")
        picker.takePhoto()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (isVolumeKey(event.keyCode)) return handleVolumeKey(event)
        if (setupOffer.onKey(event)) return true
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (isRecordingMemo) {
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                    finishAudioMemoRecording()
                }
                return true
            }
            if (selectedMessageIndex != null) {
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) {
                    // Only a release whose press came while a message was
                    // selected opens it (not the release of the OK that
                    // closed a menu over this screen).
                    if (event.repeatCount == 0) pressedOkInSelection = true
                }
                return handleSelectionModeKey(event)
            }
            if (CameraKey.matches(event.keyCode)) {
                if (event.repeatCount == 0) cameraPressed = true
                return true
            }
            when (event.keyCode) {
                // Standard "send" key on basic-phone keypads.
                KeyEvent.KEYCODE_CALL -> {
                    sendCurrentMessage()
                    return true
                }
                KeyEvent.KEYCODE_SOFT_RIGHT -> {
                    showOptions()
                    return true
                }
                KeyEvent.KEYCODE_SOFT_LEFT -> {
                    showModeMenu()
                    return true
                }
                in MicButtonKeyCodes.CODES -> {
                    // Hold to dictate, release to transcribe — key-repeat
                    // events fire while held, so only the first press
                    // counts. Two quick taps start an audio message.
                    onMicPressed(event)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    // While a word is mid-composition, Up/Down move the
                    // suggestion highlight. Otherwise Up moves the cursor
                    // up a line within whatever's typed so far — and only
                    // once there's no line above to go to does it exit the
                    // compose box into message selection, landing directly
                    // on the newest message (the one right above the
                    // compose box, likely already visible once it
                    // collapses).
                    if (inputController.hasPendingWord()) {
                        inputController.onKeyDown(event.keyCode, event)
                    } else if (!inputController.moveCursorLineUp()) {
                        if (messageAdapter.itemCount > 0) {
                            inputController.stopCursorBlink()
                            setComposeAreaVisible(false)
                            val lastIndex = messageAdapter.itemCount - 1
                            selectedMessageIndex = lastIndex
                            messageAdapter.setSelectedPosition(lastIndex)
                            messageList.scrollToPosition(lastIndex)
                        }
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (inputController.hasPendingWord()) {
                        inputController.onKeyDown(event.keyCode, event)
                    } else {
                        inputController.moveCursorLineDown()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_BACK -> {
                    // Backing the cursor all the way to the start and
                    // pressing Clear again exits (saving whatever's typed
                    // as a draft, via onPause) — you don't have to delete
                    // everything character by character first. Handling
                    // BACK the same as DEL here because on this phone the
                    // physical Clear key sends KEYCODE_BACK, not KEYCODE_DEL.
                    // Only a fresh press leaves (TurboType): a held Clear
                    // keeps deleting and stops at the start, rather than
                    // leaving the conversation part way through the hold.
                    if (inputController.isCursorAtStart()) {
                        if (event.repeatCount == 0) finish()
                    } else {
                        inputController.onKeyDown(KeyEvent.KEYCODE_DEL, event)
                    }
                    return true
                }
                else -> {
                    if (inputController.onKeyDown(event.keyCode, event)) return true
                    // Diagnostic: tells us the real keycode of any button
                    // that isn't wired up yet (useful for hardware quirks
                    // like camera/send keys that vary by device).
                    Toast.makeText(this, "Unhandled key: ${KeyEvent.keyCodeToString(event.keyCode)}", Toast.LENGTH_SHORT).show()
                }
            }
        } else if (event.action == KeyEvent.ACTION_UP) {
            if (event.keyCode in MicButtonKeyCodes.CODES) {
                onMicReleased(event)
                return true
            }
            if (CameraKey.matches(event.keyCode)) {
                onCameraReleased(event)
                return true
            }
            if ((event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) &&
                selectedMessageIndex != null && pressedOkInSelection
            ) {
                pressedOkInSelection = false
                return onSelectionOkReleased()
            }
            if (inputController.onKeyUp(event.keyCode)) return true
        }
        return super.dispatchKeyEvent(event)
    }

    /** NotificationHelper.conversationKey for this thread. */
    private fun notificationKey() = NotificationHelper.conversationKey(threadId, address)

    /** Clears this conversation's notification, repeat alert and
     *  outer-screen card. The "couldn't be downloaded" notice goes too:
     *  opening a thread shows any "press OK to download" message there. */
    private fun clearAlerts() {
        NotificationHelper.cancelForConversation(this, notificationKey())
        SoundNotificationHelper.acknowledge(this, notificationKey())
        NotificationHelper.cancelMmsDownloadFailed(this)
    }

    private var messageObserver: android.database.ContentObserver? = null
    private val reloadHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val reloadRunnable = Runnable {
        refreshLatest()
        SoundNotificationHelper.acknowledge(this, notificationKey())
    }

    /** Sends, delivery reports and new messages, straight from this app's
     *  own receivers — see MessageEvents for why the observer below isn't
     *  enough on its own. */
    private val messageEventListener = MessageEvents.Listener { changedThread ->
        if (changedThread == null || changedThread == threadId) {
            // Redraw from memory at once — that's what puts a just-sent
            // "Sending" bubble on screen the moment Send is pressed — then
            // read the newest messages. One event per change, so only a
            // short wait to group a send's few events.
            MessageCache.get(threadId)?.let { showMessages(it) }
            reloadHandler.removeCallbacks(reloadRunnable)
            reloadHandler.postDelayed(reloadRunnable, 100)
        }
    }

    /** The Conversation Background behind the messages
     *  (ConversationWallpaper): a pack picture or a gallery picture,
     *  dimmed with the theme's background so the messages stay readable.
     *  Loaded once the message area has its size. */
    private fun showWallpaper() {
        val image = findViewById<android.widget.ImageView>(R.id.wallpaper)
        val dim = findViewById<View>(R.id.wallpaperDim)
        if (!SettingsHelper.isConversationWallpaper(this)) {
            android.util.Log.i("TurboTextWallpaper", "none: setting off")
            return
        }
        val app = applicationContext
        // Sized from the message list: the picture's own view is hidden
        // (gone) until it has a picture, so it measures 0×0.
        whenSized(findViewById<View>(R.id.messageList)) { w, h ->
            Thread {
                val bitmap = ConversationWallpaper.load(app, threadId, address, w, h)
                val theme = ThemeHelper.getCurrentTheme(app)
                // Dark: 60% of the background over it; Light: 55%.
                val alpha = if (theme.isLight) 0x8C else 0x99
                val contrast = bitmap?.let { contrastMap(it, theme.background, alpha) }
                runOnUiThread {
                    if (isFinishing || isDestroyed || bitmap == null) return@runOnUiThread
                    image.setImageBitmap(bitmap)
                    image.visibility = View.VISIBLE
                    dim.setBackgroundColor((theme.background and 0x00FFFFFF) or (alpha shl 24))
                    dim.visibility = View.VISIBLE
                    messageAdapter.translucentBubbles = true
                    contrast?.let { startTimeContrast(it) }
                }
            }.start()
        }
    }

    /** How bright each part of the dimmed background looks (a small grid). */
    private fun contrastMap(bitmap: android.graphics.Bitmap, dim: Int, alpha: Int): BackgroundContrast? = try {
        val cols = 24
        val rows = 32
        val small = android.graphics.Bitmap.createScaledBitmap(bitmap, cols, rows, true)
        val pixels = IntArray(cols * rows)
        small.getPixels(pixels, 0, cols, 0, 0, cols, rows)
        if (small !== bitmap) small.recycle()
        BackgroundContrast.fromPixels(pixels, cols, rows, dim, alpha)
    } catch (e: Exception) {
        null
    }

    /** Each visible message's time line takes a colour that contrasts
     *  with the part of the background behind it — checked before every
     *  frame (scrolling, new rows), changed only when it differs. */
    private fun startTimeContrast(contrast: BackgroundContrast) {
        val list = messageList
        val shadowRadius = resources.displayMetrics.density
        val rect = android.graphics.Rect()
        list.viewTreeObserver.addOnPreDrawListener {
            for (i in 0 until list.childCount) {
                val row = list.getChildAt(i)
                val time = row.findViewById<TextView>(R.id.bubbleTime) ?: continue
                if (time.visibility != View.VISIBLE || time.width == 0) continue
                time.getDrawingRect(rect)
                list.offsetDescendantRectToMyCoords(time, rect)
                val lum = contrast.brightnessUnder(rect.left, rect.top, rect.right, rect.bottom, list.width, list.height)
                val color = BackgroundContrast.textColorFor(lum)
                if (time.currentTextColor != color) {
                    time.setTextColor(color)
                    time.setShadowLayer(shadowRadius, 0f, 0f, BackgroundContrast.shadowFor(color))
                }
            }
            true
        }
    }

    /** Calls [then] with [view]'s size once it has been laid out. */
    private fun whenSized(view: View, then: (Int, Int) -> Unit) {
        if (view.width > 0 && view.height > 0) {
            then(view.width, view.height)
            return
        }
        view.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (view.width <= 0 || view.height <= 0) return
                view.viewTreeObserver.removeOnGlobalLayoutListener(this)
                then(view.width, view.height)
            }
        })
    }

    /** The avatar left of the name in the top bar, the same image or
     *  coloured initials as this thread's row in the lists (Show Avatars
     *  setting). A group is bound the way getGroupThreads() builds its
     *  row — members in the provider's order, nickname or member names —
     *  so the colour matches; that lookup runs off the main thread. */
    private fun bindTitleAvatar(displayName: String) {
        val avatarView = findViewById<android.widget.ImageView>(R.id.contactAvatar)
        if (!address.contains(',') && !address.contains(';')) {
            AvatarLoader.bind(avatarView, address, displayName)
            return
        }
        val app = applicationContext
        Thread {
            val members = if (threadId > 0) repo.getThreadParticipants(threadId) else emptyList()
            val (groupAddress, groupNames) = if (members.size > 1) {
                members.joinToString(",") to (
                    GroupNicknameHelper.getNickname(app, threadId)
                        ?: members.joinToString(", ") { ContactHelper.lookupName(app, it) ?: it }
                    )
            } else {
                address to displayName
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) AvatarLoader.bind(avatarView, groupAddress, groupNames)
            }
        }.start()
    }

    override fun onResume() {
        super.onResume()
        // Covers both the initial open (onResume always follows onCreate)
        // and returning to an already-open conversation from the
        // background — the ContentObserver below only catches changes
        // that land while it's registered, i.e. while resumed, so a
        // message that arrived while this screen was paused would
        // otherwise sit unseen until some later change happened to fire
        // it. Re-querying here closes that gap the same way MainActivity's
        // onResume already does for the conversation list.
        MessageEvents.addListener(messageEventListener)
        restoreFailedSends()
        loadMessages()
        if (messageObserver == null) {
            messageObserver = object : android.database.ContentObserver(
                android.os.Handler(android.os.Looper.getMainLooper())
            ) {
                override fun onChange(selfChange: Boolean) {
                    super.onChange(selfChange)
                    android.util.Log.i("TurboTextLive", "ContentObserver fired, threadId=$threadId")
                    // A single incoming message can trigger several
                    // separate change notifications in quick succession
                    // (the notification row, then the actual content) —
                    // debounced so that only reloads once per burst.
                    reloadHandler.removeCallbacks(reloadRunnable)
                    reloadHandler.postDelayed(reloadRunnable, 500)
                }
            }
        }
        // Registered on all three — the combined content://mms-sms/
        // authority is what AOSP's own messaging apps watch, but this
        // device's provider has repeatedly turned out to skip standard
        // behaviors elsewhere in this project, so the specific
        // content://sms/ and content://mms/ URIs are also covered as a
        // hedge in case notifications only propagate at that level here.
        contentResolver.registerContentObserver(
            android.net.Uri.parse("content://mms-sms/"), true, messageObserver!!
        )
        contentResolver.registerContentObserver(
            android.provider.Telephony.Sms.CONTENT_URI, true, messageObserver!!
        )
        contentResolver.registerContentObserver(
            android.provider.Telephony.Mms.CONTENT_URI, true, messageObserver!!
        )
    }

    override fun onPause() {
        super.onPause()
        stopVoiceMessagePlayback()
        NotificationHelper.cancelForConversation(this, notificationKey())
        // Leaving the thread: anything that arrived while it was open is
        // read too, so the list doesn't show it bold.
        if (threadId > 0) {
            ConversationListCache.markThreadRead(threadId)
            val id = threadId
            val r = repo
            Thread { r.markThreadRead(id) }.start()
        }
        messageObserver?.let { contentResolver.unregisterContentObserver(it) }
        MessageEvents.removeListener(messageEventListener)
        reloadHandler.removeCallbacks(reloadRunnable)
        inputController.confirmPending()
        val text = inputController.currentText()
        android.util.Log.i("TurboTextDraft", "onPause save: address=\"$address\" ${text.length} chars")
        DraftHelper.saveDraft(this, address, text)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopVoiceMessagePlayback()
        voiceHelper.cancelRecording()
        audioMemoRecorder.cancelRecording()
        inputController.stopCursorBlink()
    }

    /** Plays back a received (or sent) voice-message MMS part straight from
     *  its content:// URI. Only one plays at a time; it's released on
     *  completion and whenever the thread leaves the screen. */
    private var voiceMessagePlayer: android.media.MediaPlayer? = null
    private var voiceMessagePlayingId: Long? = null

    /** Center-key action on a focused voice message: start it, or stop it
     *  if it's the one already playing. */
    private fun toggleVoiceMessage(message: Message) {
        if (voiceMessagePlayingId == message.id) {
            stopVoiceMessagePlayback()
        } else {
            playVoiceMessage(message)
        }
    }

    private fun playVoiceMessage(message: Message) {
        val uriString = message.audioUri ?: return
        stopVoiceMessagePlayback()
        try {
            voiceMessagePlayer = android.media.MediaPlayer().apply {
                setAudioStreamType(android.media.AudioManager.STREAM_MUSIC)
                setDataSource(this@ConversationActivity, Uri.parse(uriString))
                setOnCompletionListener { stopVoiceMessagePlayback() }
                setOnErrorListener { _, what, extra ->
                    android.util.Log.w("TurboTextAttach", "voice message playback error what=$what extra=$extra")
                    runOnUiThread { Toast.makeText(this@ConversationActivity, "Couldn't play voice message", Toast.LENGTH_SHORT).show() }
                    stopVoiceMessagePlayback()
                    true
                }
                prepare()
                start()
            }
            // The volume keys now change this playback's volume.
            volumeControlStream = android.media.AudioManager.STREAM_MUSIC
            voiceMessagePlayingId = message.id
            messageAdapter.setPlayingAudioId(message.id)
        } catch (e: Exception) {
            android.util.Log.w("TurboTextAttach", "failed to play voice message", e)
            Toast.makeText(this, "Couldn't play voice message", Toast.LENGTH_SHORT).show()
            stopVoiceMessagePlayback()
        }
    }

    private fun isVolumeKey(code: Int) = code == KeyEvent.KEYCODE_VOLUME_UP ||
        code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_MUTE

    /** Volume keys: while a recording plays they change its volume (the
     *  phone's volume bar shows); otherwise they act as they do anywhere.
     *  The screen's own key handling used to swallow them. */
    private fun handleVolumeKey(event: KeyEvent): Boolean {
        val player = voiceMessagePlayer
        val playing = try { player?.isPlaying == true } catch (e: Exception) { false }
        if (!playing) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN) {
            val direction = when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> android.media.AudioManager.ADJUST_RAISE
                KeyEvent.KEYCODE_VOLUME_DOWN -> android.media.AudioManager.ADJUST_LOWER
                else -> android.media.AudioManager.ADJUST_TOGGLE_MUTE
            }
            getSystemService(android.media.AudioManager::class.java)?.adjustStreamVolume(
                android.media.AudioManager.STREAM_MUSIC, direction, android.media.AudioManager.FLAG_SHOW_UI
            )
        }
        return true
    }

    private fun stopVoiceMessagePlayback() {
        voiceMessagePlayer?.let {
            try {
                it.stop()
            } catch (_: Exception) {
            }
            it.release()
        }
        voiceMessagePlayer = null
        volumeControlStream = android.media.AudioManager.USE_DEFAULT_STREAM_TYPE
        voiceMessagePlayingId = null
        messageAdapter.setPlayingAudioId(null)
    }

    private fun saveAttachmentToPhone(message: Message) {
        val (uri, mime) = when {
            message.videoUri != null -> message.videoUri to "video/mp4"
            message.fileUri != null -> message.fileUri to message.fileMime
            message.audioUri != null -> message.audioUri to null
            else -> return
        }
        Thread {
            val ok = MediaSaver.save(this, Uri.parse(uri), mime)
            runOnUiThread {
                Toast.makeText(this, if (ok) "Saved to phone" else "Couldn't save", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    /** Asks the phone's MMS service to fetch a message we only have the
     *  carrier's notice for (an earlier download failed). When it lands,
     *  LibraryMmsReceivedReceiver saves it and the thread refreshes. */
    private fun downloadPendingMms(message: Message) {
        Thread {
            // Already downloaded (a leftover notice)? Just clear it.
            repo.removeStaleMmsNotices()
            if (!repo.mmsRowExists(message.id)) {
                runOnUiThread { if (!isFinishing && !isDestroyed) loadMessages() }
                return@Thread
            }
            val info = repo.mmsDownloadInfo(message.id)
            runOnUiThread {
                if (info == null) {
                    Toast.makeText(this, "Can't download this one — the carrier's link is missing", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                try {
                    com.android.mms.transaction.DownloadManager.getInstance().downloadMultimediaMessage(
                        applicationContext, info.location, info.transactionId,
                        Uri.withAppendedPath(android.provider.Telephony.Mms.CONTENT_URI, message.id.toString()),
                        false, info.subId
                    )
                    Toast.makeText(this, "Downloading…", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    android.util.Log.w("TurboTextMms", "manual MMS download failed to start", e)
                    Toast.makeText(this, "Couldn't start the download", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    /** Hands a document attachment to whatever app on the phone opens
     *  that type (PDF viewer, etc.). */
    private fun openFile(message: Message) {
        val uri = message.fileUri ?: return
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(uri), message.fileMime ?: "*/*")
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "No app on this phone opens ${message.fileMime ?: "this file"} — try Save to Phone", Toast.LENGTH_LONG).show()
        }
    }

    /** Center-key action on a focused picture/video message — opens it
     *  full screen (zoom or play with OK, save with the right softkey). */
    private fun openMediaViewer(uri: String, mime: String, message: Message? = null) {
        val intent = android.content.Intent(this, MediaViewerActivity::class.java)
            .putExtra(MediaViewerActivity.EXTRA_URI, uri)
            .putExtra(MediaViewerActivity.EXTRA_MIME, mime)
        startViewer(intent, message)
    }

    /** Opens the viewer; for a message it can be reacted to, its Options
     *  offer React, and the chosen emoji comes back in onActivityResult. */
    private fun startViewer(intent: android.content.Intent, message: Message?) {
        if (message != null && canReact(message)) {
            reactingTo = message.id to message.isMms
            // The same React list as in the conversation (names looked up now:
            // only a few contacts, and only when there are reactions).
            val rows = reactionRows(this, message)
            intent.putExtra(MediaViewerActivity.EXTRA_CAN_REACT, true)
            intent.putExtra(MediaViewerActivity.EXTRA_ROW_LABELS, rows.map { it.label }.toTypedArray())
            intent.putExtra(MediaViewerActivity.EXTRA_ROW_EMOJI, rows.map { it.emoji.orEmpty() }.toTypedArray())
            startActivityForResult(intent, REQ_VIEWER)
        } else {
            startActivity(intent)
        }
    }

    /** A message's pictures, full screen — Left/Right steps through them
     *  when there's more than one. */
    private fun openImages(uris: List<String>, message: Message? = null) {
        startViewer(
            android.content.Intent(this, MediaViewerActivity::class.java)
                .putExtra(MediaViewerActivity.EXTRA_URI, uris.first())
                .putExtra(MediaViewerActivity.EXTRA_MIME, "image/*")
                .putExtra(MediaViewerActivity.EXTRA_IMAGE_URIS, uris.toTypedArray()),
            message
        )
    }

    // ---- Reactions ----

    /** The message whose picture is open in the viewer (id, isMms). */
    private var reactingTo: Pair<Long, Boolean>? = null

    private val REQ_VIEWER = 7301

    /** Sent and received messages that are really in the phone (not on
     *  their way out or scheduled) can be reacted to. */
    private fun canReact(message: Message): Boolean =
        SettingsHelper.isShowReactions(this) && message.id >= 0 &&
            ScheduledSends.idForBubble(message) == null &&
            message.sendStatus !in setOf("sending", "waiting", "failed") &&
            !message.mmsDownloadPending && !message.isUnretrievedMms

    /** React: who reacted with what (contact names; picking someone
     *  else's adds the same, +1), then the emoji to react with. The one
     *  already sent is marked ✓, and picking it again takes it back. */
    private fun showReactionPicker(message: Message) {
        val app = applicationContext
        Thread {
            val rows = reactionRows(app, message)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                AlertDialog.Builder(this)
                    .setTitle("React")
                    .setItems(rows.map { it.label }.toTypedArray()) { _, which ->
                        rows[which].emoji?.let { sendReaction(message, it) }
                    }
                    .show()
            }
        }.start()
    }

    /** The React list's rows for [message], with senders as contact
     *  names. Off the main thread (contact look-ups). */
    private fun reactionRows(context: android.content.Context, message: Message): List<ReactionDisplay.Row> =
        ReactionDisplay.rows(
            message.reactions,
            name = { who ->
                if (who.any { it.isLetter() }) who
                else ContactHelper.lookupName(context, who) ?: ContactIndex.formatNumber(who)
            },
            recent = EmojiUsage.recent(context),
            canDraw = EmojiUsage::drawable
        )

    /** Sends the reaction as a text ("👍 to “Hi”", or "Removed 👍 from
     *  “Hi”" to take it back), the way Google Messages does: iPhones and
     *  Android phones show it as a reaction. It goes through the normal
     *  send path, so it gets Sending / Sent / Failed like any message. */
    private fun sendReaction(message: Message, emoji: String) {
        val body = MessageReactions.composeFor(message, emoji)
        // Counts as a use, so it moves up the Recent emoji.
        if (!body.startsWith("Removed")) EmojiUsage.recordUse(this, emoji)
        AppLog.event("Reaction", "${if (body.startsWith("Removed")) "removing" else "sending"} $emoji on ${message.id}")
        PendingSends.send(
            this, threadId, address.split(","), body, emptyList(),
            onDone = { error ->
                if (error != null && !isFinishing && !isDestroyed) Toast.makeText(this, error, Toast.LENGTH_LONG).show()
            }
        )
    }
}
