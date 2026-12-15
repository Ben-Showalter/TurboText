// Shared by the four Turbo apps: keep the copies the same apart from the package line.
package com.turbotext.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class KeyShareRulesTest {
    private val own = VoiceSetup(key = "own", savedAt = 100)

    @Test fun newestWins() {
        val newer = VoiceSetup(key = "new", savedAt = 200)
        val older = VoiceSetup(key = "old", savedAt = 50)
        assertSame(newer, KeyShareRules.newest(own, listOf(older, newer)))
    }

    @Test fun ownKeptOnTieOrNothingNewer() {
        assertSame(own, KeyShareRules.newest(own, listOf(VoiceSetup(key = "x", savedAt = 100))))
        assertSame(own, KeyShareRules.newest(own, emptyList()))
    }

    @Test fun newerRemovalWins() {
        val removal = VoiceSetup(key = "", savedAt = 300)
        assertSame(removal, KeyShareRules.newest(own, listOf(removal)))
    }

    @Test fun freshInstallTakesOldKeyWithoutTime() {
        val fresh = VoiceSetup()
        val oldKey = VoiceSetup(key = "k", savedAt = 1)
        assertSame(oldKey, KeyShareRules.newest(fresh, listOf(oldKey)))
        // A fresh install's empty setup never spreads as a removal.
        assertSame(oldKey, KeyShareRules.newest(oldKey, listOf(fresh)))
    }

    @Test fun managedKeyTakesLinkOrPlainKey() {
        assertEquals("fw_TestKey123ABCxyz",
            KeyShareRules.managedKey("turbotype:add?v=1&k=MgItNgonDTsAWUJXRzQyYw5ILg"))
        assertEquals("plainKey42", KeyShareRules.managedKey("  plainKey42 "))
        assertNull(KeyShareRules.managedKey("turbotype:add?v=9&k=abc"))
        assertNull(KeyShareRules.managedKey("two words"))
        assertNull(KeyShareRules.managedKey(""))
    }

    @Test fun applyManagedKeepsBlankFields() {
        val base = VoiceSetup(key = "k", server = "https://a/v1", speechModel = "s", savedAt = 5)
        val result = KeyShareRules.applyManaged(base, ManagedValues(server = "https://b/v1"), 999)
        assertEquals(VoiceSetup(key = "k", server = "https://b/v1", speechModel = "s", savedAt = 999), result)
    }

    @Test fun stampChangesOnlyWithValues() {
        val a = ManagedValues(key = "k", server = "s")
        assertEquals(KeyShareRules.managedStamp(a), KeyShareRules.managedStamp(a.copy()))
        assertNotEquals(KeyShareRules.managedStamp(a), KeyShareRules.managedStamp(a.copy(key = "k2")))
        assertNotEquals(KeyShareRules.managedStamp(ManagedValues(key = "ab")),
            KeyShareRules.managedStamp(ManagedValues(server = "ab")))
    }
}
