package com.berkbb.channellogos.ui

import com.berkbb.channellogos.logos.LogoCandidate

/**
 * Keeps what the user decided by hand when the channels are read again (after a write, a setting,
 * a USB stick): the logos picked in the picker and the selection. Without it every rescan put the
 * automatic suggestion back, and "Write Selected" wrote logos the user had not chosen.
 */
internal object ManualChoices {

    /**
     * The [automatic] suggestions with the user's picks over them. [chosen] maps a channel to the
     * picked logo, or to null when the user picked "no logo" for it.
     */
    fun suggestions(automatic: Map<Long, LogoCandidate>, chosen: Map<Long, LogoCandidate?>): Map<Long, LogoCandidate> {
        val result = HashMap(automatic)
        for ((id, candidate) in chosen) {
            if (candidate == null) result.remove(id) else result[id] = candidate
        }
        return result
    }

    /**
     * The selection after a rescan. A selected channel stays selected while it is still offered
     * the same logo (or is preselected anyway); a channel whose suggestion changed on its own is
     * not written without a look. Channels preselected now but not at the last scan (a new match)
     * are added; ones the user took out of the selection are not put back.
     */
    fun selection(
        selected: Set<Long>,
        before: Map<Long, LogoCandidate>,
        now: Map<Long, LogoCandidate>,
        preselectedBefore: Set<Long>,
        preselectedNow: Set<Long>
    ): Set<Long> {
        val kept = selected.filter { id ->
            val candidate = now[id]
            candidate != null && (candidate.id == before[id]?.id || id in preselectedNow)
        }
        return kept.toSet() + (preselectedNow - preselectedBefore)
    }
}
