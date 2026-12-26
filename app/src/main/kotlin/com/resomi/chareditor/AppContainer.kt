package com.resomi.chareditor

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.resomi.chareditor.data.drive.DriveRestClient
import com.resomi.chareditor.data.drive.DriveTokenProvider
import com.resomi.chareditor.data.drive.GmsDriveTokenProvider
import com.resomi.chareditor.data.drive.OkHttpDriveRestClient
import com.resomi.chareditor.data.github.AnimCjkClient
import com.resomi.chareditor.data.github.GitHubBatchPrClient
import com.resomi.chareditor.data.github.GitHubPatDiagnosticsClient
import com.resomi.chareditor.data.github.GitHubRawClient
import com.resomi.chareditor.data.github.GitHubTreesClient
import com.resomi.chareditor.data.github.GitHubZipIndexClient
import com.resomi.chareditor.data.github.OkHttpAnimCjkClient
import com.resomi.chareditor.data.github.OkHttpGitHubBatchPrClient
import com.resomi.chareditor.data.github.OkHttpGitHubPatDiagnosticsClient
import com.resomi.chareditor.data.github.OkHttpGitHubRawClient
import com.resomi.chareditor.data.github.OkHttpGitHubTreesClient
import com.resomi.chareditor.data.github.OkHttpGitHubZipIndexClient
import com.resomi.chareditor.data.local.AppPrefsStore
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.local.DataStoreAppPrefsStore
import com.resomi.chareditor.data.local.DataStoreGitHubPatStore
import com.resomi.chareditor.data.local.FileStrokeGuideStore
import com.resomi.chareditor.data.local.FileUnderlayStore
import com.resomi.chareditor.data.local.GitHubPatStore
import com.resomi.chareditor.data.local.StrokeGuideStore
import com.resomi.chareditor.data.local.UnderlayStore
import com.resomi.chareditor.data.repository.BatchPublishRepository
import com.resomi.chareditor.data.repository.DriveSyncRepository
import com.resomi.chareditor.data.repository.GitHubIndexRepository
import com.resomi.chareditor.data.repository.LocalDraftRepository
import com.resomi.chareditor.data.repository.WordPriorityRepository
import com.resomi.chareditor.ui.editor.EditorViewModel
import java.util.concurrent.TimeUnit

/**
 * Simple manual DI container wired at Application scope (zero reflection/codegen overhead).
 */
class AppContainer(
    context: Context,
) {
    private val httpClient = OkHttpGitHubRawClient.defaultHttpClient()
    val database: CharEditorDatabase = CharEditorDatabase.build(context.applicationContext)
    val draftRepository: LocalDraftRepository = LocalDraftRepository(database)
    val wordPriorityRepository: WordPriorityRepository = WordPriorityRepository(database)
    val gitHubRawClient: GitHubRawClient = OkHttpGitHubRawClient(httpClient = httpClient)
    val gitHubTreesClient: GitHubTreesClient = OkHttpGitHubTreesClient(httpClient = httpClient)
    val gitHubZipIndexClient: GitHubZipIndexClient =
        OkHttpGitHubZipIndexClient(
            tempDir = context.applicationContext.cacheDir,
            httpClient = httpClient.newBuilder().readTimeout(60, TimeUnit.SECONDS).build(),
        )
    val gitHubPatDiagnosticsClient: GitHubPatDiagnosticsClient = OkHttpGitHubPatDiagnosticsClient(httpClient = httpClient)
    val gitHubBatchPrClient: GitHubBatchPrClient = OkHttpGitHubBatchPrClient(httpClient = httpClient)
    val driveRestClient: DriveRestClient = OkHttpDriveRestClient(httpClient = httpClient)
    val driveTokenProvider: DriveTokenProvider = GmsDriveTokenProvider(context.applicationContext)
    val patStore: GitHubPatStore = DataStoreGitHubPatStore.create(context.applicationContext)
    val appPrefsStore: AppPrefsStore = DataStoreAppPrefsStore.create(context.applicationContext)
    val underlayStore: UnderlayStore = FileUnderlayStore.create(context.applicationContext)
    val animCjkClient: AnimCjkClient =
        OkHttpAnimCjkClient(
            httpClient =
                httpClient
                    .newBuilder()
                    .connectTimeout(3, TimeUnit.SECONDS)
                    .readTimeout(4, TimeUnit.SECONDS)
                    .callTimeout(5, TimeUnit.SECONDS)
                    .build(),
        )
    val strokeGuideStore: StrokeGuideStore = FileStrokeGuideStore.create(context.applicationContext)
    val gitHubIndexRepository: GitHubIndexRepository =
        GitHubIndexRepository(
            database = database,
            treesClient = gitHubTreesClient,
            rawClient = gitHubRawClient,
            zipClient = gitHubZipIndexClient,
        )
    val driveSyncRepository: DriveSyncRepository =
        DriveSyncRepository(
            database = database,
            driveClient = driveRestClient,
            prefsStore = appPrefsStore,
            wordPriorityRepository = wordPriorityRepository,
            tokenProvider = driveTokenProvider,
        )
    val batchPublishRepository: BatchPublishRepository =
        BatchPublishRepository(
            database = database,
            prClient = gitHubBatchPrClient,
            remoteStageCleaner = driveSyncRepository,
        )

    fun editorViewModelFactory(): ViewModelProvider.Factory =
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass.isAssignableFrom(EditorViewModel::class.java)) {
                    "Unknown ViewModel class: ${modelClass.name}"
                }
                return EditorViewModel(
                    draftRepository = draftRepository,
                    gitHubRawClient = gitHubRawClient,
                    gitHubIndexRepository = gitHubIndexRepository,
                    wordPriorityRepository = wordPriorityRepository,
                    patStore = patStore,
                    patDiagnosticsClient = gitHubPatDiagnosticsClient,
                    batchPublishRepository = batchPublishRepository,
                    driveSyncRepository = driveSyncRepository,
                    driveTokenProvider = driveTokenProvider,
                    underlayStore = underlayStore,
                    animCjkClient = animCjkClient,
                    strokeGuideStore = strokeGuideStore,
                ) as T
            }
        }
}
