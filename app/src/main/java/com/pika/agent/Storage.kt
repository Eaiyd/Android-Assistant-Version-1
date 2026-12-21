package com.pika.agent

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Serializable
data class ApiSlot(
    val index: Int,
    val label: String,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val enabled: Boolean
)

@Entity(tableName = "macros")
data class MacroEntity(
    @PrimaryKey val normalizedCommand: String,
    val stepsJson: String,
    val successCount: Int = 1,
    val lastUsedMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "action_logs")
data class ActionLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val timestampMs: Long = System.currentTimeMillis(),
    val category: String,
    val detail: String,
    val blocked: Boolean = false,
    val dryRun: Boolean = false
)

@Entity(tableName = "style_examples")
data class StyleExampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val language: String,
    val senderName: String,
    val sampleText: String,
    val createdAtMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "contact_notes")
data class ContactNoteEntity(
    @PrimaryKey val contactKey: String,
    val displayName: String,
    val note: String,
    val preferredLanguage: String = "auto"
)

@Dao
interface MacroDao {
    @Query("SELECT * FROM macros WHERE normalizedCommand = :command LIMIT 1")
    suspend fun getMacro(command: String): MacroEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMacro(macro: MacroEntity)

    @Query("SELECT * FROM macros ORDER BY lastUsedMs DESC LIMIT 50")
    suspend fun getAllMacros(): List<MacroEntity>

    @Query("DELETE FROM macros WHERE normalizedCommand = :command")
    suspend fun deleteMacro(command: String)
}

@Dao
interface ActionLogDao {
    @Insert
    suspend fun insertLog(log: ActionLogEntity)

    @Query("SELECT * FROM action_logs ORDER BY timestampMs DESC LIMIT :limit")
    suspend fun getRecentLogs(limit: Int = 100): List<ActionLogEntity>

    @Query("DELETE FROM action_logs")
    suspend fun clearLogs()
}

@Dao
interface StyleDao {
    @Insert
    suspend fun insertExample(example: StyleExampleEntity)

    @Query("SELECT * FROM style_examples ORDER BY createdAtMs DESC LIMIT :limit")
    suspend fun getExamples(limit: Int = 50): List<StyleExampleEntity>

    @Query("DELETE FROM style_examples WHERE id = :id")
    suspend fun deleteExample(id: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertContactNote(note: ContactNoteEntity)

    @Query("SELECT * FROM contact_notes WHERE contactKey = :key LIMIT 1")
    suspend fun getContactNote(key: String): ContactNoteEntity?

    @Query("SELECT * FROM contact_notes ORDER BY displayName ASC")
    suspend fun getAllContactNotes(): List<ContactNoteEntity>
}

@Database(
    entities = [
        MacroEntity::class,
        ActionLogEntity::class,
        StyleExampleEntity::class,
        ContactNoteEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class PikaDatabase : RoomDatabase() {
    abstract fun macroDao(): MacroDao
    abstract fun actionLogDao(): ActionLogDao
    abstract fun styleDao(): StyleDao

    companion object {
        @Volatile
        private var INSTANCE: PikaDatabase? = null

        fun getInstance(context: Context): PikaDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    PikaDatabase::class.java,
                    "pika_agent.db"
                ).fallbackToDestructiveMigration().build().also { INSTANCE = it }
            }
        }
    }
}

class PikaStorage(context: Context) {
    private val appContext = context.applicationContext
    private val db: PikaDatabase = PikaDatabase.getInstance(appContext)
    private val prefs: SharedPreferences = SharedPrefsHolder.get(appContext)

    var lastSelectedSlot: Int
        get() = prefs.getInt(KEY_LAST_SLOT, 0).coerceIn(0, MAX_SLOTS - 1)
        set(value) { prefs.edit().putInt(KEY_LAST_SLOT, value.coerceIn(0, MAX_SLOTS - 1)).commit() }

    var wakeWord: String
        get() = prefs.getString(KEY_WAKE_WORD, "pika")?.trim()?.lowercase(Locale.ROOT).orEmpty().ifEmpty { "pika" }
        set(value) { prefs.edit().putString(KEY_WAKE_WORD, value.trim().lowercase(Locale.ROOT)).commit() }

    var wakeSensitivity: Float
        get() = prefs.getFloat(KEY_WAKE_SENSITIVITY, 0.7f)
        set(value) { prefs.edit().putFloat(KEY_WAKE_SENSITIVITY, value.coerceIn(0.1f, 1.0f)).commit() }

    var enrollmentSamples: Int
        get() = prefs.getInt(KEY_ENROLL_SAMPLES, 0)
        set(value) { prefs.edit().putInt(KEY_ENROLL_SAMPLES, value.coerceIn(0, 10)).commit() }

    var speakerCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_SPEAKER_CHECK, false)
        set(value) { prefs.edit().putBoolean(KEY_SPEAKER_CHECK, value).commit() }

    var draftMode: Boolean
        get() = prefs.getBoolean(KEY_DRAFT_MODE, true)
        set(value) { prefs.edit().putBoolean(KEY_DRAFT_MODE, value).commit() }

    var dryRunMode: Boolean
        get() = prefs.getBoolean(KEY_DRY_RUN, false)
        set(value) { prefs.edit().putBoolean(KEY_DRY_RUN, value).commit() }

    var lowBatteryGuard: Boolean
        get() = prefs.getBoolean(KEY_LOW_BATTERY_GUARD, true)
        set(value) { prefs.edit().putBoolean(KEY_LOW_BATTERY_GUARD, value).commit() }

    var dailyBudgetCap: Int
        get() = prefs.getInt(KEY_DAILY_BUDGET, 50)
        set(value) { prefs.edit().putInt(KEY_DAILY_BUDGET, value.coerceAtLeast(1)).commit() }

    var unlockPin: String
        get() = prefs.getString(KEY_UNLOCK_PIN, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_UNLOCK_PIN, value.filter { it.isDigit() }).commit() }

    var unlockPassphrase: String
        get() = prefs.getString(KEY_UNLOCK_PASSPHRASE, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_UNLOCK_PASSPHRASE, value.trim()).commit() }

    var replyLanguageMode: String
        get() = prefs.getString(KEY_REPLY_LANG, "auto").orEmpty()
        set(value) { prefs.edit().putString(KEY_REPLY_LANG, value).commit() }

    var readNotificationsAloud: Boolean
        get() = prefs.getBoolean(KEY_READ_NOTIFS, true)
        set(value) { prefs.edit().putBoolean(KEY_READ_NOTIFS, value).commit() }

    var hasRequestedInitialPermissions: Boolean
        get() = prefs.getBoolean(KEY_INIT_PERMS_REQUESTED, false)
        set(value) { prefs.edit().putBoolean(KEY_INIT_PERMS_REQUESTED, value).commit() }

    // Optional Groq / OpenAI-compatible Whisper STT settings (auto-falls back to Android SpeechRecognizer)
    var whisperEnabled: Boolean
        get() = prefs.getBoolean(KEY_WHISPER_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_WHISPER_ENABLED, value).commit() }

    var whisperBaseUrl: String
        get() = prefs.getString(KEY_WHISPER_BASE_URL, "https://api.groq.com/openai/v1").orEmpty().trim().trimEnd('/')
        set(value) { prefs.edit().putString(KEY_WHISPER_BASE_URL, value.trim().trimEnd('/')).commit() }

    var whisperApiKey: String
        get() = prefs.getString(KEY_WHISPER_API_KEY, "").orEmpty().trim()
        set(value) { prefs.edit().putString(KEY_WHISPER_API_KEY, value.trim()).commit() }

    var whisperModel: String
        get() = prefs.getString(KEY_WHISPER_MODEL, "whisper-large-v3-turbo").orEmpty().trim()
        set(value) { prefs.edit().putString(KEY_WHISPER_MODEL, value.trim()).commit() }

    fun isWhisperReady(): Boolean =
        whisperEnabled && whisperBaseUrl.isNotBlank() && whisperApiKey.isNotBlank() && whisperModel.isNotBlank()

    fun getApiSlot(index: Int): ApiSlot {
        val safeIdx = index.coerceIn(0, MAX_SLOTS - 1)
        return ApiSlot(
            index = safeIdx,
            label = prefs.getString("slot_${safeIdx}_label", "Slot ${safeIdx + 1}").orEmpty(),
            baseUrl = prefs.getString("slot_${safeIdx}_base_url", "").orEmpty().trim(),
            apiKey = prefs.getString("slot_${safeIdx}_api_key", "").orEmpty().trim(),
            model = prefs.getString("slot_${safeIdx}_model", "").orEmpty().trim(),
            enabled = prefs.getBoolean("slot_${safeIdx}_enabled", safeIdx == 0)
        )
    }

    fun getAllApiSlots(): List<ApiSlot> = (0 until MAX_SLOTS).map { getApiSlot(it) }

    fun getConfiguredSlotCount(): Int = getAllApiSlots().count {
        it.enabled && it.baseUrl.isNotBlank() && it.apiKey.isNotBlank() && it.model.isNotBlank()
    }

    fun hasConfiguredApiSlot(): Boolean = getConfiguredSlotCount() > 0

    fun saveApiSlot(slot: ApiSlot): Boolean {
        val safeIdx = slot.index.coerceIn(0, MAX_SLOTS - 1)
        val ok = prefs.edit()
            .putString("slot_${safeIdx}_label", slot.label.trim().ifEmpty { "Slot ${safeIdx + 1}" })
            .putString("slot_${safeIdx}_base_url", slot.baseUrl.trim().trimEnd('/'))
            .putString("slot_${safeIdx}_api_key", slot.apiKey.trim())
            .putString("slot_${safeIdx}_model", slot.model.trim())
            .putBoolean("slot_${safeIdx}_enabled", slot.enabled)
            .commit()
        Log.d(TAG, "saveApiSlot index=$safeIdx ok=$ok hasKey=${slot.apiKey.isNotBlank()} model=${slot.model}")
        return ok
    }

    private fun todayKey(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    fun getDailyApiUsage(): Int {
        val today = todayKey()
        val storedDate = prefs.getString(KEY_USAGE_DATE, "")
        if (storedDate != today) {
            prefs.edit().putString(KEY_USAGE_DATE, today).putInt(KEY_USAGE_COUNT, 0).commit()
            return 0
        }
        return prefs.getInt(KEY_USAGE_COUNT, 0)
    }

    fun incrementDailyApiUsage(): Int {
        val current = getDailyApiUsage() + 1
        prefs.edit().putString(KEY_USAGE_DATE, todayKey()).putInt(KEY_USAGE_COUNT, current).commit()
        return current
    }

    fun canSpendApiCall(): Boolean = getDailyApiUsage() < dailyBudgetCap

    suspend fun logAction(
        category: String,
        detail: String,
        blocked: Boolean = false,
        dryRun: Boolean = false
    ) = withContext(Dispatchers.IO) {
        try {
            db.actionLogDao().insertLog(
                ActionLogEntity(category = category, detail = detail, blocked = blocked, dryRun = dryRun)
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to insert action log", e)
        }
    }

    suspend fun getRecentLogs(limit: Int = 100): List<ActionLogEntity> =
        withContext(Dispatchers.IO) { db.actionLogDao().getRecentLogs(limit) }

    suspend fun clearLogs() = withContext(Dispatchers.IO) { db.actionLogDao().clearLogs() }

    suspend fun findMacro(command: String): MacroEntity? = withContext(Dispatchers.IO) {
        db.macroDao().getMacro(command.trim().lowercase(Locale.ROOT))
    }

    suspend fun saveMacro(command: String, stepsJson: String) = withContext(Dispatchers.IO) {
        val key = command.trim().lowercase(Locale.ROOT)
        val existing = db.macroDao().getMacro(key)
        val count = (existing?.successCount ?: 0) + 1
        db.macroDao().upsertMacro(
            MacroEntity(
                normalizedCommand = key,
                stepsJson = stepsJson,
                successCount = count,
                lastUsedMs = System.currentTimeMillis()
            )
        )
    }

    suspend fun getAllMacros(): List<MacroEntity> = withContext(Dispatchers.IO) {
        db.macroDao().getAllMacros()
    }

    suspend fun deleteMacro(command: String) = withContext(Dispatchers.IO) {
        db.macroDao().deleteMacro(command)
    }

    suspend fun addStyleExample(language: String, senderName: String, text: String) =
        withContext(Dispatchers.IO) {
            db.styleDao().insertExample(
                StyleExampleEntity(language = language, senderName = senderName.trim(), sampleText = text.trim())
            )
        }

    suspend fun getStyleExamples(limit: Int = 50): List<StyleExampleEntity> =
        withContext(Dispatchers.IO) { db.styleDao().getExamples(limit) }

    suspend fun deleteStyleExample(id: Long) =
        withContext(Dispatchers.IO) { db.styleDao().deleteExample(id) }

    suspend fun saveContactNote(displayName: String, note: String, preferredLanguage: String = "auto") =
        withContext(Dispatchers.IO) {
            val key = displayName.trim().lowercase(Locale.ROOT)
            db.styleDao().upsertContactNote(
                ContactNoteEntity(
                    contactKey = key,
                    displayName = displayName.trim(),
                    note = note.trim(),
                    preferredLanguage = preferredLanguage
                )
            )
        }

    suspend fun getContactNote(displayName: String): ContactNoteEntity? =
        withContext(Dispatchers.IO) {
            db.styleDao().getContactNote(displayName.trim().lowercase(Locale.ROOT))
        }

    suspend fun getAllContactNotes(): List<ContactNoteEntity> =
        withContext(Dispatchers.IO) { db.styleDao().getAllContactNotes() }

    private object SharedPrefsHolder {
        @Volatile
        private var instance: SharedPreferences? = null

        fun get(context: Context): SharedPreferences {
            return instance ?: synchronized(this) {
                instance ?: create(context.applicationContext).also { instance = it }
            }
        }

        private fun create(context: Context): SharedPreferences {
            return try {
                val masterKey = MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    context,
                    PREFS_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
            } catch (e: Exception) {
                Log.e(TAG, "EncryptedSharedPreferences unavailable; using consistent local fallback", e)
                context.getSharedPreferences(PREFS_FALLBACK_NAME, Context.MODE_PRIVATE)
            }
        }
    }

    companion object {
        private const val TAG = "PikaStorage"
        private const val PREFS_NAME = "pika_encrypted_prefs"
        private const val PREFS_FALLBACK_NAME = "pika_fallback_prefs"
        const val MAX_SLOTS = 5

        private const val KEY_LAST_SLOT = "last_selected_slot"
        private const val KEY_WAKE_WORD = "wake_word"
        private const val KEY_WAKE_SENSITIVITY = "wake_sensitivity"
        private const val KEY_ENROLL_SAMPLES = "enroll_samples"
        private const val KEY_SPEAKER_CHECK = "speaker_check"
        private const val KEY_DRAFT_MODE = "draft_mode"
        private const val KEY_DRY_RUN = "dry_run_mode"
        private const val KEY_LOW_BATTERY_GUARD = "low_battery_guard"
        private const val KEY_DAILY_BUDGET = "daily_budget_cap"
        private const val KEY_UNLOCK_PIN = "unlock_pin"
        private const val KEY_UNLOCK_PASSPHRASE = "unlock_passphrase"
        private const val KEY_REPLY_LANG = "reply_language_mode"
        private const val KEY_READ_NOTIFS = "read_notifications_aloud"
        private const val KEY_USAGE_DATE = "daily_usage_date"
        private const val KEY_USAGE_COUNT = "daily_usage_count"
        private const val KEY_INIT_PERMS_REQUESTED = "init_perms_requested"
        private const val KEY_WHISPER_ENABLED = "whisper_enabled"
        private const val KEY_WHISPER_BASE_URL = "whisper_base_url"
        private const val KEY_WHISPER_API_KEY = "whisper_api_key"
        private const val KEY_WHISPER_MODEL = "whisper_model"
    }
}
