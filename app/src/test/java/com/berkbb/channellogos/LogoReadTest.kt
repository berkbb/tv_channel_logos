package com.berkbb.channellogos

import com.berkbb.channellogos.backup.LogoBackups
import com.berkbb.channellogos.backup.LogoBackups.Original
import com.berkbb.channellogos.tv.LogoRead
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A logo that could not be read must never be taken for "the channel has no logo". */
class LogoReadTest {

    private fun base64(text: String) = java.util.Base64.getEncoder().encodeToString(text.toByteArray())

    @Test
    fun logosNoLogoAndFailedReadsAreToldApart() {
        val output = "1\t${base64("one")}\nNONE 2\nFAIL 3 java.lang.IllegalStateException: boom\n"
        val read = LogoRead.parse(output, listOf(1L, 2L, 3L, 4L))
        assertEquals(setOf(1L), read.logos.keys)
        assertArrayEquals("one".toByteArray(), read.logos[1L])
        assertEquals(setOf(2L), read.none)
        assertEquals(setOf(3L), read.failed)
        // 4 got no line at all: it is in none of the three
    }

    @Test
    fun aCutOrDamagedLineIsNotALogoAndNotNoLogo() {
        val read = LogoRead.parse("1\t!!not base64!!\n2\t\nNONE\nNONE x\n", listOf(1L, 2L))
        assertTrue(read.logos.isEmpty())
        assertTrue(read.none.isEmpty())
        assertTrue(read.failed.isEmpty())
    }

    @Test
    fun linesAboutOtherChannelsAreIgnoredAndContradictionsAreNotNoLogo() {
        val read = LogoRead.parse("NONE 9\n9\t${base64("x")}\nNONE 1\nFAIL 1 later\nNONE 2\n2\t${base64("two")}\n", listOf(1L, 2L))
        assertEquals(setOf(2L), read.logos.keys)
        assertTrue(read.none.isEmpty())
        assertEquals(setOf(1L), read.failed)
    }

    @Test
    fun theOriginalIsKeptOnlyWhenItIsKnown() {
        val read = LogoRead(mapOf(1L to "one".toByteArray()), none = setOf(2L, 5L), failed = setOf(3L, 6L))
        // The logo came back: that is the original, whatever the channel list said
        assertArrayEquals("one".toByteArray(), (LogoBackups.originalFrom(1, read, hadLogo = true) as Original.Present).png)
        assertTrue(LogoBackups.originalFrom(1, read, hadLogo = false) is Original.Present)
        // The TV says the channel has no logo, and the channel list agrees
        assertEquals(Original.Absent, LogoBackups.originalFrom(2, read, hadLogo = false))
        // The channel list saw a logo but no bytes came back: never "it had none"
        assertNull(LogoBackups.originalFrom(5, read, hadLogo = true))
        assertNull(LogoBackups.originalFrom(6, read, hadLogo = true))
        assertNull(LogoBackups.originalFrom(4, read, hadLogo = true))
        // No answer at all (the helper stopped): unknown, even for a channel listed without a logo
        assertNull(LogoBackups.originalFrom(4, read, hadLogo = false))
        // The read is refused as it was when the channels were listed (no logo there either)
        assertEquals(Original.Absent, LogoBackups.originalFrom(3, read, hadLogo = false))
    }

    @Test
    fun theDigestSentWithALogoIsLowercaseHexSha256() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", LogoBackups.sha256("abc".toByteArray()))
    }
}
