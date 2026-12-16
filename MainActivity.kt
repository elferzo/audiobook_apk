package com.kvu.offline

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections

/** Один найденный на странице аудиофайл. group — номер «набора» (нарезки), size — размер в байтах или -1. */
class Found(val url: String, val title: String, val group: Int) {
    var size: Long = -1
    var checked: Boolean = true
    var num: Int = 0
}

class MainActivity : Activity() {

    companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }

    private val h = Handler(Looper.getMainLooper())
    private val captured: MutableList<String> = Collections.synchronizedList(ArrayList<String>())

    private lateinit var tabShelf: Button
    private lateinit var tabAdd: Button
    private lateinit var tabSettings: Button
    private lateinit var tabStrategy: Button
    private lateinit var strategy: StrategyTab
    private lateinit var settingsScroll: ScrollView
    private lateinit var calStatus: TextView
    private lateinit var goalStatus: TextView
    private lateinit var calError: TextView
    private lateinit var tasksStatus: TextView
    private lateinit var libStatus: TextView
    private lateinit var btnTime: Button
    private var pendingAfterPerm: (() -> Unit)? = null
    private lateinit var shelfScroll: ScrollView
    private lateinit var shelfList: LinearLayout

    // экран «Добавить книгу»
    private lateinit var addBox: LinearLayout
    private lateinit var urlInput: EditText
    private lateinit var addStatus: TextView
    private lateinit var resultBox: LinearLayout
    private lateinit var titleInput: EditText
    private lateinit var foundSummary: TextView
    private lateinit var resultList: LinearLayout
    private lateinit var btnGo: Button
    private lateinit var probeHolder: FrameLayout

    private var found: List<Found> = emptyList()
    private val boxOf = HashMap<Found, CheckBox>()
    private val groupBoxes = HashMap<Int, CheckBox>()
    private var bulk = false
    private var foundPage = ""
    private var foundCover = ""
    private var probe: WebView? = null
    private var probeDone = true
    private var searchToken = 0

    // панель плеера
    private lateinit var playerBox: LinearLayout
    private lateinit var tvBook: TextView
    private lateinit var tvChapter: TextView
    private lateinit var tvPos: TextView
    private lateinit var tvDur: TextView
    private lateinit var tvTotal: TextView
    private lateinit var totalBar: ProgressBar
    private val durBusy = HashSet<String>()
    private lateinit var seek: SeekBar
    private lateinit var btnPlay: Button
    private lateinit var btnSpeed: Button
    private lateinit var btnSleep: Button

    private var seeking = false
    private var shelfSig = ""
    private var pollCount = 0
    private var idleBook: Book? = null
    private var idlePos: Pos? = null
    private var resumed = false

    private val poll = object : Runnable {
        override fun run() {
            if (!resumed) return
            updatePlayer()
            if (pollCount % 4 == 0 && shelfScroll.visibility == View.VISIBLE) refreshShelf(false)
            pollCount++
            h.postDelayed(this, 500)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun prefs() = getSharedPreferences("app", Context.MODE_PRIVATE)

    // ---------- построение экрана ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.hide()

        // User-Agent нужен загрузчику, чтобы скачивать теми же «глазами», какими страница была открыта
        try {
            prefs().edit().putString("ua", android.webkit.WebSettings.getDefaultUserAgent(this)).apply()
        } catch (e: Exception) {
        }

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.fitsSystemWindows = true

        val tabs = LinearLayout(this)
        tabs.orientation = LinearLayout.HORIZONTAL
        tabShelf = tabButton("Моя полка") { showShelf() }
        tabAdd = tabButton("＋ Добавить") { showAdd() }
        tabStrategy = tabButton("Стратегия") { showStrategy() }
        tabSettings = tabButton("⚙") { showSettings() }
        tabs.addView(tabShelf, LinearLayout.LayoutParams(0, WRAP, 1f))
        tabs.addView(tabAdd, LinearLayout.LayoutParams(0, WRAP, 1f))
        tabs.addView(tabStrategy, LinearLayout.LayoutParams(0, WRAP, 1f))
        tabs.addView(tabSettings, LinearLayout.LayoutParams(0, WRAP, 0.45f))
        root.addView(tabs, LinearLayout.LayoutParams(MATCH, WRAP))

        val content = FrameLayout(this)
        shelfScroll = ScrollView(this)
        shelfList = LinearLayout(this)
        shelfList.orientation = LinearLayout.VERTICAL
        shelfList.setPadding(dp(12), dp(8), dp(12), dp(8))
        shelfScroll.addView(shelfList, FrameLayout.LayoutParams(MATCH, WRAP))
        content.addView(shelfScroll, FrameLayout.LayoutParams(MATCH, MATCH))

        buildAdd()
        content.addView(addBox, FrameLayout.LayoutParams(MATCH, MATCH))

        buildSettings()
        content.addView(settingsScroll, FrameLayout.LayoutParams(MATCH, MATCH))

        // Невидимое окно, в котором открывается страница книги, чтобы достать список файлов
        probeHolder = FrameLayout(this)
        content.addView(probeHolder, FrameLayout.LayoutParams(1, 1))

        // Вкладка «Стратегия»: журнал стратегий чтения из «Виртуальной библиотеки»
        strategy = StrategyTab(this, probeHolder, { url ->
            showAdd()
            urlInput.setText(url)
            findFiles()
        }, { showSettings() })
        strategy.view.visibility = View.GONE
        content.addView(strategy.view, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f))

        buildPlayer()
        root.addView(playerBox, LinearLayout.LayoutParams(MATCH, WRAP))

        setContentView(root)

        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") != 0) {
                requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
            }
        }

        if (Store.all(this).isEmpty()) showAdd() else showShelf()
        if (savedInstanceState == null) handleShare(intent)

        Tracker.syncGoal(this)            // убирает старое повторяющееся событие цели из календаря
        GTasks.reschedule(this)
        GTasks.ensureTodayAsync(this)
        LibraryHook.flush(this)           // события «Виртуальной библиотеки», накопленные без сети
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
    }

    /** Ссылка, присланная через «Поделиться»: подставляем и сразу ищем файлы. */
    private fun handleShare(i: Intent?) {
        if (i == null || i.action != Intent.ACTION_SEND) return
        val text = i.getStringExtra(Intent.EXTRA_TEXT) ?: return
        showAdd()
        urlInput.setText(text)
        findFiles()
    }

    private fun button(text: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.isAllCaps = false
        b.setOnClickListener { onClick() }
        return b
    }

    private fun tabButton(text: String, onClick: () -> Unit): Button {
        val b = button(text, onClick)
        b.minWidth = 0
        b.minimumWidth = 0
        return b
    }

    private fun small(text: String, onClick: () -> Unit): Button {
        val b = button(text, onClick)
        b.minWidth = 0
        b.minimumWidth = 0
        b.setPadding(0, b.paddingTop, 0, b.paddingBottom)
        return b
    }

    private fun label(text: String, sizeSp: Float, bold: Boolean): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = sizeSp
        if (bold) t.setTypeface(t.typeface, Typeface.BOLD)
        return t
    }

    private fun buildAdd() {
        addBox = LinearLayout(this)
        addBox.orientation = LinearLayout.VERTICAL

        val scroll = ScrollView(this)
        scroll.isFillViewport = false
        val form = LinearLayout(this)
        form.orientation = LinearLayout.VERTICAL
        form.setPadding(dp(12), dp(10), dp(12), dp(10))

        form.addView(label("Ссылка на страницу книги", 14f, true))
        urlInput = EditText(this)
        urlInput.hint = "https://…"
        urlInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        urlInput.imeOptions = EditorInfo.IME_ACTION_GO
        urlInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                findFiles()
                true
            } else false
        }
        form.addView(urlInput, LinearLayout.LayoutParams(MATCH, WRAP))

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.addView(button("Вставить") { pasteLink() }, LinearLayout.LayoutParams(0, WRAP, 1f))
        row.addView(button("Найти файлы") { findFiles() }, LinearLayout.LayoutParams(0, WRAP, 1f))
        form.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
        form.addView(button("Добавить из файлов телефона") { pickLocal() }, LinearLayout.LayoutParams(MATCH, WRAP))

        addStatus = label("", 13f, false)
        addStatus.setPadding(0, dp(4), 0, dp(4))
        form.addView(addStatus)

        resultBox = LinearLayout(this)
        resultBox.orientation = LinearLayout.VERTICAL
        resultBox.visibility = View.GONE
        resultBox.addView(label("Название книги", 13f, true))
        titleInput = EditText(this)
        titleInput.inputType = InputType.TYPE_CLASS_TEXT
        resultBox.addView(titleInput, LinearLayout.LayoutParams(MATCH, WRAP))
        foundSummary = label("", 13f, false)
        foundSummary.setPadding(0, dp(6), 0, 0)
        resultBox.addView(foundSummary)
        val sel = LinearLayout(this)
        sel.orientation = LinearLayout.HORIZONTAL
        sel.addView(button("Выбрать все") { setAll(true) }, LinearLayout.LayoutParams(0, WRAP, 1f))
        sel.addView(button("Снять все") { setAll(false) }, LinearLayout.LayoutParams(0, WRAP, 1f))
        resultBox.addView(sel, LinearLayout.LayoutParams(MATCH, WRAP))
        resultList = LinearLayout(this)
        resultList.orientation = LinearLayout.VERTICAL
        resultBox.addView(resultList, LinearLayout.LayoutParams(MATCH, WRAP))
        form.addView(resultBox, LinearLayout.LayoutParams(MATCH, WRAP))

        scroll.addView(form, FrameLayout.LayoutParams(MATCH, WRAP))
        addBox.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))

        btnGo = button("Скачать выбранные") { startDownload() }
        btnGo.visibility = View.GONE
        addBox.addView(btnGo, LinearLayout.LayoutParams(MATCH, WRAP))
    }

    private fun buildPlayer() {
        playerBox = LinearLayout(this)
        playerBox.orientation = LinearLayout.VERTICAL
        playerBox.setPadding(dp(12), dp(6), dp(12), dp(6))
        playerBox.visibility = View.GONE

        val line = View(this)
        line.setBackgroundColor(0x33888888)
        playerBox.addView(line, LinearLayout.LayoutParams(MATCH, dp(1)))

        tvBook = label("", 15f, true)
        tvBook.maxLines = 1
        tvBook.ellipsize = TextUtils.TruncateAt.END
        tvBook.setPadding(0, dp(6), 0, 0)
        playerBox.addView(tvBook)
        tvChapter = label("", 13f, false)
        tvChapter.maxLines = 1
        tvChapter.ellipsize = TextUtils.TruncateAt.END
        playerBox.addView(tvChapter)

        val seekRow = LinearLayout(this)
        seekRow.orientation = LinearLayout.HORIZONTAL
        seekRow.gravity = Gravity.CENTER_VERTICAL
        tvPos = label("0:00", 12f, false)
        tvDur = label("0:00", 12f, false)
        seek = SeekBar(this)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) tvPos.text = time(progress)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                seeking = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                seeking = false
                val target = seek.progress
                control(PlayerService.A_SEEK) { it.putExtra("pos", target) }
            }
        })
        seekRow.addView(tvPos)
        seekRow.addView(seek, LinearLayout.LayoutParams(0, WRAP, 1f))
        seekRow.addView(tvDur)
        playerBox.addView(seekRow, LinearLayout.LayoutParams(MATCH, WRAP))

        totalBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        totalBar.max = 1000
        playerBox.addView(totalBar, LinearLayout.LayoutParams(MATCH, dp(6)))
        tvTotal = label("", 12f, false)
        tvTotal.gravity = Gravity.CENTER_HORIZONTAL
        playerBox.addView(tvTotal, LinearLayout.LayoutParams(MATCH, WRAP))

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        btnPlay = small("▶") { control(PlayerService.A_TOGGLE) }
        btnPlay.textSize = 20f
        val w = LinearLayout.LayoutParams(0, WRAP, 1f)
        row.addView(small("⏮") { control(PlayerService.A_PREV) }, w)
        row.addView(small("−15") { control(PlayerService.A_REL) { it.putExtra("delta", -15000) } }, w)
        row.addView(btnPlay, LinearLayout.LayoutParams(0, WRAP, 1.4f))
        row.addView(small("+30") { control(PlayerService.A_REL) { it.putExtra("delta", 30000) } }, w)
        row.addView(small("⏭") { control(PlayerService.A_NEXT) }, w)
        playerBox.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))

        val row2 = LinearLayout(this)
        row2.orientation = LinearLayout.HORIZONTAL
        btnSpeed = small("1×") { askSpeed() }
        btnSleep = small("Сон") { askSleep() }
        row2.addView(small("Главы") { askChapter() }, LinearLayout.LayoutParams(0, WRAP, 1f))
        row2.addView(btnSpeed, LinearLayout.LayoutParams(0, WRAP, 1f))
        row2.addView(btnSleep, LinearLayout.LayoutParams(0, WRAP, 1f))
        playerBox.addView(row2, LinearLayout.LayoutParams(MATCH, WRAP))
    }

    // ---------- вкладки ----------

    private fun showTab(tab: Int) {
        shelfScroll.visibility = if (tab == 0) View.VISIBLE else View.GONE
        addBox.visibility = if (tab == 1) View.VISIBLE else View.GONE
        settingsScroll.visibility = if (tab == 2) View.VISIBLE else View.GONE
        strategy.view.visibility = if (tab == 3) View.VISIBLE else View.GONE
        tabShelf.isEnabled = tab != 0
        tabAdd.isEnabled = tab != 1
        tabSettings.isEnabled = tab != 2
        tabStrategy.isEnabled = tab != 3
    }

    private fun showStrategy() {
        showTab(3)
        hideKeyboard()
        strategy.onShow()
    }

    private fun showShelf() {
        showTab(0)
        hideKeyboard()
        refreshShelf(true)
    }

    private fun showAdd() {
        showTab(1)
    }

    private fun showSettings() {
        showTab(2)
        hideKeyboard()
        refreshSettings()
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onBackPressed() {
        if (shelfScroll.visibility != View.VISIBLE) {
            showShelf()
            return
        }
        super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        idleBook = null
        idlePos = null
        h.removeCallbacks(poll)
        h.post(poll)
    }

    override fun onPause() {
        resumed = false
        h.removeCallbacks(poll)
        super.onPause()
    }

    override fun onDestroy() {
        searchToken++
        disposeProbe()
        strategy.dispose()
        super.onDestroy()
    }

    private fun hideKeyboard() {
        try {
            getSystemService(InputMethodManager::class.java)
                .hideSoftInputFromWindow(urlInput.windowToken, 0)
        } catch (e: Exception) {
        }
    }

    private fun pasteLink() {
        val cm = getSystemService(ClipboardManager::class.java)
        val t = try {
            cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        } catch (e: Exception) {
            null
        }
        if (t.isNullOrBlank()) {
            toast("Буфер обмена пуст")
        } else {
            urlInput.setText(t.trim())
        }
    }


    // ---------- книга из файлов, уже лежащих на телефоне ----------

    private val REQ_LOCAL = 7712

    private fun pickLocal() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        i.putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "application/ogg"))
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try {
            startActivityForResult(i, REQ_LOCAL)
        } catch (e: Exception) {
            toast("Не открывается выбор файлов: ${e.message}")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_LOCAL || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (k in 0 until clip.itemCount) uris.add(clip.getItemAt(k).uri)
        } else {
            data.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return
        val named = uris.map { Pair(it, displayName(it)) }.sortedWith { a, b -> naturalCompare(a.second, b.second) }
        val box = EditText(this)
        box.inputType = InputType.TYPE_CLASS_TEXT
        box.setText("Новая книга")
        box.selectAll()
        AlertDialog.Builder(this)
            .setTitle("Название книги (файлов: ${named.size})")
            .setView(box)
            .setPositiveButton("Добавить") { _, _ ->
                importLocal(named, box.text.toString().trim().ifEmpty { "Книга" })
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun displayName(u: Uri): String {
        try {
            contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0) ?: ""
            }
        } catch (e: Exception) {
        }
        return u.lastPathSegment ?: "file"
    }

    private fun naturalCompare(a: String, b: String): Int {
        val ra = Regex("\\d+|\\D+").findAll(a.lowercase()).map { it.value }.toList()
        val rb = Regex("\\d+|\\D+").findAll(b.lowercase()).map { it.value }.toList()
        for (i in 0 until minOf(ra.size, rb.size)) {
            val x = ra[i]
            val y = rb[i]
            val c = if (x[0].isDigit() && y[0].isDigit()) {
                val nx = x.toBigInteger()
                val ny = y.toBigInteger()
                nx.compareTo(ny)
            } else x.compareTo(y)
            if (c != 0) return c
        }
        return ra.size - rb.size
    }

    private fun importLocal(items: List<Pair<Uri, String>>, title: String) {
        val id = "l" + Integer.toHexString((title + items.joinToString("|") { it.second } + System.currentTimeMillis()).hashCode())
        val b = Book(id, Store.dirFor(this, id))
        b.title = title
        b.page = "local:$id"
        addStatus.text = "Копирую файлы…"
        Thread {
            try {
                b.dir.mkdirs()
                for (i in items.indices) {
                    val (uri, name) = items[i]
                    var ext = name.substringAfterLast('.', "mp3").lowercase()
                    if (ext != "mp3" && ext != "m4a" && ext != "m4b" && ext != "ogg" && ext != "aac") ext = "mp3"
                    val file = String.format("%03d.%s", i + 1, ext)
                    h.post { addStatus.text = "Копирую ${i + 1} из ${items.size}…" }
                    val inp = contentResolver.openInputStream(uri) ?: throw Exception("не открывается $name")
                    inp.use { src ->
                        java.io.FileOutputStream(java.io.File(b.dir, file)).use { dst -> src.copyTo(dst) }
                    }
                    val t = name.substringBeforeLast('.', name).trim()
                    b.tracks.add(Track(if (t.isNotEmpty()) t else "Глава ${i + 1}", "", file))
                }
                b.saveMeta()
                h.post {
                    addStatus.text = ""
                    toast("Добавлено: «$title», глав: ${items.size}")
                    showShelf()
                }
            } catch (e: Exception) {
                b.dir.deleteRecursively()
                h.post {
                    addStatus.text = "Не удалось добавить: ${e.message}"
                }
            }
        }.start()
    }

    // ---------- поиск файлов по ссылке ----------

    private fun disposeProbe() {
        val w = probe ?: return
        probe = null
        h.post {
            try {
                w.stopLoading()
                probeHolder.removeView(w)
                w.destroy()
            } catch (e: Exception) {
            }
        }
    }

    private fun findFiles() {
        val raw = urlInput.text.toString()
        var url = Regex("https?://\\S+").find(raw)?.value ?: raw.trim()
        if (url.isEmpty()) {
            toast("Вставьте ссылку на страницу книги")
            return
        }
        if (!url.startsWith("http")) url = "https://$url"
        urlInput.setText(url)
        hideKeyboard()

        val js = try {
            assets.open("extract.js").bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            toast("Не найден extract.js")
            return
        }

        searchToken++
        val token = searchToken
        probeDone = false
        captured.clear()
        found = emptyList()
        resultBox.visibility = View.GONE
        btnGo.visibility = View.GONE
        addStatus.text = "Открываю страницу…"
        disposeProbe()

        val w = WebView(this)
        val s = w.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.blockNetworkImage = true          // картинки и реклама не нужны — быстрее и дешевле по трафику
        s.mediaPlaybackRequiresUserGesture = true
        CookieManager.getInstance().setAcceptCookie(true)

        var started = false
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val scheme = request?.url?.scheme ?: ""
                return !(scheme == "http" || scheme == "https")
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val uri = request?.url ?: return null
                val path = (uri.path ?: "").lowercase()
                if (path.endsWith(".mp3") || path.endsWith(".m4a") || path.endsWith(".m4b")) {
                    val u = uri.toString()
                    if (!captured.contains(u)) captured.add(u)
                }
                return null
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true && token == searchToken && !probeDone) {
                    failSearch(token, "Не удалось открыть страницу: ${error?.description ?: "ошибка сети"}")
                }
            }

            override fun onPageFinished(view: WebView?, pageUrl: String?) {
                if (started || token != searchToken || probeDone) return
                started = true
                addStatus.text = "Ищу аудиофайлы…"
                h.postDelayed({ attempt(token, js, 1, url) }, 800)
            }
        }
        probe = w
        probeHolder.addView(w, FrameLayout.LayoutParams(1, 1))
        w.loadUrl(url)

        // страховка: если страница так и не «закончила» загрузку — пробуем взять то, что есть
        h.postDelayed({
            if (token == searchToken && !probeDone) attempt(token, js, 3, url)
        }, 30000)
    }

    private fun attempt(token: Int, js: String, n: Int, page: String) {
        if (token != searchToken || probeDone) return
        val w = probe ?: return
        w.evaluateJavascript(js) { res ->
            if (token != searchToken || probeDone) return@evaluateJavascript
            val o = parseResult(res)
            val list = tracksOf(o)
            when {
                list.isNotEmpty() -> finishFound(token, page, o, list)
                n >= 3 -> {
                    val fallback = ArrayList<Found>()
                    synchronized(captured) {
                        for (u in captured) fallback.add(Found(u, "", 1))
                    }
                    if (fallback.isNotEmpty()) finishFound(token, page, o, fallback)
                    else {
                        failSearch(
                            token,
                            "Аудиофайлы на странице не найдены. Проверьте, что это ссылка на страницу самой книги, а не на каталог."
                        )
                        offerManual(page, js)
                    }
                }
                else -> h.postDelayed({ attempt(token, js, n + 1, page) }, 2000)
            }
        }
    }


    // Запасной путь: сайт просит пройти проверку или запускает звук только после нажатия Play.
    // Открываем страницу на весь экран, человек сам нажимает что нужно, потом «Готово — забрать».
    private fun offerManual(page: String, js: String) {
        AlertDialog.Builder(this)
            .setTitle("Открыть страницу самому?")
            .setMessage("Возможно, сайт просит пройти проверку («Я не робот») или отдаёт звук только после нажатия Play. Откройте страницу, сделайте это, затем нажмите «Готово — забрать».")
            .setPositiveButton("Открыть") { _, _ -> manualBrowse(page, js) }
            .setNegativeButton("Нет", null)
            .show()
    }

    private fun manualBrowse(page: String, js: String) {
        val dlg = android.app.Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        val hint = TextView(this)
        hint.text = "Нажмите Play на книге, затем «Все главы» (если глав много), потом «Готово — забрать»"
        hint.textSize = 12f
        hint.setPadding(dp(8), dp(4), dp(8), dp(4))
        val w = WebView(this)
        val s = w.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        CookieManager.getInstance().setAcceptCookie(true)
        val seen: MutableList<String> = Collections.synchronizedList(ArrayList<String>())
        val hook = """
(function(){if(window.__vlHook)return;window.__vlHook=1;window.__vlU=[];
var re=/https?:\/\/[^"'\s<>\\]+?\.(?:mp3|m4a|m4b)(?:\?[^"'\s<>\\]*)?/gi;
function scan(t){try{t=String(t).replace(/\\\//g,'/');var m=t.match(re);if(m)for(var i=0;i<m.length;i++)if(window.__vlU.indexOf(m[i])<0)window.__vlU.push(m[i]);}catch(e){}}
var p=HTMLMediaElement.prototype.play;HTMLMediaElement.prototype.play=function(){window.__vlM=this;scan(this.currentSrc||this.src);return p.apply(this,arguments);};
var f=window.fetch;if(f)window.fetch=function(){var r=f.apply(this,arguments);try{r.then(function(x){x.clone().text().then(scan)})}catch(e){}return r;};
var o=XMLHttpRequest.prototype.open;XMLHttpRequest.prototype.open=function(){this.addEventListener('load',function(){try{scan(this.responseText)}catch(e){}});return o.apply(this,arguments);};
})();
"""
        val skip = "(function(){var a=window.__vlM||document.querySelector('audio');if(!a)return 'noaudio';" +
            "try{a.muted=true;if(a.duration&&isFinite(a.duration)){a.currentTime=Math.max(0,a.duration-0.4);}" +
            "if(a.paused)a.play();}catch(e){}return 'ok';})();"
        var walking = false
        fun pull(done: () -> Unit) {
            w.evaluateJavascript("JSON.stringify(window.__vlU||[])") { r ->
                try {
                    val inner = JSONTokener(r ?: "null").nextValue()
                    if (inner is String) {
                        val arr = JSONArray(inner)
                        for (k in 0 until arr.length()) {
                            val u = arr.optString(k)
                            if (u.startsWith("http") && !seen.contains(u)) seen.add(u)
                        }
                    }
                } catch (e: Exception) {
                }
                done()
            }
        }
        w.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                view?.evaluateJavascript(hook, null)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val sc = request?.url?.scheme ?: ""
                return !(sc == "http" || sc == "https")
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val uri = request?.url ?: return null
                val path = (uri.path ?: "").lowercase()
                if (path.endsWith(".mp3") || path.endsWith(".m4a") || path.endsWith(".m4b")) {
                    val u = uri.toString()
                    if (!seen.contains(u)) seen.add(u)
                }
                return null
            }
        }
        val ok = button("Готово — забрать") { pull { w.evaluateJavascript(js) { res ->
                val o = parseResult(res)
                var list = tracksOf(o)
                if (list.isEmpty()) synchronized(seen) { list = seen.map { Found(it, "", 1) } }
                if (list.isEmpty()) {
                    toast("Файлов пока нет — нажмите Play, подождите и повторите")
                } else {
                    walking = false
                    dlg.dismiss()
                    w.destroy()
                    searchToken++
                    probeDone = false
                    finishFound(searchToken, page, o, list)
                }
            } } }
        val walk = button("Все главы") {
            if (walking) return@button
            walking = true
            hint.text = "Перебираю главы… (найдено: ${seen.size}). Не закрывайте окно."
            var lastCount = -1
            var same = 0
            var rounds = 0
            val step = object : Runnable {
                override fun run() {
                    if (!walking || !dlg.isShowing) { walking = false; return }
                    rounds++
                    if (seen.size == lastCount) same++ else { same = 0; lastCount = seen.size }
                    hint.text = "Перебираю главы… найдено файлов: ${seen.size}"
                    if (same >= 4 || rounds > 400) {
                        walking = false
                        hint.text = "Найдено файлов: ${seen.size}. Нажмите «Готово — забрать»"
                        return
                    }
                    w.evaluateJavascript(skip, null)
                    pull { }
                    h.postDelayed(this, 2500)
                }
            }
            w.evaluateJavascript("(function(){var a=window.__vlM||document.querySelector('audio');if(a&&a.paused)a.play();})();", null)
            h.postDelayed(step, 3000)
        }
        val close = button("Закрыть") {
            walking = false
            dlg.dismiss()
            w.destroy()
        }
        bar.addView(walk, LinearLayout.LayoutParams(0, WRAP, 1f))
        bar.addView(ok, LinearLayout.LayoutParams(0, WRAP, 1f))
        bar.addView(close, LinearLayout.LayoutParams(0, WRAP, 1f))
        root.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
        root.addView(hint, LinearLayout.LayoutParams(MATCH, WRAP))
        root.addView(w, LinearLayout.LayoutParams(MATCH, 0, 1f))
        dlg.setContentView(root)
        dlg.setCancelable(false)
        dlg.show()
        w.loadUrl(page)
    }

    private fun parseResult(res: String?): JSONObject {
        try {
            val inner = JSONTokener(res ?: "null").nextValue()
            if (inner is String) return JSONObject(inner)
        } catch (e: Exception) {
        }
        return JSONObject()
    }

    private fun tracksOf(o: JSONObject): List<Found> {
        val arr = o.optJSONArray("tracks") ?: JSONArray()
        val list = ArrayList<Found>()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val u = t.optString("url")
            if (u.startsWith("http")) list.add(Found(u, t.optString("title"), maxOf(1, t.optInt("group", 1))))
        }
        return list
    }

    private fun failSearch(token: Int, text: String) {
        if (token != searchToken) return
        probeDone = true
        disposeProbe()
        addStatus.text = text
    }

    private fun finishFound(token: Int, page: String, o: JSONObject, list: List<Found>) {
        if (token != searchToken) return
        probeDone = true
        disposeProbe()
        val title = cleanTitle(o.optString("title")).ifEmpty { "Книга" }
        showFound(page, title, o.optString("cover"), list)
        probeSizes(list, token)
    }

    private fun cleanTitle(raw: String): String {
        var t = raw.trim()
        t = t.replace(Regex("\\s*[-—–|]\\s*(слушать|аудиокнига|скачать|онлайн).*$", RegexOption.IGNORE_CASE), "")
        t = t.replace(Regex("\\s+(слушать|аудиокнига)\\s+(онлайн|бесплатно).*$", RegexOption.IGNORE_CASE), "")
        return t.trim()
    }

    // ---------- список найденного с галочками ----------

    private fun showFound(page: String, title: String, cover: String, list: List<Found>) {
        found = list
        foundPage = page
        foundCover = cover
        val groups = list.map { it.group }.distinct().sorted()

        // Если на странице несколько наборов (разная нарезка одной книги), по умолчанию
        // отмечен только первый — остальное пользователь отмечает сам.
        for (f in list) f.checked = groups.size <= 1 || f.group == groups[0]

        titleInput.setText(title)
        resultList.removeAllViews()
        boxOf.clear()
        groupBoxes.clear()

        for (g in groups) {
            val items = list.filter { it.group == g }
            if (groups.size > 1) {
                val hb = CheckBox(this)
                hb.text = "Набор $g · ${items.size} шт."
                hb.setTypeface(hb.typeface, Typeface.BOLD)
                hb.setPadding(0, dp(10), 0, 0)
                hb.setOnCheckedChangeListener { _, on ->
                    if (!bulk) {
                        bulk = true
                        for (f in items) {
                            f.checked = on
                            boxOf[f]?.isChecked = on
                        }
                        bulk = false
                        updateSelection()
                    }
                }
                groupBoxes[g] = hb
                resultList.addView(hb)
            }
            var n = 0
            for (f in items) {
                n++
                f.num = n
                val cb = CheckBox(this)
                cb.text = rowText(f)
                cb.isChecked = f.checked
                cb.setOnCheckedChangeListener { _, on ->
                    if (!bulk) {
                        f.checked = on
                        updateSelection()
                    }
                }
                boxOf[f] = cb
                resultList.addView(cb)
            }
        }

        foundSummary.text = if (groups.size > 1) {
            "Найдено файлов: ${list.size}, наборов: ${groups.size}. На странице одна и та же книга лежит " +
                "в разной нарезке — отметьте нужный набор целиком или отдельные файлы."
        } else {
            "Найдено файлов: ${list.size}."
        }
        addStatus.text = "Отметьте нужное и нажмите «Скачать выбранные»."
        resultBox.visibility = View.VISIBLE
        btnGo.visibility = View.VISIBLE
        updateSelection()
    }

    private fun rowText(f: Found): String {
        val name = if (f.title.isNotBlank()) f.title
        else Uri.decode(f.url.substringBefore('?').substringAfterLast('/'))
        val sz = if (f.size > 0) " · " + sizeText(f.size) else ""
        return "${f.num}. $name$sz"
    }

    private fun sizeText(b: Long): String {
        val mb = Math.round(b / 1048576.0)
        return if (mb < 1) "<1 МБ" else "$mb МБ"
    }

    private fun setAll(on: Boolean) {
        bulk = true
        for (f in found) {
            f.checked = on
            boxOf[f]?.isChecked = on
        }
        bulk = false
        updateSelection()
    }

    private fun updateSelection() {
        val sel = found.filter { it.checked }
        var text = "Скачать выбранные: ${sel.size} шт."
        if (sel.isNotEmpty() && sel.all { it.size > 0 }) {
            text += " · ~" + sizeText(sel.sumOf { it.size })
        }
        btnGo.text = text
        btnGo.isEnabled = sel.isNotEmpty()

        bulk = true
        for ((g, cb) in groupBoxes) {
            val items = found.filter { it.group == g }
            cb.isChecked = items.isNotEmpty() && items.all { it.checked }
        }
        bulk = false
    }

    /** Узнаём размеры файлов (по заголовкам, без скачивания) — по ним видно, где какая нарезка. */
    private fun probeSizes(list: List<Found>, token: Int) {
        val ua = prefs().getString("ua", DownloadService.DEFAULT_UA) ?: DownloadService.DEFAULT_UA
        val referer = foundPage
        Thread {
            for (f in list) {
                if (token != searchToken) return@Thread
                var size = -1L
                try {
                    val c = URL(f.url).openConnection() as HttpURLConnection
                    try {
                        c.requestMethod = "HEAD"
                        c.connectTimeout = 8000
                        c.readTimeout = 8000
                        c.setRequestProperty("User-Agent", ua)
                        if (referer.isNotEmpty()) c.setRequestProperty("Referer", referer)
                        val cookies = CookieManager.getInstance().getCookie(f.url)
                        if (!cookies.isNullOrEmpty()) c.setRequestProperty("Cookie", cookies)
                        if (c.responseCode in 200..299) size = c.contentLengthLong
                    } finally {
                        c.disconnect()
                    }
                } catch (e: Exception) {
                }
                f.size = size
                runOnUiThread {
                    if (token == searchToken) {
                        boxOf[f]?.text = rowText(f)
                        updateSelection()
                    }
                }
            }
        }.start()
    }

    private fun startDownload() {
        val sel = found.filter { it.checked }
        if (sel.isEmpty()) return
        val title = titleInput.text.toString().trim().ifEmpty { "Книга" }
        val id = Store.idFor(foundPage, sel.map { it.url })
        val b = Book(id, Store.dirFor(this, id))
        b.title = title
        b.page = foundPage
        b.cover = foundCover
        for (i in sel.indices) {
            val path = sel[i].url.substringBefore('?').substringBefore('#')
            var ext = path.substringAfterLast('.', "mp3").lowercase()
            if (ext != "mp3" && ext != "m4a" && ext != "m4b" && ext != "ogg" && ext != "aac") ext = "mp3"
            val name = String.format("%03d.%s", i + 1, ext)
            val t = sel[i].title.trim()
            b.tracks.add(Track(if (t.isNotEmpty()) t else "Глава ${i + 1}", sel[i].url, name))
        }
        try {
            b.saveMeta()
        } catch (e: Exception) {
            toast("Не удалось сохранить книгу: ${e.message}")
            return
        }
        DownloadService.lastError = null
        DownloadService.enqueue(this, id)
        toast("Скачиваю «$title»")

        // форма очищается — можно сразу добавлять следующую книгу
        searchToken++
        found = emptyList()
        boxOf.clear()
        groupBoxes.clear()
        resultList.removeAllViews()
        resultBox.visibility = View.GONE
        btnGo.visibility = View.GONE
        addStatus.text = ""
        urlInput.setText("")
        showShelf()
    }

    // ---------- настройки: календарь и цель ----------

    private fun buildSettings() {
        settingsScroll = ScrollView(this)
        val form = LinearLayout(this)
        form.orientation = LinearLayout.VERTICAL
        form.setPadding(dp(12), dp(10), dp(12), dp(10))

        form.addView(label("Календарь", 16f, true))
        calStatus = label("", 14f, false)
        calStatus.setPadding(0, dp(4), 0, dp(4))
        form.addView(calStatus)
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.addView(button("Выбрать календарь") { pickCalendar() }, LinearLayout.LayoutParams(0, WRAP, 1f))
        row.addView(button("Отключить") { confirmDisconnect() }, LinearLayout.LayoutParams(0, WRAP, 1f))
        form.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
        form.addView(button("Проверить календарь") { checkCalendar() }, LinearLayout.LayoutParams(MATCH, WRAP))
        val info = label(
            "Прослушивание записывается в календарь на телефоне — он синхронизируется с Google Календарём, " +
                "а запись работает и без интернета. На каждую книгу создаётся одно событие вида " +
                "Автор_Название на несколько дней: от первого дня прослушивания до последнего.",
            12f, false
        )
        info.setPadding(0, dp(6), 0, dp(20))
        form.addView(info)

        form.addView(label("Цель на день", 16f, true))
        goalStatus = label("", 14f, false)
        goalStatus.setPadding(0, dp(4), 0, dp(4))
        form.addView(goalStatus)
        form.addView(button("Задать цель") { askGoal() }, LinearLayout.LayoutParams(MATCH, WRAP))
        val info2 = label("Сколько прослушано сегодня, видно наверху полки.", 12f, false)
        info2.setPadding(0, dp(6), 0, dp(20))
        form.addView(info2)

        form.addView(label("Задача в Google Tasks", 16f, true))
        tasksStatus = label("", 14f, false)
        tasksStatus.setPadding(0, dp(4), 0, dp(4))
        form.addView(tasksStatus)
        val tr1 = LinearLayout(this)
        tr1.orientation = LinearLayout.HORIZONTAL
        tr1.addView(button("Ключ Google") { askKey() }, LinearLayout.LayoutParams(0, WRAP, 1f))
        tr1.addView(button("Войти в Google") { loginGoogle() }, LinearLayout.LayoutParams(0, WRAP, 1f))
        form.addView(tr1, LinearLayout.LayoutParams(MATCH, WRAP))
        val tr2 = LinearLayout(this)
        tr2.orientation = LinearLayout.HORIZONTAL
        btnTime = button("Время") { askTime() }
        tr2.addView(btnTime, LinearLayout.LayoutParams(0, WRAP, 1f))
        tr2.addView(button("Выйти") { confirmTasksLogout() }, LinearLayout.LayoutParams(0, WRAP, 1f))
        form.addView(tr2, LinearLayout.LayoutParams(MATCH, WRAP))
        form.addView(button("Проверить задачу") { checkTasks() }, LinearLayout.LayoutParams(MATCH, WRAP))
        form.addView(button("Режим: сервер библиотеки / напрямую") { toggleTasksMode() }, LinearLayout.LayoutParams(MATCH, WRAP))
        val info3 = label(
            "Каждое утро в выбранное время на сегодня ставится одна задача «читать N минут» в список «T» Google Tasks: её ставит сервер библиотеки (если она подключена) или само приложение напрямую. Когда за день прослушано столько минут, сколько в цели, на задаче ставится галочка. " +
                "Если телефон без сети, задача появится позже: приложение повторит попытку. " +
                "Нужен ключ типа «Приложение для ПК» из вашего проекта Google Cloud: вставьте содержимое " +
                "credentials.json или token.json (с token.json вход выполнять не нужно).",
            12f, false
        )
        info3.setPadding(0, dp(6), 0, dp(16))
        form.addView(info3)

        form.addView(label("Виртуальная библиотека", 16f, true))
        libStatus = label("", 14f, false)
        libStatus.setPadding(0, dp(4), 0, dp(4))
        form.addView(libStatus)
        val lr1 = LinearLayout(this)
        lr1.orientation = LinearLayout.HORIZONTAL
        lr1.addView(button("Адрес и токен") { askLibrary() }, LinearLayout.LayoutParams(0, WRAP, 1f))
        lr1.addView(button("Проверить") { testLibrary() }, LinearLayout.LayoutParams(0, WRAP, 1f))
        form.addView(lr1, LinearLayout.LayoutParams(MATCH, WRAP))
        form.addView(button("Отправить полку в библиотеку") { sendShelfToLibrary() }, LinearLayout.LayoutParams(MATCH, WRAP))
        val info4 = label(
            "Начатая книга ложится в библиотеке на читальный стол, дослушанная встаёт в шкаф с датой. " +
                "Токен создаётся в кабинете библиотеки: вкладка «Кабинет» → «Аудиополка». " +
                "Без сети события ждут в очереди и уходят позже.",
            12f, false
        )
        info4.setPadding(0, dp(6), 0, dp(16))
        form.addView(info4)

        calError = label("", 13f, false)
        calError.setTextColor(0xFFD9534F.toInt())
        form.addView(calError)

        settingsScroll.addView(form, FrameLayout.LayoutParams(MATCH, WRAP))
    }

    private fun refreshSettings() {
        calStatus.text = if (Tracker.calId(this) > 0) "Подключён: " + Tracker.calName(this) else "Не подключён"
        val g = Tracker.goalMin(this)
        goalStatus.text = if (g > 0) "Цель: читать $g мин в день" else "Цель не задана"
        tasksStatus.text = if (GTasks.serverMode(this)) when (LibraryHook.tasksStatus) {
            "no_key" -> "Через сервер библиотеки. Ключи Google не загружены: нажмите «Ключ Google»"
            "no_goal" -> "Через сервер библиотеки. Цель не задана"
            "waiting" -> "Через сервер библиотеки. Задачу поставит сервер в " + String.format("%02d:%02d", GTasks.hour(this), GTasks.minute(this))
            "created" -> "Через сервер библиотеки. Задача на сегодня поставлена"
            "done" -> "Через сервер библиотеки. Цель выполнена, галочка стоит"
            else -> "Через сервер библиотеки. Нажмите «Проверить задачу»"
        } else when {
            !GTasks.hasKey(this) -> "Не подключено: сначала введите ключ Google"
            !GTasks.connected(this) -> "Ключ введён. Нажмите «Войти в Google»"
            GTasks.todayTaskCreated(this) -> "Подключено. Задача на сегодня поставлена"
            else -> "Подключено. Задача ставится утром"
        }
        btnTime.text = "Время: " + String.format("%02d:%02d", GTasks.hour(this), GTasks.minute(this))
        Tracker.lastOk?.let { calStatus.text = calStatus.text.toString() + "\nпоследняя запись: $it" }
        libStatus.text = when {
            !LibraryHook.configured(this) -> "Не подключена"
            LibraryHook.owner != null -> "Подключена: ${LibraryHook.owner}"
            else -> "Адрес: " + LibraryHook.url(this)
        } + (if (LibraryHook.queued(this) > 0) "\nв очереди событий: ${LibraryHook.queued(this)}" else "") +
            (LibraryHook.lastOk?.let { "\nпоследняя отправка: $it" } ?: "")
        val errs = ArrayList<String>()
        LibraryHook.lastError?.let { errs.add("Библиотека: $it") }
        Tracker.lastError?.let { errs.add("Ошибка календаря: $it") }
        if (GTasks.serverMode(this)) LibraryHook.tasksError?.let { errs.add("Задача через сервер: $it") }
        else GTasks.lastError?.let { errs.add("Ошибка Google Tasks: $it") }
        calError.text = errs.joinToString("\n")
    }

    private fun askLibrary() {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(16), dp(4), dp(16), 0)
        val urlIn = EditText(this)
        urlIn.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        urlIn.hint = "http://178.208.86.99:8085"
        urlIn.setText(LibraryHook.url(this).ifEmpty { "http://178.208.86.99:8085" })
        val tokIn = EditText(this)
        tokIn.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        tokIn.hint = "vl_…"
        tokIn.setText(LibraryHook.token(this))
        box.addView(label("Адрес библиотеки", 13f, true))
        box.addView(urlIn)
        box.addView(label("Токен из кабинета", 13f, true))
        box.addView(tokIn)
        AlertDialog.Builder(this)
            .setTitle("Виртуальная библиотека")
            .setView(box)
            .setPositiveButton("Сохранить") { _, _ ->
                LibraryHook.save(this, urlIn.text.toString(), tokIn.text.toString())
                refreshSettings()
                testLibrary()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun testLibrary() {
        if (!LibraryHook.configured(this)) {
            toast("Сначала укажите адрес и токен")
            return
        }
        LibraryHook.test(this) { _, msg -> runOnUiThread { toast(msg); refreshSettings() } }
    }

    private fun sendShelfToLibrary() {
        if (!LibraryHook.configured(this)) {
            toast("Сначала укажите адрес и токен")
            return
        }
        LibraryHook.sendShelf(this) { n ->
            runOnUiThread {
                toast(if (n > 0) "Отправлено книг: $n" else "Новых начатых книг нет")
                refreshSettings()
            }
        }
    }

    private fun pickCalendar() {
        if (!Tracker.hasPerm(this)) {
            pendingAfterPerm = { pickCalendar() }
            requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR), 3)
            return
        }
        val list = try {
            Tracker.calendars(this)
        } catch (e: Exception) {
            emptyList()
        }
        if (list.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Календари не найдены")
                .setMessage(
                    "На телефоне нет календаря, в который можно писать. Добавьте аккаунт Google в настройках " +
                        "телефона и включите синхронизацию календаря."
                )
                .setPositiveButton("Понятно", null)
                .show()
            return
        }
        val names = Array(list.size) { list[it].name + " (" + list[it].account + ")" }
        AlertDialog.Builder(this)
            .setTitle("Куда записывать")
            .setItems(names) { _, i ->
                Tracker.setCalendar(this, list[i])
                refreshSettings()
                toast("Календарь подключён")
            }
            .show()
    }

    private fun confirmDisconnect() {
        if (Tracker.calId(this) <= 0) {
            toast("Календарь не подключён")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Отключить календарь?")
            .setMessage("Записи о прослушанных книгах в календаре останутся, новые писаться не будут.")
            .setPositiveButton("Отключить") { _, _ ->
                Tracker.disconnect(this)
                refreshSettings()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun askGoal() {
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_NUMBER
        val cur = Tracker.goalMin(this)
        input.setText((if (cur > 0) cur else 30).toString())
        AlertDialog.Builder(this)
            .setTitle("Читать минут в день")
            .setMessage("0 — выключить цель")
            .setView(input)
            .setPositiveButton("Сохранить") { _, _ ->
                val n = (input.text.toString().trim().toIntOrNull() ?: 0).coerceIn(0, 600)
                Tracker.setGoal(this, n)
                refreshSettings()
                refreshShelf(true)
                if (n > 0 && !GTasks.serverMode(this) && !GTasks.connected(this)) {
                    toast("Цель сохранена. Подключите Google Tasks — тогда она будет ставиться задачей каждое утро")
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun askKey() {
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        input.minLines = 4
        input.gravity = Gravity.TOP
        input.hint = "credentials.json, token.json или client_id и client_secret через пробел"
        AlertDialog.Builder(this)
            .setTitle("Ключ Google")
            .setView(input)
            .setPositiveButton("Сохранить") { _, _ ->
                if (GTasks.serverMode(this)) {
                    val text = input.text.toString()
                    toast("Отправляю ключ на сервер…")
                    Thread {
                        val err = LibraryHook.sendGoogleKey(applicationContext, text)
                        if (err == null) LibraryHook.pushTasksNow(applicationContext, Tracker.todaySeconds(applicationContext), true, true)
                        runOnUiThread {
                            toast(if (err == null) "Ключ отправлен на сервер" else "Не вышло: $err")
                            refreshSettings()
                        }
                    }.start()
                } else if (GTasks.saveKey(this, input.text.toString())) {
                    toast(if (GTasks.connected(this)) "Ключ сохранён, вход выполнен" else "Ключ сохранён. Теперь «Войти в Google»")
                } else {
                    toast("Не удалось разобрать ключ")
                }
                refreshSettings()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showReport(title: String, text: String) {
        runOnUiThread {
            android.app.AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("Ок", null).show()
            refreshSettings()
        }
    }

    private fun toggleTasksMode() {
        if (!LibraryHook.configured(this)) {
            toast("Сначала подключите библиотеку: адрес и токен")
            return
        }
        val on = !LibraryHook.tasksViaServer(this)
        LibraryHook.setTasksViaServer(this, on)
        GTasks.reschedule(this)
        toast(if (on) "Задачу ведёт сервер библиотеки" else "Задача ставится с телефона напрямую (нужен доступ к Google)")
        refreshSettings()
    }

    private fun checkCalendar() {
        val id = prefs().getString("last", null)
        val b = if (id != null) Store.load(this, id) else null
        val app = applicationContext
        Thread { showReport("Календарь", Tracker.check(app, b?.id, b?.title)) }.start()
    }

    private fun checkTasks() {
        val app = applicationContext
        Thread { showReport("Задача в Google Tasks", GTasks.check(app)) }.start()
    }

    private fun loginGoogle() {
        if (GTasks.serverMode(this)) {
            toast("Задачу ведёт сервер библиотеки: вход на телефоне не нужен. Нажмите «Ключ Google» и вставьте token.json")
            return
        }
        if (!GTasks.hasKey(this)) {
            toast("Сначала введите ключ Google")
            return
        }
        toast("Открываю вход Google в браузере…")
        GTasks.login(this) { err ->
            runOnUiThread {
                refreshSettings()
                refreshShelf(true)
                toast(if (err == null) "Google Tasks подключён" else "Вход не выполнен: $err")
            }
        }
    }

    private fun askTime() {
        TimePickerDialog(this, { _, h, m ->
            GTasks.setTime(this, h, m)
            refreshSettings()
        }, GTasks.hour(this), GTasks.minute(this), true).show()
    }

    private fun confirmTasksLogout() {
        if (!GTasks.connected(this)) {
            toast("Google Tasks не подключён")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Выйти из Google?")
            .setMessage("Новые задачи ставиться не будут. Уже созданная задача останется в Google Tasks.")
            .setPositiveButton("Выйти") { _, _ ->
                GTasks.logout(this)
                refreshSettings()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 3) {
            val ok = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            val act = pendingAfterPerm
            pendingAfterPerm = null
            if (ok) act?.invoke() else toast("Без доступа к календарю запись невозможна")
        }
    }

    // ---------- полка ----------

    private fun refreshShelf(force: Boolean) {
        val books = Store.all(this)
        val playingId = PlayerService.instance?.book?.id
        val sb = StringBuilder()
        for (b in books) {
            sb.append(b.id).append(':').append(b.doneCount()).append('/').append(b.tracks.size)
                .append(DownloadService.isQueued(b.id)).append(';')
        }
        sb.append(DownloadService.lastError).append(playingId)
            .append(Tracker.todaySeconds(this) / 60).append('/').append(Tracker.goalMin(this))
        val sig = sb.toString()
        if (!force && sig == shelfSig) return
        shelfSig = sig

        shelfList.removeAllViews()
        val goal = Tracker.goalMin(this)
        if (goal > 0) {
            val mins = Tracker.todaySeconds(this) / 60
            val g = label(
                "Сегодня: $mins из $goal мин" + if (mins >= goal) " ✓ цель выполнена" else "",
                14f, true
            )
            g.setPadding(0, 0, 0, dp(8))
            shelfList.addView(g)
        }
        val err = DownloadService.lastError
        if (err != null) {
            val e = label("Ошибка загрузки — $err. Нажмите «Докачать»; если не помогло, добавьте книгу заново через «Добавить книгу».", 13f, false)
            e.setTextColor(0xFFD9534F.toInt())
            e.setPadding(0, 0, 0, dp(8))
            shelfList.addView(e)
        }
        if (books.isEmpty()) {
            val t = label("Полка пуста.\n\nОткройте «Добавить книгу», вставьте ссылку на страницу книги, отметьте нужные файлы и нажмите «Скачать выбранные». После этого книгу можно слушать без интернета.", 15f, false)
            t.setPadding(0, dp(24), 0, 0)
            shelfList.addView(t)
            return
        }
        for (b in books) shelfList.addView(bookRow(b, playingId == b.id))
    }

    private fun bookRow(b: Book, current: Boolean): View {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(0, dp(8), 0, dp(8))

        val done = b.doneCount()
        val total = b.tracks.size
        val queued = DownloadService.isQueued(b.id)
        box.addView(label((if (current) "▶ " else "") + b.title, 16f, true))
        val status = when {
            queued -> "Скачивается: $done из $total"
            done < total -> "Скачано $done из $total"
            else -> {
                val p = b.loadPos()
                "Готово к прослушиванию · глава ${p.index + 1} из $total"
            }
        }
        box.addView(label(status, 13f, false))

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        val listen = button("Слушать") {
            PlayerService.send(this, PlayerService.A_PLAY) {
                it.putExtra("id", b.id)
                it.putExtra("index", -1)
            }
        }
        listen.isEnabled = done > 0
        row.addView(listen)
        if (done < total && !queued) {
            row.addView(button("Докачать") {
                DownloadService.lastError = null
                DownloadService.enqueue(this, b.id)
                refreshShelf(true)
            })
        }
        row.addView(button("Удалить") { confirmDelete(b) })
        box.addView(row)

        val line = View(this)
        line.setBackgroundColor(0x33888888)
        box.addView(line, LinearLayout.LayoutParams(MATCH, dp(1)))
        return box
    }

    private fun confirmDelete(b: Book) {
        AlertDialog.Builder(this)
            .setTitle("Удалить книгу?")
            .setMessage(b.title)
            .setPositiveButton("Удалить") { _, _ ->
                if (PlayerService.instance?.book?.id == b.id) PlayerService.send(this, PlayerService.A_STOP)
                if (DownloadService.currentId == b.id) DownloadService.cancelId = b.id
                Store.delete(b)
                if (prefs().getString("last", null) == b.id) prefs().edit().remove("last").apply()
                idleBook = null
                refreshShelf(true)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // ---------- панель плеера ----------

    /** Команда плееру. Если плеер ещё не запущен — сначала открываем последнюю книгу. */
    private fun control(action: String, fill: (android.content.Intent) -> Unit = {}) {
        val svc = PlayerService.instance
        if (svc?.book == null) {
            val b = idleBook ?: return
            PlayerService.send(this, PlayerService.A_PLAY) {
                it.putExtra("id", b.id)
                it.putExtra("index", -1)
            }
            return
        }
        PlayerService.send(this, action, fill)
    }

    private fun updatePlayer() {
        val svc = PlayerService.instance
        val live = svc?.book
        val b: Book?
        val index: Int
        val pos: Int
        val dur: Int
        val playing: Boolean
        val speed: Float
        if (svc != null && live != null) {
            idleBook = null
            idlePos = null
            b = live
            index = svc.index
            pos = svc.position()
            dur = svc.duration()
            playing = svc.isPlaying()
            speed = svc.speed
        } else {
            if (idleBook == null) {
                val id = prefs().getString("last", null)
                idleBook = if (id != null) Store.load(this, id) else null
                idlePos = idleBook?.loadPos()
            }
            b = idleBook
            val p = idlePos
            index = p?.index ?: 0
            pos = p?.ms ?: 0
            dur = 0
            playing = false
            speed = p?.speed ?: 1.0f
        }
        if (b == null || b.tracks.isEmpty()) {
            playerBox.visibility = View.GONE
            return
        }
        playerBox.visibility = View.VISIBLE
        tvBook.text = b.title
        val ct = b.tracks.getOrNull(index)?.title ?: ""
        tvChapter.text = "${index + 1}/${b.tracks.size} · " + (if (ct.isNotBlank()) ct else "Глава ${index + 1}")
        btnPlay.text = if (playing) "⏸" else "▶"
        btnSpeed.text = speedText(speed)
        seek.isEnabled = dur > 0
        if (!seeking) {
            seek.max = if (dur > 0) dur else 1
            seek.progress = if (dur > 0) pos.coerceIn(0, dur) else 0
            tvPos.text = time(pos)
        }
        tvDur.text = if (dur > 0) time(dur) else "—"
        updateTotal(b, index, pos)

        val sleepText = when {
            svc == null -> "Сон"
            svc.sleepChapter -> "Сон: глава"
            svc.sleepAt > 0 -> {
                val left = (svc.sleepAt - SystemClock.elapsedRealtime()) / 60000 + 1
                "Сон: $left мин"
            }
            else -> "Сон"
        }
        btnSleep.text = sleepText
    }

    // Длительности глав кэшируются в durs.json (имя файла -> мс); считаем в фоне
    private fun updateTotal(b: Book, index: Int, pos: Int) {
        val f = File(b.dir, "durs.json")
        val cache = HashMap<String, Int>()
        try {
            if (f.exists()) {
                val o = JSONObject(f.readText())
                for (k in o.keys()) cache[k] = o.optInt(k, 0)
            }
        } catch (e: Exception) {
        }
        val missing = b.tracks.indices.filter { b.isDone(it) && (cache[b.tracks[it].file] ?: 0) <= 0 }
        if (missing.isNotEmpty() && durBusy.add(b.id)) {
            Thread {
                try {
                    val r = android.media.MediaMetadataRetriever()
                    for (i in missing) {
                        try {
                            r.setDataSource(b.trackFile(i).absolutePath)
                            val d = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: 0
                            if (d > 0) cache[b.tracks[i].file] = d
                        } catch (e: Exception) {
                        }
                    }
                    r.release()
                    val o = JSONObject()
                    for ((k, v) in cache) o.put(k, v)
                    Store.writeAtomic(f, o.toString())
                } catch (e: Exception) {
                } finally {
                    durBusy.remove(b.id)
                }
                runOnUiThread { updatePlayer() }
            }.start()
        }
        var total = 0L
        var before = 0L
        var unknown = 0
        for (i in b.tracks.indices) {
            val d = cache[b.tracks[i].file] ?: 0
            if (d <= 0) unknown++
            total += d
            if (i < index) before += d
        }
        if (total <= 0) {
            tvTotal.text = "Считаю длину книги…"
            totalBar.progress = 0
            return
        }
        val heard = (before + pos).coerceAtMost(total)
        val pct = (heard * 100 / total).toInt()
        totalBar.progress = (heard * 1000 / total).toInt()
        val tilde = if (unknown > 0) "~" else ""
        tvTotal.text = "Прослушано ${time(heard.toInt())} из $tilde${time(total.toInt())} · осталось ${time((total - heard).toInt())} · $pct%"
    }

    private fun speedText(s: Float): String {
        val x = Math.round(s * 100)
        return if (x % 100 == 0) "${x / 100}×" else "${x / 100},${(x % 100).toString().padStart(2, '0').trimEnd('0')}×"
    }

    private fun askSpeed() {
        val values = floatArrayOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
        val names = Array(values.size) { speedText(values[it]) }
        AlertDialog.Builder(this)
            .setTitle("Скорость")
            .setItems(names) { _, which ->
                val v = values[which]
                if (PlayerService.instance?.book != null) {
                    PlayerService.send(this, PlayerService.A_SPEED) { it.putExtra("speed", v) }
                } else {
                    toast("Сначала запустите книгу")
                }
            }
            .show()
    }

    private fun askSleep() {
        if (PlayerService.instance?.book == null) {
            toast("Сначала запустите книгу")
            return
        }
        val mins = intArrayOf(0, 15, 30, 45, 60, -1)
        val names = arrayOf("Выключить", "15 минут", "30 минут", "45 минут", "60 минут", "До конца главы")
        AlertDialog.Builder(this)
            .setTitle("Таймер сна")
            .setItems(names) { _, which ->
                val m = mins[which]
                PlayerService.send(this, PlayerService.A_SLEEP) { it.putExtra("min", m) }
            }
            .show()
    }

    private fun askChapter() {
        val b = PlayerService.instance?.book ?: idleBook ?: return
        val names = Array(b.tracks.size) { i ->
            val t = b.tracks[i].title
            (if (b.isDone(i)) "" else "⏳ ") + (i + 1) + ". " + (if (t.isNotBlank()) t else "Глава ${i + 1}")
        }
        AlertDialog.Builder(this)
            .setTitle(b.title)
            .setItems(names) { _, which ->
                if (!b.isDone(which)) {
                    toast("Эта глава ещё не скачана")
                } else {
                    PlayerService.send(this, PlayerService.A_PLAY) {
                        it.putExtra("id", b.id)
                        it.putExtra("index", which)
                    }
                }
            }
            .show()
    }

    private fun time(ms: Int): String {
        val s = ms / 1000
        val hh = s / 3600
        val mm = (s % 3600) / 60
        val ss = s % 60
        return if (hh > 0) String.format("%d:%02d:%02d", hh, mm, ss) else String.format("%d:%02d", mm, ss)
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }
}
