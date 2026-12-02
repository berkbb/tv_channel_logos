package com.berkbb.channellogos

import com.berkbb.channellogos.logos.FileLogoSource
import com.berkbb.channellogos.logos.LogoImage
import com.berkbb.channellogos.logos.readLimited
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

/** Content from the internet, a stick or the TV's storage is read with a limit. */
class BoundedReadsTest {

    @Test
    fun aDownloadIsReadUpToItsLimit() {
        val bytes = ByteArray(100_000) { it.toByte() }
        assertArrayEquals(bytes, readLimited(bytes.inputStream(), 100_000))
        assertArrayEquals(ByteArray(0), readLimited(ByteArray(0).inputStream(), 10))
        assertThrows(IllegalStateException::class.java) { readLimited(bytes.inputStream(), 99_999) }
    }

    @Test
    fun aHugeFileIsNotReadIntoMemory() {
        val file = File.createTempFile("logo", ".png")
        try {
            file.writeText("small")
            assertEquals("small", FileLogoSource().read(file.path).toString(Charsets.UTF_8))
            // A sparse file: over the limit without taking the space
            RandomAccessFile(file, "rw").use { it.setLength(FileLogoSource.MAX_FILE_BYTES + 1) }
            assertThrows(IllegalStateException::class.java) { FileLogoSource().read(file.path) }
        } finally {
            file.delete()
        }
    }

    @Test
    fun aVeryWideOrTallImageIsDecodedReduced() {
        assertEquals(1, LogoImage.sampleSize(136, 104))
        assertEquals(1, LogoImage.sampleSize(400, 400))
        // 60000×200 was decoded at full size (48 MB of pixels): the height never allowed a reduction
        assertEquals(128, LogoImage.sampleSize(60000, 200))
        assertEquals(256, LogoImage.sampleSize(200, 60000))
        // A 12 MP photo keeps at least twice the box on the side that decides its fitted size
        val sample = LogoImage.sampleSize(4000, 3000)
        assertEquals(8, sample)
        assert(4000 / sample >= LogoImage.WIDTH * 2 || 3000 / sample >= LogoImage.HEIGHT * 2)
        // Not an image (bounds of -1): nothing to reduce
        assertEquals(1, LogoImage.sampleSize(-1, -1))
    }
}
