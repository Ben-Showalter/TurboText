// From TurboType (github.com/Ben-Showalter/TurboType), branch claude/fireworks-voice,
// app/src/main/java/com/turbotype/app/voice/SetupCode.kt.
// Modified for TurboText: package name only. The scheme and MASK stay "turbotype", so one
// setup code sets up TurboType, TurboVoice, TurboText and TurboTranslate.
package com.turbotext.app.voice

/**
 * TurboType's setup code (Flip-DumbPhoneGuide docs/text-input.md "Setup codes"): the one place
 * that reads it. An admin makes it on a computer with tools/setup-code.html; the phone scans
 * it as a QR code or has it pasted as a link.
 *
 *     turbotype:add?v=1&k=<encoded DeepInfra API key>
 *
 * The page encodes the key so it never shows as plain text in the link (owner's request): the
 * key's UTF-8 bytes XOR [MASK], written as URL-safe Base64 without padding. This only hides the
 * key from a glance; it is not encryption, so the link is as secret as the key itself. `v=1`
 * stays readable forever (printed codes live for years); unknown fields are ignored. Never log
 * the code or anything decoded from it.
 */
object SetupCode {
    const val SCHEME = "turbotype"
    const val VERSION = 1

    /** Must match MASK in tools/setup-code/src/setup-code.html. */
    private val MASK = "TurboType setup v1".toByteArray(Charsets.UTF_8)

    sealed class Result {
        data class Key(val apiKey: String) : Result()
        /** Not a TurboType setup code at all. */
        object NotACode : Result()
        /** A TurboType code from a newer version this app can't read. */
        object TooNew : Result()
    }

    fun parse(text: String): Result {
        val query = queryPart(text.trim()) ?: return Result.NotACode
        val fields = HashMap<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            fields[pair.substring(0, eq)] = percentDecode(pair.substring(eq + 1)) ?: return Result.NotACode
        }
        val version = fields["v"]?.toIntOrNull() ?: return Result.NotACode
        if (version > VERSION) return Result.TooNew
        if (version < 1) return Result.NotACode
        val key = fields["k"]?.let { decodeKey(it) }?.trim() ?: return Result.NotACode
        if (key.isEmpty() || key.any { it.isWhitespace() || it.isISOControl() }) return Result.NotACode
        return Result.Key(key)
    }

    /** The part after `add?`, from `turbotype:add?…`, `https://…#add?…` or a bare `add?…`. */
    private fun queryPart(text: String): String? {
        val marker = "add?"
        val lower = text.lowercase()
        val at = when {
            lower.startsWith("$SCHEME:$marker") -> SCHEME.length + 1
            lower.startsWith("$SCHEME://$marker") -> SCHEME.length + 3
            lower.startsWith(marker) -> 0
            lower.startsWith("#$marker") -> 1
            lower.startsWith("http://") || lower.startsWith("https://") ->
                lower.indexOf("#$marker").takeIf { it >= 0 }?.plus(1) ?: return null
            else -> return null
        }
        if (text.any { it.isWhitespace() }) return null
        return text.substring(at + marker.length)
    }

    /** For tests and for symmetry with the page: the link for [apiKey]. */
    fun link(apiKey: String): String = "$SCHEME:add?v=$VERSION&k=${encodeKey(apiKey)}"

    fun encodeKey(apiKey: String): String = base64UrlEncode(xor(apiKey.toByteArray(Charsets.UTF_8)))

    fun decodeKey(encoded: String): String? {
        val bytes = base64UrlDecode(encoded) ?: return null
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
            decoder.decode(java.nio.ByteBuffer.wrap(xor(bytes))).toString()
        } catch (e: java.nio.charset.CharacterCodingException) {
            null
        }
    }

    private fun xor(bytes: ByteArray) = ByteArray(bytes.size) { i -> (bytes[i].toInt() xor MASK[i % MASK.size].toInt()).toByte() }

    // java.util.Base64 needs API 26 and android.util.Base64 doesn't run in unit tests, so a
    // small URL-safe Base64 here.
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    private fun base64UrlEncode(data: ByteArray): String {
        val out = StringBuilder()
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xFF else 0
            out.append(ALPHABET[b0 shr 2])
            out.append(ALPHABET[((b0 and 3) shl 4) or (b1 shr 4)])
            if (i + 1 < data.size) out.append(ALPHABET[((b1 and 15) shl 2) or (b2 shr 6)])
            if (i + 2 < data.size) out.append(ALPHABET[b2 and 63])
            i += 3
        }
        return out.toString()
    }

    private fun base64UrlDecode(text: String): ByteArray? {
        // Also accept standard Base64 and padding, in case the link went through something
        // that rewrote it.
        val clean = text.trimEnd('=').replace('+', '-').replace(' ', '-').replace('/', '_')
        if (clean.isEmpty() || clean.length % 4 == 1) return null
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (c in clean) {
            val v = ALPHABET.indexOf(c)
            if (v < 0) return null
            buffer = (buffer shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    private fun percentDecode(s: String): String? = try {
        java.net.URLDecoder.decode(s, "UTF-8")
    } catch (e: IllegalArgumentException) {
        null
    }
}
