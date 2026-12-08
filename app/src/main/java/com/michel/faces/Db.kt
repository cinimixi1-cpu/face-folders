package com.michel.faces

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.nio.ByteBuffer
import java.nio.ByteOrder

fun FloatArray.toBlob(): ByteArray {
    val bb = ByteBuffer.allocate(size * 4).order(ByteOrder.LITTLE_ENDIAN)
    bb.asFloatBuffer().put(this)
    return bb.array()
}

fun ByteArray.toFloats(): FloatArray {
    val fb = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    val a = FloatArray(fb.remaining())
    fb.get(a)
    return a
}

fun cosine(a: FloatArray, b: FloatArray): Float {
    if (a.size != b.size) return 0f
    var s = 0f
    for (i in a.indices) s += a[i] * b[i]
    return s
}

data class Person(
    val id: Long,
    val name: String,
    val folder: String,
    val threshold: Float,
    val auto: Boolean
)

data class MediaRow(
    val id: Long,
    val uri: String,
    val kind: Int,
    val name: String,
    val mime: String,
    val date: Long
)

/** One photo/video shown in a grid. */
data class Item(
    val mediaId: Long,
    val faceId: Long,
    val score: Float,
    val uri: String,
    val kind: Int,
    val dhash: Long,
    val sharp: Float,
    val cpId: Long = 0
)

class Db(c: Context) : SQLiteOpenHelper(c, "faces.db", null, 1) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(d: SQLiteDatabase) {
        d.execSQL(
            "CREATE TABLE media(_id INTEGER PRIMARY KEY AUTOINCREMENT, uri TEXT UNIQUE, kind INTEGER, " +
                "name TEXT, mime TEXT, bucket TEXT, date INTEGER, mod INTEGER, scanned INTEGER DEFAULT 0, " +
                "nfaces INTEGER DEFAULT 0, dhash INTEGER DEFAULT 0)"
        )
        d.execSQL(
            "CREATE TABLE face(_id INTEGER PRIMARY KEY AUTOINCREMENT, media_id INTEGER, emb BLOB, " +
                "sharp REAL, px INTEGER)"
        )
        d.execSQL("CREATE INDEX face_media ON face(media_id)")
        d.execSQL(
            "CREATE TABLE person(_id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, folder TEXT, " +
                "threshold REAL, auto INTEGER DEFAULT 1, created INTEGER)"
        )
        d.execSQL(
            "CREATE TABLE refs(_id INTEGER PRIMARY KEY AUTOINCREMENT, person_id INTEGER, emb BLOB, " +
                "pos INTEGER, batch INTEGER DEFAULT 0)"
        )
        d.execSQL(
            "CREATE TABLE mt(person_id INTEGER, media_id INTEGER, face_id INTEGER, score REAL, " +
                "state INTEGER DEFAULT 0, batch INTEGER DEFAULT 0, PRIMARY KEY(person_id, media_id))"
        )
        d.execSQL(
            "CREATE TABLE cp(_id INTEGER PRIMARY KEY AUTOINCREMENT, person_id INTEGER, media_id INTEGER, " +
                "folder TEXT, out_uri TEXT, batch INTEGER, kind INTEGER)"
        )
        d.execSQL("CREATE INDEX cp_person ON cp(person_id)")
        d.execSQL("CREATE INDEX cp_batch ON cp(batch)")
        d.execSQL("CREATE TABLE batch(_id INTEGER PRIMARY KEY AUTOINCREMENT, time INTEGER, label TEXT)")
    }

    override fun onUpgrade(d: SQLiteDatabase, o: Int, n: Int) {}

    val w: SQLiteDatabase get() = writableDatabase

    private fun args(a: Array<out Any?>): Array<String?> = a.map { it?.toString() }.toTypedArray()

    fun q(sql: String, vararg a: Any?): Cursor = w.rawQuery(sql, args(a))

    fun long(sql: String, vararg a: Any?): Long =
        q(sql, *a).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L }

    fun exec(sql: String, vararg a: Any?) = w.execSQL(sql, a.map { it }.toTypedArray())

    inline fun tx(block: () -> Unit) {
        val d = w
        d.beginTransaction()
        try {
            block()
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
    }

    // ---------- persons ----------

    fun persons(): List<Person> = q("SELECT _id, name, folder, threshold, auto FROM person ORDER BY _id").use {
        val l = ArrayList<Person>()
        while (it.moveToNext()) l.add(Person(it.getLong(0), it.getString(1), it.getString(2), it.getFloat(3), it.getInt(4) == 1))
        l
    }

    fun person(id: Long): Person? = persons().firstOrNull { it.id == id }

    fun addPerson(name: String, folder: String, threshold: Float): Long {
        val v = ContentValues()
        v.put("name", name)
        v.put("folder", folder)
        v.put("threshold", threshold)
        v.put("auto", 1)
        v.put("created", System.currentTimeMillis())
        return w.insert("person", null, v)
    }

    fun refs(pid: Long, pos: Boolean): List<FloatArray> =
        q("SELECT emb FROM refs WHERE person_id=? AND pos=?", pid, if (pos) 1 else 0).use {
            val l = ArrayList<FloatArray>()
            while (it.moveToNext()) l.add(it.getBlob(0).toFloats())
            l
        }

    fun addRef(pid: Long, emb: FloatArray, pos: Boolean, batch: Long) {
        val v = ContentValues()
        v.put("person_id", pid)
        v.put("emb", emb.toBlob())
        v.put("pos", if (pos) 1 else 0)
        v.put("batch", batch)
        w.insert("refs", null, v)
    }

    fun faceEmb(faceId: Long): FloatArray? =
        q("SELECT emb FROM face WHERE _id=?", faceId).use { if (it.moveToFirst()) it.getBlob(0).toFloats() else null }

    fun folderCount(pid: Long) = long("SELECT count(*) FROM cp WHERE person_id=?", pid)

    fun pendingCount(p: Person) =
        long("SELECT count(*) FROM mt WHERE person_id=? AND state=0 AND score>=?", p.id, p.threshold)

    // ---------- media ----------

    fun counts(): Pair<Long, Long> = q("SELECT count(*), sum(scanned) FROM media").use {
        if (it.moveToFirst()) Pair(if (it.isNull(1)) 0L else it.getLong(1), it.getLong(0)) else Pair(0L, 0L)
    }

    fun media(id: Long): MediaRow? =
        q("SELECT _id, uri, kind, name, mime, date FROM media WHERE _id=?", id).use {
            if (it.moveToFirst()) MediaRow(
                it.getLong(0), it.getString(1), it.getInt(2),
                it.getString(3) ?: "file", it.getString(4) ?: "", it.getLong(5)
            ) else null
        }

    // ---------- grids ----------

    fun candidates(pid: Long): List<Item> = q(
        "SELECT mt.media_id, mt.face_id, mt.score, m.uri, m.kind, m.dhash, IFNULL(f.sharp, 999) " +
            "FROM mt JOIN media m ON m._id=mt.media_id LEFT JOIN face f ON f._id=mt.face_id " +
            "WHERE mt.person_id=? AND mt.state=0 ORDER BY mt.score DESC", pid
    ).use {
        val l = ArrayList<Item>()
        while (it.moveToNext()) l.add(
            Item(it.getLong(0), it.getLong(1), it.getFloat(2), it.getString(3), it.getInt(4), it.getLong(5), it.getFloat(6))
        )
        l
    }

    fun folderItems(pid: Long): List<Item> = q(
        "SELECT cp.media_id, cp.out_uri, cp.kind, IFNULL(m.dhash, 0), cp._id FROM cp LEFT JOIN media m ON m._id=cp.media_id " +
            "WHERE cp.person_id=? ORDER BY cp._id DESC", pid
    ).use {
        val l = ArrayList<Item>()
        while (it.moveToNext()) l.add(Item(it.getLong(0), 0, 1f, it.getString(1), it.getInt(2), it.getLong(3), 999f, it.getLong(4)))
        l
    }

    /** Media copied for both persons. */
    fun together(a: Long, b: Long): List<Item> = q(
        "SELECT x.media_id, m.uri, m.kind FROM cp x JOIN cp y ON y.media_id=x.media_id AND y.person_id=? " +
            "JOIN media m ON m._id=x.media_id WHERE x.person_id=? GROUP BY x.media_id ORDER BY m.date DESC", b, a
    ).use {
        val l = ArrayList<Item>()
        while (it.moveToNext()) l.add(Item(it.getLong(0), 0, 1f, it.getString(1), it.getInt(2), 0, 999f))
        l
    }

    // ---------- batches ----------

    fun newBatch(label: String): Long {
        val v = ContentValues()
        v.put("time", System.currentTimeMillis())
        v.put("label", label)
        return w.insert("batch", null, v)
    }

    fun lastBatch(): Pair<Long, String>? =
        q("SELECT _id, label FROM batch ORDER BY _id DESC LIMIT 1").use {
            if (it.moveToFirst()) Pair(it.getLong(0), it.getString(1)) else null
        }
}
