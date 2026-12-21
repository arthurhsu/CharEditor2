package com.resomi.chareditor.data.github

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.repository.FullZipSyncOutcome
import com.resomi.chareditor.data.repository.GitHubIndexRepository
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Glyph
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GitHubZipIndexTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var server: MockWebServer
    private lateinit var db: CharEditorDatabase

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val directExecutor = Executor(Runnable::run)
        db =
            Room
                .inMemoryDatabaseBuilder(
                    ApplicationProvider.getApplicationContext(),
                    CharEditorDatabase::class.java,
                ).allowMainThreadQueries()
                .setQueryExecutor(directExecutor)
                .setTransactionExecutor(directExecutor)
                .build()
    }

    @After
    fun tearDown() {
        db.close()
        server.shutdown()
    }

    private fun buildZip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) {
                    zos.write(bytes)
                }
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun `path safety and canonical character path extraction reject unsafe entries`() {
        assertTrue(OkHttpGitHubZipIndexClient.isSafeEntryPath("calligraphy-abc/data/4/4E8C.json"))
        assertTrue(OkHttpGitHubZipIndexClient.isSafeEntryPath("calligraphy-abc/data/4/"))
        assertFalse(OkHttpGitHubZipIndexClient.isSafeEntryPath("../evil.json"))
        assertFalse(OkHttpGitHubZipIndexClient.isSafeEntryPath("calligraphy-abc/../../etc/passwd"))
        assertFalse(OkHttpGitHubZipIndexClient.isSafeEntryPath("/abs/path.json"))
        assertFalse(OkHttpGitHubZipIndexClient.isSafeEntryPath("calligraphy-abc\\data\\4\\4E8C.json"))
        assertFalse(OkHttpGitHubZipIndexClient.isSafeEntryPath("calligraphy-abc/./data/4/4E8C.json"))

        assertEquals("4E8C", OkHttpGitHubZipIndexClient.extractCanonicalCharCode("calligraphy-abc/data/4/4E8C.json"))
        assertEquals("6C38", OkHttpGitHubZipIndexClient.extractCanonicalCharCode("calligraphy-abc/data/6/6C38.json"))
        // Mismatched bucket, lowercase code, out-of-range code, or nested path must be ignored.
        assertNull(OkHttpGitHubZipIndexClient.extractCanonicalCharCode("calligraphy-abc/data/5/4E8C.json"))
        assertNull(OkHttpGitHubZipIndexClient.extractCanonicalCharCode("calligraphy-abc/data/4/4e8c.json"))
        assertNull(OkHttpGitHubZipIndexClient.extractCanonicalCharCode("calligraphy-abc/data/3/3FFF.json"))
        assertNull(OkHttpGitHubZipIndexClient.extractCanonicalCharCode("calligraphy-abc/README.md"))
    }

    @Test
    fun `rejects path traversal oversized entry and total zip-bomb cap`() =
        runTest(testDispatcher) {
            val tmpDir = tempFolder.newFolder("zip-cache")
            val sha = "1111111111111111111111111111111111111111"

            // 1. Path traversal entry aborts download validation and cleans up temp file.
            val traversalZip = buildZip(listOf("calligraphy-1/../../evil.txt" to "boom".toByteArray()))
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(traversalZip)))
            val client =
                OkHttpGitHubZipIndexClient(
                    tempDir = tmpDir,
                    httpClient = OkHttpClient(),
                    codeloadBaseUrl = server.url("/").toString(),
                    maxEntryBytes = 512,
                    maxTotalUncompressedBytes = 1024,
                )
            val traversalRes = client.downloadAndValidateArchive(sha)
            assertTrue(traversalRes is ZipArchiveDownloadResult.Error)
            assertTrue((traversalRes as ZipArchiveDownloadResult.Error).message.contains("Unsafe ZIP entry"))
            assertTrue(tmpDir.listFiles().orEmpty().isEmpty())

            // 2. Oversized character JSON entry rejected.
            val bigEntry = ByteArray(700) { ' '.code.toByte() }
            val oversizedZip = buildZip(listOf("calligraphy-1/data/4/4E8C.json" to bigEntry))
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(oversizedZip)))
            val overRes = client.downloadAndValidateArchive(sha)
            assertTrue(overRes is ZipArchiveDownloadResult.Error)
            assertTrue((overRes as ZipArchiveDownloadResult.Error).message.contains("exceeds"))
            assertTrue(tmpDir.listFiles().orEmpty().isEmpty())

            // 3. Total uncompressed zip-bomb cap enforced across non-JSON entries too.
            val bombZip = buildZip(listOf("calligraphy-1/README.md" to ByteArray(2048) { 'A'.code.toByte() }))
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(bombZip)))
            val bombRes = client.downloadAndValidateArchive(sha)
            assertTrue(bombRes is ZipArchiveDownloadResult.Error)
            assertTrue((bombRes as ZipArchiveDownloadResult.Error).message.contains("uncompressed size exceeds"))
            assertTrue(tmpDir.listFiles().orEmpty().isEmpty())

            // 4. Non-ZIP payload rejected cleanly.
            server.enqueue(MockResponse().setResponseCode(200).setBody("not a zip archive"))
            val corruptRes = client.downloadAndValidateArchive(sha)
            assertTrue(corruptRes is ZipArchiveDownloadResult.Error)
            assertTrue(tmpDir.listFiles().orEmpty().isEmpty())
        }

    @Test
    fun `syncFullLocalTagIndex populates 100 percent of tagsCsv and jsonBody in Room`() =
        runTest(testDispatcher) {
            val commitSha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            val charTwo =
                Character(
                    text = "二",
                    code = "4E8C",
                    glyphs = listOf(Glyph(tags = listOf("楷", "優"), strokes = listOf(Stroke(listOf(Pt(40, 100), Pt(200, 100)))))),
                )
            val charYong =
                Character(
                    text = "永",
                    code = "6C38",
                    glyphs = listOf(Glyph(tags = emptyList(), strokes = listOf(Stroke(listOf(Pt(100, 60), Pt(100, 400)))))),
                )
            val zipBytes =
                buildZip(
                    listOf(
                        "calligraphy-$commitSha/README.md" to "# Calligraphy".toByteArray(),
                        "calligraphy-$commitSha/data/4/4E8C.json" to CharacterJsonCodec.encode(charTwo).toByteArray(),
                        "calligraphy-$commitSha/data/6/6C38.json" to CharacterJsonCodec.encode(charYong).toByteArray(),
                    ),
                )
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(zipBytes)))

            val fakeTrees =
                object : GitHubTreesClient {
                    override suspend fun fetchIndex(
                        ifNoneMatchEtag: String?,
                        authToken: String?,
                    ): GitHubTreesFetchResult =
                        GitHubTreesFetchResult.Updated(
                            commitSha = commitSha,
                            etag = "\"etag-1\"",
                            entries =
                                listOf(
                                    GitHubTreeCharEntry("4E8C", "二", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"),
                                    GitHubTreeCharEntry("6C38", "永", "cccccccccccccccccccccccccccccccccccccccc"),
                                ),
                        )
                }
            val fakeRaw =
                object : GitHubRawClient {
                    override suspend fun fetchCharacterJson(
                        code: String,
                        ref: String,
                    ): GitHubRawFetchResult = GitHubRawFetchResult.NotFound
                }
            val tmpDir = tempFolder.newFolder("zip-sync")
            val zipClient =
                OkHttpGitHubZipIndexClient(
                    tempDir = tmpDir,
                    httpClient = OkHttpClient(),
                    codeloadBaseUrl = server.url("/").toString(),
                )
            val repo =
                GitHubIndexRepository(
                    database = db,
                    treesClient = fakeTrees,
                    rawClient = fakeRaw,
                    zipClient = zipClient,
                    ioDispatcher = testDispatcher,
                )

            val outcome = repo.syncFullLocalTagIndex()
            assertTrue(outcome is FullZipSyncOutcome.Synced)
            val synced = outcome as FullZipSyncOutcome.Synced
            assertEquals(2, synced.indexedCount)
            assertEquals(2, synced.totalCount)
            assertEquals(commitSha, synced.commitSha)
            assertTrue(tmpDir.listFiles().orEmpty().isEmpty())

            // Verify pinned request path used commitSha and sent no Authorization header.
            val req = server.takeRequest()
            assertEquals("/arthurhsu/calligraphy/zip/$commitSha", req.path)
            assertNull(req.getHeader("Authorization"))

            // Room now has 100% indexed coverage, including empty string "" (not null) for zero-tag chars.
            assertEquals(2, repo.observeIndexedCount().first())
            assertEquals(2, repo.observeTotalCount().first())
            val rowTwo = db.cachedCharDao().getByCode("4E8C")
            val rowYong = db.cachedCharDao().getByCode("6C38")
            assertNotNull(rowTwo?.jsonBody)
            assertEquals("楷,優", rowTwo?.tagsCsv)
            assertNotNull(rowYong?.jsonBody)
            assertEquals("", rowYong?.tagsCsv)
        }

    @Test
    fun `readCharacterBatches enforces non-JSON zip-bomb cap directly`() =
        runTest(testDispatcher) {
            val tmpDir = tempFolder.newFolder("direct-stream")
            val bombFile = File(tmpDir, "bomb.zip")
            bombFile.writeBytes(
                buildZip(listOf("calligraphy-1/README.md" to ByteArray(2048) { 'Z'.code.toByte() })),
            )
            val client =
                OkHttpGitHubZipIndexClient(
                    tempDir = tmpDir,
                    httpClient = OkHttpClient(),
                    maxTotalUncompressedBytes = 1024,
                )
            val result = client.readCharacterBatches(bombFile) {}
            assertTrue(result is ZipStreamResult.Error)
            assertTrue((result as ZipStreamResult.Error).message.contains("uncompressed size limit"))
        }

    @Test
    fun `syncFullLocalTagIndex rolls back Room transaction and deletes temp file on mid-stream error`() =
        runTest(testDispatcher) {
            val commitSha = "dddddddddddddddddddddddddddddddddddddddd"
            val tmpFile = tempFolder.newFile("rollback.zip")
            val fakeTrees =
                object : GitHubTreesClient {
                    override suspend fun fetchIndex(
                        ifNoneMatchEtag: String?,
                        authToken: String?,
                    ): GitHubTreesFetchResult =
                        GitHubTreesFetchResult.Updated(
                            commitSha = commitSha,
                            etag = null,
                            entries =
                                listOf(
                                    GitHubTreeCharEntry("4E8C", "二", "1111111111111111111111111111111111111111"),
                                    GitHubTreeCharEntry("6C38", "永", "2222222222222222222222222222222222222222"),
                                ),
                        )
                }
            val fakeRaw =
                object : GitHubRawClient {
                    override suspend fun fetchCharacterJson(
                        code: String,
                        ref: String,
                    ): GitHubRawFetchResult = GitHubRawFetchResult.NotFound
                }
            val failingZipClient =
                object : GitHubZipIndexClient {
                    override suspend fun downloadAndValidateArchive(commitSha: String): ZipArchiveDownloadResult =
                        ZipArchiveDownloadResult.Downloaded(tmpFile)

                    override suspend fun readCharacterBatches(
                        zipFile: File,
                        batchSize: Int,
                        onBatch: suspend (List<ZipCharEntry>) -> Unit,
                    ): ZipStreamResult {
                        // First batch succeeds and writes to SQLite, then second batch aborts mid-stream.
                        onBatch(
                            listOf(
                                ZipCharEntry(
                                    code = "4E8C",
                                    text = "二",
                                    jsonBody = """{"text":"二","code":"4E8C","glyphs":[{"tags":["楷"],"strokes":[]}]}""",
                                    tagsCsv = "楷",
                                ),
                            ),
                        )
                        return ZipStreamResult.Error("Simulated mid-stream error")
                    }
                }
            val repo =
                GitHubIndexRepository(
                    database = db,
                    treesClient = fakeTrees,
                    rawClient = fakeRaw,
                    zipClient = failingZipClient,
                    ioDispatcher = testDispatcher,
                )

            val outcome = repo.syncFullLocalTagIndex()
            assertTrue(outcome is FullZipSyncOutcome.Error)
            assertFalse(tmpFile.exists())
            // Atomic Room transaction rollback ensures first batch was NOT committed.
            assertEquals(0, repo.observeIndexedCount().first())
            assertNull(db.cachedCharDao().getByCode("4E8C")?.jsonBody)
        }

    @Test
    fun `cancellation during downloadAndValidateArchive cleans up temp file`() =
        kotlinx.coroutines.runBlocking {
            val tmpDir = tempFolder.newFolder("cancel-zip")
            val sha = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(ByteArray(32 * 1024)))
                    .throttleBody(1024, 250, TimeUnit.MILLISECONDS),
            )
            val client =
                OkHttpGitHubZipIndexClient(
                    tempDir = tmpDir,
                    httpClient = OkHttpClient(),
                    codeloadBaseUrl = server.url("/").toString(),
                )
            var caughtCancel = false
            val job =
                launch(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        client.downloadAndValidateArchive(sha)
                    } catch (_: CancellationException) {
                        caughtCancel = true
                    }
                }
            kotlinx.coroutines.delay(150)
            job.cancel()
            job.join()
            assertTrue(caughtCancel)
            assertTrue(tmpDir.listFiles().orEmpty().isEmpty())
        }
}
