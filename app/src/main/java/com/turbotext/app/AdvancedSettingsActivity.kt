package com.turbotext.app

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.turbotext.app.voice.KeyShare
import com.turbotext.app.voice.VoiceSettings

class AdvancedSettingsActivity : AppCompatActivity() {

    private lateinit var defaultAppRow: TextView
    private lateinit var backgroundHelperRow: TextView
    private lateinit var voiceKeyRow: TextView
    private lateinit var mmsReportsRow: TextView
    private lateinit var reactionsRow: TextView
    private lateinit var messagesShownRow: TextView
    private lateinit var clearLearningRow: TextView
    private lateinit var bugReportRow: TextView
    private lateinit var checkUpdatesRow: TextView
    private var currentRow = 0
    private val rows get() = listOf(defaultAppRow, backgroundHelperRow, voiceKeyRow, mmsReportsRow, reactionsRow, messagesShownRow, clearLearningRow, bugReportRow, checkUpdatesRow)
    private val lastRow get() = rows.size - 1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_advanced_settings)
        ThemeHelper.apply(this)

        defaultAppRow = findViewById(R.id.defaultAppRow)
        backgroundHelperRow = findViewById(R.id.backgroundHelperRow)
        voiceKeyRow = findViewById(R.id.voiceKeyRow)
        mmsReportsRow = findViewById(R.id.mmsReportsRow)
        reactionsRow = findViewById(R.id.reactionsRow)
        messagesShownRow = findViewById(R.id.messagesShownRow)
        clearLearningRow = findViewById(R.id.clearLearningRow)
        bugReportRow = findViewById(R.id.bugReportRow)
        checkUpdatesRow = findViewById(R.id.checkUpdatesRow)

        defaultAppRow.setOnClickListener { openDefaultAppSettings() }
        backgroundHelperRow.setOnClickListener { AccessibilityHelper.openSettings(this) }
        voiceKeyRow.setOnClickListener { startActivity(Intent(this, VoiceSetupActivity::class.java)) }
        mmsReportsRow.setOnClickListener { toggleMmsReports() }
        updateMmsReportsRowLabel()
        reactionsRow.setOnClickListener { toggleReactions() }
        updateReactionsRowLabel()
        messagesShownRow.setOnClickListener { cycleMessagesShown() }
        clearLearningRow.setOnClickListener { confirmClearLearning() }
        updateMessagesShownRowLabel()
        bugReportRow.setOnClickListener { saveBugReport() }
        checkUpdatesRow.setOnClickListener { checkForUpdate() }
        checkUpdatesRow.text = "Check for Updates (installed v${UpdateChecker.installedVersion(this)})"

        updateVoiceKeyRowLabel()
        updateRowHighlight()
    }

    override fun onResume() {
        super.onResume()
        updateVoiceKeyRowLabel()
        // Another Turbo app or the MDM may have a newer voice setup.
        KeyShare.syncAsync(this) { changed -> if (changed && !isFinishing) updateVoiceKeyRowLabel() }
        // Back from Accessibility settings: show the new state, and swap
        // the "running" notification in or out to match.
        backgroundHelperRow.text =
            "Background Helper: ${if (AccessibilityHelper.isServiceEnabled(this)) "On" else "Off"}"
        BackgroundHost.ensureRunning(this)
    }

    private fun updateMmsReportsRowLabel() {
        mmsReportsRow.text = "Picture Delivery Reports: ${if (SettingsHelper.isMmsDeliveryReports(this)) "On" else "Off"}"
    }

    /** Whether picture messages ask for a "Delivered" report. */
    private fun toggleMmsReports() {
        SettingsHelper.setMmsDeliveryReports(this, !SettingsHelper.isMmsDeliveryReports(this))
        updateMmsReportsRowLabel()
    }

    /** T9 Word forgets which words you use most (My Words and contacts
     *  stay), after a confirmation. */
    private fun confirmClearLearning() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Clear Learned Words?")
            .setMessage("T9 Word forgets which words you use most. Your own words and contacts stay.")
            .setPositiveButton("Clear") { _, _ ->
                T9EngineHolder.get(this).clearLearning()
                android.widget.Toast.makeText(this, "Learned words cleared", android.widget.Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun updateMessagesShownRowLabel() {
        messagesShownRow.text = "Messages Shown: ${ThreadWindow.label(SettingsHelper.getMessagesShown(this))}"
    }

    /** How many of a conversation's newest messages it shows: 100, 200,
     *  500 or All. Fewer keeps long threads quick; Load More shows older. */
    private fun cycleMessagesShown() {
        SettingsHelper.setMessagesShown(this, ThreadWindow.next(SettingsHelper.getMessagesShown(this)))
        updateMessagesShownRowLabel()
        MessageCache.clear()
    }

    private fun updateReactionsRowLabel() {
        reactionsRow.text = "Show Reactions: ${if (SettingsHelper.isShowReactions(this)) "On" else "Off"}"
    }

    /** Reactions on messages, or every reaction as its original text. */
    private fun toggleReactions() {
        SettingsHelper.setShowReactions(this, !SettingsHelper.isShowReactions(this))
        updateReactionsRowLabel()
        MessageCache.clear()
    }

    /** Voice typing and Translate use the voice key from a setup code, another Turbo app or the MDM (VoiceSetupActivity). */
    private fun updateVoiceKeyRowLabel() {
        voiceKeyRow.text = "Voice Key: ${if (VoiceSettings.hasApiKey(this)) "Set" else "Not Set"}"
    }

    /** Manual counterpart to the conversation list's weekly automatic
     *  check (MainActivity.maybeCheckForUpdate). */
    private fun checkForUpdate() {
        Toast.makeText(this, "Checking for updates…", Toast.LENGTH_SHORT).show()
        UpdatePrompt.fetch(this) { result ->
            val release = result.getOrNull()
            when {
                result.isFailure ->
                    Toast.makeText(this, "Couldn't check for updates", Toast.LENGTH_LONG).show()
                release == null ->
                    Toast.makeText(this, "TurboText is up to date", Toast.LENGTH_SHORT).show()
                else -> UpdatePrompt.show(this, release)
            }
        }
    }

    private fun updateRowHighlight() {
        val surface2 = ThemeHelper.getCurrentTheme(this).surface2
        val rows = rows
        rows.forEachIndexed { index, row ->
            row.setBackgroundColor(if (currentRow == index) surface2 else android.graphics.Color.TRANSPARENT)
        }
        rows[currentRow].requestRectangleOnScreen(
            android.graphics.Rect(0, 0, rows[currentRow].width, rows[currentRow].height), true
        )
    }

    /** Saves TurboText's log (AppLog) to Download, to hand to whoever
     *  is fixing a problem. */
    private fun saveBugReport() {
        Toast.makeText(this, "Saving bug report…", Toast.LENGTH_SHORT).show()
        Thread {
            val where = AppLog.saveReport(applicationContext)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                AlertDialog.Builder(this)
                    .setTitle("Bug Report")
                    .setMessage(
                        if (where != null) "Saved to $where.\n\nCopy it to a computer over USB and send it to whoever is " +
                            "helping you. It lists phone numbers and contact names, but not what your messages say."
                        else "Couldn't save the bug report."
                    )
                    .setPositiveButton("OK", null)
                    .show()
            }
        }.start()
    }

    private fun openDefaultAppSettings() {
        val intent = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
        } else {
            Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Open Settings > Apps > Default apps > SMS app", Toast.LENGTH_LONG).show()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (currentRow > 0) {
                    currentRow--
                    updateRowHighlight()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (currentRow < lastRow) {
                    currentRow++
                    updateRowHighlight()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER -> {
                // The row's own click action, so the order lives in one place (rows).
                if (event.repeatCount == 0) rows[currentRow].performClick()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
}
