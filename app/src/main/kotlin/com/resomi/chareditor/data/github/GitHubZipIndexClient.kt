package com.resomi.chareditor.data.github

import com.resomi.chareditor.domain.codec.CharacterJsonCodec
import com.resomi.chareditor.domain.model.Character
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream
import kotlin.coroutines.CoroutineContext

data class ZipCharEntry(
    val code: String,
    val text: String,
    val jsonBody: String,
    val tagsCsv: String,
)

sealed interface ZipArchiveDownloadResult {
    data class Downloaded(
        val zipFile: File,
    ) : ZipArchiveDownloadResult

    data class Error(
        val message: String,
    ) : ZipArchiveDownloadResult
}

sealed interface ZipStreamResult {
    data class Success(
        val parsedCount: Int,
        val skippedInvalidCount: Int,
    ) : ZipStreamResult

    data class Error(
        val message: String,
    ) : ZipStreamResult
}

interface GitHubZipIndexClient {
    /**
     * Downloads the commit-pinned ZIP archive to a bounded temporary file and validates all entries
     * before returning the file. Caller MUST delete [ZipArchiveDownloadResult.Downloaded.zipFile].
     */
    suspend fun downloadAndValidateArchive(commitSha: String): ZipArchiveDownloadResult

    /**
     * Streams validated `data/{4..9}/{CODE}.json` entries from [zipFile] in bounded batches.
     */
    suspend fun readCharacterBatches(
        zipFile: File,
        batchSize: Int = DEFAULT_BATCH_SIZE,
        onBatch: suspend (List<ZipCharEntry>) -> Unit,
    ): ZipStreamResult

    companion object {
        const val DEFAULT_BATCH_SIZE: Int = 200
    }
}

/**
 * Commit-pinned GitHub codeload ZIP archive client using stdlib [ZipInputStream] with strict
 * path-traversal rejection and compressed/per-entry/total-uncompressed byte caps.
 */
class OkHttpGitHubZipIndexClient(
    private val tempDir: File,
    private val httpClient: OkHttpClient = OkHttpGitHubRawClient.defaultHttpClient(),
    private val codeloadBaseUrl: String = DEFAULT_CODELOAD_BASE_URL,
    private val owner: String = OkHttpGitHubTreesClient.DEFAULT_OWNER,
    private val repo: String = OkHttpGitHubTreesClient.DEFAULT_REPO,
    private val maxCompressedBytes: Long = DEFAULT_MAX_COMPRESSED_BYTES,
    private val maxEntryBytes: Int = DEFAULT_MAX_ENTRY_BYTES,
    private val maxTotalUncompressedBytes: Long = DEFAULT_MAX_TOTAL_UNCOMPRESSED_BYTES,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) : GitHubZipIndexClient {
    override suspend fun downloadAndValidateArchive(commitSha: String): ZipArchiveDownloadResult {
        if (!SHA_REGEX.matches(commitSha)) {
            return ZipArchiveDownloadResult.Error("Invalid commit SHA for ZIP sync")
        }
        val ctx = currentCoroutineContext()
        val url = "${codeloadBaseUrl.trimEnd('/')}/$owner/$repo/zip/$commitSha"
        val request =
            try {
                Request
                    .Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .get()
                    .build()
            } catch (e: IllegalArgumentException) {
                return ZipArchiveDownloadResult.Error(e.message ?: "Invalid ZIP URL")
            }

        if (!tempDir.exists() && !tempDir.mkdirs()) {
            return ZipArchiveDownloadResult.Error("Could not create temporary ZIP cache directory")
        }
        val call = httpClient.newCall(request)
        val cancelHandle =
            ctx[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
        var tmpFile: File? = null
        var handedOff = false

        return try {
            ctx.ensureActive()
            val file = File.createTempFile("calligraphy-index-", ".zip", tempDir)
            tmpFile = file
            call.execute().use { response ->
                if (response.code != 200) {
                    return ZipArchiveDownloadResult.Error("ZIP download failed (HTTP ${response.code})")
                }
                val stream =
                    response.body?.byteStream()
                        ?: return ZipArchiveDownloadResult.Error("Empty ZIP response body")
                copyBoundedToFile(stream, file, maxCompressedBytes, ctx)
            }
            val validationError = validateZipSafety(file, ctx)
            if (validationError != null) {
                ZipArchiveDownloadResult.Error(validationError)
            } else {
                handedOff = true
                ZipArchiveDownloadResult.Downloaded(file)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            ZipArchiveDownloadResult.Error(e.message ?: "ZIP archive rejected")
        } catch (e: IOException) {
            if (!ctx.isActive || call.isCanceled()) {
                throw CancellationException("ZIP download cancelled", e)
            }
            ZipArchiveDownloadResult.Error(e.message ?: "Network error")
        } finally {
            cancelHandle?.dispose()
            if (!handedOff) {
                tmpFile?.delete()
            }
        }
    }

    override suspend fun readCharacterBatches(
        zipFile: File,
        batchSize: Int,
        onBatch: suspend (List<ZipCharEntry>) -> Unit,
    ): ZipStreamResult {
        val safeBatchSize = batchSize.coerceAtLeast(1)
        val ctx = currentCoroutineContext()
        var parsedCount = 0
        var skippedInvalid = 0
        var totalUncompressed = 0L
        var entryCount = 0
        val batch = ArrayList<ZipCharEntry>(safeBatchSize)
        val buffer = ByteArray(16 * 1024)

        return try {
            ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                while (true) {
                    ctx.ensureActive()
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > maxEntries) {
                        return ZipStreamResult.Error("ZIP archive exceeds $maxEntries entry limit")
                    }
                    val name = entry.name
                    if (!isSafeEntryPath(name)) {
                        return ZipStreamResult.Error("Unsafe ZIP entry path: $name")
                    }
                    if (entry.isDirectory) {
                        zis.closeEntry()
                        continue
                    }
                    val expectedCode = extractCanonicalCharCode(name)
                    if (expectedCode == null) {
                        totalUncompressed +=
                            skipEntryBounded(
                                zis = zis,
                                buffer = buffer,
                                remainingTotalBytes = maxTotalUncompressedBytes - totalUncompressed,
                                ctx = ctx,
                            )
                        zis.closeEntry()
                        continue
                    }
                    val entryBytes =
                        readEntryBytesBounded(
                            zis = zis,
                            buffer = buffer,
                            maxEntryBytes = maxEntryBytes,
                            remainingTotalBytes = maxTotalUncompressedBytes - totalUncompressed,
                            ctx = ctx,
                        )
                    totalUncompressed += entryBytes.size.toLong()
                    zis.closeEntry()

                    val jsonText = entryBytes.toString(Charsets.UTF_8)
                    val decoded =
                        try {
                            CharacterJsonCodec.decode(jsonText)
                        } catch (_: Exception) {
                            skippedInvalid++
                            continue
                        }
                    if (decoded.code != expectedCode) {
                        skippedInvalid++
                        continue
                    }
                    val tagsCsv =
                        decoded.glyphs
                            .flatMap { it.tags }
                            .distinct()
                            .joinToString(",")
                    batch.add(
                        ZipCharEntry(
                            code = decoded.code,
                            text = decoded.text,
                            jsonBody = jsonText,
                            tagsCsv = tagsCsv,
                        ),
                    )
                    parsedCount++
                    if (batch.size >= safeBatchSize) {
                        onBatch(batch.toList())
                        batch.clear()
                    }
                }
            }
            if (batch.isNotEmpty()) {
                onBatch(batch.toList())
                batch.clear()
            }
            ZipStreamResult.Success(parsedCount = parsedCount, skippedInvalidCount = skippedInvalid)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            ZipStreamResult.Error(e.message ?: "ZIP archive exceeds safety limits")
        } catch (e: IOException) {
            ZipStreamResult.Error("Failed to read ZIP archive: ${e.message ?: "I/O error"}")
        }
    }

    private fun validateZipSafety(
        zipFile: File,
        ctx: CoroutineContext,
    ): String? {
        var entryCount = 0
        var totalUncompressed = 0L
        val buffer = ByteArray(16 * 1024)
        return try {
            ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                while (true) {
                    ctx.ensureActive()
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > maxEntries) {
                        return "ZIP archive exceeds $maxEntries entry limit"
                    }
                    val name = entry.name
                    if (!isSafeEntryPath(name)) {
                        return "Unsafe ZIP entry path: $name"
                    }
                    if (!entry.isDirectory) {
                        val isCharJson = extractCanonicalCharCode(name) != null
                        var entryRead = 0L
                        while (true) {
                            ctx.ensureActive()
                            val n = zis.read(buffer)
                            if (n == -1) break
                            entryRead += n.toLong()
                            totalUncompressed += n.toLong()
                            if (isCharJson && entryRead > maxEntryBytes.toLong()) {
                                return "ZIP entry $name exceeds ${maxEntryBytes / 1024} KB limit"
                            }
                            if (totalUncompressed > maxTotalUncompressedBytes) {
                                return "ZIP archive uncompressed size exceeds ${maxTotalUncompressedBytes / (1024 * 1024)} MB limit"
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }
            if (entryCount == 0) {
                "Archive is empty or not a valid ZIP file"
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            "Corrupted ZIP archive: ${e.message ?: "I/O error"}"
        }
    }

    private fun copyBoundedToFile(
        input: java.io.InputStream,
        dest: File,
        maxBytes: Long,
        ctx: CoroutineContext,
    ) {
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        dest.outputStream().buffered().use { out ->
            while (true) {
                ctx.ensureActive()
                val read = input.read(buffer)
                if (read == -1) break
                total += read.toLong()
                require(total <= maxBytes) { "ZIP download exceeds ${maxBytes / (1024 * 1024)} MB limit" }
                out.write(buffer, 0, read)
            }
            out.flush()
        }
    }

    private fun readEntryBytesBounded(
        zis: ZipInputStream,
        buffer: ByteArray,
        maxEntryBytes: Int,
        remainingTotalBytes: Long,
        ctx: CoroutineContext,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        var entryTotal = 0
        while (true) {
            ctx.ensureActive()
            val n = zis.read(buffer)
            if (n == -1) break
            entryTotal += n
            require(entryTotal <= maxEntryBytes) { "ZIP entry exceeds ${maxEntryBytes / 1024} KB limit" }
            require(entryTotal.toLong() <= remainingTotalBytes) { "ZIP archive exceeds total uncompressed size limit" }
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun skipEntryBounded(
        zis: ZipInputStream,
        buffer: ByteArray,
        remainingTotalBytes: Long,
        ctx: CoroutineContext,
    ): Long {
        var skipped = 0L
        while (true) {
            ctx.ensureActive()
            val n = zis.read(buffer)
            if (n == -1) break
            skipped += n.toLong()
            require(skipped <= remainingTotalBytes) { "ZIP archive exceeds total uncompressed size limit" }
        }
        return skipped
    }

    companion object {
        const val DEFAULT_CODELOAD_BASE_URL: String = "https://codeload.github.com"
        const val DEFAULT_MAX_COMPRESSED_BYTES: Long = 24L * 1024L * 1024L
        const val DEFAULT_MAX_ENTRY_BYTES: Int = 1 * 1024 * 1024
        const val DEFAULT_MAX_TOTAL_UNCOMPRESSED_BYTES: Long = 64L * 1024L * 1024L
        const val DEFAULT_MAX_ENTRIES: Int = 30_000
        private const val USER_AGENT: String = "CharEditor2/2.0"
        private val SHA_REGEX = Regex("^[0-9a-fA-F]{7,40}$")
        private val CHAR_JSON_PATH_REGEX = Regex("^[^/]+/data/([4-9])/([4-9][0-9A-F]{3})\\.json$")

        fun isSafeEntryPath(name: String): Boolean {
            if (name.isEmpty()) return false
            if (name.startsWith("/") || name.startsWith("\\")) return false
            if (name.contains('\\') || name.contains('\u0000')) return false
            val trimmed = name.trimEnd('/')
            if (trimmed.isEmpty()) return false
            val segments = trimmed.split('/')
            return segments.none { it.isEmpty() || it == "." || it == ".." }
        }

        fun extractCanonicalCharCode(entryName: String): String? {
            if (!isSafeEntryPath(entryName)) return null
            val match = CHAR_JSON_PATH_REGEX.matchEntire(entryName) ?: return null
            val bucket = match.groupValues[1][0]
            val code = match.groupValues[2]
            if (code[0] != bucket) return null
            val cp = code.toIntOrNull(16) ?: return null
            return if (cp in Character.MIN_CJK_CODEPOINT..Character.MAX_CJK_CODEPOINT) code else null
        }
    }
}
