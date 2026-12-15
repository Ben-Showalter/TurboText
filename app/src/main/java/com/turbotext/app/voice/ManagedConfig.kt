// Shared by the four Turbo apps (TurboType, TurboVoice, TurboText, TurboTranslate): keep the
// copies the same apart from the package line.
package com.turbotext.app.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.RestrictionsManager
import android.os.Bundle
import android.util.Log

/**
 * Voice settings from an MDM (Android "managed configurations"; Headwind's "Application
 * settings" arrive this way). Names, the same in every Turbo app and listed in
 * res/xml/app_restrictions.xml (never rename them, MDM setups use them): voice_key (the key or a
 * setup link), voice_server, speech_model, translate_model, photo_model.
 *
 * The MDM is "just another way in": its values count only when they change, and then they're
 * saved as the newest setup and shared like a scanned code. A blank value changes nothing.
 */
object ManagedConfig {
    private const val TAG = "VoiceMdm"
    private const val PREFS = "turbo_voice_mdm"
    private const val STAMP = "applied_stamp"

    /** Applies the MDM values if they changed since last time. True when the setup changed. */
    @Synchronized
    fun apply(context: Context): Boolean {
        val values = read(context)
        if (values.isEmpty) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stamp = KeyShareRules.managedStamp(values)
        if (prefs.getString(STAMP, null) == stamp) return false
        val own = VoiceSettings.current(context)
        VoiceSettings.save(context, KeyShareRules.applyManaged(own, values, System.currentTimeMillis()))
        prefs.edit().putString(STAMP, stamp).commit()
        Log.i(TAG, "voice settings from the MDM applied")
        KeyShare.notifyPeers(context)
        return true
    }

    private fun read(context: Context): ManagedValues {
        val bundle: Bundle = try {
            (context.getSystemService(Context.RESTRICTIONS_SERVICE) as? RestrictionsManager)
                ?.applicationRestrictions ?: Bundle.EMPTY
        } catch (e: Exception) { Bundle.EMPTY }
        // Headwind turns a value that looks like a number into a number, so read any type as text.
        fun text(name: String) = bundle.get(name)?.toString()?.trim().orEmpty()
        return ManagedValues(
            key = text("voice_key"),
            server = text("voice_server"),
            speechModel = text("speech_model"),
            translateModel = text("translate_model"),
            photoModel = text("photo_model"),
        )
    }

    /** For a part that keeps running (a keyboard or accessibility service): applies MDM changes
     *  as they arrive. Android sends this only to receivers registered in code. */
    fun register(context: Context): BroadcastReceiver {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                KeyShare.syncAsync(c, force = true)
            }
        }
        context.registerReceiver(receiver, IntentFilter(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED))
        return receiver
    }

    fun unregister(context: Context, receiver: BroadcastReceiver?) {
        if (receiver == null) return
        try { context.unregisterReceiver(receiver) } catch (_: Exception) { }
    }
}
