package app.shilex.android.wake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakePhraseTest {
    private fun result(vararg words: Pair<String, Double>) =
        """{"result":[${words.joinToString(",") { """{"word":"${it.first}","conf":${it.second}}""" }}]}"""

    @Test
    fun acceptsTheNameAfterAnOpenerOrAlone() {
        assertTrue(WakePhrase.matches(result("hey" to 1.0, "jarvis" to 0.9), 0.5))
        assertTrue(WakePhrase.matches(result("jarvis" to 0.8), 0.5))
        assertEquals(0.61, WakePhrase.confidence(result("hey" to 0.3, "jarvis" to 0.61))!!, 1e-9)
    }

    @Test
    fun rejectsWeakOrMidSentenceNames() {
        assertFalse(WakePhrase.matches(result("hey" to 1.0, "jarvis" to 0.3), 0.5))
        assertNull(WakePhrase.confidence(result("[unk]" to 1.0, "jarvis" to 1.0)))
        assertNull(WakePhrase.confidence("""{"text":""}"""))
    }

    @Test
    fun backoffGrowsAndCaps() {
        assertEquals(2_000L, WakeListener.backoffMs(1))
        assertEquals(60_000L, WakeListener.backoffMs(20))
    }
}

class WakePhraseMusicTest {
    @Test
    fun underAVideoTheNameAloneDoesNotWake() {
        val nameOnly = """{"result":[{"word":"jarvis","conf":1.0}]}"""
        val full = """{"result":[{"word":"hey","conf":1.0},{"word":"jarvis","conf":1.0}]}"""
        assertFalse(WakePhrase.matches(nameOnly, 0.5, needOpener = true))
        assertTrue(WakePhrase.matches(full, 0.5, needOpener = true))
        assertTrue(WakePhrase.onlyThePhrase("hey Jarvis"))
        assertTrue(WakePhrase.onlyThePhrase("hey jarv"))
        assertFalse(WakePhrase.onlyThePhrase("Jarvis go back"))
    }
}
