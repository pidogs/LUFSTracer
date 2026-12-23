package com.pidog.lufstracer

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.gson.Gson

class AudioDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    private val appContext = context.applicationContext
    private val gson = Gson()

    companion object {
        private const val DATABASE_NAME = "lufs_tracer_cache.db"
        private const val DATABASE_VERSION = 3
        private const val TABLE_NAME = "file_analysis_cache"

        private const val COLUMN_HASH = "file_hash"
        private const val COLUMN_FILE_NAME = "file_name"
        private const val COLUMN_FILE_URI = "file_uri"
        private const val COLUMN_TIMESTAMP = "timestamp"
        private const val COLUMN_AUDIO_INFO = "audio_info_json"
        private const val COLUMN_ANALYSIS_VERSION = "analysis_data_version"
        private const val COLUMN_APP_VERSION_CODE = "app_version_code"
        private const val COLUMN_APP_VERSION_NAME = "app_version_name"
    }

    override fun onCreate(db: SQLiteDatabase) {
        val createTableQuery = """
            CREATE TABLE $TABLE_NAME (
                $COLUMN_HASH TEXT PRIMARY KEY,
                $COLUMN_FILE_NAME TEXT NOT NULL,
                $COLUMN_FILE_URI TEXT NOT NULL,
                $COLUMN_TIMESTAMP INTEGER NOT NULL,
                $COLUMN_AUDIO_INFO TEXT NOT NULL,
                $COLUMN_ANALYSIS_VERSION INTEGER NOT NULL DEFAULT 0,
                $COLUMN_APP_VERSION_CODE INTEGER NOT NULL DEFAULT 0,
                $COLUMN_APP_VERSION_NAME TEXT
            )
        """.trimIndent()
        db.execSQL(createTableQuery)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("DROP TABLE IF EXISTS $TABLE_NAME")
            onCreate(db)
        } else if (oldVersion < 3) {
            db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COLUMN_ANALYSIS_VERSION INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COLUMN_APP_VERSION_CODE INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COLUMN_APP_VERSION_NAME TEXT")
        }
    }

    private fun parseAudioInfo(
        json: String,
        colAnalysisVersion: Int,
        colAppVersionCode: Int,
        colAppVersionName: String?
    ): DecodedAudioInfo? {
        return try {
            val info = gson.fromJson(json, DecodedAudioInfo::class.java) ?: return null
            val resolvedAnalysisVersion = if (info.analysisDataVersion > 0) info.analysisDataVersion else colAnalysisVersion
            val resolvedAppVersionCode = if (info.appVersionCode > 0) info.appVersionCode else colAppVersionCode
            val resolvedAppVersionName = info.appVersionName ?: colAppVersionName
            val sanitizedMetrics = info.lufsMetrics?.sanitized()?.let { m ->
                m.copy(
                    analysisDataVersion = if (m.analysisDataVersion > 0) m.analysisDataVersion else resolvedAnalysisVersion,
                    appVersionCode = if (m.appVersionCode > 0) m.appVersionCode else resolvedAppVersionCode,
                    appVersionName = m.appVersionName ?: resolvedAppVersionName
                )
            }
            info.copy(
                lufsMetrics = sanitizedMetrics,
                analysisDataVersion = resolvedAnalysisVersion,
                appVersionCode = resolvedAppVersionCode,
                appVersionName = resolvedAppVersionName
            )
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    @Synchronized
    fun getCachedResult(hash: String): DecodedAudioInfo? {
        val db = readableDatabase
        val cursor = db.query(
            TABLE_NAME,
            arrayOf(COLUMN_AUDIO_INFO, COLUMN_ANALYSIS_VERSION, COLUMN_APP_VERSION_CODE, COLUMN_APP_VERSION_NAME),
            "$COLUMN_HASH = ?",
            arrayOf(hash),
            null, null, null
        )
        return cursor.use {
            if (it.moveToFirst()) {
                parseAudioInfo(
                    json = it.getString(it.getColumnIndexOrThrow(COLUMN_AUDIO_INFO)),
                    colAnalysisVersion = it.getInt(it.getColumnIndexOrThrow(COLUMN_ANALYSIS_VERSION)),
                    colAppVersionCode = it.getInt(it.getColumnIndexOrThrow(COLUMN_APP_VERSION_CODE)),
                    colAppVersionName = it.getString(it.getColumnIndexOrThrow(COLUMN_APP_VERSION_NAME))
                )
            } else {
                null
            }
        }
    }

    @Synchronized
    fun getCachedResultByUri(uri: String): DecodedAudioInfo? {
        val db = readableDatabase
        val cursor = db.query(
            TABLE_NAME,
            arrayOf(COLUMN_AUDIO_INFO, COLUMN_ANALYSIS_VERSION, COLUMN_APP_VERSION_CODE, COLUMN_APP_VERSION_NAME),
            "$COLUMN_FILE_URI = ?",
            arrayOf(uri),
            null, null, "$COLUMN_TIMESTAMP DESC", "1"
        )
        return cursor.use {
            if (it.moveToFirst()) {
                parseAudioInfo(
                    json = it.getString(it.getColumnIndexOrThrow(COLUMN_AUDIO_INFO)),
                    colAnalysisVersion = it.getInt(it.getColumnIndexOrThrow(COLUMN_ANALYSIS_VERSION)),
                    colAppVersionCode = it.getInt(it.getColumnIndexOrThrow(COLUMN_APP_VERSION_CODE)),
                    colAppVersionName = it.getString(it.getColumnIndexOrThrow(COLUMN_APP_VERSION_NAME))
                )
            } else {
                null
            }
        }
    }

    @Synchronized
    fun saveResult(hash: String, fileName: String, fileUri: String, info: DecodedAudioInfo) {
        val db = writableDatabase
        val json = gson.toJson(info)
        val values = ContentValues().apply {
            put(COLUMN_HASH, hash)
            put(COLUMN_FILE_NAME, fileName)
            put(COLUMN_FILE_URI, fileUri)
            put(COLUMN_TIMESTAMP, System.currentTimeMillis())
            put(COLUMN_AUDIO_INFO, json)
            put(COLUMN_ANALYSIS_VERSION, info.analysisDataVersion)
            put(COLUMN_APP_VERSION_CODE, info.appVersionCode)
            put(COLUMN_APP_VERSION_NAME, info.appVersionName)
        }
        db.insertWithOnConflict(TABLE_NAME, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun clearAll() {
        close()
        val deleted = appContext.deleteDatabase(DATABASE_NAME)
        if (!deleted && appContext.getDatabasePath(DATABASE_NAME).exists()) {
            writableDatabase.delete(TABLE_NAME, null, null)
        }
    }
}
