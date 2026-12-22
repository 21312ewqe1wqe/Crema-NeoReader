package com.crema.neoreader

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.OnConflictStrategy

@Entity(tableName = "annotations")
data class AnnotationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookPath: String,
    val type: String,
    val pageIndex: Int,
    val selectedText: String?,
    val noteContent: String?,
    val colorHex: String = "#FFE082",
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "reading_stats")
data class ReadingStatEntity(
    @PrimaryKey val bookPath: String,
    val totalPages: Int,
    val currentPage: Int,
    val totalReadTimeSeconds: Long,
    val lastReadTimestamp: Long
)

@Dao
interface ReaderDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAnnotation(annotation: AnnotationEntity)

    @Delete
    suspend fun deleteAnnotation(annotation: AnnotationEntity)

    @Query("SELECT * FROM annotations WHERE bookPath = :bookPath ORDER BY pageIndex ASC")
    suspend fun getAnnotationsForBook(bookPath: String): List<AnnotationEntity>

    @Upsert
    suspend fun updateReadingStat(stat: ReadingStatEntity)

    @Query("SELECT * FROM reading_stats WHERE bookPath = :bookPath")
    suspend fun getReadingStat(bookPath: String): ReadingStatEntity?
}

@Database(
    entities = [AnnotationEntity::class, ReadingStatEntity::class],
    version = 1,
    exportSchema = false
)
abstract class ReaderDatabase : RoomDatabase() {
    abstract fun readerDao(): ReaderDao

    companion object {
        @Volatile
        private var INSTANCE: ReaderDatabase? = null

        fun getInstance(context: Context): ReaderDatabase = INSTANCE ?: synchronized(this) {
            INSTANCE ?: Room.databaseBuilder(
                context.applicationContext,
                ReaderDatabase::class.java,
                "crema_neoreader.db"
            ).fallbackToDestructiveMigration().build().also { INSTANCE = it }
        }
    }
}
