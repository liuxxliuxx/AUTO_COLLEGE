package com.upcpocket.app.recording

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

val schoolZone: ZoneId = ZoneId.of("Asia/Shanghai")

data class RecordingClass(
    val key: String,
    val name: String,
    val start: Long?,
    val end: Long?,
    val location: String,
)

interface RecordingHost {
    fun currentOwner(): String?

    fun openRecordings(context: Context): android.app.PendingIntent? = null

    suspend fun classes(date: LocalDate): List<RecordingClass>

    suspend fun addExam(owner: String, key: String, title: String, dueAt: Long?): Boolean
}

object ClassroomAudio {
    lateinit var host: RecordingHost
    internal val changes = MutableStateFlow(0L)

    internal fun updated() {
        changes.update { it + 1 }
    }
}

internal data class Clip(
    val id: String,
    val owner: String,
    val title: String,
    val number: Long,
    val started: Long,
    val status: String,
    val analyzed: String,
) {
    fun directory(context: Context) = File(File(context.noBackupFilesDir, "class-recordings"), id)

    fun raw(context: Context) = File(directory(context), "capture.aac")

    fun audio(context: Context): File {
        val name =
            title.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_").trim().take(55).ifBlank { "课程" }
        return File(directory(context), "$name$number.m4a")
    }
}

internal data class ExamMention(
    val offset: Long,
    val text: String,
    val dueAt: Long?,
    val added: Boolean,
)

internal class RecordingStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "classroom-audio.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE clip(id TEXT PRIMARY KEY, owner TEXT NOT NULL, title TEXT NOT NULL, number INTEGER NOT NULL, started INTEGER NOT NULL, status TEXT NOT NULL, analyzed TEXT NOT NULL, UNIQUE(owner,title,number))"
        )
        db.execSQL(
            "CREATE TABLE mention(clip TEXT NOT NULL, offset INTEGER NOT NULL, text TEXT NOT NULL, dueAt INTEGER, added INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(clip,offset))"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = error("未知录音库版本")

    fun begin(owner: String, title: String, started: Long): Clip {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val number =
                db.rawQuery(
                        "SELECT COALESCE(MAX(number),0)+1 FROM clip WHERE owner=? AND title=?",
                        arrayOf(owner, title),
                    )
                    .use {
                        it.moveToFirst()
                        it.getLong(0)
                    }
            val clip =
                Clip(UUID.randomUUID().toString(), owner, title, number, started, "录音中", "等待转写")
            db.execSQL(
                "INSERT INTO clip VALUES(?,?,?,?,?,?,?)",
                arrayOf<Any>(clip.id, owner, title, number, started, clip.status, clip.analyzed),
            )
            db.setTransactionSuccessful()
            return clip
        } finally {
            db.endTransaction()
            ClassroomAudio.updated()
        }
    }

    private fun read(cursor: Cursor) =
        Clip(
            cursor.getString(0),
            cursor.getString(1),
            cursor.getString(2),
            cursor.getLong(3),
            cursor.getLong(4),
            cursor.getString(5),
            cursor.getString(6),
        )

    fun clip(id: String): Clip? =
        readableDatabase.rawQuery("SELECT * FROM clip WHERE id=?", arrayOf(id)).use {
            if (it.moveToFirst()) read(it) else null
        }

    fun clips(owner: String): List<Clip> =
        readableDatabase
            .rawQuery("SELECT * FROM clip WHERE owner=? ORDER BY started DESC", arrayOf(owner))
            .use { rows -> buildList { while (rows.moveToNext()) add(read(rows)) } }

    fun update(id: String, status: String? = null, analysis: String? = null) {
        val values =
            ContentValues().apply {
                status?.let { put("status", it) }
                analysis?.let { put("analyzed", it) }
            }
        writableDatabase.update("clip", values, "id=?", arrayOf(id))
        ClassroomAudio.updated()
    }

    fun mention(id: String, offset: Long, text: String, dueAt: Long?) {
        val values =
            ContentValues().apply {
                put("clip", id)
                put("offset", offset)
                put("text", text)
                put("dueAt", dueAt)
            }
        writableDatabase.insertWithOnConflict(
            "mention",
            null,
            values,
            SQLiteDatabase.CONFLICT_IGNORE,
        )
        ClassroomAudio.updated()
    }

    fun mentions(id: String): List<ExamMention> =
        readableDatabase
            .rawQuery(
                "SELECT offset,text,dueAt,added FROM mention WHERE clip=? ORDER BY offset",
                arrayOf(id),
            )
            .use { rows ->
                buildList {
                    while (rows.moveToNext()) add(
                        ExamMention(
                            rows.getLong(0),
                            rows.getString(1),
                            if (rows.isNull(2)) null else rows.getLong(2),
                            rows.getInt(3) != 0,
                        )
                    )
                }
            }

    fun markAdded(id: String, offset: Long) {
        writableDatabase.execSQL(
            "UPDATE mention SET added=1 WHERE clip=? AND offset=?",
            arrayOf<Any>(id, offset),
        )
        ClassroomAudio.updated()
    }

    companion object {
        @Volatile private var instance: RecordingStore? = null

        fun get(context: Context): RecordingStore =
            instance
                ?: synchronized(this) { instance ?: RecordingStore(context).also { instance = it } }
    }
}
