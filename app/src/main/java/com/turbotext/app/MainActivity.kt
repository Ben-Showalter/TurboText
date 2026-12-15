package com.turbotext.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView

class MainActivity : AppCompatActivity() {

    private lateinit var repo: SmsRepository
    private lateinit var adapter: ConversationAdapter
    private lateinit var list: RecyclerView
    private var focusedConversation: Conversation? = null

    // Keeps the list live while it's on screen — without this, a message
    // (or an MMS download finishing) after the list loaded only showed up
    // after leaving and coming back. Same debounced-observer approach as
    // ConversationActivity's thread view.
    private val reloadHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val reloadRunnable = Runnable {
        if (isFinishing || isDestroyed) return@Runnable
        refreshConversations()
        updateGroupsLabel()
    }
    private val messageObserver = object : android.database.ContentObserver(reloadHandler) {
        override fun onChange(selfChange: Boolean) {
            // One incoming message fires several notifications in a row
            // (row insert, then parts/thread updates) — reload once per
            // burst rather than once per notification.
            reloadHandler.removeCallbacks(reloadRunnable)
            reloadHandler.postDelayed(reloadRunnable, 800)
        }
    }
    private var observerRegistered = false

    /** A text just arrived (SmsDeliverReceiver already moved its conversation up in
     *  ConversationListCache): show that at once; the observer's full re-read follows. */
    private var lastEventList: List<Conversation>? = null
    private val listEvents = MessageEvents.Listener {
        if (isFinishing || isDestroyed) return@Listener
        val cached = ConversationListCache.get() ?: return@Listener
        if (cached == lastEventList) return@Listener
        lastEventList = cached
        adapter.update(cached, this)
    }

    // WRITE_EXTERNAL_STORAGE is declared in the manifest with
    // maxSdkVersion="28" (READ_EXTERNAL_STORAGE now goes to 32, but only
    // the picture picker asks for it there — MediaPickerActivity)
    // (scoped storage replaces them from API 29 on —
    // see MANAGE_EXTERNAL_STORAGE, requested separately via
    // NotificationSettingsActivity, for the one place this app still
    // needs broad storage access on newer versions). Above that level the
    // OS never grants them to the app at all, so checkSelfPermission
    // returns DENIED for these two forever — including them in the
    // unconditional list below made hasAllPermissions() permanently false
    // on API 29+ devices (confirmed on a Kyocera E4811/Android 10), which
    // meant refreshConversations() never ran and the conversation list
    // silently never populated, regardless of what's actually in SMS.
    private val requiredPermissions = arrayOf(
        Manifest.permission.READ_SMS,
        Manifest.permission.SEND_SMS,
        Manifest.permission.RECEIVE_SMS,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.READ_PHONE_STATE
    ) + if (android.os.Build.VERSION.SDK_INT <= android.os.Build.VERSION_CODES.P) {
        arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE)
    } else {
        emptyArray()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        ThemeHelper.apply(this)
        repo = SmsRepository(this)

        list = findViewById(R.id.conversationList)
        list.setUpForDpad()
        // Without this, the RecyclerView container itself is a valid focus
        // target — descendantFocusability="afterDescendants" only affects
        // search order *within* it. Returning from a thread (window focus
        // restored before row 0 is bound) could land default focus on the
        // list container itself, which ConversationAdapter's `findFocus()
        // == null` check then reads as "something's already focused" and
        // skips handing focus to row 0 — visually the whole list gets the
        // default highlight instead of just the top conversation.
        list.isFocusable = false
        list.isFocusableInTouchMode = false
        adapter = ConversationAdapter(
            emptyList(),
            onSelected = { convo -> openThread(convo) },
            onFocusChanged = { convo -> focusedConversation = convo }
        )
        list.adapter = adapter

        findViewById<android.widget.TextView>(R.id.softLeftLabel).setOnClickListener { startNewMessage() }
        findViewById<android.widget.TextView>(R.id.softRightLabel).setOnClickListener { showOptions() }

        ensurePermissions()
    }

    override fun onResume() {
        super.onResume()
        // Drops the old Groq key copy and trusted number (cheap, harmless to repeat).
        com.turbotext.app.voice.VoiceSettings.forgetGroqSettings(this)
        // One voice setup for all the Turbo apps: copy a newer one, and follow the MDM's.
        com.turbotext.app.voice.KeyShare.syncAsync(this)
        // The Background Helper may have just been turned on or off.
        BackgroundHost.ensureRunning(this)
        if (hasAllPermissions()) {
            refreshConversations()
            updateGroupsLabel()
            registerMessageObserver()
            // Not while a setup prompt is up — the two dialogs would stack.
            if (setupDialog?.isShowing != true) maybeCheckForUpdate()
        }
    }

    /** Checks GitHub for a newer release about once a week (this screen
     *  resumes constantly, so no background scheduler is needed) and, if
     *  there is one, asks whether to install it. Only runs once permissions
     *  are granted, so it never stacks on top of the first-launch prompts.
     *  Advanced settings has a manual "Check for Updates" too. */
    private fun maybeCheckForUpdate() {
        val now = System.currentTimeMillis()
        val last = SettingsHelper.getLastUpdateCheckAt(this)
        // A last-check time in the future means the clock was turned back; check anyway.
        if (now - last in 0 until UpdateChecker.CHECK_INTERVAL_MS) return
        // Recorded up front so resumes while the check is in flight don't start another.
        SettingsHelper.setLastUpdateCheckAt(this, now)
        UpdatePrompt.fetch(this) { result ->
            result.onFailure {
                // Offline or rate-limited: try again in a day rather than a week.
                SettingsHelper.setLastUpdateCheckAt(
                    this, now - UpdateChecker.CHECK_INTERVAL_MS + UpdateChecker.RETRY_AFTER_FAILURE_MS
                )
            }
            val release = result.getOrNull() ?: return@fetch
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                UpdatePrompt.show(this, release)
            } else {
                // Left this screen mid-check; ask on the next resume instead.
                SettingsHelper.setLastUpdateCheckAt(this, 0L)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        if (observerRegistered) {
            contentResolver.unregisterContentObserver(messageObserver)
            MessageEvents.removeListener(listEvents)
            observerRegistered = false
        }
        reloadHandler.removeCallbacks(reloadRunnable)
    }

    /** Watches all three URIs for the same reason ConversationActivity
     *  does — this device's provider can't be relied on to propagate
     *  changes up to the combined content://mms-sms/ authority alone. */
    private fun registerMessageObserver() {
        if (observerRegistered) return
        contentResolver.registerContentObserver(
            android.net.Uri.parse("content://mms-sms/"), true, messageObserver
        )
        contentResolver.registerContentObserver(
            android.provider.Telephony.Sms.CONTENT_URI, true, messageObserver
        )
        contentResolver.registerContentObserver(
            android.provider.Telephony.Mms.CONTENT_URI, true, messageObserver
        )
        MessageEvents.addListener(listEvents)
        observerRegistered = true
    }

    /** Highlights the "◀ Groups" header entry when a group thread has an
     *  unread message, so a new one landing on that separate screen is
     *  visible from the main list. Runs off the main thread — it's a
     *  couple of provider queries. */
    private fun updateGroupsLabel() {
        Thread {
            val unread = try {
                repo.hasUnreadGroupMessage()
            } catch (e: Exception) {
                android.util.Log.w("TurboTextGroup", "updateGroupsLabel: check failed", e)
                false
            }
            android.util.Log.i("TurboTextGroup", "updateGroupsLabel: unreadGroup=$unread")
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val label = findViewById<android.widget.TextView>(R.id.groupsLabel)
                val theme = ThemeHelper.getCurrentTheme(this)
                // Stays the accent colour in both states — only the size,
                // weight and a trailing dot change. This device's system
                // font has no real bold face and Typeface.defaultFromStyle(
                // BOLD) returns one that merely *claims* bold, so
                // setTypeface alone is invisible — force the synthetic-bold
                // stroke directly.
                label.setTextColor(theme.accent)
                if (unread) {
                    label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f)
                    label.setTypeface(null, android.graphics.Typeface.BOLD)
                    label.paint.isFakeBoldText = true
                    label.text = "◀ GROUPS ●"
                } else {
                    label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                    label.setTypeface(null, android.graphics.Typeface.NORMAL)
                    label.paint.isFakeBoldText = false
                    label.text = "◀ Groups"
                }
                label.invalidate()
            }
        }.start()
    }

    /** Needed to receive picture/group messages and their delivery
     *  reports: without them Android drops every incoming MMS push
     *  ("Permission Denial ... requires RECEIVE_MMS"). Normally granted
     *  with the default-SMS-app role, but they can be missing or revoked,
     *  and were never asked for. Not in [requiredPermissions], so a
     *  refusal doesn't stop the conversation list loading. */
    private val receivePermissions = arrayOf(
        Manifest.permission.RECEIVE_MMS,
        Manifest.permission.RECEIVE_WAP_PUSH
    )

    private fun hasAllPermissions() = requiredPermissions.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun missingReceivePermissions() = receivePermissions.filter {
        ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
    }

    private fun ensurePermissions() {
        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        } + missingReceivePermissions()
        if (missing.isNotEmpty()) {
            android.util.Log.w("TurboTextMms", "asking for permissions: ${missing.joinToString()}")
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 100)
        } else {
            continueSetup()
        }
        // No else-branch refresh call here — onResume() always fires
        // immediately after onCreate() regardless, and already handles
        // this case. Calling it here too meant two full, expensive
        // queries running concurrently on every single app launch,
        // contending with each other for the same database connection —
        // confirmed directly in a real log capture (both calls taking
        // 1000ms+ instead of the usual well under that).
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CALL) {
            val number = pendingCallNumber ?: return
            pendingCallNumber = null
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            // Without the call permission, the dial pad with the number filled in.
            startCall(if (granted) DialerIntents.call(this, number) else DialerIntents.dial(this, number))
            return
        }
        if (hasAllPermissions()) {
            refreshConversations()
        }
        if (requestCode == 100 && missingReceivePermissions().isNotEmpty() && !isFinishing && !isDestroyed) {
            android.util.Log.w("TurboTextMms", "still missing: ${missingReceivePermissions().joinToString()}")
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Picture messages blocked")
                .setMessage(
                    "TurboText isn't allowed to receive picture and group messages. " +
                        "Turn on SMS in Settings > Apps > TurboText > Permissions."
                )
                .setPositiveButton("Open Settings") { _, _ ->
                    try {
                        startActivity(
                            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                .setData(android.net.Uri.fromParts("package", packageName, null))
                        )
                    } catch (e: Exception) {
                    }
                }
                .setNegativeButton("Later") { _, _ -> continueSetup() }
                .show()
            return
        }
        continueSetup()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == DefaultSmsRoleHelper.REQUEST_CODE) {
            refreshConversations()
            continueSetup()
        }
    }

    // Each setup prompt is shown at most once per launch; anything still
    // missing is asked for again on the next launch.
    private var askedDefaultThisLaunch = false
    private var askedHelperThisLaunch = false
    private var setupDialog: androidx.appcompat.app.AlertDialog? = null

    /** Startup setup, one step at a time (each step's result calls this
     *  again): app permissions → default SMS app → Background Helper. Steps
     *  already granted are skipped. */
    private fun continueSetup() {
        if (isFinishing || isDestroyed) return
        if (!DefaultSmsRoleHelper.isDefault(this) && !askedDefaultThisLaunch) {
            askedDefaultThisLaunch = true
            DefaultSmsRoleHelper.requestDefault(this)
            return
        }
        if (!AccessibilityHelper.isServiceEnabled(this) && !askedHelperThisLaunch &&
            !SettingsHelper.isHelperPromptDismissed(this)
        ) {
            askedHelperThisLaunch = true
            setupDialog = androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Turn on Background Helper")
                .setMessage(
                    "Keeps TurboText running in the background without a \"running\" notification. " +
                        "On the next screen, choose TurboText and turn it on. " +
                        "You can also turn it on later in Settings > Advanced."
                )
                .setPositiveButton("Open Settings") { _, _ -> AccessibilityHelper.openSettings(this) }
                .setNegativeButton("Not now", null)
                .setNeutralButton("Don't ask again") { _, _ -> SettingsHelper.setHelperPromptDismissed(this, true) }
                .show()
        }
    }

    private val refreshGate = RefreshGate()

    private fun refreshConversations() {
        val startedAt = System.currentTimeMillis()
        val ticket = refreshGate.start()
        android.util.Log.i("TurboTextPerf", "refreshConversations() started")

        // Show whatever's cached from a previous load immediately —
        // this is what actually fixes the repeated-slow-reopen problem,
        // since a real log showed the live query costing 2+ seconds
        // even 3.5 seconds after the app was last open. A live query
        // always still runs below to catch anything new since the
        // cache was built.
        val cachedList = ConversationListCache.get()
        if (cachedList != null) {
            adapter.update(cachedList, this)
            lastEventList = cachedList
            findViewById<android.view.View>(R.id.emptyView).visibility =
                if (cachedList.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
            android.util.Log.i("TurboTextPerf", "shown from cache instantly: ${System.currentTimeMillis() - startedAt}ms")
        }

        Thread {
            val prewarmed = ConversationPrewarm.consumeIfFresh()
            val conversations = if (prewarmed != null) {
                android.util.Log.i("TurboTextPerf", "used prewarmed conversations: ${System.currentTimeMillis() - startedAt}ms, got ${prewarmed.size}")
                prewarmed
            } else {
                val list = repo.getConversations()
                android.util.Log.i("TurboTextPerf", "getConversations() done: ${System.currentTimeMillis() - startedAt}ms, got ${list.size}")
                list
            }
            // A newer reload started meanwhile: its result is the one to
            // show and cache, not this (possibly older) one.
            if (!refreshGate.isLatest(ticket)) {
                android.util.Log.i("TurboTextPerf", "newer refresh running, dropping this result")
                return@Thread
            }
            ConversationListCache.put(conversations)
            // Skip the redundant re-render (and the full rebind/refocus
            // that comes with it) when the live result is identical to
            // what the cache already showed — two back-to-back full
            // rebinds racing each other was implicated in a top-row
            // focus/scroll glitch.
            if (conversations == cachedList) {
                android.util.Log.i("TurboTextPerf", "live result matched cache, skipping re-render")
                return@Thread
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || !refreshGate.isLatest(ticket)) return@runOnUiThread
                adapter.update(conversations, this)
                lastEventList = conversations
                findViewById<android.view.View>(R.id.emptyView).visibility =
                    if (conversations.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
                android.util.Log.i("TurboTextPerf", "refreshConversations() rendered: ${System.currentTimeMillis() - startedAt}ms")
            }
        }.start()
    }

    private fun openThread(convo: Conversation) {
        android.util.Log.i("TurboTextPerf", "conversation tapped, threadId=${convo.threadId}")
        val intent = Intent(this, ConversationActivity::class.java)
        intent.putExtra("threadId", convo.threadId)
        intent.putExtra("address", convo.address)
        intent.putExtra("displayName", convo.displayName)
        startActivity(intent)
    }

    private fun startNewMessage() {
        startActivity(Intent(this, ComposeActivity::class.java))
    }

    private fun showOptions() {
        // AlertDialog's list is D-pad navigable out of the box (arrow keys
        // move the highlight, center/OK selects) — no touch needed.
        val convo = focusedConversation
        val options = if (convo != null) {
            arrayOf("Contact Options", "Mark All as Read", "Move to Trash", "Trash Bin", "Settings")
        } else {
            arrayOf("Mark All as Read", "Trash Bin", "Settings")
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Options")
            .setItems(options) { _, which ->
                val choice = options[which]
                when (choice) {
                    "Mark All as Read" -> ReadAll.run(this) { refreshConversations() }
                    "Move to Trash" -> convo?.let { trashConversation(it) }
                    "Contact Options" -> convo?.let { showContactOptions(it) }
                    "Trash Bin" -> startActivity(Intent(this, TrashBinActivity::class.java))
                    "Settings" -> startActivity(Intent(this, SettingsActivity::class.java))
                }
            }
            .show()
    }

    /** Options > Contact Options for the highlighted conversation: add
     *  them to contacts, give them their own notification sound, choose
     *  the Conversation Background, or call (the SEND key does the same). */
    private fun showContactOptions(convo: Conversation) {
        val key = NotificationHelper.conversationKey(convo.threadId, convo.address)
        val own = SettingsHelper.getConversationSound(this, key)
        val soundLabel = "Special Notification Sound: ${own?.let { NotificationSounds.nameOf(this, it) } ?: "Default"}"
        val backgroundLabel = "Conversation Background: " +
            ConversationWallpaper.label(ConversationWallpaper.getChoice(this, convo.threadId))
        val options = arrayOf("Add to Contacts", soundLabel, backgroundLabel, "Call (or press SEND)")
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(convo.displayName)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> addToContacts(convo)
                    1 -> SoundPicker.show(this, "Sound for ${convo.displayName}", own, "Use default sound") { ref ->
                        SettingsHelper.setConversationSound(this, key, ref)
                    }
                    2 -> if (convo.threadId > 0) WallpaperPickerActivity.open(this, convo.threadId, convo.displayName)
                    3 -> callFocusedConversation()
                }
            }
            .show()
    }

    private fun callFocusedConversation() {
        val convo = focusedConversation ?: return
        if (convo.address.contains(",")) {
            android.widget.Toast.makeText(this, "Can't call a group — no single number", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            // Placed (or the dial pad opened) once the answer comes back.
            pendingCallNumber = convo.address
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CALL_PHONE), REQ_CALL)
            return
        }
        startCall(DialerIntents.call(this, convo.address))
    }

    /** The number to call once the call permission is answered. */
    private var pendingCallNumber: String? = null
    private val REQ_CALL = 600

    /** Starts a call or dial-pad intent (aimed at the default phone app). */
    private fun startCall(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(this, "No phone app found", android.widget.Toast.LENGTH_SHORT).show()
        } catch (e: SecurityException) {
            android.widget.Toast.makeText(this, "Not allowed to make calls", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /** Hands off to Android's own "insert new contact" flow, pre-filled
     *  with the number — same pattern as vCard import, delegating to the
     *  system's own contact-editing UI rather than building our own. */
    private fun addToContacts(convo: Conversation) {
        if (convo.address.contains(",")) {
            android.widget.Toast.makeText(this, "Can't add a group to contacts", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_INSERT, android.provider.ContactsContract.Contacts.CONTENT_URI)
        intent.putExtra(android.provider.ContactsContract.Intents.Insert.PHONE, convo.address)
        startActivity(intent)
    }

    private fun trashConversation(convo: Conversation) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Move to Trash?")
            .setMessage("This whole conversation with ${convo.displayName} will be moved to the trash.")
            .setPositiveButton("Move to Trash") { _, _ ->
                Thread {
                    val messages = repo.getMessages(convo.threadId)
                    messages.forEach { TrashHelper.trash(this, it) }
                    // Trashing without ever opening the conversation would
                    // otherwise leave it READ=0 in the provider forever,
                    // which keeps SmsRepository.hasAnyUnread() stuck true
                    // and the outer-screen pulse blinking on every key
                    // press system-wide indefinitely.
                    repo.markThreadRead(convo.threadId)
                    runOnUiThread {
                        android.widget.Toast.makeText(this, "Moved to trash", android.widget.Toast.LENGTH_SHORT).show()
                        refreshConversations()
                    }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Writes a plain-text transcript of every conversation into
     *  Internal Storage/Documents/Archived conversations/<today's date>/ —
     *  browsable in a normal file manager, not tucked away in this app's
     *  own sandboxed storage. Each run gets its own dated subfolder so
     *  archiving again later doesn't mix this batch's files in with an
     *  earlier one. */
    // Archiving moved to Settings > Archive Options (ArchiveManager).

    // Physical softkeys on most feature-style Android phones map to these keycodes.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    startActivity(Intent(this, GroupMessagesActivity::class.java))
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    startActivity(Intent(this, BroadcastListsActivity::class.java))
                    return true
                }
                KeyEvent.KEYCODE_CALL -> {
                    callFocusedConversation()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_SOFT_RIGHT -> { showOptions(); return true }
            KeyEvent.KEYCODE_SOFT_LEFT -> { startNewMessage(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }
}
