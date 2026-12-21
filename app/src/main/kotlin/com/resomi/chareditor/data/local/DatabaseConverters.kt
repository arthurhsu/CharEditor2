package com.resomi.chareditor.data.local

import androidx.room.TypeConverter
import com.resomi.chareditor.domain.model.CharStatus

/**
 * Persists enum `.name` strings in SQLite. Never rename enum constants without a Room migration.
 */
class DatabaseConverters {
    @TypeConverter
    fun fromCharStatus(status: CharStatus): String = status.name

    @TypeConverter
    fun toCharStatus(raw: String): CharStatus = CharStatus.valueOf(raw)

    @TypeConverter
    fun fromPrBatchStatus(status: PrBatchStatus): String = status.name

    @TypeConverter
    fun toPrBatchStatus(raw: String): PrBatchStatus = PrBatchStatus.valueOf(raw)

    @TypeConverter
    fun fromCleanupStatus(status: CleanupStatus): String = status.name

    @TypeConverter
    fun toCleanupStatus(raw: String): CleanupStatus = CleanupStatus.valueOf(raw)
}
