package com.turbotext.app.voice

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.widget.Toast
import com.turbotext.app.R
import com.turbotext.app.VoiceSetupActivity

/**
 * TurboType's "no key" offer (TurboTypeService.offerVoiceSetup), shared by TurboText's typing
 * screens: when Mic is pressed with no voice key, [show] puts "No voice key. Set it up now?
 * OK = yes" on the screen's status line, with a short toast. OK within 5 seconds opens
 * VoiceSetupActivity; any other key dismisses it (and still does its own job).
 *
 * Call [onKey] first for every key event the screen gets; when it returns true the event is
 * consumed.
 */
class VoiceSetupOffer(
    private val activity: Activity,
    private val show: (String) -> Unit,
    private val hide: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var active = false
    private var okDown = false
    private val end = Runnable { finish() }

    /** Shows the offer. Returns nothing; the caller stops starting a recording. */
    fun offer() {
        // Another Turbo app may have a key; the next press then uses it.
        KeyShare.syncAsync(activity)
        show(activity.getString(R.string.no_voice_key_offer))
        Toast.makeText(activity, R.string.toast_no_voice_key, Toast.LENGTH_SHORT).show()
        active = true
        okDown = false
        handler.removeCallbacks(end)
        handler.postDelayed(end, OFFER_MS)
    }

    fun onKey(event: KeyEvent): Boolean {
        if (!active) return false
        val ok = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER
        if (ok) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0) okDown = true
                return true
            }
            if (event.action == KeyEvent.ACTION_UP && okDown) {
                finish()
                activity.startActivity(Intent(activity, VoiceSetupActivity::class.java))
                return true
            }
            return false
        }
        // The Mic release that brought the offer up mustn't close it.
        if (event.action == KeyEvent.ACTION_DOWN) finish()
        return false
    }

    /** Ends the offer (on leaving the screen, too). */
    fun finish() {
        handler.removeCallbacks(end)
        if (active) hide()
        active = false
        okDown = false
    }

    companion object {
        private const val OFFER_MS = 5000L
    }
}
