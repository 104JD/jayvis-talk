package com.jayvis.talk

import com.jayvis.talk.core.WakePhraseMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakePhraseMatcherTest {
    @Test
    fun matchesWakePhraseAndExtractsTrailingQuery() {
        val bare = WakePhraseMatcher.matchWakePhrase("Hey Jayvis")
        assertTrue(bare.matched)
        assertEquals("", bare.trailingQuery)

        val inline = WakePhraseMatcher.matchWakePhrase("Jarvis, what's my next class today?")
        assertTrue(inline.matched)
        assertEquals("what's my next class today?", inline.trailingQuery)

        val hindi = WakePhraseMatcher.matchWakePhrase("अरे जेविस आज का प्लान बताओ")
        assertTrue(hindi.matched)
        assertEquals("आज का प्लान बताओ", hindi.trailingQuery)

        val none = WakePhraseMatcher.matchWakePhrase("Good morning everyone")
        assertFalse(none.matched)
    }

    @Test
    fun recognizesPlayAndStopIntents() {
        assertTrue(WakePhraseMatcher.isPlayIntent("play"))
        assertTrue(WakePhraseMatcher.isPlayIntent("Yes play lecture"))
        assertTrue(WakePhraseMatcher.isPlayIntent("chalao"))
        assertFalse(WakePhraseMatcher.isPlayIntent("tell me about endocrine glands"))

        assertTrue(WakePhraseMatcher.isStopIntent("bye"))
        assertTrue(WakePhraseMatcher.isStopIntent("Thank you"))
        assertTrue(WakePhraseMatcher.isStopIntent("bas"))
        assertFalse(WakePhraseMatcher.isStopIntent("keep going with another question"))
    }
}
