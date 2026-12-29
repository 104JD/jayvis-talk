package com.jayvis.talk.core

/** Picks the best transcript from recognition candidates, falling back to the last partial result. */
object TranscriptPicker {
    fun pick(candidates: List<String>?, lastPartial: String?): String {
        val best = candidates?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }
        if (best != null) return best
        return lastPartial?.trim().orEmpty()
    }

    /** In wake mode, any candidate containing the wake phrase wins. */
    fun pickWake(candidates: List<String>?, lastPartial: String?): String? {
        val all = (candidates ?: emptyList()) + listOfNotNull(lastPartial)
        return all.map { it.trim() }.firstOrNull { it.isNotEmpty() && WakePhraseMatcher.matchWakePhrase(it).matched }
    }
}
