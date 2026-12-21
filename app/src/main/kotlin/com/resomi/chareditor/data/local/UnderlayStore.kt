package com.resomi.chareditor.data.local

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.File
import java.io.InputStream
import kotlin.math.max

/**
 * Persistent per-character reference underlay image store backed by `filesDir/underlays/`.
 * Images are strictly local UI tracing aids and are never serialized into character JSON.
 */
interface UnderlayStore {
    fun savePhoto(
        code: String,
        input: InputStream,
        sourceSha: String? = null,
    ): File

    fun photoFileFor(code: String): File?

    /**
     * Returns the GitHub blob SHA sidecar if the cached image was auto-fetched from
     * `arthurhsu/calligraphy/assets`, or `null` if it is a custom user-picked local photo.
     */
    fun cachedSourceShaFor(code: String): String? = null

    fun deletePhoto(code: String): Boolean

    companion object {
        const val MAX_UNDERLAY_BYTES: Int = 10 * 1024 * 1024
        const val DEFAULT_MAX_DECODE_DIM_PX: Int = 1024
    }
}

class FileUnderlayStore(
    private val underlaysDir: File,
    private val maxBytes: Int = UnderlayStore.MAX_UNDERLAY_BYTES,
    private val validateImageBounds: (File) -> Boolean = ::defaultValidateImageBounds,
) : UnderlayStore {
    override fun savePhoto(
        code: String,
        input: InputStream,
        sourceSha: String?,
    ): File {
        val canonical = requireCanonicalCode(code)
        if (!underlaysDir.exists() && !underlaysDir.mkdirs()) {
            throw IllegalStateException("Could not create underlays directory")
        }
        val tmpFile = File(underlaysDir, "$canonical.img.tmp")
        val targetFile = File(underlaysDir, "$canonical.img")
        val shaFile = File(underlaysDir, "$canonical.sha")
        try {
            copyBounded(input, tmpFile, maxBytes)
            if (tmpFile.length() <= 0L) {
                throw IllegalArgumentException("Selected image file is empty")
            }
            if (!validateImageBounds(tmpFile)) {
                throw IllegalArgumentException("Selected file is not a supported image")
            }
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
            if (sourceSha != null) {
                shaFile.writeText(sourceSha, Charsets.UTF_8)
            } else if (shaFile.exists()) {
                shaFile.delete()
            }
            return targetFile
        } catch (e: Exception) {
            tmpFile.delete()
            throw e
        }
    }

    override fun photoFileFor(code: String): File? {
        val canonical = normalizeCanonicalCode(code) ?: return null
        val file = File(underlaysDir, "$canonical.img")
        return if (file.isFile && file.length() > 0L) file else null
    }

    override fun cachedSourceShaFor(code: String): String? {
        val canonical = normalizeCanonicalCode(code) ?: return null
        val shaFile = File(underlaysDir, "$canonical.sha")
        if (!shaFile.isFile) return null
        return runCatching { shaFile.readText(Charsets.UTF_8).trim() }.getOrNull()
    }

    override fun deletePhoto(code: String): Boolean {
        val canonical = normalizeCanonicalCode(code) ?: return false
        val file = File(underlaysDir, "$canonical.img")
        val shaFile = File(underlaysDir, "$canonical.sha")
        if (shaFile.exists()) shaFile.delete()
        return if (file.exists()) file.delete() else false
    }

    companion object {
        private val CANONICAL_CODE_REGEX = Regex("^[4-9][0-9A-F]{3}$")

        fun create(context: Context): FileUnderlayStore = FileUnderlayStore(File(context.applicationContext.filesDir, "underlays"))

        fun decodeDownsampledBitmap(
            file: File,
            maxDimensionPx: Int = UnderlayStore.DEFAULT_MAX_DECODE_DIM_PX,
        ): Bitmap? {
            if (!file.isFile || file.length() <= 0L || maxDimensionPx <= 0) return null
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
            val rawW = boundsOpts.outWidth
            val rawH = boundsOpts.outHeight
            if (rawW <= 0 || rawH <= 0) return null

            var sampleSize = 1
            while (max(rawW / sampleSize, rawH / sampleSize) > maxDimensionPx) {
                sampleSize *= 2
            }
            val decodeOpts =
                BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null
            return applyExifOrientation(file, decoded)
        }

        fun normalizeCanonicalCode(code: String): String? {
            val upper = code.trim().uppercase()
            return if (CANONICAL_CODE_REGEX.matches(upper)) upper else null
        }

        private fun requireCanonicalCode(code: String): String =
            requireNotNull(normalizeCanonicalCode(code)) {
                "Invalid character code for underlay storage: $code"
            }

        private fun copyBounded(
            input: InputStream,
            dest: File,
            maxBytes: Int,
        ) {
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            dest.outputStream().use { out ->
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    total += read
                    if (total > maxBytes.toLong()) {
                        throw IllegalArgumentException(
                            "Image exceeds ${maxBytes / (1024 * 1024)} MB limit",
                        )
                    }
                    out.write(buffer, 0, read)
                }
                out.flush()
            }
        }

        private fun defaultValidateImageBounds(file: File): Boolean {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            return opts.outWidth > 0 && opts.outHeight > 0
        }

        private fun applyExifOrientation(
            file: File,
            bitmap: Bitmap,
        ): Bitmap {
            val orientation =
                runCatching {
                    ExifInterface(file.absolutePath).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL,
                    )
                }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.postRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.postRotate(270f)
                    matrix.postScale(-1f, 1f)
                }
                else -> return bitmap
            }
            return runCatching {
                val transformed = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                if (transformed !== bitmap) bitmap.recycle()
                transformed
            }.getOrDefault(bitmap)
        }
    }
}
