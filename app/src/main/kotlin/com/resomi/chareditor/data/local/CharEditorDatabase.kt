package com.resomi.chareditor.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Local-first Room database storing drafts, GitHub cache, word.txt priority ranks, and PR batches.
 * `fallbackToDestructiveMigration` is intentionally forbidden so upgrades never wipe local drafts.
 */
@Database(
    entities = [
        DraftEntity::class,
        CachedCharEntity::class,
        WordPriorityEntity::class,
        PrBatchEntity::class,
        PrBatchItemEntity::class,
    ],
    version = 2,
    exportSchema = true,
)
@TypeConverters(DatabaseConverters::class)
abstract class CharEditorDatabase : RoomDatabase() {
    abstract fun draftDao(): DraftDao

    abstract fun cachedCharDao(): CachedCharDao

    abstract fun wordPriorityDao(): WordPriorityDao

    abstract fun prBatchDao(): PrBatchDao

    companion object {
        const val DATABASE_NAME: String = "chareditor.db"

        val MIGRATION_1_2: Migration =
            object : Migration(1, 2) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE cached_chars ADD COLUMN hasJson INTEGER NOT NULL DEFAULT 1")
                    db.execSQL("ALTER TABLE cached_chars ADD COLUMN assetBlobSha TEXT")
                }
            }

        fun build(context: Context): CharEditorDatabase =
            Room
                .databaseBuilder(
                    context.applicationContext,
                    CharEditorDatabase::class.java,
                    DATABASE_NAME,
                ).addMigrations(MIGRATION_1_2)
                .build()
    }
}
