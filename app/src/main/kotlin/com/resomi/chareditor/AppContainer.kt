package com.resomi.chareditor

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.resomi.chareditor.data.github.GitHubRawClient
import com.resomi.chareditor.data.github.OkHttpGitHubRawClient
import com.resomi.chareditor.data.local.CharEditorDatabase
import com.resomi.chareditor.data.repository.LocalDraftRepository
import com.resomi.chareditor.data.repository.WordPriorityRepository
import com.resomi.chareditor.ui.editor.EditorViewModel

/**
 * Simple manual DI container wired at Application scope (zero reflection/codegen overhead).
 */
class AppContainer(
    context: Context,
) {
    val database: CharEditorDatabase = CharEditorDatabase.build(context.applicationContext)
    val draftRepository: LocalDraftRepository = LocalDraftRepository(database)
    val wordPriorityRepository: WordPriorityRepository = WordPriorityRepository(database)
    val gitHubRawClient: GitHubRawClient = OkHttpGitHubRawClient()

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
                ) as T
            }
        }
}
