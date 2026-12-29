package com.jayvis.talk

import com.jayvis.talk.core.TextChunker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextChunkerTest {
    @Test
    fun stripsMarkdownAndSplitsLongText() {
        val raw = "**Good morning Jaya!** Here is your plan. " +
            "First, drink warm water and breathe deeply. " +
            "Second, your first session starts at nine. " +
            "Third, take a calm five-minute break before lunch. " +
            "Finally, enjoy your evening drive with relaxing music."

        val chunks = TextChunker.splitIntoChunks(raw, maxChunkLength = 100)
        assertTrue(chunks.size >= 3)
        assertTrue(chunks.all { it.length <= 100 })
        assertFalse(chunks.joinToString(" ").contains("**"))
    }

    @Test
    fun detectsDevanagariScript() {
        assertTrue(TextChunker.containsDevanagari("शुभ रात्रि जया"))
        assertFalse(TextChunker.containsDevanagari("Good evening Jaya"))
    }
}
