package com.resomi.chareditor.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.resomi.chareditor.data.local.CharEditorDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WordPriorityRepositoryTest {
    private lateinit var db: CharEditorDatabase
    private lateinit var repo: WordPriorityRepository

    @Before
    fun setUp() {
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
        repo = WordPriorityRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun importFromText_replacesOrderedEntriesAndPreservesExistingOnEmptyInput() =
        runTest {
            val count1 = repo.importFromText("永二一永")
            assertEquals(3, count1)
            val stored1 = repo.observePriorities().first()
            assertEquals(listOf("6C38", "4E8C", "4E00"), stored1.map { it.code })
            assertEquals(listOf("永", "二", "一"), stored1.map { it.text })
            assertEquals(listOf(0, 1, 2), stored1.map { it.priorityRank })

            // Invalid/empty file throws and does NOT wipe previously imported priorities.
            try {
                repo.importFromText("# no cjk here")
                fail("Expected IllegalArgumentException for empty word.txt")
            } catch (_: IllegalArgumentException) {
                // Expected.
            }
            assertEquals(3, repo.count())

            // Re-importing replaces cleanly in new frequency order.
            val count2 = repo.importFromText("天人")
            assertEquals(2, count2)
            assertEquals(listOf("5929", "4EBA"), repo.observePriorities().first().map { it.code })
        }
}
