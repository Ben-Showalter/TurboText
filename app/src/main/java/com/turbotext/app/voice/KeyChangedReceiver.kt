// Shared by the four Turbo apps (TurboType, TurboVoice, TurboText, TurboTranslate): keep the
// copies the same apart from the package line.
package com.turbotext.app.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Another app's voice setup changed (KeyShare.notifyPeers): ask for it now. The nudge carries
 *  nothing, so anyone sending it can at most make this app ask again. */
class KeyChangedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != KeyShare.ACTION_CHANGED) return
        val pending = goAsync()
        val app = context.applicationContext
        Thread {
            try { KeyShare.sync(app, force = true) } catch (_: Exception) {
            } finally { pending.finish() }
        }.start()
    }
}
