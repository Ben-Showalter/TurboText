package com.turbotext.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.turbotext.app.voice.KeyShare
import com.turbotext.app.voice.VoiceServer
import com.turbotext.app.voice.VoiceSettings
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val TAG = "TurboTextTranslate"

/* The chat address and the model come from VoiceServer: the built-in service (the same
 * gpt-oss 20B model Groq ran) unless an MDM set another server address or model. */

/** Translates message text to English via DeepInfra's chat completions API, with the voice
 *  typing key (VoiceSettings). Was GroqTranslateHelper: same prompt, only the address, the key
 *  and the error words changed. Never logs the message or the translation. */
object TranslateHelper {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun translateToEnglish(context: Context, text: String, onResult: (String) -> Unit, onError: (String) -> Unit) {
        val setup = VoiceSettings.current(context)
        val apiKey = setup.key
        val appContext = context.applicationContext
        if (apiKey.isBlank()) {
            onError("No voice key. Set it up in Settings > Advanced > Voice Key")
            return
        }
        Thread {
            try {
                val messages = JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "system")
                        put(
                            "content",
                            "Translate the user's message to English. Reply with ONLY the " +
                                "translation, nothing else — no notes, no quotation marks, no " +
                                "explanation. If the message is already in English, reply with " +
                                "it unchanged."
                        )
                    })
                    put(JSONObject().apply {
                        put("role", "user")
                        put("content", text)
                    })
                }
                val requestBody = JSONObject().apply {
                    put("model", VoiceServer.translateModel(setup))
                    put("messages", messages)
                    put("temperature", 0.2)
                }.toString().toRequestBody("application/json".toMediaTypeOrNull())

                val request = Request.Builder()
                    .url(VoiceServer.chatUrl(setup))
                    .addHeader("Authorization", "Bearer $apiKey")
                    .post(requestBody)
                    .build()

                client.newCall(request).execute().use { response ->
                    val bodyStr = response.body?.string() ?: ""
                    if (!response.isSuccessful) {
                        Log.e(TAG, "translate service error ${response.code}")
                        if (response.code == 401 || response.code == 403) KeyShare.syncAsync(appContext, force = true)
                        val message = when (response.code) {
                            401, 403 -> "Voice key not accepted"
                            402 -> "Voice credit used up"
                            429 -> "Limit reached, try later"
                            else -> "Translation error ${response.code}"
                        }
                        mainHandler.post { onError(message) }
                        return@Thread
                    }
                    val content = JSONObject(bodyStr).getJSONArray("choices")
                        .getJSONObject(0)
                        .getJSONObject("message")
                        .getString("content")
                    // gpt-oss can show its reasoning in <think>…</think>; keep only the answer.
                    val translated = content.replace(Regex("(?s)<think>.*?</think>"), "").trim()
                    Log.i(TAG, "translated: ${translated.length} chars")
                    mainHandler.post { onResult(translated) }
                }
            } catch (e: IOException) {
                Log.e(TAG, "network error", e)
                mainHandler.post { onError("No internet") }
            } catch (e: Exception) {
                Log.e(TAG, "translate error", e)
                mainHandler.post { onError("Translation error") }
            }
        }.start()
    }
}
