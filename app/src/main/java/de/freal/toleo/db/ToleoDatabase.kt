package de.freal.toleo.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

class Converters {
    @TypeConverter fun drmToString(v: DrmStatus) = v.name
    @TypeConverter fun stringToDrm(v: String) = runCatching { DrmStatus.valueOf(v) }.getOrDefault(DrmStatus.UNKNOWN)
    @TypeConverter fun typeToString(v: AnnotationType) = v.name
    @TypeConverter fun stringToType(v: String) = AnnotationType.valueOf(v)
}

@Database(
    entities = [BookEntity::class, PositionEntity::class, AnnotationEntity::class, TagEntity::class, SyncStateEntity::class],
    version = 7,
)
@TypeConverters(Converters::class)
abstract class ToleoDatabase : RoomDatabase() {
    abstract fun books(): BookDao
    abstract fun positions(): PositionDao
    abstract fun annotations(): AnnotationDao
    abstract fun tags(): TagDao
    abstract fun syncState(): SyncStateDao

    companion object {
        fun create(context: Context) =
            Room.databaseBuilder(context, ToleoDatabase::class.java, "toleo.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
                .build()

        /** Adds `book.dismissedAt` for the "Also reading" shelf on the home screen. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE book ADD COLUMN dismissedAt INTEGER")
            }
        }

        /** Adds `book.pinnedAt` for books added to "Also reading" by hand. */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE book ADD COLUMN pinnedAt INTEGER")
            }
        }

        /** Adds `book.hidden` for books the user moved out of the Library. */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE book ADD COLUMN hidden INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** Adds `book.detailsEdited` so details changed with "Edit details" survive a library refresh. */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE book ADD COLUMN detailsEdited INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * Adds `book.lastReadAt`: "Also reading" now needs a sitting of five minutes. Books opened
         * before this keep their place, so the shelf doesn't empty out on update.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE book ADD COLUMN lastReadAt INTEGER")
                db.execSQL("UPDATE book SET lastReadAt = lastOpened")
            }
        }

        /** Adds `book.localCover` for covers taken from uploaded books' own files. */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE book ADD COLUMN localCover TEXT")
            }
        }
    }
}
