package com.michel.faces

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import java.util.concurrent.Executors

class MainActivity : Activity() {

    companion object {
        private const val REQ_PERM = 1
        private const val REQ_PICK = 2
        private const val BLUR = 60f
    }

    private lateinit var ui: UiKit
    private lateinit var thumbs: ThumbLoader
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val db get() = Engine.db

    private val stack = ArrayList<() -> Unit>()
    private var screen: (() -> Unit)? = null
    private var listener: (() -> Unit)? = null
    private var onHome = false

    // ----- "add person" state -----
    private var addName = ""
    private var addTarget = -1L
    private val addFaces = ArrayList<Engine.Found>()
    private var addBusy = false

    // ----- person screen state -----
    private var pidShown = -1L
    private var tab = 0
    private val unchecked = HashSet<Long>()
    private var hideDup = true
    private var hideBlur = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Engine.init(this)
        ui = UiKit(this)
        thumbs = ThumbLoader(this)
        actionBar?.hide()
        window.statusBarColor = ui.bg
        window.navigationBarColor = ui.bg
        if (!ui.night) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        NewMediaJob.schedule(this)
        go(push = false) { home() }
        if (!hasMedia()) askPerms()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        val pid = i?.getLongExtra("person", -1L) ?: -1L
        if (pid > 0 && db.person(pid) != null) {
            i?.removeExtra("person")
            go { personScreen(pid) }
        }
    }

    override fun onResume() {
        super.onResume()
        if (onHome) screen?.invoke()
    }

    override fun onDestroy() {
        setListener(null)
        super.onDestroy()
    }

    // =====================================================================
    // Navigation
    // =====================================================================

    private fun go(push: Boolean = true, s: () -> Unit) {
        if (push) screen?.let { stack.add(it) }
        screen = s
        setListener(null)
        onHome = false
        s()
    }

    private fun back() {
        if (stack.isEmpty()) {
            finish()
            return
        }
        val s = stack.removeAt(stack.size - 1)
        screen = s
        setListener(null)
        onHome = false
        s()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = back()

    private fun setListener(l: (() -> Unit)?) {
        listener?.let { Engine.removeListener(it) }
        listener = l
        l?.let { Engine.addListener(it) }
    }

    private fun page(scroll: Boolean = true, build: (LinearLayout) -> Unit): LinearLayout {
        val root = ui.vbox()
        root.setBackgroundColor(ui.bg)
        root.setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(16))
        build(root)
        if (scroll) {
            val sv = ScrollView(this)
            sv.setBackgroundColor(ui.bg)
            sv.isFillViewport = true
            sv.addView(root)
            setContentView(sv)
        } else {
            setContentView(root)
        }
        return root
    }

    private fun topBar(root: LinearLayout, title: String) {
        val row = ui.hbox()
        val backBtn = ui.text("→", 24f, ui.fg, true)
        backBtn.setPadding(0, 0, ui.dp(14), ui.dp(4))
        backBtn.setOnClickListener { back() }
        row.add(backBtn, w = ViewGroup.LayoutParams.WRAP_CONTENT)
        row.add(ui.text(title, 22f, ui.fg, true), w = 0, weight = 1f)
        root.add(row)
    }

    private fun dialog() = AlertDialog.Builder(this)

    // =====================================================================
    // Permissions
    // =====================================================================

    private fun hasMedia(): Boolean {
        val p = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
        else Manifest.permission.READ_EXTERNAL_STORAGE
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    }

    private fun askPerms() {
        val p = if (Build.VERSION.SDK_INT >= 33) arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.POST_NOTIFICATIONS
        ) else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        requestPermissions(p, REQ_PERM)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERM) {
            if (hasMedia() && !Prefs.initialDone(this) && !ScanService.started && Engine.modelError() == null) {
                ScanService.start(this)
            }
            screen?.invoke()
        }
    }

    private fun openAppSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    // =====================================================================
    // Home
    // =====================================================================

    private fun home() {
        page { root ->
            onHome = true
            root.add(ui.text("وجوه", 32f, ui.fg, true))
            root.add(ui.text("كل شخص بفولدرو · كل شي بيضلّ عَ تلفونك", 14f, ui.sub), top = 2)

            if (!hasMedia()) {
                val c = ui.card()
                c.add(ui.text("حتى فتّش بالصور، لازم تسمحلي شوف الصور والفيديوهات. اختار «اسمح بالكل».", 15f))
                c.add(ui.button("اسمح بالصور") { askPerms() }, top = 10)
                c.add(ui.button("افتح إعدادات التطبيق", 1) { openAppSettings() }, top = 8)
                root.add(c, top = 16)
            }

            Engine.modelError()?.let {
                val c = ui.card()
                c.background = ui.round(ui.dangerSoft, 18)
                c.add(ui.text("⚠️ في مشكلة بموديل الوجوه:\n$it", 14f, ui.danger))
                root.add(c, top = 16)
            }

            // ----- gallery status -----
            val status = ui.card()
            status.add(ui.text("الغاليري", 13f, ui.sub, true))
            val st = ui.text("", 16f)
            status.add(st, top = 4)
            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
            status.add(bar, top = 8)
            val btn = ui.button("") {}
            status.add(btn, top = 10)
            root.add(status, top = 16)

            fun upd() {
                val (scanned, all) = db.counts()
                if (Engine.running || ScanService.started) {
                    val t = Engine.total
                    st.text = Engine.phase.ifEmpty { "عم فتّش…" } + if (t > 0) "\n${Engine.done} من $t" else ""
                    bar.visibility = View.VISIBLE
                    bar.isIndeterminate = t == 0L
                    bar.max = t.toInt().coerceAtLeast(1)
                    bar.progress = Engine.done.toInt()
                    btn.text = "⏸ وقّف الفحص"
                    btn.setOnClickListener { ScanService.stop(this) }
                } else {
                    bar.visibility = View.GONE
                    st.text = when {
                        all == 0L -> "لسّا ما فحصنا الغاليري."
                        scanned < all -> "مفحوص $scanned من $all\nبيكمّل من وين ما وقف."
                        else -> "مفحوص كل الغاليري ($all) ✓\nالصور الجديدة بتنفحص لحالها."
                    }
                    btn.text = when {
                        all == 0L -> "🔍 افحص الغاليري"
                        scanned < all -> "▶️ كمّل الفحص"
                        else -> "🔄 فتّش عالجديد"
                    }
                    btn.setOnClickListener {
                        if (!hasMedia()) askPerms()
                        else if (Engine.modelError() != null) ui.toast("موديل الوجوه مش شغّال")
                        else {
                            ScanService.start(this)
                            main.postDelayed({ upd() }, 400)
                        }
                    }
                }
            }
            upd()

            // ----- persons -----
            root.add(ui.text("الأشخاص", 19f, ui.fg, true), top = 22)
            val box = ui.vbox()
            root.add(box)
            fun fill() {
                box.removeAllViews()
                val ps = db.persons()
                if (ps.isEmpty()) {
                    box.add(ui.text("لسّا ما زدت حدا. اكبس «زيد شخص» واختار صورة إلو.", 14f, ui.sub), top = 6)
                }
                for (p in ps) box.add(personRow(p), top = 8)
            }
            fill()

            var last = 0L
            setListener {
                upd()
                val now = System.currentTimeMillis()
                if (!Engine.running || now - last > 3000) {
                    last = now
                    fill()
                }
            }

            root.add(ui.button("➕ زيد شخص") { startAdd(-1) }, top = 16)
            if (db.persons().size >= 2) {
                root.add(ui.button("👥 فلان وفلان سوا", 1) { go { togetherScreen() } }, top = 8)
            }
            root.add(ui.button("⚙️ الإعدادات", 1) { go { settingsScreen() } }, top = 8)
            db.lastBatch()?.let { (_, label) ->
                root.add(ui.button("↩️ تراجع عن: $label", 1) { confirmUndo(label) }, top = 8)
            }
            root.add(ui.text("🔒 التطبيق ما عندو إذن إنترنت: صورك ما بتطلع من التلفون.", 12f, ui.sub), top = 20)
        }
    }

    private fun personRow(p: Person): View {
        val row = ui.hbox()
        row.background = ui.round(ui.card, 16)
        row.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
        row.add(ui.avatar(p.id, p.name, 52), w = ui.dp(52), h = ui.dp(52))
        val col = ui.vbox()
        col.setPadding(ui.dp(12), 0, ui.dp(8), 0)
        col.add(ui.text(p.name, 17f, ui.fg, true))
        val n = db.folderCount(p.id)
        val pend = db.pendingCount(p)
        val info = "📁 $n بالفولدر" + if (pend > 0) " · 🆕 $pend للمراجعة" else ""
        col.add(ui.text(info, 13f, if (pend > 0) ui.accent else ui.sub), top = 2)
        row.add(col, w = 0, weight = 1f)
        row.add(ui.text("‹", 24f, ui.sub), w = ViewGroup.LayoutParams.WRAP_CONTENT)
        row.setOnClickListener { go { personScreen(p.id) } }
        return row
    }

    private fun confirmUndo(label: String) {
        dialog()
            .setTitle("تراجع؟")
            .setMessage("بتراجع عن «$label».\nالنسخ اللي انعملت بهالعملية بتنمحى من الفولدر، والصور الأصلية بتضلّ مكانها.")
            .setPositiveButton("تراجع") { _, _ ->
                Engine.user {
                    val l = Engine.undoLast()
                    main.post {
                        ui.toast(if (l != null) "✓ تراجعت عن: $l" else "ما في شي تتراجع عنو")
                        screen?.invoke()
                    }
                }
            }
            .setNegativeButton("لا", null)
            .show()
    }

    // =====================================================================
    // Add person / add reference photos
    // =====================================================================

    private fun startAdd(target: Long) {
        addName = ""
        addTarget = target
        addFaces.clear()
        addBusy = false
        go { addScreen() }
    }

    private fun addScreen() {
        page { root ->
            val target = if (addTarget > 0) db.person(addTarget) else null
            topBar(root, if (target != null) "صور مرجع لـ ${target.name}" else "شخص جديد")

            if (target == null) {
                val et = EditText(this)
                et.hint = "الاسم (مثلاً: بيي)"
                et.setText(addName)
                et.textSize = 17f
                et.setSingleLine()
                et.setTextColor(ui.fg)
                et.setHintTextColor(ui.sub)
                et.background = ui.round(ui.card, 14, 1, ui.line)
                et.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
                et.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        addName = s?.toString() ?: ""
                    }
                })
                root.add(et, top = 14)
            }

            root.add(
                ui.text(
                    "اختار من ١ لـ ٥ صور واضحة للشخص. كل ما كانوا من زوايا وأعمار مختلفة، كل ما طلع أدقّ.",
                    14f, ui.sub
                ), top = 12
            )

            if (addFaces.isNotEmpty()) {
                val hs = HorizontalScrollView(this)
                val row = ui.hbox()
                for (f in addFaces.toList()) {
                    val iv = ImageView(this)
                    iv.setImageBitmap(f.avatar)
                    iv.scaleType = ImageView.ScaleType.CENTER_CROP
                    iv.outlineProvider = ovalOutline()
                    iv.clipToOutline = true
                    iv.setOnClickListener {
                        dialog().setMessage("بتشيل هالصورة؟")
                            .setPositiveButton("شيل") { _, _ -> addFaces.remove(f); screen?.invoke() }
                            .setNegativeButton("لا", null).show()
                    }
                    val lp = LinearLayout.LayoutParams(ui.dp(76), ui.dp(76))
                    lp.marginEnd = ui.dp(8)
                    row.addView(iv, lp)
                }
                hs.addView(row)
                root.add(hs, top = 14)
                root.add(ui.text("${addFaces.size} وجّ مختار · كبسة عالوجّ لتشيلو", 13f, ui.sub), top = 6)
            }

            if (addBusy) root.add(ui.text("⏳ عم دوّر عالوجوه…", 15f, ui.accent, true), top = 12)

            root.add(ui.button("📷 اختار صور", 1) { pick() }, top = 16)
            root.add(ui.button(if (target != null) "💾 زيد وفتّش من جديد" else "💾 حفظ وفتّش") { saveAdd() }, top = 8)
        }
    }

    private fun ovalOutline() = object : android.view.ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) {
            outline.setOval(0, 0, view.width, view.height)
        }
    }

    private fun pick() {
        if (addBusy) return
        val left = 5 - addFaces.size
        if (left <= 0) {
            ui.toast("خلص، ٥ صور بيكفّوا")
            return
        }
        val i = if (Build.VERSION.SDK_INT >= 33) {
            Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*").apply {
                if (left > 1) putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, left)
            }
        } else {
            Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            startActivityForResult(i, REQ_PICK)
        } catch (t: Throwable) {
            ui.toast("ما قدرت افتح الصور")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) for (k in 0 until clip.itemCount) uris.add(clip.getItemAt(k).uri)
        else data.data?.let { uris.add(it) }
        if (uris.isEmpty()) return
        addBusy = true
        screen?.invoke()
        io.execute {
            val results = uris.take(5 - addFaces.size).map { u ->
                val bmp = FaceEngine.decode(contentResolver, u, 1600)
                val f = if (bmp != null) {
                    try { Engine.facesIn(bmp, true) } catch (t: Throwable) { emptyList() }
                } else emptyList()
                bmp?.recycle()
                f.sortedByDescending { it.px }
            }
            main.post {
                addBusy = false
                choose(results, 0)
            }
        }
    }

    private fun choose(results: List<List<Engine.Found>>, idx: Int) {
        if (idx >= results.size) {
            screen?.invoke()
            return
        }
        val r = results[idx]
        when {
            r.isEmpty() -> {
                ui.toast(if (Engine.modelError() != null) "موديل الوجوه مش شغّال" else "ما لقيت وجّ واضح بصورة منّن")
                choose(results, idx + 1)
            }
            r.size == 1 -> {
                addFaces.add(r[0])
                choose(results, idx + 1)
            }
            else -> {
                val hs = HorizontalScrollView(this)
                val row = ui.hbox()
                row.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(4))
                hs.addView(row)
                var dlg: AlertDialog? = null
                for (f in r.take(12)) {
                    val iv = ImageView(this)
                    iv.setImageBitmap(f.avatar)
                    iv.scaleType = ImageView.ScaleType.CENTER_CROP
                    iv.outlineProvider = ovalOutline()
                    iv.clipToOutline = true
                    iv.setOnClickListener {
                        addFaces.add(f)
                        dlg?.dismiss()
                    }
                    val lp = LinearLayout.LayoutParams(ui.dp(84), ui.dp(84))
                    lp.marginEnd = ui.dp(10)
                    row.addView(iv, lp)
                }
                dlg = dialog()
                    .setTitle("بهالصورة في أكتر من وجّ. مين هو؟")
                    .setView(hs)
                    .setNegativeButton("ولا واحد", null)
                    .setOnDismissListener { choose(results, idx + 1) }
                    .show()
            }
        }
    }

    private fun saveAdd() {
        if (addBusy) return
        val target = addTarget
        if (target <= 0 && addName.isBlank()) {
            ui.toast("اكتب الاسم")
            return
        }
        if (addFaces.isEmpty()) {
            ui.toast("اختار صورة فيها وجّ الشخص")
            return
        }
        val faces = ArrayList(addFaces)
        val name = addName.trim()
        addBusy = true
        screen?.invoke()
        Engine.user {
            val pid = if (target > 0) {
                Engine.addRefs(target, faces)
                target
            } else Engine.createPerson(name, faces)
            Engine.matchPerson(pid)
            main.post {
                addBusy = false
                addFaces.clear()
                if (target > 0) {
                    back()
                } else {
                    go(push = false) { personScreen(pid) }
                }
                if (hasMedia() && !Prefs.initialDone(this) && !ScanService.started) {
                    ScanService.start(this)
                    ui.toast("بلّشت فتّش الغاليري، النتايج بتزيد شوي شوي")
                }
            }
        }
    }

    // =====================================================================
    // Person
    // =====================================================================

    private inner class Cell : Square(this@MainActivity) {
        val iv = ImageView(context)
        val check = TextView(context)
        val badge = TextView(context)
        val corner = TextView(context)

        init {
            iv.scaleType = ImageView.ScaleType.CENTER_CROP
            iv.setBackgroundColor(ui.line)
            addView(iv, FrameLayout.LayoutParams(-1, -1))

            check.gravity = Gravity.CENTER
            check.textSize = 14f
            check.typeface = Typeface.DEFAULT_BOLD
            check.setTextColor(0xFFFFFFFF.toInt())
            val cl = FrameLayout.LayoutParams(ui.dp(26), ui.dp(26), Gravity.TOP or Gravity.START)
            cl.setMargins(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6))
            addView(check, cl)

            badge.textSize = 11f
            badge.setTextColor(0xFFFFFFFF.toInt())
            badge.setPadding(ui.dp(6), ui.dp(2), ui.dp(6), ui.dp(2))
            badge.background = ui.round(0x99000000.toInt(), 8)
            val bl = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END)
            bl.setMargins(ui.dp(5), ui.dp(5), ui.dp(5), ui.dp(5))
            addView(badge, bl)

            corner.textSize = 14f
            val kl = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END)
            kl.setMargins(ui.dp(6), ui.dp(4), ui.dp(6), ui.dp(4))
            addView(corner, kl)
        }

        fun bind(it: Item, review: Boolean) {
            thumbs.load(it.uri, iv)
            if (review) {
                val on = it.mediaId !in unchecked
                check.visibility = View.VISIBLE
                check.text = if (on) "✓" else ""
                check.background = if (on) ui.oval(ui.accent) else ui.oval(0x66000000).also {
                    it.setStroke(ui.dp(2), 0xFFFFFFFF.toInt())
                }
                iv.alpha = if (on) 1f else 0.45f
                badge.visibility = View.VISIBLE
                badge.text = "${(it.score * 100).toInt()}%"
            } else {
                check.visibility = View.GONE
                badge.visibility = View.GONE
                iv.alpha = 1f
            }
            corner.text = buildString {
                if (it.kind == 1) append("🎬")
                if (review && it.sharp < BLUR) append("⚠️")
            }
        }
    }

    private inner class GridAdapter : BaseAdapter() {
        var items: List<Item> = emptyList()
        var review = true
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = items[position].mediaId
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val c = (convertView as? Cell) ?: Cell()
            c.bind(items[position], review)
            return c
        }
    }

    private fun grid(adapter: GridAdapter): GridView {
        val g = GridView(this)
        g.numColumns = 3
        g.horizontalSpacing = ui.dp(3)
        g.verticalSpacing = ui.dp(3)
        g.stretchMode = GridView.STRETCH_COLUMN_WIDTH
        g.adapter = adapter
        g.clipToPadding = false
        return g
    }

    private fun openMedia(uri: String, kind: Int) {
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(Uri.parse(uri), if (kind == 1) "video/*" else "image/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (t: Throwable) {
            ui.toast("ما في تطبيق يفتحها")
        }
    }

    private fun personScreen(pid: Long) {
        if (pid != pidShown) {
            pidShown = pid
            tab = 0
            unchecked.clear()
        }
        val p = db.person(pid) ?: run { back(); return }
        var threshold = p.threshold

        val root = page(scroll = false) { root ->
            topBar(root, "")
            // header
            val head = ui.hbox()
            head.add(ui.avatar(p.id, p.name, 60), w = ui.dp(60), h = ui.dp(60))
            val col = ui.vbox()
            col.setPadding(ui.dp(12), 0, 0, 0)
            col.add(ui.text(p.name, 22f, ui.fg, true))
            col.add(ui.text("📁 Pictures/وجوه/${p.folder}", 12f, ui.sub), top = 2)
            head.add(col, w = 0, weight = 1f)
            root.add(head, top = 4)
        }

        // actions
        val acts = ui.hbox()
        fun actChip(label: String, f: () -> Unit) {
            val c = ui.chip(label, false, f)
            val lp = LinearLayout.LayoutParams(-2, -2)
            lp.marginEnd = ui.dp(6)
            acts.addView(c, lp)
        }
        actChip("📷 صور مرجع") { startAdd(pid) }
        actChip(if (p.auto) "🔄 أوتوماتيك: شغّال" else "🔄 أوتوماتيك: مطفى") {
            Engine.user { Engine.setAuto(pid, !p.auto) }
            main.postDelayed({ screen?.invoke() }, 150)
        }
        actChip("✏️ الاسم") { renameDialog(p) }
        actChip("🔗 دمج") { mergeDialog(p) }
        actChip("🗑 امحي") { deleteDialog(p) }
        val hs = HorizontalScrollView(this)
        hs.isHorizontalScrollBarEnabled = false
        hs.addView(acts)
        root.add(hs, top = 12)

        // tabs
        val tabs = ui.hbox()
        val pending = db.pendingCount(p)
        val inFolder = db.folderCount(pid)
        val t0 = ui.chip("🆕 للمراجعة ($pending)", tab == 0) { tab = 0; screen?.invoke() }
        val t1 = ui.chip("📁 بالفولدر ($inFolder)", tab == 1) { tab = 1; screen?.invoke() }
        tabs.add(t0, w = 0, weight = 1f)
        val gap = View(this)
        tabs.add(gap, w = ui.dp(8), h = 1)
        tabs.add(t1, w = 0, weight = 1f)
        root.add(tabs, top = 10)

        val adapter = GridAdapter()
        adapter.review = tab == 0
        var visible: List<Item> = emptyList()
        var hiddenDups: List<Item> = emptyList()
        var cands: List<Item> = emptyList()
        var folder: List<Item> = emptyList()
        val empty = ui.text("", 15f, ui.sub)
        empty.gravity = Gravity.CENTER
        empty.setPadding(ui.dp(20), ui.dp(30), ui.dp(20), 0)
        lateinit var mainBtn: Button

        fun computeVisible() {
            if (tab == 1) {
                visible = folder
                hiddenDups = emptyList()
            } else {
                val folderHashes = folder.filter { it.dhash != 0L }
                val out = ArrayList<Item>()
                val dups = ArrayList<Item>()
                for (it in cands) {
                    if (it.score < threshold) continue
                    if (hideBlur && it.sharp < BLUR) continue
                    if (hideDup && it.dhash != 0L && (
                            out.any { o -> o.kind == it.kind && FaceEngine.hamming(o.dhash, it.dhash) <= 4 } ||
                                folderHashes.any { o -> o.kind == it.kind && FaceEngine.hamming(o.dhash, it.dhash) <= 4 })
                    ) {
                        dups.add(it)
                        continue
                    }
                    out.add(it)
                }
                visible = out
                hiddenDups = dups
            }
            adapter.items = visible
            adapter.notifyDataSetChanged()
            empty.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
            empty.text = when {
                tab == 1 -> "الفولدر لسّا فاضي. راجع الصور ونسخها من «للمراجعة»."
                Engine.running || ScanService.started -> "⏳ الفحص لسّا شغّال، الصور عم تزيد…"
                cands.isEmpty() -> "ما لقيت صور جديدة إلو. إذا لسّا ما فحصت الغاليري، افحصو من الصفحة الرئيسية."
                else -> "ما في صور فوق هالنسبة. نزّل نسبة الشبه شوي."
            }
            if (tab == 0) {
                val k = visible.count { it.mediaId !in unchecked }
                mainBtn.text = "✅ انسخ ($k) عالفولدر"
            }
        }

        if (tab == 0) {
            val lbl = ui.text("", 14f, ui.fg, true)
            fun lblText() {
                lbl.text = "قدّيش لازم يشبهو: ${(threshold * 100).toInt()}%  (أكتر = أدقّ، بس صور أقلّ)"
            }
            lblText()
            root.add(lbl, top = 12)
            val sb = SeekBar(this)
            sb.max = 60
            sb.progress = ((threshold * 100).toInt() - 30).coerceIn(0, 60)
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    threshold = (30 + progress) / 100f
                    lblText()
                    computeVisible()
                }

                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {
                    val t = threshold
                    Engine.user { Engine.setThreshold(pid, t) }
                }
            })
            root.add(sb, top = 2)

            val opts = ui.hbox()
            val cbDup = CheckBox(this)
            cbDup.text = "خبّي المكرّر"
            cbDup.setTextColor(ui.fg)
            cbDup.isChecked = hideDup
            cbDup.setOnCheckedChangeListener { _, v -> hideDup = v; computeVisible() }
            val cbBlur = CheckBox(this)
            cbBlur.text = "خبّي الماصحين ⚠️"
            cbBlur.setTextColor(ui.fg)
            cbBlur.isChecked = hideBlur
            cbBlur.setOnCheckedChangeListener { _, v -> hideBlur = v; computeVisible() }
            opts.add(cbDup, w = 0, weight = 1f)
            opts.add(cbBlur, w = 0, weight = 1f)
            root.add(opts, top = 2)
            root.add(ui.text("كبسة = علّم أو شيل · كبسة طويلة = «مش هو» أو فتح", 12f, ui.sub))
        }

        // grid + empty text
        val frame = FrameLayout(this)
        val g = grid(adapter)
        frame.addView(g, FrameLayout.LayoutParams(-1, -1))
        frame.addView(empty, FrameLayout.LayoutParams(-1, -2))
        root.add(frame, top = 8, h = 0, weight = 1f)

        g.onItemClickListener = AdapterView.OnItemClickListener { _, _, pos, _ ->
            val it = visible[pos]
            if (tab == 0) {
                if (!unchecked.remove(it.mediaId)) unchecked.add(it.mediaId)
                computeVisible()
            } else openMedia(it.uri, it.kind)
        }
        g.onItemLongClickListener = AdapterView.OnItemLongClickListener { _, _, pos, _ ->
            val it = visible[pos]
            if (tab == 0) {
                dialog().setItems(arrayOf("❌ مش هو (علّمها غلط)", "👁 افتح")) { _, w ->
                    if (w == 0) {
                        Engine.user { Engine.reject(pid, it) }
                        cands = cands.filter { c -> c.mediaId != it.mediaId }
                        computeVisible()
                    } else openMedia(it.uri, it.kind)
                }.show()
            } else {
                dialog().setItems(arrayOf("🗑 شيلها من الفولدر", "👁 افتح")) { _, w ->
                    if (w == 0) {
                        Engine.user { Engine.removeFromFolder(pid, it) }
                        folder = folder.filter { c -> c.cpId != it.cpId }
                        computeVisible()
                    } else openMedia(it.uri, it.kind)
                }.show()
            }
            true
        }

        // bottom bar
        val bottom = ui.hbox()
        if (tab == 0) {
            mainBtn = ui.button("✅ انسخ عالفولدر") {}
            mainBtn.setOnClickListener {
                val chosen = visible.filter { it.mediaId !in unchecked }
                val skipped = visible.filter { it.mediaId in unchecked } + hiddenDups
                if (chosen.isEmpty() && skipped.isEmpty()) return@setOnClickListener
                mainBtn.isEnabled = false
                mainBtn.text = "⏳ عم ينسخ…"
                val b = mainBtn
                Engine.user {
                    Engine.accept(pid, chosen, skipped) { d, t -> b.text = "⏳ عم ينسخ $d من $t…" }
                    main.post {
                        unchecked.clear()
                        ui.toast("✓ ${chosen.size} صارو بفولدر ${p.folder}")
                        if (pidShown == pid) screen?.invoke()
                    }
                }
            }
            val all = ui.button("☑️ الكل", 1) {
                if (visible.any { it.mediaId in unchecked }) unchecked.removeAll(visible.map { it.mediaId }.toSet())
                else unchecked.addAll(visible.map { it.mediaId })
                computeVisible()
            }
            bottom.add(mainBtn, w = 0, weight = 1f)
            bottom.add(View(this), w = ui.dp(8), h = 1)
            bottom.add(all, w = ViewGroup.LayoutParams.WRAP_CONTENT)
        } else {
            mainBtn = ui.button("📤 ابعت الكل") { shareMany(folder.map { it.uri }, folder.all { it.kind == 0 }) }
            val zip = ui.button("🗜 ZIP", 1) {}
            zip.setOnClickListener {
                if (folder.isEmpty()) return@setOnClickListener
                zip.isEnabled = false
                val uris = folder.map { it.uri }
                Engine.user {
                    val out = Engine.makeZip(p.folder, uris) { d, t -> zip.text = "🗜 $d/$t" }
                    main.post {
                        zip.isEnabled = true
                        zip.text = "🗜 ZIP"
                        if (out == null) ui.toast("ما زبط الـZIP")
                        else {
                            ui.toast("انحفظ بـ Download/وجوه")
                            shareOne(out, "application/zip")
                        }
                    }
                }
            }
            bottom.add(mainBtn, w = 0, weight = 1f)
            bottom.add(View(this), w = ui.dp(8), h = 1)
            bottom.add(zip, w = ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        root.add(bottom, top = 10)

        fun load() {
            io.execute {
                val c = db.candidates(pid)
                val f = db.folderItems(pid)
                main.post {
                    if (pidShown != pid) return@post
                    cands = c
                    folder = f
                    computeVisible()
                }
            }
        }
        load()

        var last = System.currentTimeMillis()
        setListener {
            val now = System.currentTimeMillis()
            if (mainBtn.isEnabled && (!Engine.running || now - last > 6000)) {
                last = now
                load()
            }
        }
    }

    private fun shareMany(uris: List<String>, imagesOnly: Boolean) {
        if (uris.isEmpty()) {
            ui.toast("ما في صور")
            return
        }
        val i = Intent(Intent.ACTION_SEND_MULTIPLE)
            .setType(if (imagesOnly) "image/*" else "*/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.map { Uri.parse(it) }))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(i, "ابعت لـ…"))
    }

    private fun shareOne(uri: Uri, type: String) {
        val i = Intent(Intent.ACTION_SEND)
            .setType(type)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(i, "ابعت لـ…"))
    }

    private fun renameDialog(p: Person) {
        val et = EditText(this)
        et.setText(p.name)
        et.setSingleLine()
        val box = FrameLayout(this)
        box.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0)
        box.addView(et)
        dialog().setTitle("الاسم الجديد")
            .setView(box)
            .setPositiveButton("حفظ") { _, _ ->
                val n = et.text.toString().trim()
                if (n.isNotEmpty()) Engine.user {
                    Engine.rename(p.id, n)
                    main.post { screen?.invoke() }
                }
            }
            .setNegativeButton("لا", null)
            .show()
    }

    private fun mergeDialog(p: Person) {
        val others = db.persons().filter { it.id != p.id }
        if (others.isEmpty()) {
            ui.toast("ما في حدا تاني تدمجو معو")
            return
        }
        dialog().setTitle("مين نفس الشخص متل ${p.name}؟")
            .setItems(others.map { it.name }.toTypedArray()) { _, w ->
                val o = others[w]
                dialog().setMessage("«${o.name}» و«${p.name}» نفس الشخص؟\nرح يصيروا واحد باسم «${p.name}»، وصور «${o.name}» بتنتقل لفولدرو.")
                    .setPositiveButton("ادمج") { _, _ ->
                        Engine.user {
                            Engine.merge(p.id, o.id)
                            main.post {
                                ui.toast("✓ اندمجوا")
                                screen?.invoke()
                            }
                        }
                    }
                    .setNegativeButton("لا", null)
                    .show()
            }
            .show()
    }

    private fun deleteDialog(p: Person) {
        dialog().setTitle("تمحي «${p.name}»؟")
            .setMessage("الصور الأصلية بالغاليري ما بتنمسّ.")
            .setPositiveButton("امحي مع الفولدر") { _, _ -> doDelete(p, true) }
            .setNeutralButton("بس من التطبيق") { _, _ -> doDelete(p, false) }
            .setNegativeButton("لا", null)
            .show()
    }

    private fun doDelete(p: Person, files: Boolean) {
        Engine.user {
            Engine.deletePerson(p.id, files)
            main.post {
                pidShown = -1
                back()
            }
        }
    }

    // =====================================================================
    // Two persons together
    // =====================================================================

    private fun togetherScreen() {
        val ps = db.persons()
        if (ps.size < 2) {
            back()
            return
        }
        val root = page(scroll = false) { root ->
            topBar(root, "فلان وفلان سوا")
            root.add(
                ui.text("اختار شخصين، وبجبلك الصور اللي هنّي الاتنين فيها (من الصور اللي صارت بفولدراتن).", 14f, ui.sub),
                top = 8
            )
        }
        val names = ps.map { it.name }
        fun spinner(sel: Int): Spinner {
            val s = Spinner(this)
            s.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
            s.setSelection(sel)
            s.background = ui.round(ui.card, 14, 1, ui.line)
            return s
        }
        val sa = spinner(0)
        val sb = spinner(1)
        val row = ui.hbox()
        row.add(sa, w = 0, weight = 1f)
        row.add(ui.text("  و  ", 16f, ui.fg, true), w = ViewGroup.LayoutParams.WRAP_CONTENT)
        row.add(sb, w = 0, weight = 1f)
        root.add(row, top = 12)

        val info = ui.text("", 15f, ui.fg, true)
        root.add(info, top = 10)
        val adapter = GridAdapter()
        adapter.review = false
        val g = grid(adapter)
        root.add(g, top = 8, h = 0, weight = 1f)
        g.onItemClickListener = AdapterView.OnItemClickListener { _, _, pos, _ ->
            val it = adapter.items[pos]
            openMedia(it.uri, it.kind)
        }

        val bottom = ui.hbox()
        val copyBtn = ui.button("📁 انسخ لفولدر مشترك") {}
        val shareBtn = ui.button("📤 ابعت", 1) {
            shareMany(adapter.items.map { it.uri }, adapter.items.all { it.kind == 0 })
        }
        bottom.add(copyBtn, w = 0, weight = 1f)
        bottom.add(View(this), w = ui.dp(8), h = 1)
        bottom.add(shareBtn, w = ViewGroup.LayoutParams.WRAP_CONTENT)
        root.add(bottom, top = 10)

        fun refresh() {
            val a = ps[sa.selectedItemPosition]
            val b = ps[sb.selectedItemPosition]
            if (a.id == b.id) {
                info.text = "اختار شخصين مختلفين"
                adapter.items = emptyList()
                adapter.notifyDataSetChanged()
                return
            }
            io.execute {
                val items = db.together(a.id, b.id)
                main.post {
                    adapter.items = items
                    adapter.notifyDataSetChanged()
                    info.text = "${items.size} صورة فيها ${a.name} و ${b.name}"
                }
            }
        }
        val sel = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = refresh()
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        sa.onItemSelectedListener = sel
        sb.onItemSelectedListener = sel

        copyBtn.setOnClickListener {
            val a = ps[sa.selectedItemPosition]
            val b = ps[sb.selectedItemPosition]
            val items = adapter.items
            if (a.id == b.id || items.isEmpty()) return@setOnClickListener
            copyBtn.isEnabled = false
            Engine.user {
                val folder = Engine.copyTogether(a, b, items) { d, t -> copyBtn.text = "⏳ $d من $t" }
                main.post {
                    copyBtn.isEnabled = true
                    copyBtn.text = "📁 انسخ لفولدر مشترك"
                    ui.toast("✓ بفولدر Pictures/وجوه/$folder")
                }
            }
        }
        refresh()
    }

    // =====================================================================
    // Settings
    // =====================================================================

    private fun settingsScreen() {
        page { root ->
            topBar(root, "الإعدادات")

            fun sw(label: String, on: Boolean, f: (Boolean) -> Unit) {
                val s = Switch(this)
                s.text = label
                s.textSize = 16f
                s.setTextColor(ui.fg)
                s.isChecked = on
                s.setPadding(0, ui.dp(10), 0, ui.dp(10))
                s.setOnCheckedChangeListener { _, v -> f(v) }
                root.add(s, top = 6)
            }
            sw("🎬 فتّش بالفيديوهات كمان", Prefs.videos(this)) { Prefs.setVideos(this, it) }
            sw("🔄 زيد الصور الجديدة لحالها", Prefs.auto(this)) { Prefs.setAuto(this, it) }
            root.add(
                ui.text("الصور الجديدة اللي أكيد إنها للشخص بتنحطّ بفولدرو لحالها، والباقي بيوصلك إشعار لتراجعو.", 13f, ui.sub)
            )

            root.add(ui.text("الفولدرات اللي بفتّش فيها", 18f, ui.fg, true), top = 22)
            root.add(
                ui.text("شيل العلامة عن أي فولدر ما بدّك ياه (متل ستيكرز الواتساب). بيتطبّق بالفحص الجاي.", 13f, ui.sub),
                top = 2
            )
            val box = ui.vbox()
            box.add(ui.text("⏳ …", 14f, ui.sub), top = 6)
            root.add(box, top = 4)
            io.execute {
                val list = Engine.buckets()
                main.post {
                    box.removeAllViews()
                    val excl = HashSet(
                        if (Prefs.excludedInit(this)) Prefs.excluded(this)
                        else list.map { it.name }.filter { Prefs.isJunkBucket(it) }.toSet()
                    )
                    for (b in list) {
                        val cb = CheckBox(this)
                        cb.text = "${b.name}  (${b.count})"
                        cb.setTextColor(ui.fg)
                        cb.isChecked = b.name !in excl
                        cb.setOnCheckedChangeListener { _, v ->
                            if (v) excl.remove(b.name) else excl.add(b.name)
                            Prefs.setExcluded(this, excl)
                        }
                        box.add(cb)
                    }
                    if (list.isEmpty()) box.add(ui.text("ما لقيت صور. اسمح للتطبيق يشوف الصور.", 14f, ui.sub))
                }
            }

            root.add(ui.button("🔄 فحص كل الصور من الأوّل", 1) {
                dialog().setMessage("بعيد يفحص كل الغاليري من الأوّل. الأشخاص والفولدرات بيضلّوا متل ما هنّي.")
                    .setPositiveButton("فحص") { _, _ ->
                        Engine.user {
                            Engine.resetIndex()
                            main.post { ScanService.start(this) ; back() }
                        }
                    }
                    .setNegativeButton("لا", null)
                    .show()
            }, top = 22)

            root.add(
                ui.text(
                    "🔒 التطبيق ما عندو إذن إنترنت أبداً. الفحص والوجوه والفولدرات كلّها بتصير عَ تلفونك.\n" +
                        "📁 الفولدرات بتلاقيها بالغاليري تحت Pictures/وجوه.",
                    13f, ui.sub
                ), top = 20
            )
        }
    }
}
