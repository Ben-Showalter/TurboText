// Shared by the four Turbo apps (TurboType, TurboVoice, TurboText, TurboTranslate): keep the
// copies the same apart from the package line.
package com.turbotext.app.voice

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

private const val TAG = "VoiceShare"

/**
 * Shares one voice setup (key, server address, models) between every app that has the voice
 * setup desk (KeyShareProvider, found by [ACTION_DESK]): set it in one app and the others copy
 * it; the newest setup wins (KeyShareRules), so a removal spreads too.
 *
 * The owner chose to let any app ask (no name or signature check): the key is passed as a setup
 * link and read with SetupCode, exactly like a scanned code. It is never logged.
 */
object KeyShare {
    /** On every app's KeyShareProvider. Never rename: older copies look for it. */
    const val ACTION_DESK = "com.turbo.VOICE_SETUP"
    /** The nudge sent after a change (carries no key). Never rename. */
    const val ACTION_CHANGED = "com.turbo.VOICE_SETUP_CHANGED"
    const val METHOD_GET = "get"

    // Bundle fields between the apps. Never rename: other apps' copies read them.
    const val FIELD_FORMAT = "format"
    const val FIELD_LINK = "link"
    const val FIELD_SERVER = "server"
    const val FIELD_SPEECH_MODEL = "speech_model"
    const val FIELD_TRANSLATE_MODEL = "translate_model"
    const val FIELD_PHOTO_MODEL = "photo_model"
    const val FIELD_SAVED_AT = "saved_at"
    const val FORMAT = 1

    private const val MIN_GAP_MS = 60_000L
    @Volatile private var lastSyncAt = 0L
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** Asks the other apps (and the MDM) off the main thread; [onDone] gets, on the main thread,
     *  whether this app's setup changed. Unless [force], at most once a minute. */
    fun syncAsync(context: Context, force: Boolean = false, onDone: ((Boolean) -> Unit)? = null) {
        val app = context.applicationContext
        Thread {
            val changed = try { sync(app, force) } catch (e: Exception) {
                Log.w(TAG, "sync failed", e); false
            }
            if (onDone != null) mainHandler.post { onDone(changed) }
        }.start()
    }

    /** Blocking; call off the main thread. True when this app's setup changed. */
    fun sync(context: Context, force: Boolean = false): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!force && lastSyncAt != 0L && now - lastSyncAt < MIN_GAP_MS) return false
        lastSyncAt = now
        val fromMdm = ManagedConfig.apply(context)
        val own = VoiceSettings.current(context)
        val others = askOthers(context)
        val newest = KeyShareRules.newest(own, others)
        if (newest === own) return fromMdm
        VoiceSettings.save(context, newest)
        Log.i(TAG, "voice setup copied from another app (key ${if (newest.hasKey) "set" else "removed"})")
        return true
    }

    /** Tells the other apps the setup changed, so they ask for it now. */
    fun notifyPeers(context: Context) {
        val app = context.applicationContext
        Thread {
            try {
                val intent = Intent(ACTION_CHANGED)
                for (info in app.packageManager.queryBroadcastReceivers(intent, 0)) {
                    val receiver = info.activityInfo ?: continue
                    if (receiver.packageName == app.packageName) continue
                    app.sendBroadcast(Intent(ACTION_CHANGED)
                        .setClassName(receiver.packageName, receiver.name)
                        .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES))
                }
            } catch (e: Exception) {
                Log.w(TAG, "notify failed", e)
            }
        }.start()
    }

    private fun askOthers(context: Context): List<VoiceSetup> {
        val found = ArrayList<VoiceSetup>()
        val desks = try {
            context.packageManager.queryIntentContentProviders(Intent(ACTION_DESK), 0)
        } catch (e: Exception) { emptyList() }
        for (info in desks) {
            val provider = info.providerInfo ?: continue
            if (provider.packageName == context.packageName) continue
            val authority = provider.authority?.split(';')?.firstOrNull() ?: continue
            try {
                val answer = context.contentResolver.call(
                    Uri.parse("content://$authority"), METHOD_GET, null, null
                ) ?: continue
                fromBundle(answer)?.let { found.add(it) }
            } catch (e: Exception) {
                Log.w(TAG, "no answer from ${provider.packageName}: ${e.javaClass.simpleName}")
            }
        }
        return found
    }

    /** This app's setup for another app; the key goes as a setup link. */
    fun toBundle(setup: VoiceSetup): Bundle = Bundle().apply {
        putInt(FIELD_FORMAT, FORMAT)
        if (setup.hasKey) putString(FIELD_LINK, SetupCode.link(setup.key))
        putString(FIELD_SERVER, setup.server)
        putString(FIELD_SPEECH_MODEL, setup.speechModel)
        putString(FIELD_TRANSLATE_MODEL, setup.translateModel)
        putString(FIELD_PHOTO_MODEL, setup.photoModel)
        putLong(FIELD_SAVED_AT, setup.savedAt)
    }

    /** Another app's answer, or null when it can't be used (a newer format or setup link). */
    fun fromBundle(b: Bundle): VoiceSetup? {
        if (b.getInt(FIELD_FORMAT, 0) != FORMAT) return null
        val link = b.getString(FIELD_LINK)
        val key = if (link.isNullOrEmpty()) "" else {
            when (val result = SetupCode.parse(link)) {
                is SetupCode.Result.Key -> result.apiKey
                else -> return null
            }
        }
        return VoiceSetup(
            key = key,
            server = b.getString(FIELD_SERVER).orEmpty(),
            speechModel = b.getString(FIELD_SPEECH_MODEL).orEmpty(),
            translateModel = b.getString(FIELD_TRANSLATE_MODEL).orEmpty(),
            photoModel = b.getString(FIELD_PHOTO_MODEL).orEmpty(),
            savedAt = b.getLong(FIELD_SAVED_AT, 0L),
        )
    }
}

/** Reads and writes a [VoiceSetup] in an app's private voice preferences (VoiceSettings). The
 *  key keeps its old preference name, so a key saved before sharing is still found. */
object VoiceSetupStore {
    private const val KEY = "whisper_api_key"
    private const val SERVER = "voice_server"
    private const val SPEECH_MODEL = "speech_model"
    private const val TRANSLATE_MODEL = "translate_model"
    private const val PHOTO_MODEL = "photo_model"
    private const val SAVED_AT = "voice_saved_at"

    fun read(prefs: SharedPreferences): VoiceSetup {
        val key = prefs.getString(KEY, null)?.trim().orEmpty()
        return VoiceSetup(
            key = key,
            server = prefs.getString(SERVER, null).orEmpty(),
            speechModel = prefs.getString(SPEECH_MODEL, null).orEmpty(),
            translateModel = prefs.getString(TRANSLATE_MODEL, null).orEmpty(),
            photoModel = prefs.getString(PHOTO_MODEL, null).orEmpty(),
            // A key saved before setups had a time counts as the oldest.
            savedAt = prefs.getLong(SAVED_AT, if (key.isNotEmpty()) 1L else 0L),
        )
    }

    fun write(prefs: SharedPreferences, setup: VoiceSetup) {
        prefs.edit()
            .putString(KEY, setup.key.trim().ifEmpty { null })
            .putString(SERVER, setup.server)
            .putString(SPEECH_MODEL, setup.speechModel)
            .putString(TRANSLATE_MODEL, setup.translateModel)
            .putString(PHOTO_MODEL, setup.photoModel)
            .putLong(SAVED_AT, setup.savedAt)
            .apply() // visible in memory at once (the desk reads it); written to disk after
    }
}
