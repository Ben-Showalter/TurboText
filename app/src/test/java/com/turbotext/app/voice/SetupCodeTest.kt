// From TurboType (github.com/Ben-Showalter/TurboType), branch claude/fireworks-voice,
// app/src/test/java/com/turbotype/app/voice/SetupCodeTest.kt. Modified for TurboText: package name only.
package com.turbotext.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupCodeTest {
    private val key = "fw_TestKey123ABCxyz"

    /** Made by tools/setup-code/setup-code.html in a browser for [key]: the app must read what
     *  the page writes. */
    private val pageLink = "turbotype:add?v=1&k=MgItNgonDTsAWUJXRzQyYw5ILg"

    @Test fun readsTheLinkThePageMakes() {
        assertEquals(SetupCode.Result.Key(key), SetupCode.parse(pageLink))
    }

    @Test fun encodesLikeThePage() {
        assertEquals(pageLink, SetupCode.link(key))
    }

    @Test fun keyIsNotPlainTextInTheLink() {
        assertFalse(SetupCode.link(key).contains(key))
        assertFalse(SetupCode.link(key).contains("TestKey"))
    }

    @Test fun roundTripsLongAndOddKeys() {
        for (k in listOf("a", "ab", "abc", "x".repeat(64), "fw_3ZQx-9_Ab+c/d=")) {
            assertEquals(SetupCode.Result.Key(k), SetupCode.parse(SetupCode.link(k)))
        }
    }

    @Test fun acceptsOtherForms() {
        val query = pageLink.substringAfter("turbotype:")
        assertEquals(SetupCode.Result.Key(key), SetupCode.parse("  $pageLink\n"))
        assertEquals(SetupCode.Result.Key(key), SetupCode.parse("TurboType:$query"))
        assertEquals(SetupCode.Result.Key(key), SetupCode.parse(query))
        assertEquals(SetupCode.Result.Key(key), SetupCode.parse("https://example.com/turbotype#$query"))
        assertEquals(SetupCode.Result.Key(key), SetupCode.parse("$pageLink&later=field"))
        // Standard Base64 with padding, in case something rewrote the link.
        val std = SetupCode.encodeKey(key).replace('-', '+').replace('_', '/') + "=="
        val escaped = std.replace("+", "%2B").replace("/", "%2F").replace("=", "%3D")
        assertEquals(SetupCode.Result.Key(key), SetupCode.parse("turbotype:add?v=1&k=$escaped"))
    }

    @Test fun rejectsWhatIsNotACode() {
        for (text in listOf(
            "", "hello", "https://example.com", "turbotype:add?v=1", "turbotype:add?k=abc",
            "othertype:add?v=1&k=MgItNg", "turbotype:add?v=1&k=***", "turbotype:add?v=1&k=a",
            "turbotype:add?v=0&k=MgItNg", "turbotype:add?v=1&k=Mg It",
        )) {
            assertEquals(text, SetupCode.Result.NotACode, SetupCode.parse(text))
        }
    }

    @Test fun newerVersionIsTooNew() {
        assertEquals(SetupCode.Result.TooNew, SetupCode.parse("turbotype:add?v=2&k=MgItNg"))
    }

    @Test fun decodedKeyWithSpacesIsRefused() {
        assertTrue(SetupCode.parse(SetupCode.link("has space")) is SetupCode.Result.NotACode)
    }
}
