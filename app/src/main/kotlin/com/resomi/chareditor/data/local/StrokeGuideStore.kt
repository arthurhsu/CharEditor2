package com.resomi.chareditor.data.local

import android.content.Context
import java.io.File

/**
 * Persistent local disk cache (`filesDir/stroke_guides/{CODE}.svg`) for AnimCJK stroke-order SVGs
 * so previously fetched character guides work 100% offline.
 */
interface StrokeGuideStore {
    fun loadGuideSvg(code: String): String?

    fun saveGuideSvg(
        code: String,
        svg: String,
    )
}

class FileStrokeGuideStore(
    private val guidesDir: File,
    private val maxBytes: Int = MAX_GUIDE_BYTES,
) : StrokeGuideStore {
    private val lock = Any()

    override fun loadGuideSvg(code: String): String? =
        synchronized(lock) {
            val canonical = FileUnderlayStore.normalizeCanonicalCode(code) ?: return null
            val file = File(guidesDir, "$canonical.svg")
            if (!file.isFile || file.length() <= 0L || file.length() > maxBytes.toLong()) return null
            runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        }

    override fun saveGuideSvg(
        code: String,
        svg: String,
    ) {
        synchronized(lock) {
            val canonical = FileUnderlayStore.normalizeCanonicalCode(code) ?: return
            val bytes = svg.toByteArray(Charsets.UTF_8)
            if (bytes.isEmpty() || bytes.size > maxBytes) return
            if (!guidesDir.isDirectory && !guidesDir.mkdirs() && !guidesDir.isDirectory) return
            val tmp = File(guidesDir, "$canonical.svg.tmp")
            val target = File(guidesDir, "$canonical.svg")
            try {
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            } catch (_: Exception) {
                tmp.delete()
            }
        }
    }

    companion object {
        private const val MAX_GUIDE_BYTES: Int = 512 * 1024

        fun create(context: Context): FileStrokeGuideStore =
            FileStrokeGuideStore(File(context.applicationContext.filesDir, "stroke_guides"))
    }
}
