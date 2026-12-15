// Shared by the four Turbo apps (TurboType, TurboVoice, TurboText, TurboTranslate): keep the
// copies the same apart from the package line. Plain Kotlin, unit-tested (VoiceServerTest).
package com.turbotext.app.voice

/**
 * Where voice, translation and photo requests go. With no server address set (the default),
 * the built-in service is used exactly as tested. With an address set (by the MDM), the
 * standard OpenAI-style API at that address is used instead, so the service can be changed
 * without a new release.
 */
object VoiceServer {
    /** The built-in service's own Whisper endpoint: the model goes in the address and the
     *  audio in the multipart field "audio". */
    private const val BUILT_IN_INFERENCE = "https://api.deepinfra.com/v1/inference/"
    private const val BUILT_IN_OPENAI = "https://api.deepinfra.com/v1/openai"

    const val DEFAULT_SPEECH_MODEL = "openai/whisper-large-v3-turbo"
    const val DEFAULT_TRANSLATE_MODEL = "openai/gpt-oss-20b"

    /** How to send one recording: the address, the multipart field for the audio, and the
     *  model to name in a "model" field (null = no such field). */
    data class Transcription(val url: String, val audioField: String, val model: String?)

    /** The server address as set, without a trailing "/" or an endpoint path, or "" when it's
     *  blank or not a web address (then the built-in service is used). */
    fun base(setup: VoiceSetup): String {
        var s = setup.server.trim().trimEnd('/')
        if (!(s.startsWith("https://") || s.startsWith("http://"))) return ""
        for (end in listOf("/audio/transcriptions", "/chat/completions")) {
            if (s.endsWith(end)) s = s.removeSuffix(end)
        }
        return s.trimEnd('/')
    }

    fun transcription(setup: VoiceSetup): Transcription {
        val model = setup.speechModel.trim().ifEmpty { DEFAULT_SPEECH_MODEL }
        val base = base(setup)
        return if (base.isEmpty()) {
            Transcription(BUILT_IN_INFERENCE + model, "audio", null)
        } else {
            Transcription("$base/audio/transcriptions", "file", model)
        }
    }

    fun chatUrl(setup: VoiceSetup): String =
        base(setup).ifEmpty { BUILT_IN_OPENAI } + "/chat/completions"

    fun translateModel(setup: VoiceSetup): String =
        setup.translateModel.trim().ifEmpty { DEFAULT_TRANSLATE_MODEL }

    /** Photo models to try, best first: the one set by the MDM, then [builtIn]. */
    fun photoModels(setup: VoiceSetup, builtIn: List<String>): List<String> =
        (listOfNotNull(setup.photoModel.trim().ifEmpty { null }) + builtIn).distinct()
}
