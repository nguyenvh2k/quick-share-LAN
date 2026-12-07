package me.meocoder.quickshare.data

import org.junit.Assert.*
import org.junit.Test

class OutgoingFileNameTest {
    @Test fun galleryNameWithoutExtensionUsesMimeSuffix() {
        assertEquals("IMG_1234.jpg", OutgoingFileName.resolve("IMG_1234", "jpg"))
        assertEquals("20260101.heic", OutgoingFileName.resolve("20260101", "heic"))
    }
    @Test fun preservesExistingExtensionAndNeverGuessesUnknownType() {
        assertEquals("IMG_1234.JPEG", OutgoingFileName.resolve("IMG_1234.JPEG", "jpg"))
        assertEquals("photo.png", OutgoingFileName.resolve("photo.png", "jpg"))
        assertEquals("file", OutgoingFileName.resolve("file", null))
    }
    @Test fun removesPathAndKeepsSuffixWithinNameLimit() {
        assertEquals("photo.jpg", OutgoingFileName.resolve("../../photo", "jpg"))
        val longName = OutgoingFileName.resolve("x".repeat(150), "jpeg")
        assertTrue(longName.endsWith(".jpeg"))
        assertEquals(120, longName.length)
    }
}
