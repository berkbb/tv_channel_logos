package com.berkbb.channellogos

import com.berkbb.channellogos.logos.LogoCandidate
import com.berkbb.channellogos.logos.LogoSource
import com.berkbb.channellogos.logos.NameMatcher
import com.berkbb.channellogos.ui.ManualChoices
import org.junit.Assert.assertEquals
import org.junit.Test

/** A rescan must not undo what the user picked or selected by hand. */
class ManualChoicesTest {

    private fun candidate(id: String) = LogoCandidate(LogoSource.GITHUB, id, NameMatcher.Strength.EXACT, id)

    @Test
    fun aPickedLogoStaysOverTheSuggestionAndNoLogoStaysNoLogo() {
        val automatic = mapOf(1L to candidate("auto-1"), 2L to candidate("auto-2"), 3L to candidate("auto-3"))
        val merged = ManualChoices.suggestions(automatic, mapOf(1L to candidate("picked"), 2L to null, 4L to candidate("drawn")))
        assertEquals(mapOf(1L to "picked", 3L to "auto-3", 4L to "drawn"), merged.mapValues { it.value.id })
    }

    @Test
    fun theSelectionSurvivesARescan() {
        val suggestions = mapOf(1L to candidate("a"), 2L to candidate("b"), 3L to candidate("c"))
        // 1 was preselected and kept, 2 was preselected and deselected by the user, 3 was added by hand
        val selected = ManualChoices.selection(setOf(1L, 3L), suggestions, suggestions, preselectedBefore = setOf(1L, 2L), preselectedNow = setOf(1L, 2L))
        assertEquals(setOf(1L, 3L), selected)
    }

    @Test
    fun theFirstScanPreselectsAndANewMatchIsAdded() {
        val now = mapOf(1L to candidate("a"), 2L to candidate("b"))
        assertEquals(setOf(1L), ManualChoices.selection(emptySet(), emptyMap(), now, emptySet(), setOf(1L)))
        // A USB stick brought a safe match for 2
        assertEquals(setOf(1L, 2L), ManualChoices.selection(setOf(1L), now, now, setOf(1L), setOf(1L, 2L)))
    }

    @Test
    fun aSuggestionThatChangedOnItsOwnIsNotWrittenUnseen() {
        val before = mapOf(1L to candidate("a"), 2L to candidate("b"), 3L to candidate("c"))
        // 1 lost its suggestion, 2 got another logo that is not a safe match, 3 got another one that is
        val now = mapOf(2L to candidate("other"), 3L to candidate("safe"))
        val selected = ManualChoices.selection(setOf(1L, 2L, 3L), before, now, preselectedBefore = setOf(3L), preselectedNow = setOf(3L))
        assertEquals(setOf(3L), selected)
    }
}
