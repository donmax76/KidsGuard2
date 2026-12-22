package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.data.model.AlertNotificationEntity
import com.example.data.model.AppControlEntity
import com.example.data.model.ChatMessageEntity
import com.example.data.model.ChildProfileEntity
import com.example.data.model.ContentRuleEntity
import com.example.data.model.FamilyConfigEntity
import com.example.data.model.GeofenceZoneEntity
import com.example.data.model.OfflineActivityLogEntity
import com.example.data.model.OfflineLocationPointEntity
import com.example.data.model.OfflineScreenshotEntity
import com.example.data.model.ParentSettingsEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Database(
  entities = [
    ChildProfileEntity::class,
    FamilyConfigEntity::class,
    AppControlEntity::class,
    GeofenceZoneEntity::class,
    ContentRuleEntity::class,
    ParentSettingsEntity::class,
    AlertNotificationEntity::class,
    ChatMessageEntity::class,
    OfflineActivityLogEntity::class,
    OfflineLocationPointEntity::class,
    OfflineScreenshotEntity::class
  ],
  version = 11,
  exportSchema = false
)
abstract class KidsGuardDatabase : RoomDatabase() {
  abstract fun kidsGuardDao(): KidsGuardDao

  companion object {
    @Volatile
    private var INSTANCE: KidsGuardDatabase? = null

    private val MIGRATION_6_7 = object : androidx.room.migration.Migration(6, 7) {
      override fun migrate(db: SupportSQLiteDatabase) {
        try {
          db.execSQL("ALTER TABLE child_profiles ADD COLUMN gpsTrackingEnabled INTEGER NOT NULL DEFAULT 1")
        } catch (_: Exception) {}
      }
    }

    // Pro 28: Закрываем дыру в цепочке миграций 7 -> 8, из-за которой fallbackToDestructiveMigration мог стереть БД!
    private val MIGRATION_7_8 = object : androidx.room.migration.Migration(7, 8) {
      override fun migrate(db: SupportSQLiteDatabase) {
        try {
          db.execSQL("ALTER TABLE child_profiles ADD COLUMN allowMobileData INTEGER NOT NULL DEFAULT 1")
        } catch (_: Exception) {}
      }
    }

    private val MIGRATION_9_10 = object : androidx.room.migration.Migration(9, 10) {
      override fun migrate(db: SupportSQLiteDatabase) {
        try {
          db.execSQL("ALTER TABLE offline_activity_logs ADD COLUMN startedAtMs INTEGER NOT NULL DEFAULT 0")
        } catch (_: Exception) {}
      }
    }

    private val MIGRATION_10_11 = object : androidx.room.migration.Migration(10, 11) {
      override fun migrate(db: SupportSQLiteDatabase) {
        try {
          db.execSQL("ALTER TABLE child_profiles ADD COLUMN networkLocationEnabled INTEGER NOT NULL DEFAULT 1")
        } catch (_: Exception) {}
        try {
          db.execSQL("ALTER TABLE offline_location_points ADD COLUMN source TEXT NOT NULL DEFAULT 'NETWORK'")
        } catch (_: Exception) {}
        try {
          db.execSQL("ALTER TABLE offline_location_points ADD COLUMN cellSignature TEXT NOT NULL DEFAULT ''")
        } catch (_: Exception) {}
      }
    }

    private val MIGRATION_8_9 = object : androidx.room.migration.Migration(8, 9) {
      override fun migrate(db: SupportSQLiteDatabase) {
        try {
          db.execSQL(
            "CREATE TABLE IF NOT EXISTS `offline_activity_logs` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `childId` INTEGER NOT NULL, `deviceType` TEXT NOT NULL, `packageName` TEXT NOT NULL, `appName` TEXT NOT NULL, `windowTitle` TEXT NOT NULL, `durationSeconds` INTEGER NOT NULL, `hourOfDay` INTEGER NOT NULL, `dateIso` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `isSyncedToParent` INTEGER NOT NULL)"
          )
          db.execSQL(
            "CREATE TABLE IF NOT EXISTS `offline_location_points` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `childId` INTEGER NOT NULL, `latitude` REAL NOT NULL, `longitude` REAL NOT NULL, `address` TEXT NOT NULL, `speedKmh` REAL NOT NULL, `accuracyMeters` REAL NOT NULL, `timestamp` INTEGER NOT NULL, `isSyncedToParent` INTEGER NOT NULL)"
          )
          db.execSQL(
            "CREATE TABLE IF NOT EXISTS `offline_screenshots` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `childId` INTEGER NOT NULL, `deviceType` TEXT NOT NULL, `activeAppName` TEXT NOT NULL, `statusNote` TEXT NOT NULL, `base64Bitmap` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `isSyncedToParent` INTEGER NOT NULL)"
          )
        } catch (_: Exception) {}
      }
    }

    fun getDatabase(context: Context): KidsGuardDatabase {
      return INSTANCE ?: synchronized(this) {
        val instance = Room.databaseBuilder(
          context.applicationContext,
          KidsGuardDatabase::class.java,
          "kidsguard_database"
        )
          .addMigrations(MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11)
          .fallbackToDestructiveMigration()
          .addCallback(DatabaseCallback())
          .build()
        INSTANCE = instance
        instance
      }
    }

    private class DatabaseCallback : Callback() {
      override fun onCreate(db: SupportSQLiteDatabase) {
        super.onCreate(db)
        INSTANCE?.let { database ->
          CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob()).launch {
            populateInitialData(database.kidsGuardDao())
          }
        }
      }

      suspend fun populateInitialData(dao: KidsGuardDao) {
        // Pro 28: Не перезаписываем уже сохранённую конфигурацию (устраняет гонку с ParentalControlRepository.init!)
        if (dao.getFamilyConfigOnce() == null) {
          dao.insertOrUpdateFamilyConfig(
            FamilyConfigEntity(
              id = 1,
              familyId = "FAM-73921",
              familyName = "Моя семья",
              parentMasterPin = "1234",
              selectedRole = "UNCONFIGURED",
              currentActiveChildId = 0,
              thisDeviceChildId = 0,
              antiUninstallEnabled = true
            )
          )
        }

        // Web Filter system categories (disabled by default — Parent enables or adds sites when needed)
        val initialRules = listOf(
          ContentRuleEntity(ruleType = "CATEGORY", value = "ADULT", displayName = "Контент 18+ и материалы для взрослых", isBlocked = false, hitsCount = 0),
          ContentRuleEntity(ruleType = "CATEGORY", value = "GAMBLING", displayName = "Азартные игры и казино", isBlocked = false, hitsCount = 0),
          ContentRuleEntity(ruleType = "CATEGORY", value = "VIOLENCE", displayName = "Насилие и оружие", isBlocked = false, hitsCount = 0),
          ContentRuleEntity(ruleType = "CATEGORY", value = "MALWARE", displayName = "Фишинговые и опасные сайты", isBlocked = false, hitsCount = 0),
          ContentRuleEntity(ruleType = "KEYWORD", value = "вейп", displayName = "Ключевое слово: вейп", isBlocked = false, hitsCount = 0)
        )
        dao.insertContentRules(initialRules)
      }
    }
  }
}
