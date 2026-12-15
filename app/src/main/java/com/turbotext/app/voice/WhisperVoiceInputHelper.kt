// From TurboType (github.com/Ben-Showalter/TurboType), branch claude/fireworks-voice,
// app/src/main/java/com/turbotype/app/voice/WhisperVoiceInputHelper.kt (itself from this app's
// GroqVoiceInputHelper). Modified for TurboText: package name and log tag; vibration back on
// VibrationPatterns.tick(); AudioTrimmer is TurboText's own; cancel() keeps TurboText's name
// cancelRecording(), which its screens call.
package com.turbotext.app.voice

import com.turbotext.app.AudioTrimmer
import com.turbotext.app.VibrationPatterns

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val TAG = "TurboTextVoice"

/* Where the audio goes (the built-in service, or the server address an MDM set) comes from
 * VoiceServer: the built-in endpoint takes the multipart field `audio` with the model in the
 * address; an OpenAI-style server takes `file` plus a `model` field. */

/**
 * Push-to-talk voice input: hold a key to record, release to send the clip to the hosted
 * Whisper API and get text back. Whisper outputs proper punctuation and capitalization on its
 * own, so no extra post-processing is needed for that.
 */
class WhisperVoiceInputHelper(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** Bumped by cancelRecording(), so an upload already under way is ignored. */
    @Volatile private var generation = 0

    val isRecording: Boolean get() = recorder != null

    /** Call on key-down. Returns false if recording couldn't start. Always the phone's mic. */
    fun startRecording(): Boolean {
        val file = File(context.cacheDir, "voice_${System.currentTimeMillis()}.m4a")
        outputFile = file
        return try {
            val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mr.setAudioSamplingRate(16000)
            mr.setAudioEncodingBitRate(32000)
            mr.setOutputFile(file.absolutePath)
            mr.prepare()
            mr.start()
            recorder = mr
            Log.i(TAG, "recording started -> ${file.name}")
            VibrationPatterns.tick(context, 40)
            true
        } catch (e: Exception) {
            Log.e(TAG, "startRecording failed", e)
            recorder = null
            file.delete()
            false
        }
    }

    /** Call on key-up. Stops recording and uploads the clip in the background; onResult/onError
     *  are invoked on the main thread, unless cancel() was called in the meantime. */
    fun stopRecordingAndTranscribe(onResult: (String) -> Unit, onError: (String) -> Unit) {
        val mr = recorder
        val file = outputFile
        recorder = null
        outputFile = null
        if (mr == null || file == null) {
            onError("Recording didn't start")
            return
        }
        try {
            mr.stop()
        } catch (e: Exception) {
            // Throws if almost no audio was captured (very quick tap) —
            // treat that as "nothing said" rather than a real error.
            Log.w(TAG, "stop() threw (likely too-short recording)", e)
            mr.release()
            file.delete()
            onError("Recording too short")
            return
        }
        mr.release()
        Log.i(TAG, "recording stopped, uploading ${file.length()} bytes")

        val setup = VoiceSettings.current(context)
        val apiKey = setup.key
        val target = VoiceServer.transcription(setup)
        if (apiKey.isBlank()) {
            onError("No voice key")
            file.delete()
            return
        }

        val myGeneration = generation
        fun deliver(block: () -> Unit) {
            mainHandler.post { if (myGeneration == generation) block() }
        }

        Thread {
            // Try trimming silence off both ends before upload — smaller
            // file, faster round-trip. Falls back to the original
            // recording if trimming doesn't work out for any reason;
            // this should never be the thing that breaks voice-to-text.
            val trimmedFile = File(context.cacheDir, "voice_trimmed_${System.currentTimeMillis()}.m4a")
            val uploadFile = if (AudioTrimmer.trimSilence(file, trimmedFile)) {
                Log.i(TAG, "trimmed ${file.length()} bytes -> ${trimmedFile.length()} bytes")
                trimmedFile
            } else {
                trimmedFile.delete()
                file
            }

            try {
                val form = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart(
                        target.audioField, uploadFile.name,
                        uploadFile.asRequestBody("audio/m4a".toMediaTypeOrNull())
                    )
                target.model?.let { form.addFormDataPart("model", it) }
                val requestBody = form.build()

                val request = Request.Builder()
                    .url(target.url)
                    .addHeader("Authorization", "Bearer $apiKey")
                    .post(requestBody)
                    .build()

                client.newCall(request).execute().use { response ->
                    val bodyStr = response.body?.string() ?: ""
                    if (!response.isSuccessful) {
                        Log.e(TAG, "voice service error ${response.code}")
                        // A refused key: maybe another Turbo app has a newer one.
                        if (response.code == 401 || response.code == 403) KeyShare.syncAsync(context, force = true)
                        val message = when (response.code) {
                            401, 403 -> "Voice key not accepted"
                            402 -> "Voice credit used up"
                            429 -> "Voice limit reached, try later"
                            else -> "Voice service error ${response.code}"
                        }
                        deliver { onError(message) }
                        return@Thread
                    }
                    val text = JSONObject(bodyStr).optString("text").trim()
                    Log.i(TAG, "transcription: ${text.length} chars")
                    if (text.isNotEmpty() && myGeneration == generation) VibrationPatterns.tick(context, 40)
                    deliver { onResult(text) }
                }
            } catch (e: IOException) {
                Log.e(TAG, "network error", e)
                deliver { onError("No internet") }
            } catch (e: Exception) {
                Log.e(TAG, "transcription error", e)
                deliver { onError("Voice error") }
            } finally {
                file.delete()
                trimmedFile.delete()
            }
        }.start()
    }

    /** Discards an in-progress recording, or ignores an upload already under way. */
    fun cancelRecording() {
        generation++
        try {
            recorder?.stop()
        } catch (e: Exception) {
            // fine — we're discarding it anyway
        }
        recorder?.release()
        recorder = null
        outputFile?.delete()
        outputFile = null
    }
}
