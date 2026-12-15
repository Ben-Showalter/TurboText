// Shared by the four Turbo apps (TurboType, TurboVoice, TurboText, TurboTranslate): keep the
// copies the same apart from the package line. Plain Kotlin with no Android code, so it is
// unit-tested (KeyShareRulesTest).
package com.turbotext.app.voice

import java.security.MessageDigest

/**
 * The voice setup every Turbo app shares: the key, the voice server address and the model names.
 * Blank fields mean "the built-in default" (VoiceServer). [savedAt] is when it was set (ms):
 * the newest setup wins across the apps, and a removal is a setup with no key and a time, so it
 * spreads too. 0 = never set here (a fresh install), 1 = a key saved before setups had a time.
 */
data class VoiceSetup(
    val key: String = "",
    val server: String = "",
    val speechModel: String = "",
    val translateModel: String = "",
    val photoModel: String = "",
    val savedAt: Long = 0L,
) {
    val hasKey: Boolean get() = key.isNotEmpty()
}

/** What the MDM set (Android managed configurations). Blank = not set by the MDM. */
data class ManagedValues(
    val key: String = "",
    val server: String = "",
    val speechModel: String = "",
    val translateModel: String = "",
    val photoModel: String = "",
) {
    val isEmpty: Boolean
        get() = key.isEmpty() && server.isEmpty() && speechModel.isEmpty() &&
            translateModel.isEmpty() && photoModel.isEmpty()
}

object KeyShareRules {
    /** The newest of this app's setup and the others'. Only a strictly newer one replaces
     *  [own], so two apps with the same setup never swap back and forth. */
    fun newest(own: VoiceSetup, others: List<VoiceSetup>): VoiceSetup {
        var best = own
        for (other in others) if (other.savedAt > best.savedAt) best = other
        return best
    }

    /** The key from an MDM "voice_key" value: a setup link (read like a scanned code) or the key
     *  itself. Null when it can't be used (a link from a newer version, or text with spaces). */
    fun managedKey(value: String): String? {
        val text = value.trim()
        if (text.isEmpty()) return null
        return when (val result = SetupCode.parse(text)) {
            is SetupCode.Result.Key -> result.apiKey
            SetupCode.Result.TooNew -> null
            SetupCode.Result.NotACode ->
                if (text.contains("add?") || text.any { it.isWhitespace() || it.isISOControl() }) null else text
        }
    }

    /** [own] with what the MDM set laid over it, saved at [now]. Blank MDM values keep [own]'s. */
    fun applyManaged(own: VoiceSetup, mdm: ManagedValues, now: Long): VoiceSetup = VoiceSetup(
        key = managedKey(mdm.key) ?: own.key,
        server = mdm.server.ifEmpty { own.server },
        speechModel = mdm.speechModel.ifEmpty { own.speechModel },
        translateModel = mdm.translateModel.ifEmpty { own.translateModel },
        photoModel = mdm.photoModel.ifEmpty { own.photoModel },
        savedAt = now,
    )

    /** A one-way stamp of the MDM values, to tell whether they changed since last applied
     *  (Headwind sends the same settings again at every check-in). The key itself isn't kept. */
    fun managedStamp(mdm: ManagedValues): String {
        val joined = listOf(mdm.key, mdm.server, mdm.speechModel, mdm.translateModel, mdm.photoModel)
            .joinToString("\u0000")
        return MessageDigest.getInstance("SHA-256").digest(joined.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
