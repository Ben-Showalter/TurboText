// Shared by the four Turbo apps: keep the copies the same apart from the package line.
package com.turbotext.app.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceServerTest {
    @Test fun builtInWhenBlank() {
        val t = VoiceServer.transcription(VoiceSetup())
        assertEquals("https://api.deepinfra.com/v1/inference/openai/whisper-large-v3-turbo", t.url)
        assertEquals("audio", t.audioField)
        assertEquals(null, t.model)
        assertEquals("https://api.deepinfra.com/v1/openai/chat/completions", VoiceServer.chatUrl(VoiceSetup()))
        assertEquals("openai/gpt-oss-20b", VoiceServer.translateModel(VoiceSetup()))
    }

    @Test fun customServerUsesOpenAiStyle() {
        val setup = VoiceSetup(server = " https://api.example.com/v1/ ", speechModel = "whisper-1")
        val t = VoiceServer.transcription(setup)
        assertEquals("https://api.example.com/v1/audio/transcriptions", t.url)
        assertEquals("file", t.audioField)
        assertEquals("whisper-1", t.model)
        assertEquals("https://api.example.com/v1/chat/completions", VoiceServer.chatUrl(setup))
    }

    @Test fun endpointPathAndBadAddress() {
        assertEquals("https://x.io/v1",
            VoiceServer.base(VoiceSetup(server = "https://x.io/v1/audio/transcriptions")))
        assertEquals("", VoiceServer.base(VoiceSetup(server = "x.io/v1")))
    }

    @Test fun photoModelsPutMdmFirst() {
        assertEquals(listOf("m", "a", "b"),
            VoiceServer.photoModels(VoiceSetup(photoModel = "m"), listOf("a", "b")))
        assertEquals(listOf("a", "b"), VoiceServer.photoModels(VoiceSetup(), listOf("a", "b")))
    }
}
