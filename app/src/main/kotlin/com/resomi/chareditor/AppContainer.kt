package com.resomi.chareditor

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.resomi.chareditor.data.github.GitHubBatchPrClient
import com.resomi.chareditor.data.github.GitHubPatDiagnosticsClient
import com.resomi.chareditor.data.github.GitHubRawClient
import com.resomi.chareditor.data.github.GitHubTreesClient
import com.resomi.chareditor.data.github.OkHttpGitHubBatchPrClient
import com.resomi.chareditor.data.github.OkHttpGitHubPatDiagnosticsClient
import com.resomi.chareditor.data.github.OkHttpGitHubRawClient
import com.resomi.chareditor.data.github.OkHttpGitHubTreesClient
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.local.DataStoreGitHubPatStore
import com.resomi.chareditor.data.local.GitHubPatStore
import com.resomi.chareditor.data.repository.BatchPublishRepository
import com.resomi.chareditor.data.repository.GitHubIndexRepository
import com.resomi.chareditor.data.repository.LocalDraftRepository
import com.resomi.chareditor.data.repository.WordPriorityRepository
import com.resomi.chareditor.ui.editor.EditorViewModel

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
    val gitHubPatDiagnosticsClient: GitHubPatDiagnosticsClient = OkHttpGitHubPatDiagnosticsClient(httpClient = httpClient)
    val gitHubBatchPrClient: GitHubBatchPrClient = OkHttpGitHubBatchPrClient(httpClient = httpClient)
    val patStore: GitHubPatStore = DataStoreGitHubPatStore.create(context.applicationContext)
    val gitHubIndexRepository: GitHubIndexRepository =
        GitHubIndexRepository(
            database = database,
            treesClient = gitHubTreesClient,
            rawClient = gitHubRawClient,
        )
    val batchPublishRepository: BatchPublishRepository =
        BatchPublishRepository(
            database = database,
            prClient = gitHubBatchPrClient,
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
                ) as T
            }
        }
}
