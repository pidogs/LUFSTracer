package com.pidog.lufstracer

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.gson.Gson
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class CachedAnalysisEntry(
    val fileHash: String,
    val fileName: String,
    val fileUri: String,
    val timestamp: Long,
    val info: DecodedAudioInfo
)

internal fun encodeTimelineBlob(timeline: FloatArray): ByteArray? {
    if (timeline.isEmpty()) return null
    val bytes = ByteArray(timeline.size * 4)
    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().put(timeline)
    return bytes
}

internal fun decodeTimelineBlob(blob: ByteArray?): FloatArray? {
    if (blob == null || blob.size < 4) return null
    val count = blob.size / 4
    val out = FloatArray(count)
    ByteBuffer.wrap(blob, 0, count * 4).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out)
    return out
}

class AudioDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    private val appContext = context.applicationContext
    private val gson = Gson()

    companion object {
        private const val DATABASE_NAME = "lufs_tracer_cache.db"
        private const val DATABASE_VERSION = 4
        private const val TABLE_NAME = "file_analysis_cache"
        private const val LEGACY_HISTORY_FILE = "lufs_history.json"
        const val DEFAULT_HISTORY_LIMIT = 50

        private const val COLUMN_HASH = "file_hash"
        private const val COLUMN_FILE_NAME = "file_name"
        private const val COLUMN_FILE_URI = "file_uri"
        private const val COLUMN_TIMESTAMP = "timestamp"
        private const val COLUMN_AUDIO_INFO = "audio_info_json"
        private const val COLUMN_ANALYSIS_VERSION = "analysis_data_version"
        private const val COLUMN_APP_VERSION_CODE = "app_version_code"
        private const val COLUMN_APP_VERSION_NAME = "app_version_name"
        private const val COLUMN_INTEGRATED_LUFS = "integrated_lufs"
        private const val COLUMN_TRUE_PEAK = "true_peak"
        private const val COLUMN_PROCESSING_TIME_MS = "processing_time_ms"
        private const val COLUMN_TIMELINE_BLOB = "short_term_timeline_blob"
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
                $COLUMN_APP_VERSION_NAME TEXT,
                $COLUMN_INTEGRATED_LUFS REAL NOT NULL DEFAULT -70.0,
                $COLUMN_TRUE_PEAK REAL NOT NULL DEFAULT -70.0,
                $COLUMN_PROCESSING_TIME_MS INTEGER NOT NULL DEFAULT 0,
                $COLUMN_TIMELINE_BLOB BLOB
            )
        """.trimIndent()
        db.execSQL(createTableQuery)
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_${TABLE_NAME}_timestamp ON $TABLE_NAME($COLUMN_TIMESTAMP DESC)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("DROP TABLE IF EXISTS $TABLE_NAME")
            onCreate(db)
            return
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COLUMN_ANALYSIS_VERSION INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COLUMN_APP_VERSION_CODE INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COLUMN_APP_VERSION_NAME TEXT")
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COLUMN_INTEGRATED_LUFS REAL NOT NULL DEFAULT -70.0")
            db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COLUMN_TRUE_PEAK REAL NOT NULL DEFAULT -70.0")
            db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COLUMN_PROCESSING_TIME_MS INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN $COLUMN_TIMELINE_BLOB BLOB")
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_${TABLE_NAME}_timestamp ON $TABLE_NAME($COLUMN_TIMESTAMP DESC)"
            )
            migrateV3RowsToV4(db)
        }
    }

    /**
     * Backfills summary columns and extracts bulky shortTermTimeline arrays from JSON
     * into the compact binary BLOB column for rows created prior to schema v4.
     */
    private fun migrateV3RowsToV4(db: SQLiteDatabase) {
        val rowsToMigrate = mutableListOf<Pair<String, String>>()
        db.query(
            TABLE_NAME,
            arrayOf(COLUMN_HASH, COLUMN_AUDIO_INFO),
            null, null, null, null, null
        ).use { cursor ->
            val hashIdx = cursor.getColumnIndexOrThrow(COLUMN_HASH)
            val jsonIdx = cursor.getColumnIndexOrThrow(COLUMN_AUDIO_INFO)
            while (cursor.moveToNext()) {
                rowsToMigrate.add(cursor.getString(hashIdx) to cursor.getString(jsonIdx))
            }
        }

        if (rowsToMigrate.isEmpty()) return

        db.beginTransaction()
        try {
            for ((hash, json) in rowsToMigrate) {
                val info = try {
                    gson.fromJson(json, DecodedAudioInfo::class.java)
                } catch (_: Exception) {
                    null
                } ?: continue

                val metrics = info.lufsMetrics?.sanitized()
                val timelineBlob = metrics?.shortTermTimeline?.let { encodeTimelineBlob(it) }
                val slimInfo = if (metrics != null && metrics.shortTermTimeline.isNotEmpty()) {
                    info.copy(lufsMetrics = metrics.copy(shortTermTimeline = FloatArray(0)))
                } else {
                    info
                }

                val values = ContentValues().apply {
                    put(COLUMN_INTEGRATED_LUFS, metrics?.integrated ?: -70.0)
                    put(COLUMN_TRUE_PEAK, metrics?.truePeak ?: -70.0)
                    put(COLUMN_PROCESSING_TIME_MS, info.processingTimeMs)
                    if (timelineBlob != null) {
                        put(COLUMN_TIMELINE_BLOB, timelineBlob)
                        put(COLUMN_AUDIO_INFO, gson.toJson(slimInfo))
                    }
                }
                db.update(TABLE_NAME, values, "$COLUMN_HASH = ?", arrayOf(hash))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun parseAudioInfo(
        json: String,
        timelineBlob: ByteArray?,
        colAnalysisVersion: Int,
        colAppVersionCode: Int,
        colAppVersionName: String?
    ): DecodedAudioInfo? {
        return try {
            val info = gson.fromJson(json, DecodedAudioInfo::class.java) ?: return null
            val resolvedAnalysisVersion = if (info.analysisDataVersion > 0) info.analysisDataVersion else colAnalysisVersion
            val resolvedAppVersionCode = if (info.appVersionCode > 0) info.appVersionCode else colAppVersionCode
            val resolvedAppVersionName = info.appVersionName ?: colAppVersionName
            val blobTimeline = decodeTimelineBlob(timelineBlob)
            val sanitizedMetrics = info.lufsMetrics?.sanitized()?.let { m ->
                val resolvedTimeline = if (blobTimeline != null && blobTimeline.isNotEmpty()) {
                    blobTimeline
                } else {
                    m.shortTermTimeline
                }
                m.copy(
                    shortTermTimeline = resolvedTimeline,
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
    fun getCachedEntry(hash: String): CachedAnalysisEntry? {
        val db = readableDatabase
        val cursor = db.query(
            TABLE_NAME,
            arrayOf(
                COLUMN_HASH,
                COLUMN_FILE_NAME,
                COLUMN_FILE_URI,
                COLUMN_TIMESTAMP,
                COLUMN_AUDIO_INFO,
                COLUMN_TIMELINE_BLOB,
                COLUMN_ANALYSIS_VERSION,
                COLUMN_APP_VERSION_CODE,
                COLUMN_APP_VERSION_NAME
            ),
            "$COLUMN_HASH = ?",
            arrayOf(hash),
            null, null, null
        )
        return cursor.use {
            if (it.moveToFirst()) {
                val info = parseAudioInfo(
                    json = it.getString(it.getColumnIndexOrThrow(COLUMN_AUDIO_INFO)),
                    timelineBlob = it.getBlob(it.getColumnIndexOrThrow(COLUMN_TIMELINE_BLOB)),
                    colAnalysisVersion = it.getInt(it.getColumnIndexOrThrow(COLUMN_ANALYSIS_VERSION)),
                    colAppVersionCode = it.getInt(it.getColumnIndexOrThrow(COLUMN_APP_VERSION_CODE)),
                    colAppVersionName = it.getString(it.getColumnIndexOrThrow(COLUMN_APP_VERSION_NAME))
                ) ?: return@use null
                CachedAnalysisEntry(
                    fileHash = it.getString(it.getColumnIndexOrThrow(COLUMN_HASH)),
                    fileName = it.getString(it.getColumnIndexOrThrow(COLUMN_FILE_NAME)),
                    fileUri = it.getString(it.getColumnIndexOrThrow(COLUMN_FILE_URI)),
                    timestamp = it.getLong(it.getColumnIndexOrThrow(COLUMN_TIMESTAMP)),
                    info = info
                )
            } else {
                null
            }
        }
    }

    @Synchronized
    fun getCachedResult(hash: String): DecodedAudioInfo? = getCachedEntry(hash)?.info

    /**
     * Loads lightweight recent file summaries directly from indexed SQLite columns
     * without reading or parsing `audio_info_json` or `short_term_timeline_blob`.
     */
    @Synchronized
    fun getRecentHistory(limit: Int = DEFAULT_HISTORY_LIMIT): List<FileHistoryEntry> {
        val db = readableDatabase
        val cursor = db.query(
            TABLE_NAME,
            arrayOf(
                COLUMN_HASH,
                COLUMN_FILE_NAME,
                COLUMN_TIMESTAMP,
                COLUMN_INTEGRATED_LUFS,
                COLUMN_TRUE_PEAK,
                COLUMN_PROCESSING_TIME_MS,
                COLUMN_ANALYSIS_VERSION,
                COLUMN_APP_VERSION_NAME
            ),
            null, null, null, null,
            "$COLUMN_TIMESTAMP DESC",
            limit.toString()
        )
        val entries = mutableListOf<FileHistoryEntry>()
        cursor.use {
            val hashIdx = it.getColumnIndexOrThrow(COLUMN_HASH)
            val nameIdx = it.getColumnIndexOrThrow(COLUMN_FILE_NAME)
            val tsIdx = it.getColumnIndexOrThrow(COLUMN_TIMESTAMP)
            val lufsIdx = it.getColumnIndexOrThrow(COLUMN_INTEGRATED_LUFS)
            val tpIdx = it.getColumnIndexOrThrow(COLUMN_TRUE_PEAK)
            val procIdx = it.getColumnIndexOrThrow(COLUMN_PROCESSING_TIME_MS)
            val verIdx = it.getColumnIndexOrThrow(COLUMN_ANALYSIS_VERSION)
            val appVerIdx = it.getColumnIndexOrThrow(COLUMN_APP_VERSION_NAME)
            while (it.moveToNext()) {
                val analysisVersion = it.getInt(verIdx)
                entries.add(
                    FileHistoryEntry(
                        id = it.getString(hashIdx),
                        fileName = it.getString(nameIdx),
                        timestamp = it.getLong(tsIdx),
                        integratedLufs = it.getDouble(lufsIdx),
                        truePeak = it.getDouble(tpIdx),
                        processingTimeMs = it.getLong(procIdx),
                        appVersionName = it.getString(appVerIdx),
                        isOutdated = isAnalysisDataOutdated(analysisVersion)
                    )
                )
            }
        }
        return entries
    }

    /**
     * Bumps a cached file's timestamp and latest file name/URI so re-opening it
     * moves it to the top of Recent Files without re-serializing its metrics.
     */
    @Synchronized
    fun touchEntry(hash: String, fileName: String, fileUri: String) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put(COLUMN_FILE_NAME, fileName)
            put(COLUMN_FILE_URI, fileUri)
            put(COLUMN_TIMESTAMP, System.currentTimeMillis())
        }
        db.update(TABLE_NAME, values, "$COLUMN_HASH = ?", arrayOf(hash))
    }

    @Synchronized
    fun saveResult(hash: String, fileName: String, fileUri: String, info: DecodedAudioInfo) {
        val db = writableDatabase
        val metrics = info.lufsMetrics
        val timelineBlob = metrics?.shortTermTimeline?.let { encodeTimelineBlob(it) }
        // Keep shortTermTimeline out of JSON; store it in the compact binary BLOB column instead
        val slimInfo = if (metrics != null && metrics.shortTermTimeline.isNotEmpty()) {
            info.copy(lufsMetrics = metrics.copy(shortTermTimeline = FloatArray(0)))
        } else {
            info
        }
        val json = gson.toJson(slimInfo)
        val values = ContentValues().apply {
            put(COLUMN_HASH, hash)
            put(COLUMN_FILE_NAME, fileName)
            put(COLUMN_FILE_URI, fileUri)
            put(COLUMN_TIMESTAMP, System.currentTimeMillis())
            put(COLUMN_AUDIO_INFO, json)
            put(COLUMN_ANALYSIS_VERSION, info.analysisDataVersion)
            put(COLUMN_APP_VERSION_CODE, info.appVersionCode)
            put(COLUMN_APP_VERSION_NAME, info.appVersionName)
            put(COLUMN_INTEGRATED_LUFS, metrics?.integrated ?: -70.0)
            put(COLUMN_TRUE_PEAK, metrics?.truePeak ?: -70.0)
            put(COLUMN_PROCESSING_TIME_MS, info.processingTimeMs)
            put(COLUMN_TIMELINE_BLOB, timelineBlob)
        }
        db.insertWithOnConflict(TABLE_NAME, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Removes obsolete lufs_history.json left over from earlier versions. */
    fun deleteLegacyHistoryFile() {
        try {
            val legacyFile = File(appContext.filesDir, LEGACY_HISTORY_FILE)
            if (legacyFile.exists()) {
                legacyFile.delete()
            }
        } catch (_: Exception) { }
    }

    @Synchronized
    fun clearAll() {
        close()
        val deleted = appContext.deleteDatabase(DATABASE_NAME)
        if (!deleted && appContext.getDatabasePath(DATABASE_NAME).exists()) {
            writableDatabase.delete(TABLE_NAME, null, null)
        }
        deleteLegacyHistoryFile()
    }
}
