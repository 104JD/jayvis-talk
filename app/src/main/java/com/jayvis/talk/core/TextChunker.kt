package com.jayvis.talk.core

object TextChunker {
    fun sanitizeForSpeech(raw: String): String {
        return raw
            .replace(Regex("""\*\*(.+?)\*\*"""), "$1")
            .replace(Regex("""\*(.+?)\*"""), "$1")
            .replace(Regex("""__(.+?)__"""), "$1")
            .replace(Regex("""`+([^`]+)`+"""), "$1")
            .replace(Regex("""^\s*#{1,6}\s*""", RegexOption.MULTILINE), "")
            .replace(Regex("""^\s*[-*•]\s+""", RegexOption.MULTILINE), "")
            .replace(Regex("""https?://\S+"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    fun splitIntoChunks(text: String, maxChunkLength: Int = 260): List<String> {
        val clean = sanitizeForSpeech(text)
        if (clean.isEmpty()) return emptyList()
        if (clean.length <= maxChunkLength) return listOf(clean)

        val sentences = clean.split(Regex("""(?<=[.!?।])\s+"""))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        for (sentence in sentences) {
            if (sentence.length > maxChunkLength) {
                if (current.isNotEmpty()) {
                    chunks.add(current.toString().trim())
                    current.clear()
                }
                // Hard split long sentence on word boundaries
                var start = 0
                while (start < sentence.length) {
                    val end = (start + maxChunkLength).coerceAtMost(sentence.length)
                    val cut = if (end < sentence.length) {
                        val lastSpace = sentence.lastIndexOf(' ', end)
                        if (lastSpace > start + 40) lastSpace else end
                    } else end
                    chunks.add(sentence.substring(start, cut).trim())
                    start = cut
                    while (start < sentence.length && sentence[start] == ' ') start++
                }
            } else if (current.length + sentence.length + 1 <= maxChunkLength) {
                if (current.isNotEmpty()) current.append(' ')
                current.append(sentence)
            } else {
                if (current.isNotEmpty()) {
                    chunks.add(current.toString().trim())
                    current.clear()
                }
                current.append(sentence)
            }
        }
        if (current.isNotEmpty()) {
            chunks.add(current.toString().trim())
        }
        return chunks
    }

    fun containsDevanagari(text: String): Boolean {
        return text.any { it in '\u0900'..'\u097F' }
    }
}
