package com.resomi.chareditor.data.drive

import com.resomi.chareditor.data.IoStreamUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

data class DriveFileMeta(
    val id: String,
    val name: String,
    val mimeType: String? = null,
    val sha256Checksum: String? = null,
    val trashed: Boolean = false,
)

sealed interface DriveApiResult<out T> {
    data class Ok<T>(
        val value: T,
    ) : DriveApiResult<T>

    data object NotFound : DriveApiResult<Nothing>

    data object Unauthorized : DriveApiResult<Nothing>

    data class Error(
        val message: String,
    ) : DriveApiResult<Nothing>
}

interface DriveRestClient {
    suspend fun getFileMetadata(
        accessToken: String,
        fileId: String,
    ): DriveApiResult<DriveFileMeta>

    suspend fun findChildByName(
        accessToken: String,
        name: String,
        parentId: String?,
        mimeType: String? = null,
    ): DriveApiResult<DriveFileMeta?>

    suspend fun listChildren(
        accessToken: String,
        folderId: String,
    ): DriveApiResult<List<DriveFileMeta>>

    suspend fun createFolder(
        accessToken: String,
        name: String,
        parentId: String?,
    ): DriveApiResult<DriveFileMeta>

    suspend fun downloadFileUtf8(
        accessToken: String,
        fileId: String,
        maxBytes: Int = DEFAULT_MAX_DOWNLOAD_BYTES,
    ): DriveApiResult<String>

    suspend fun createFile(
        accessToken: String,
        name: String,
        parentId: String,
        mimeType: String,
        contentUtf8: String,
    ): DriveApiResult<DriveFileMeta>

    suspend fun updateFileMedia(
        accessToken: String,
        fileId: String,
        mimeType: String,
        contentUtf8: String,
    ): DriveApiResult<DriveFileMeta>

    suspend fun deleteFile(
        accessToken: String,
        fileId: String,
    ): DriveApiResult<Unit>

    companion object {
        const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
        const val JSON_MIME_TYPE = "application/json"
        const val TEXT_PLAIN_MIME_TYPE = "text/plain"
        const val DEFAULT_MAX_DOWNLOAD_BYTES = 2 * 1024 * 1024
    }
}

/**
 * Lightweight Google Drive REST API v3 client using OkHttp (zero Google API Java SDK bloat).
 */
class OkHttpDriveRestClient(
    private val httpClient: OkHttpClient = defaultDriveHttpClient(),
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val uploadBaseUrl: String = DEFAULT_UPLOAD_BASE_URL,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : DriveRestClient {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

    override suspend fun getFileMetadata(
        accessToken: String,
        fileId: String,
    ): DriveApiResult<DriveFileMeta> =
        withContext(ioDispatcher) {
            val url =
                buildFileUrl(apiBaseUrl, fileId)
                    .addQueryParameter("fields", "id,name,mimeType,sha256Checksum,trashed")
                    .build()
                    .toString()
            parseSingleMeta(execute("GET", url, accessToken, null, null))
        }

    override suspend fun findChildByName(
        accessToken: String,
        name: String,
        parentId: String?,
        mimeType: String?,
    ): DriveApiResult<DriveFileMeta?> =
        withContext(ioDispatcher) {
            val parts = mutableListOf<String>()
            parts.add("name='${escapeQueryLiteral(name)}'")
            parts.add("trashed=false")
            if (parentId != null) {
                parts.add("'${escapeQueryLiteral(parentId)}' in parents")
            }
            if (mimeType != null) {
                parts.add("mimeType='${escapeQueryLiteral(mimeType)}'")
            }
            val query = URLEncoder.encode(parts.joinToString(" and "), Charsets.UTF_8.name())
            val url =
                "${apiBaseUrl.trimEnd('/')}/files?q=$query&pageSize=1&" +
                    "fields=files(id,name,mimeType,sha256Checksum,trashed)"
            when (val res = execute("GET", url, accessToken, null, null)) {
                is HttpResult.Ok -> {
                    val dto =
                        try {
                            json.decodeFromString<DriveFileListDto>(res.body)
                        } catch (e: Exception) {
                            return@withContext DriveApiResult.Error(
                                "Invalid Drive list payload: ${e.message ?: "parse error"}",
                            )
                        }
                    DriveApiResult.Ok(dto.files.firstOrNull()?.toModel())
                }
                HttpResult.NotFound -> DriveApiResult.Ok(null)
                HttpResult.Unauthorized -> DriveApiResult.Unauthorized
                is HttpResult.Error -> DriveApiResult.Error(res.message)
            }
        }

    override suspend fun listChildren(
        accessToken: String,
        folderId: String,
    ): DriveApiResult<List<DriveFileMeta>> =
        withContext(ioDispatcher) {
            val allFiles = mutableListOf<DriveFileMeta>()
            var pageToken: String? = null
            val query =
                URLEncoder.encode(
                    "'${escapeQueryLiteral(folderId)}' in parents and trashed=false",
                    Charsets.UTF_8.name(),
                )
            var pages = 0
            while (pages < MAX_LIST_PAGES) {
                pages++
                val tokenParam =
                    if (pageToken != null) {
                        "&pageToken=${URLEncoder.encode(pageToken, Charsets.UTF_8.name())}"
                    } else {
                        ""
                    }
                val url =
                    "${apiBaseUrl.trimEnd('/')}/files?q=$query&pageSize=200" +
                        "&fields=nextPageToken,files(id,name,mimeType,sha256Checksum,trashed)$tokenParam"
                when (val res = execute("GET", url, accessToken, null, null)) {
                    is HttpResult.Ok -> {
                        val dto =
                            try {
                                json.decodeFromString<DriveFileListDto>(res.body)
                            } catch (e: Exception) {
                                return@withContext DriveApiResult.Error(
                                    "Invalid Drive list payload: ${e.message ?: "parse error"}",
                                )
                            }
                        allFiles.addAll(dto.files.map { it.toModel() })
                        pageToken = dto.nextPageToken?.takeIf { it.isNotBlank() }
                        if (pageToken == null) break
                    }
                    HttpResult.NotFound -> return@withContext DriveApiResult.NotFound
                    HttpResult.Unauthorized -> return@withContext DriveApiResult.Unauthorized
                    is HttpResult.Error -> return@withContext DriveApiResult.Error(res.message)
                }
            }
            if (pageToken != null) {
                return@withContext DriveApiResult.Error("Drive stage folder exceeded pagination limit")
            }
            DriveApiResult.Ok(allFiles)
        }

    override suspend fun createFolder(
        accessToken: String,
        name: String,
        parentId: String?,
    ): DriveApiResult<DriveFileMeta> =
        withContext(ioDispatcher) {
            val payload =
                json.encodeToString(
                    CreateMetadataRequest(
                        name = name,
                        mimeType = DriveRestClient.FOLDER_MIME_TYPE,
                        parents = parentId?.let(::listOf),
                    ),
                )
            val url = "${apiBaseUrl.trimEnd('/')}/files?fields=id,name,mimeType,sha256Checksum,trashed"
            parseSingleMeta(execute("POST", url, accessToken, payload.toByteArray(Charsets.UTF_8), JSON_MEDIA_TYPE))
        }

    override suspend fun downloadFileUtf8(
        accessToken: String,
        fileId: String,
        maxBytes: Int,
    ): DriveApiResult<String> =
        withContext(ioDispatcher) {
            val url =
                buildFileUrl(apiBaseUrl, fileId)
                    .addQueryParameter("alt", "media")
                    .build()
                    .toString()
            when (val res = execute("GET", url, accessToken, null, null, maxBytes = maxBytes)) {
                is HttpResult.Ok -> DriveApiResult.Ok(res.body)
                HttpResult.NotFound -> DriveApiResult.NotFound
                HttpResult.Unauthorized -> DriveApiResult.Unauthorized
                is HttpResult.Error -> DriveApiResult.Error(res.message)
            }
        }

    override suspend fun createFile(
        accessToken: String,
        name: String,
        parentId: String,
        mimeType: String,
        contentUtf8: String,
    ): DriveApiResult<DriveFileMeta> =
        withContext(ioDispatcher) {
            val boundary = "chareditor_${UUID.randomUUID().toString().replace("-", "")}"
            val metadataJson =
                json.encodeToString(
                    CreateMetadataRequest(
                        name = name,
                        mimeType = mimeType,
                        parents = listOf(parentId),
                    ),
                )
            val multipartBytes =
                buildString {
                    append("--").append(boundary).append("\r\n")
                    append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
                    append(metadataJson).append("\r\n")
                    append("--").append(boundary).append("\r\n")
                    append("Content-Type: ").append(mimeType).append("; charset=UTF-8\r\n\r\n")
                    append(contentUtf8).append("\r\n")
                    append("--").append(boundary).append("--\r\n")
                }.toByteArray(Charsets.UTF_8)
            val url =
                "${uploadBaseUrl.trimEnd('/')}/files?uploadType=multipart&" +
                    "fields=id,name,mimeType,sha256Checksum,trashed"
            val mediaType = "multipart/related; boundary=$boundary".toMediaType()
            parseSingleMeta(execute("POST", url, accessToken, multipartBytes, mediaType))
        }

    override suspend fun updateFileMedia(
        accessToken: String,
        fileId: String,
        mimeType: String,
        contentUtf8: String,
    ): DriveApiResult<DriveFileMeta> =
        withContext(ioDispatcher) {
            val url =
                buildFileUrl(uploadBaseUrl, fileId)
                    .addQueryParameter("uploadType", "media")
                    .addQueryParameter("fields", "id,name,mimeType,sha256Checksum,trashed")
                    .build()
                    .toString()
            val mediaType = "$mimeType; charset=utf-8".toMediaType()
            parseSingleMeta(execute("PATCH", url, accessToken, contentUtf8.toByteArray(Charsets.UTF_8), mediaType))
        }

    override suspend fun deleteFile(
        accessToken: String,
        fileId: String,
    ): DriveApiResult<Unit> =
        withContext(ioDispatcher) {
            val url = buildFileUrl(apiBaseUrl, fileId).build().toString()
            when (val res = execute("DELETE", url, accessToken, null, null)) {
                is HttpResult.Ok, HttpResult.NotFound -> DriveApiResult.Ok(Unit)
                HttpResult.Unauthorized -> DriveApiResult.Unauthorized
                is HttpResult.Error -> DriveApiResult.Error(res.message)
            }
        }

    private fun parseSingleMeta(res: HttpResult): DriveApiResult<DriveFileMeta> =
        when (res) {
            is HttpResult.Ok -> {
                val dto =
                    try {
                        json.decodeFromString<DriveFileDto>(res.body)
                    } catch (e: Exception) {
                        return DriveApiResult.Error("Invalid Drive file payload: ${e.message ?: "parse error"}")
                    }
                DriveApiResult.Ok(dto.toModel())
            }
            HttpResult.NotFound -> DriveApiResult.NotFound
            HttpResult.Unauthorized -> DriveApiResult.Unauthorized
            is HttpResult.Error -> DriveApiResult.Error(res.message)
        }

    private suspend fun execute(
        method: String,
        url: String,
        accessToken: String,
        bodyBytes: ByteArray?,
        mediaType: okhttp3.MediaType?,
        maxBytes: Int = DEFAULT_MAX_META_BYTES,
    ): HttpResult {
        val ctx = currentCoroutineContext()
        val request =
            try {
                val cleanToken = accessToken.trim()
                require(cleanToken.isNotEmpty()) { "Missing Drive access token" }
                val builder =
                    Request
                        .Builder()
                        .url(url)
                        .header("Authorization", "Bearer $cleanToken")
                        .header("User-Agent", USER_AGENT)
                val payload = bodyBytes ?: ByteArray(0)
                when (method) {
                    "GET" -> builder.get()
                    "DELETE" -> builder.delete()
                    "POST" -> builder.post(payload.toRequestBody(mediaType ?: JSON_MEDIA_TYPE))
                    "PATCH" -> builder.patch(payload.toRequestBody(mediaType ?: JSON_MEDIA_TYPE))
                    else -> error("Unsupported HTTP method: $method")
                }
                builder.build()
            } catch (e: IllegalArgumentException) {
                return HttpResult.Error(e.message ?: "Invalid Drive request")
            }

        val call = httpClient.newCall(request)
        val cancelHandle =
            ctx[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
        return try {
            ctx.ensureActive()
            call.execute().use { response ->
                val text =
                    response.body
                        ?.byteStream()
                        ?.let { stream -> IoStreamUtil.readBoundedUtf8(stream, maxBytes, ctx) }
                        .orEmpty()
                when {
                    response.code in 200..299 -> HttpResult.Ok(text)
                    response.code == 404 -> HttpResult.NotFound
                    response.code == 401 -> HttpResult.Unauthorized
                    else -> HttpResult.Error("Drive HTTP ${response.code}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            HttpResult.Error(e.message ?: "Drive response too large")
        } catch (e: IOException) {
            if (!ctx.isActive || call.isCanceled()) {
                throw CancellationException("Drive API request cancelled", e)
            }
            HttpResult.Error(e.message ?: "Network error")
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun escapeQueryLiteral(value: String): String = value.replace("\\", "\\\\").replace("'", "\\'")

    private fun buildFileUrl(
        base: String,
        fileId: String,
    ) = "${base.trimEnd('/')}/files"
        .toHttpUrl()
        .newBuilder()
        .addPathSegment(fileId.trim())

    private sealed interface HttpResult {
        data class Ok(
            val body: String,
        ) : HttpResult

        data object NotFound : HttpResult

        data object Unauthorized : HttpResult

        data class Error(
            val message: String,
        ) : HttpResult
    }

    @Serializable
    private data class CreateMetadataRequest(
        val name: String,
        val mimeType: String,
        val parents: List<String>? = null,
    )

    @Serializable
    private data class DriveFileDto(
        val id: String,
        val name: String,
        val mimeType: String? = null,
        val sha256Checksum: String? = null,
        val trashed: Boolean = false,
    ) {
        fun toModel(): DriveFileMeta =
            DriveFileMeta(
                id = id,
                name = name,
                mimeType = mimeType,
                sha256Checksum = sha256Checksum,
                trashed = trashed,
            )
    }

    @Serializable
    private data class DriveFileListDto(
        val nextPageToken: String? = null,
        val files: List<DriveFileDto> = emptyList(),
    )

    companion object {
        const val DEFAULT_API_BASE_URL = "https://www.googleapis.com/drive/v3"
        const val DEFAULT_UPLOAD_BASE_URL = "https://www.googleapis.com/upload/drive/v3"
        private const val USER_AGENT = "CharEditor2/2.0"
        private const val DEFAULT_MAX_META_BYTES = 1024 * 1024
        private const val MAX_LIST_PAGES = 50
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun defaultDriveHttpClient(): OkHttpClient =
            OkHttpClient
                .Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
    }
}
