package com.resomi.chareditor.data.local

import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnderlayStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun samplePngBytes(
        width: Int = 64,
        height: Int = 64,
    ): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    @Test
    fun `rejects invalid and path-traversal character codes`() {
        val dir = tempFolder.newFolder("underlays")
        val store = FileUnderlayStore(dir, validateImageBounds = { true })
        val invalidCodes = listOf("", "3FFF", "A000", "../4E8C", "4E8C/a", "4E8", "4E8G")

        for (bad in invalidCodes) {
            assertNull(store.photoFileFor(bad))
            assertFalse(store.deletePhoto(bad))
            val threw =
                runCatching {
                    store.savePhoto(bad, ByteArrayInputStream(byteArrayOf(1, 2, 3)))
                }.isFailure
            assertTrue("Expected failure for code=$bad", threw)
        }
    }

    @Test
    fun `saves decodes within max dimension cap and deletes valid image per character code`() {
        val dir = tempFolder.newFolder("underlays")
        val store = FileUnderlayStore(dir)
        val png = samplePngBytes(512, 256)

        val saved = store.savePhoto("6c38", ByteArrayInputStream(png))
        assertEquals("6C38.img", saved.name)
        assertEquals(saved.absolutePath, store.photoFileFor("6C38")?.absolutePath)

        val decoded = FileUnderlayStore.decodeDownsampledBitmap(saved, maxDimensionPx = 128)
        assertNotNull(decoded)
        assertTrue(decoded!!.width <= 128 && decoded.height <= 128)
        decoded.recycle()

        assertTrue(store.deletePhoto("6C38"))
        assertNull(store.photoFileFor("6C38"))
    }

    @Test
    fun `enforces max byte cap and preserves existing photo on invalid replacement`() {
        val dir = tempFolder.newFolder("underlays")
        val store =
            FileUnderlayStore(dir, maxBytes = 1024, validateImageBounds = { file ->
                file.readBytes().firstOrNull() ==
                    0x89.toByte()
            })
        val validHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val saved = store.savePhoto("4E8C", ByteArrayInputStream(validHeader))
        assertTrue(saved.exists())

        // Oversized upload fails and does not leave .tmp or overwrite existing valid photo.
        val oversized = ByteArray(2048) { 0x89.toByte() }
        val overErr = runCatching { store.savePhoto("4E8C", ByteArrayInputStream(oversized)) }.exceptionOrNull()
        assertNotNull(overErr)
        assertFalse(dir.listFiles().orEmpty().any { it.name.endsWith(".tmp") })
        assertEquals(4L, store.photoFileFor("4E8C")?.length())

        // Non-image upload fails and keeps existing valid photo intact.
        val invalidErr = runCatching { store.savePhoto("4E8C", ByteArrayInputStream("not an image".toByteArray())) }.exceptionOrNull()
        assertNotNull(invalidErr)
        assertEquals(4L, store.photoFileFor("4E8C")?.length())
    }
}
