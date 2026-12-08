package com.michel.faces

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.min

object Engine {
    const val TAG = "Faces"
    const val ROOT = "وجوه"
    const val DEFAULT_THRESHOLD = 0.55f
    const val MIN_KEEP = 0.30f
    const val AUTO_BONUS = 0.08f
    private const val MAX_POS_REFS = 80
    private const val MAX_NEG_REFS = 80

    lateinit var app: Context
        private set
    lateinit var db: Db
        private set

    /** Heavy background work: scanning the gallery. */
    val scanExec: ExecutorService = Executors.newSingleThreadExecutor()
    /** User actions (copy, match, merge…) so they never wait for a long scan. */
    val userExec: ExecutorService = Executors.newSingleThreadExecutor()

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile var running = false
    @Volatile var cancel = false
    @Volatile var phase = ""
    @Volatile var done = 0L
    @Volatile var total = 0L
    @Volatile var lastError: String? = null

    private var fe: FaceEngine? = null
    private var feError: String? = null

    fun init(c: Context) {
        if (!::app.isInitialized) {
            app = c.applicationContext
            db = Db(app)
        }
    }

    @Synchronized
    fun fe(): FaceEngine? {
        if (fe == null && feError == null) {
            try {
                fe = FaceEngine(app)
            } catch (t: Throwable) {
                feError = t.message ?: t.toString()
                Log.e(TAG, "model", t)
            }
        }
        return fe
    }

    fun modelError(): String? {
        fe()
        return feError
    }

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)
    fun changed() = main.post { for (l in listeners) l() }

    fun user(task: () -> Unit) = userExec.execute {
        try {
            task()
        } catch (t: Throwable) {
            Log.e(TAG, "user task", t)
            lastError = t.message
        }
        changed()
    }

    private val outRel get() = Environment.DIRECTORY_PICTURES + "/" + ROOT + "/"

    fun safeFolder(name: String): String {
        val s = name.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), " ").trim().replace(Regex("\\s+"), " ")
        return s.ifEmpty { "شخص" }.take(60)
    }

    // =====================================================================
    // Gallery list
    // =====================================================================

    data class Bucket(val name: String, val count: Int)

    /** All gallery folders with their photo/video counts (for settings). */
    fun buckets(): List<Bucket> {
        val map = LinkedHashMap<String, Int>()
        val cols = listOf(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL),
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        )
        for (c in cols) {
            try {
                app.contentResolver.query(
                    c, arrayOf(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH),
                    null, null, null
                )?.use { cur ->
                    while (cur.moveToNext()) {
                        val rel = cur.getString(1) ?: ""
                        if (rel.startsWith(outRel)) continue
                        val b = cur.getString(0) ?: "?"
                        map[b] = (map[b] ?: 0) + 1
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "buckets", t)
            }
        }
        return map.entries.map { Bucket(it.key, it.value) }.sortedByDescending { it.count }
    }

    private fun ensureExcludedInit() {
        if (Prefs.excludedInit(app)) return
        Prefs.setExcluded(app, buckets().map { it.name }.filter { Prefs.isJunkBucket(it) }.toSet())
    }

    /** Brings the DB in line with the gallery. Returns ids of new/changed media. */
    fun syncMedia() {
        ensureExcludedInit()
        val excluded = Prefs.excluded(app)
        val withVideo = Prefs.videos(app)
        val known = HashMap<String, Pair<Long, Long>>()
        db.q("SELECT uri, _id, mod FROM media").use {
            while (it.moveToNext()) known[it.getString(0)] = Pair(it.getLong(1), it.getLong(2))
        }
        val seen = HashSet<String>()
        val d = db.w
        fun scan(coll: Uri, kind: Int) {
            val proj = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.DATE_TAKEN,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.MIME_TYPE
            )
            app.contentResolver.query(coll, proj, null, null, null)?.use { c ->
                d.beginTransaction()
                try {
                    while (c.moveToNext()) {
                        val rel = c.getString(2) ?: ""
                        if (rel.startsWith(outRel)) continue
                        val bucket = c.getString(1) ?: "?"
                        if (bucket in excluded) continue
                        val uri = ContentUris.withAppendedId(coll, c.getLong(0)).toString()
                        seen.add(uri)
                        val mod = c.getLong(4)
                        val k = known[uri]
                        if (k != null && k.second == mod) continue
                        val taken = if (c.isNull(3) || c.getLong(3) == 0L) mod * 1000 else c.getLong(3)
                        val v = ContentValues()
                        v.put("uri", uri)
                        v.put("kind", kind)
                        v.put("name", c.getString(5) ?: "file")
                        v.put("mime", c.getString(6) ?: if (kind == 1) "video/mp4" else "image/jpeg")
                        v.put("bucket", bucket)
                        v.put("date", taken)
                        v.put("mod", mod)
                        v.put("scanned", 0)
                        if (k == null) {
                            d.insert("media", null, v)
                        } else {
                            d.update("media", v, "_id=?", arrayOf(k.first.toString()))
                            d.delete("face", "media_id=?", arrayOf(k.first.toString()))
                            d.delete("mt", "media_id=? AND state=0", arrayOf(k.first.toString()))
                        }
                    }
                    d.setTransactionSuccessful()
                } finally {
                    d.endTransaction()
                }
            }
        }
        scan(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), 0)
        if (withVideo) scan(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), 1)

        // Forget media that were deleted, excluded or are videos when videos are off.
        val gone = known.filterKeys { it !in seen }.values.map { it.first }
        if (gone.isNotEmpty()) db.tx {
            for (id in gone) {
                val a = arrayOf(id.toString())
                d.delete("face", "media_id=?", a)
                d.delete("mt", "media_id=? AND state<>1", a)
                d.delete("media", "_id=?", a)
            }
        }
    }

    // =====================================================================
    // Reading faces from one photo / video
    // =====================================================================

    private fun storeFace(mediaId: Long, emb: FloatArray, sharp: Float, px: Int) {
        val v = ContentValues()
        v.put("media_id", mediaId)
        v.put("emb", emb.toBlob())
        v.put("sharp", sharp)
        v.put("px", px)
        db.w.insert("face", null, v)
    }

    private fun markScanned(id: Long, n: Int, hash: Long) {
        db.exec("UPDATE media SET scanned=1, nfaces=?, dhash=? WHERE _id=?", n, hash, id)
    }

    /** Faces found in one bitmap: embedding, sharpness, face size in px, and a display crop. */
    class Found(val emb: FloatArray, val sharp: Float, val px: Int, val avatar: Bitmap?)

    fun facesIn(bmp: Bitmap, withAvatar: Boolean = false): List<Found> {
        val f = fe() ?: return emptyList()
        val out = ArrayList<Found>()
        for (face in f.detect(bmp)) {
            val b = face.boundingBox
            val px = min(b.width(), b.height())
            if (px < 32) continue
            val crop = f.crop(bmp, b, face.headEulerAngleZ, f.size)
            val emb = f.embed(crop)
            val sharp = FaceEngine.sharpness(crop)
            crop.recycle()
            val av = if (withAvatar) f.crop(bmp, b, face.headEulerAngleZ, 256, 1.5f) else null
            out.add(Found(emb, sharp, px, av))
        }
        return out
    }

    private fun processImage(id: Long, uri: Uri) {
        val bmp = FaceEngine.decode(app.contentResolver, uri, 1600)
        if (bmp == null) {
            markScanned(id, 0, 0L)
            return
        }
        val hash = FaceEngine.dhash(bmp)
        val found = try { facesIn(bmp) } catch (t: Throwable) { emptyList() }
        bmp.recycle()
        db.tx {
            for (x in found) storeFace(id, x.emb, x.sharp, x.px)
            markScanned(id, found.size, hash)
        }
    }

    private fun processVideo(id: Long, uri: Uri) {
        val r = MediaMetadataRetriever()
        val kept = ArrayList<Found>()
        var hash = 0L
        try {
            r.setDataSource(app, uri)
            val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val count = max(1, min(12, (dur / 2000).toInt()))
            for (i in 0 until count) {
                if (cancel) break
                val tMs = (dur * (i + 0.5) / count).toLong()
                val frame = r.getScaledFrameAtTime(tMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 960, 960)
                    ?: continue
                val bmp = FaceEngine.toArgb(frame)
                if (i == 0) hash = FaceEngine.dhash(bmp)
                val found = try { facesIn(bmp) } catch (t: Throwable) { emptyList() }
                bmp.recycle()
                for (x in found) {
                    val same = kept.indexOfFirst { cosine(it.emb, x.emb) > 0.8f }
                    if (same < 0) {
                        if (kept.size < 15) kept.add(x)
                    } else if (x.px > kept[same].px) {
                        kept[same] = x
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "video $uri", t)
        } finally {
            try { r.release() } catch (_: Throwable) {}
        }
        db.tx {
            for (x in kept) storeFace(id, x.emb, x.sharp, x.px)
            markScanned(id, kept.size, hash)
        }
    }

    /** Reads faces from every media not read yet. Returns their ids. */
    private fun processPending(deadline: Long = Long.MAX_VALUE, onProgress: (() -> Unit)? = null): List<Long> {
        val todo = ArrayList<Triple<Long, String, Int>>()
        db.q("SELECT _id, uri, kind FROM media WHERE scanned=0 ORDER BY date DESC").use {
            while (it.moveToNext()) todo.add(Triple(it.getLong(0), it.getString(1), it.getInt(2)))
        }
        val c = db.counts()
        done = c.first
        total = c.second
        val processed = ArrayList<Long>()
        var tick = 0
        for ((id, uri, kind) in todo) {
            if (cancel || System.currentTimeMillis() > deadline) break
            try {
                if (kind == 1) processVideo(id, Uri.parse(uri)) else processImage(id, Uri.parse(uri))
            } catch (t: Throwable) {
                Log.w(TAG, "process $uri", t)
                markScanned(id, 0, 0L)
            }
            processed.add(id)
            done++
            if (++tick % 5 == 0) {
                onProgress?.invoke()
                changed()
            }
        }
        return processed
    }

    // =====================================================================
    // Full scan (from ScanService) and new-photo scan (from NewMediaJob)
    // =====================================================================

    fun scanAll(onProgress: () -> Unit) {
        if (fe() == null) {
            lastError = "موديل الوجوه مش موجود: $feError"
            changed()
            return
        }
        running = true
        cancel = false
        phase = "عم جمّع لايحة الصور…"
        changed()
        try {
            syncMedia()
            phase = "عم فتّش عالوجوه…"
            processPending(onProgress = onProgress)
            if (!cancel) {
                phase = "عم قارن الوجوه…"
                changed()
                matchAll()
                Prefs.setInitialDone(app, true)
            }
        } finally {
            running = false
            phase = ""
            changed()
        }
    }

    /** Called when new photos/videos appear on the phone. */
    fun incremental() {
        if (fe() == null) return
        running = true
        cancel = false
        phase = "عم رتّب الصور الجديدة…"
        changed()
        try {
            syncMedia()
            val ids = processPending(deadline = System.currentTimeMillis() + 8 * 60_000L)
            if (ids.isNotEmpty()) {
                matchAll()
                autoFile(ids.toHashSet())
            }
        } finally {
            running = false
            phase = ""
            changed()
        }
    }

    // =====================================================================
    // Matching
    // =====================================================================

    fun score(emb: FloatArray, pos: List<FloatArray>, neg: List<FloatArray>): Float {
        var p = -1f
        for (r in pos) p = max(p, cosine(emb, r))
        var n = -1f
        for (r in neg) n = max(n, cosine(emb, r))
        return if (n > p) p - 0.3f else p
    }

    fun matchAll() {
        for (p in db.persons()) matchPerson(p.id)
    }

    /** Recomputes the photos waiting for review for one person. */
    fun matchPerson(pid: Long) {
        val pos = db.refs(pid, true)
        if (pos.isEmpty()) return
        val neg = db.refs(pid, false)
        val decided = HashSet<Long>()
        db.q("SELECT media_id FROM mt WHERE person_id=? AND state<>0", pid).use {
            while (it.moveToNext()) decided.add(it.getLong(0))
        }
        val bestFace = HashMap<Long, Long>()
        val bestScore = HashMap<Long, Float>()
        db.q("SELECT _id, media_id, emb FROM face").use {
            while (it.moveToNext()) {
                val mid = it.getLong(1)
                if (mid in decided) continue
                val s = score(it.getBlob(2).toFloats(), pos, neg)
                if (s < MIN_KEEP) continue
                if (s > (bestScore[mid] ?: -9f)) {
                    bestScore[mid] = s
                    bestFace[mid] = it.getLong(0)
                }
            }
        }
        val d = db.w
        db.tx {
            d.delete("mt", "person_id=? AND state=0", arrayOf(pid.toString()))
            for ((mid, s) in bestScore) {
                val v = ContentValues()
                v.put("person_id", pid)
                v.put("media_id", mid)
                v.put("face_id", bestFace[mid])
                v.put("score", s)
                v.put("state", 0)
                d.insertWithOnConflict("mt", null, v, android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE)
            }
        }
    }

    private fun learn(pid: Long, faceIds: List<Long>, positive: Boolean, batch: Long) {
        val existing = db.refs(pid, positive).toMutableList()
        val cap = if (positive) MAX_POS_REFS else MAX_NEG_REFS
        for (fid in faceIds) {
            if (existing.size >= cap) break
            val e = db.faceEmb(fid) ?: continue
            if (existing.any { cosine(it, e) > 0.92f }) continue
            db.addRef(pid, e, positive, batch)
            existing.add(e)
        }
    }

    // =====================================================================
    // Files in folders
    // =====================================================================

    private fun copyFile(m: MediaRow, folder: String): Uri? {
        val cr = app.contentResolver
        val coll = if (m.kind == 1)
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val v = ContentValues()
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, m.name)
        if (m.mime.isNotEmpty()) v.put(MediaStore.MediaColumns.MIME_TYPE, m.mime)
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, outRel + folder + "/")
        v.put(MediaStore.MediaColumns.DATE_TAKEN, m.date)
        v.put(MediaStore.MediaColumns.IS_PENDING, 1)
        val out = cr.insert(coll, v) ?: return null
        try {
            cr.openOutputStream(out)!!.use { o ->
                cr.openInputStream(Uri.parse(m.uri))!!.use { i -> i.copyTo(o, 256 * 1024) }
            }
            val v2 = ContentValues()
            v2.put(MediaStore.MediaColumns.IS_PENDING, 0)
            cr.update(out, v2, null, null)
            return out
        } catch (t: Throwable) {
            Log.w(TAG, "copy ${m.uri}", t)
            try { cr.delete(out, null, null) } catch (_: Throwable) {}
            return null
        }
    }

    private fun recordCopy(pid: Long, m: MediaRow, folder: String, out: Uri, batch: Long) {
        val v = ContentValues()
        v.put("person_id", pid)
        v.put("media_id", m.id)
        v.put("folder", folder)
        v.put("out_uri", out.toString())
        v.put("batch", batch)
        v.put("kind", m.kind)
        db.w.insert("cp", null, v)
    }

    private fun deleteFile(uri: String) {
        try {
            app.contentResolver.delete(Uri.parse(uri), null, null)
        } catch (t: Throwable) {
            Log.w(TAG, "delete $uri", t)
        }
    }

    private fun moveFile(uri: String, folder: String) {
        try {
            val v = ContentValues()
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, outRel + folder + "/")
            app.contentResolver.update(Uri.parse(uri), v, null, null)
        } catch (t: Throwable) {
            Log.w(TAG, "move $uri", t)
        }
    }

    /**
     * Copies the chosen photos into the person's folder, learns from them,
     * and puts the unchosen ones aside (not shown again, not counted as "not him").
     */
    fun accept(pid: Long, chosen: List<Item>, skipped: List<Item>, progress: (Int, Int) -> Unit) {
        val p = db.person(pid) ?: return
        val batch = db.newBatch("نسخ ${chosen.size} لـ «${p.name}»")
        var i = 0
        for (it in chosen) {
            val m = db.media(it.mediaId)
            if (m != null && db.long("SELECT count(*) FROM cp WHERE person_id=? AND media_id=?", pid, m.id) == 0L) {
                val out = copyFile(m, p.folder)
                if (out != null) recordCopy(pid, m, p.folder, out, batch)
            }
            db.exec("UPDATE mt SET state=1, batch=? WHERE person_id=? AND media_id=?", batch, pid, it.mediaId)
            i++
            val n = i
            main.post { progress(n, chosen.size) }
        }
        for (it in skipped) {
            db.exec("UPDATE mt SET state=3, batch=? WHERE person_id=? AND media_id=? AND state=0", batch, pid, it.mediaId)
        }
        learn(pid, chosen.map { it.faceId }.filter { it > 0 }, true, batch)
        matchPerson(pid)
    }

    /** "Not him": remembered so similar faces of that other person rank lower. */
    fun reject(pid: Long, item: Item) {
        val batch = db.newBatch("صورة مش إلو")
        db.exec("UPDATE mt SET state=2, batch=? WHERE person_id=? AND media_id=?", batch, pid, item.mediaId)
        if (item.faceId > 0) learn(pid, listOf(item.faceId), false, batch)
        matchPerson(pid)
    }

    /** Removes a photo from the person's folder (the original stays in the gallery). */
    fun removeFromFolder(pid: Long, item: Item) {
        db.q("SELECT out_uri FROM cp WHERE _id=?", item.cpId).use { if (it.moveToFirst()) deleteFile(it.getString(0)) }
        db.exec("DELETE FROM cp WHERE _id=?", item.cpId)
        db.exec("UPDATE mt SET state=3 WHERE person_id=? AND media_id=?", pid, item.mediaId)
    }

    /** New photos found automatically: sure ones go straight to the folder, the rest wait for review. */
    private fun autoFile(newIds: Set<Long>) {
        if (!Prefs.auto(app)) return
        val nm = app.getSystemService(NotificationManager::class.java)
        for (p in db.persons()) {
            if (!p.auto) continue
            val cands = db.candidates(p.id).filter { it.mediaId in newIds && it.score >= p.threshold }
            if (cands.isEmpty()) continue
            val sure = cands.filter { it.score >= p.threshold + AUTO_BONUS }
            if (sure.isNotEmpty()) {
                val batch = db.newBatch("زيادة أوتوماتيك لـ «${p.name}»")
                for (it in sure) {
                    val m = db.media(it.mediaId) ?: continue
                    val out = copyFile(m, p.folder) ?: continue
                    recordCopy(p.id, m, p.folder, out, batch)
                    db.exec("UPDATE mt SET state=1, batch=? WHERE person_id=? AND media_id=?", batch, p.id, m.id)
                }
                learn(p.id, sure.map { it.faceId }, true, batch)
            }
            val review = cands.size - sure.size
            val text = buildString {
                if (sure.isNotEmpty()) append("زدت ${sure.size} لفولدر «${p.name}»")
                if (review > 0) {
                    if (isNotEmpty()) append(" · ")
                    append("$review بدّن مراجعة")
                }
            }
            val pi = PendingIntent.getActivity(
                app, p.id.toInt(),
                Intent(app, MainActivity::class.java).putExtra("person", p.id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = Notification.Builder(app, App.CH_NEWS)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("صور جديدة لـ ${p.name}")
                .setContentText(text)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            try { nm.notify(1000 + p.id.toInt(), n) } catch (_: SecurityException) {}
        }
    }

    // =====================================================================
    // Persons
    // =====================================================================

    fun avatarFile(pid: Long) = File(File(app.filesDir, "avatars").apply { mkdirs() }, "$pid.png")

    fun saveAvatar(pid: Long, bmp: Bitmap) {
        FileOutputStream(avatarFile(pid)).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    fun createPerson(name: String, faces: List<Found>): Long {
        val pid = db.addPerson(name.trim(), uniqueFolder(safeFolder(name), -1), DEFAULT_THRESHOLD)
        for (f in faces) db.addRef(pid, f.emb, true, 0)
        faces.firstOrNull()?.avatar?.let { saveAvatar(pid, it) }
        return pid
    }

    fun addRefs(pid: Long, faces: List<Found>) {
        for (f in faces) db.addRef(pid, f.emb, true, 0)
    }

    private fun uniqueFolder(base: String, exceptPid: Long): String {
        var f = base
        var n = 2
        while (db.long("SELECT count(*) FROM person WHERE folder=? AND _id<>?", f, exceptPid) > 0) f = "$base $n".also { n++ }
        return f
    }

    fun setThreshold(pid: Long, t: Float) = db.exec("UPDATE person SET threshold=? WHERE _id=?", t, pid)

    fun setAuto(pid: Long, on: Boolean) = db.exec("UPDATE person SET auto=? WHERE _id=?", if (on) 1 else 0, pid)

    fun rename(pid: Long, name: String) {
        val folder = uniqueFolder(safeFolder(name), pid)
        db.exec("UPDATE person SET name=?, folder=? WHERE _id=?", name.trim(), folder, pid)
        val uris = ArrayList<String>()
        db.q("SELECT out_uri FROM cp WHERE person_id=?", pid).use { while (it.moveToNext()) uris.add(it.getString(0)) }
        for (u in uris) moveFile(u, folder)
        db.exec("UPDATE cp SET folder=? WHERE person_id=?", folder, pid)
    }

    /** Puts [other] inside [keep]: same person split in two. */
    fun merge(keep: Long, other: Long) {
        val k = db.person(keep) ?: return
        db.exec("UPDATE refs SET person_id=? WHERE person_id=?", keep, other)
        val rows = ArrayList<Triple<Long, Long, String>>()
        db.q("SELECT _id, media_id, out_uri FROM cp WHERE person_id=?", other).use {
            while (it.moveToNext()) rows.add(Triple(it.getLong(0), it.getLong(1), it.getString(2)))
        }
        for ((id, mid, uri) in rows) {
            if (db.long("SELECT count(*) FROM cp WHERE person_id=? AND media_id=?", keep, mid) > 0) {
                deleteFile(uri)
                db.exec("DELETE FROM cp WHERE _id=?", id)
            } else {
                moveFile(uri, k.folder)
                db.exec("UPDATE cp SET person_id=?, folder=? WHERE _id=?", keep, k.folder, id)
            }
        }
        db.exec(
            "INSERT OR IGNORE INTO mt(person_id, media_id, face_id, score, state, batch) " +
                "SELECT ?, media_id, face_id, score, state, batch FROM mt WHERE person_id=? AND state<>0", keep, other
        )
        db.exec("DELETE FROM mt WHERE person_id=?", other)
        db.exec("DELETE FROM person WHERE _id=?", other)
        avatarFile(other).delete()
        matchPerson(keep)
    }

    fun deletePerson(pid: Long, withFiles: Boolean) {
        if (withFiles) {
            db.q("SELECT out_uri FROM cp WHERE person_id=?", pid).use { while (it.moveToNext()) deleteFile(it.getString(0)) }
        }
        db.exec("DELETE FROM cp WHERE person_id=?", pid)
        db.exec("DELETE FROM mt WHERE person_id=?", pid)
        db.exec("DELETE FROM refs WHERE person_id=?", pid)
        db.exec("DELETE FROM person WHERE _id=?", pid)
        avatarFile(pid).delete()
    }

    /** Copies photos where both persons appear into one shared folder. */
    fun copyTogether(a: Person, b: Person, items: List<Item>, progress: (Int, Int) -> Unit): String {
        val folder = safeFolder("${a.name} و ${b.name}")
        val batch = db.newBatch("«$folder»")
        var i = 0
        for (it in items) {
            if (db.long("SELECT count(*) FROM cp WHERE person_id=-1 AND folder=? AND media_id=?", folder, it.mediaId) == 0L) {
                val m = db.media(it.mediaId)
                if (m != null) {
                    val out = copyFile(m, folder)
                    if (out != null) recordCopy(-1, m, folder, out, batch)
                }
            }
            i++
            val n = i
            main.post { progress(n, items.size) }
        }
        return folder
    }

    // =====================================================================
    // Undo
    // =====================================================================

    fun undoLast(): String? {
        val (b, label) = db.lastBatch() ?: return null
        val uris = ArrayList<String>()
        db.q("SELECT out_uri FROM cp WHERE batch=?", b).use { while (it.moveToNext()) uris.add(it.getString(0)) }
        for (u in uris) deleteFile(u)
        val pids = HashSet<Long>()
        db.q("SELECT DISTINCT person_id FROM mt WHERE batch=?", b).use { while (it.moveToNext()) pids.add(it.getLong(0)) }
        db.q("SELECT DISTINCT person_id FROM refs WHERE batch=?", b).use { while (it.moveToNext()) pids.add(it.getLong(0)) }
        db.exec("DELETE FROM cp WHERE batch=?", b)
        db.exec("UPDATE mt SET state=0, batch=0 WHERE batch=?", b)
        db.exec("DELETE FROM refs WHERE batch=?", b)
        db.exec("DELETE FROM batch WHERE _id=?", b)
        for (p in pids) if (p > 0) matchPerson(p)
        return label
    }

    // =====================================================================
    // Sharing
    // =====================================================================

    fun makeZip(name: String, uris: List<String>, progress: (Int, Int) -> Unit): Uri? {
        val cr = app.contentResolver
        val v = ContentValues()
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.zip")
        v.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + ROOT + "/")
        v.put(MediaStore.MediaColumns.IS_PENDING, 1)
        val out = cr.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v) ?: return null
        try {
            cr.openOutputStream(out)!!.use { os ->
                ZipOutputStream(os.buffered()).use { zip ->
                    zip.setLevel(1)
                    val used = HashSet<String>()
                    for ((i, u) in uris.withIndex()) {
                        val uri = Uri.parse(u)
                        var fname = cr.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "file_$i"
                        if (!used.add(fname)) fname = "${i + 1}_$fname".also { used.add(it) }
                        try {
                            cr.openInputStream(uri)?.use { ins ->
                                zip.putNextEntry(ZipEntry(fname))
                                ins.copyTo(zip, 256 * 1024)
                                zip.closeEntry()
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "zip $u", t)
                        }
                        main.post { progress(i + 1, uris.size) }
                    }
                }
            }
            val v2 = ContentValues()
            v2.put(MediaStore.MediaColumns.IS_PENDING, 0)
            cr.update(out, v2, null, null)
            return out
        } catch (t: Throwable) {
            Log.w(TAG, "zip", t)
            try { cr.delete(out, null, null) } catch (_: Throwable) {}
            return null
        }
    }

    /** Forgets everything read from the gallery (people and folders stay). */
    fun resetIndex() {
        db.exec("DELETE FROM face")
        db.exec("UPDATE media SET scanned=0, nfaces=0")
        db.exec("DELETE FROM mt WHERE state=0")
        Prefs.setInitialDone(app, false)
    }
}
