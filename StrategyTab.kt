package com.kvu.offline

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Html
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.Executors

/**
 * Вкладка «Стратегия»: стратегии чтения из журнала «Виртуальной библиотеки».
 *
 *  - запрос к Claude прямо из приложения — ответ показывается здесь и записывается в журнал библиотеки;
 *  - нажатие на книгу — приложение само ищет её страницу на «Книге в ухе» и предлагает выбрать нужную;
 *  - выбранная страница открывается в «Добавить книгу»: дальше как обычно — файлы, «Скачать выбранные», «Моя полка».
 */
class StrategyTab(
    private val act: Activity,
    private val searchHolder: FrameLayout,
    private val openPage: (String) -> Unit,
    private val openSettings: () -> Unit
) {
    val view = ScrollView(act)
    private val box = LinearLayout(act)
    private val h = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var topicInput: EditText
    private lateinit var genBtn: Button
    private lateinit var genStatus: TextView
    private val listBox = LinearLayout(act)
    private var data: JSONArray = JSONArray()
    private var claude = false
    private var open = HashSet<Int>()
    private var textOpen = HashSet<Int>()
    private var busy = false
    private var loaded = false
    private var searchView: WebView? = null
    private var searchToken = 0
    private var dialog: AlertDialog? = null

    private fun dp(v: Int): Int = (v * act.resources.displayMetrics.density).toInt()

    private fun label(text: CharSequence, sp: Float, bold: Boolean): TextView {
        val t = TextView(act)
        t.text = text
        t.textSize = sp
        if (bold) t.setTypeface(t.typeface, Typeface.BOLD)
        return t
    }

    private fun button(text: String, onClick: () -> Unit): Button {
        val b = Button(act)
        b.text = text
        b.isAllCaps = false
        b.setOnClickListener { onClick() }
        return b
    }

    init {
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(12), dp(10), dp(12), dp(16))
        view.addView(box, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))

        box.addView(label("Новая стратегия чтения", 15f, true))
        topicInput = EditText(act)
        topicInput.hint = "Что хочется прочитать? Например: русская эмиграция — проза и мемуары, на полгода"
        topicInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        topicInput.minLines = 2
        topicInput.maxLines = 6
        box.addView(topicInput, LinearLayout.LayoutParams(-1, -2))
        genBtn = button("Составить с Claude") { generate() }
        box.addView(genBtn, LinearLayout.LayoutParams(-1, -2))
        genStatus = label("", 13f, false)
        genStatus.setPadding(0, dp(4), 0, dp(8))
        box.addView(genStatus)

        val row = LinearLayout(act)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        val title = label("Журнал", 17f, true)
        row.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(button("Обновить") { load() })
        box.addView(row, LinearLayout.LayoutParams(-1, -2))
        listBox.orientation = LinearLayout.VERTICAL
        box.addView(listBox, LinearLayout.LayoutParams(-1, -2))
    }

    /** Вызывается при открытии вкладки. */
    fun onShow() {
        if (!loaded) load()
    }

    fun dispose() {
        searchToken++
        disposeSearch()
    }

    // ---------- журнал ----------

    fun load() {
        if (!LibraryHook.configured(act)) {
            listBox.removeAllViews()
            listBox.addView(label("Подключите «Виртуальную библиотеку» в настройках (⚙ → «Адрес и токен») — стратегии хранятся в её журнале.", 14f, false))
            listBox.addView(button("Открыть настройки") { openSettings() })
            genBtn.isEnabled = false
            return
        }
        genBtn.isEnabled = !busy
        if (data.length() == 0) {
            listBox.removeAllViews()
            listBox.addView(label("Загружаю журнал…", 14f, false))
        }
        val app = act.applicationContext
        io.execute {
            try {
                val o = LibraryHook.strategies(app)
                h.post {
                    loaded = true
                    data = o.optJSONArray("strategies") ?: JSONArray()
                    claude = o.optBoolean("claude", false)
                    if (!busy) genStatus.text = if (claude) "" else "На сервере библиотеки не задан ключ ИИ (VL_AI_API_KEY) — составить новую стратегию пока нельзя."
                    if (open.isEmpty() && data.length() > 0) open.add(data.getJSONObject(0).optInt("id"))
                    render()
                }
            } catch (e: Exception) {
                h.post {
                    listBox.removeAllViews()
                    listBox.addView(label("Не удалось загрузить журнал: ${e.message}", 14f, false))
                }
            }
        }
    }

    private fun generate() {
        val topic = topicInput.text.toString().trim()
        if (topic.length < 3) {
            genStatus.text = "Опишите, какую стратегию составить."
            return
        }
        if (busy) return
        busy = true
        genBtn.isEnabled = false
        topicInput.isEnabled = false
        genStatus.text = "Claude составляет стратегию… обычно 1–2 минуты. Можно переключиться на другую вкладку."
        val app = act.applicationContext
        io.execute {
            try {
                val st = LibraryHook.generateStrategy(app, topic)
                h.post {
                    busy = false
                    topicInput.isEnabled = true
                    topicInput.setText("")
                    genBtn.isEnabled = true
                    genStatus.text = "Готово: «${st.optString("title")}» записана в журнал библиотеки."
                    val id = st.optInt("id")
                    open.clear(); open.add(id); textOpen.add(id)
                    val arr = JSONArray().put(st)
                    for (i in 0 until data.length()) if (data.getJSONObject(i).optInt("id") != id) arr.put(data.get(i))
                    data = arr
                    render()
                    view.post { view.smoothScrollTo(0, listBox.top) }
                }
            } catch (e: Exception) {
                h.post {
                    busy = false
                    topicInput.isEnabled = true
                    genBtn.isEnabled = true
                    genStatus.text = "Не получилось: ${e.message}"
                }
            }
        }
    }

    private fun render() {
        listBox.removeAllViews()
        if (data.length() == 0) {
            listBox.addView(label("В журнале пока нет стратегий. Составьте первую — она появится и здесь, и в библиотеке на столе.", 14f, false))
            return
        }
        for (i in 0 until data.length()) {
            val st = data.getJSONObject(i)
            val id = st.optInt("id")
            val isOpen = open.contains(id)
            val head = label("${if (isOpen) "▾" else "▸"} ${st.optString("title")}", 16f, true)
            head.setPadding(0, dp(14), 0, 0)
            head.setOnClickListener { if (!open.add(id)) open.remove(id); render() }
            listBox.addView(head)
            val sub = label("прочитано ${st.optInt("read")} из ${st.optInt("total")}", 12f, false)
            sub.alpha = 0.7f
            listBox.addView(sub)
            if (!isOpen) continue

            val md = st.optString("contentMd")
            if (md.isNotBlank()) {
                val tOpen = textOpen.contains(id)
                val tb = button(if (tOpen) "Скрыть текст стратегии" else "Показать текст стратегии") {
                    if (!textOpen.add(id)) textOpen.remove(id); render()
                }
                listBox.addView(tb, LinearLayout.LayoutParams(-1, -2))
                if (tOpen) {
                    val tv = label(mdToText(md), 14f, false)
                    tv.setLineSpacing(0f, 1.15f)
                    tv.setTextIsSelectable(true)
                    tv.setPadding(dp(4), dp(4), dp(4), dp(10))
                    listBox.addView(tv)
                }
            }
            val books = st.optJSONArray("books") ?: JSONArray()
            var stage = "\u0000"
            for (k in 0 until books.length()) {
                val b = books.getJSONObject(k)
                val s = b.optString("stage")
                if (s != stage) {
                    stage = s
                    if (s.isNotBlank()) {
                        val sl = label(s.uppercase(), 11f, true)
                        sl.setPadding(0, dp(10), 0, dp(2))
                        sl.alpha = 0.65f
                        listBox.addView(sl)
                    }
                }
                listBox.addView(bookRow(b))
            }
        }
    }

    private fun bookRow(b: JSONObject): View {
        val state = b.optString("state")
        val mark = when (state) {
            "read" -> "✓ "
            "reading" -> "▶ "
            "found" -> "🎧 "
            else -> "○ "
        }
        val author = b.optString("author")
        val t = TextView(act)
        val html = "$mark<b>${TextUtils.htmlEncode(b.optString("title"))}</b>" +
            (if (author.isNotBlank()) " — ${TextUtils.htmlEncode(author)}" else "") +
            (if (b.optString("note").isNotBlank()) "<br><small>${TextUtils.htmlEncode(b.optString("note"))}</small>" else "")
        t.text = fromHtml(html)
        t.textSize = 15f
        t.setPadding(dp(2), dp(8), dp(2), dp(8))
        if (state == "read") t.alpha = 0.55f
        t.setOnClickListener { findAudio(b) }
        return t
    }

    private fun fromHtml(s: String): CharSequence =
        if (Build.VERSION.SDK_INT >= 24) Html.fromHtml(s, Html.FROM_HTML_MODE_COMPACT) else @Suppress("DEPRECATION") Html.fromHtml(s)

    /** Markdown стратегии → форматированный текст: заголовки, списки, жирный. */
    private fun mdToText(md: String): CharSequence {
        val sb = StringBuilder()
        for (raw in md.replace("\r", "").split("\n")) {
            val line = raw.trimEnd()
            var x = TextUtils.htmlEncode(line.trim())
            x = x.replace(Regex("\\*\\*(.+?)\\*\\*"), "<b>$1</b>")
            when {
                line.isBlank() -> sb.append("<br>")
                line.startsWith("#") -> {
                    val txt = x.trimStart('#').trim()
                    sb.append("<br><b><big>").append(txt).append("</big></b><br>")
                }
                Regex("^\\s*[-*]\\s+\\[[xX]\\]").containsMatchIn(line) -> sb.append("☑ ").append(x.replace(Regex("^[-*]\\s+\\[[xX]\\]\\s*"), "")).append("<br>")
                Regex("^\\s*[-*]\\s+\\[ \\]").containsMatchIn(line) -> sb.append("☐ ").append(x.replace(Regex("^[-*]\\s+\\[ \\]\\s*"), "")).append("<br>")
                Regex("^\\s*[-*]\\s+").containsMatchIn(line) -> sb.append("• ").append(x.replace(Regex("^[-*]\\s+"), "")).append("<br>")
                Regex("^\\s*\\|[\\s:|-]+\\|\\s*$").matches(line) -> {}
                line.trim().startsWith("|") -> sb.append(x.trim('|').replace("|", " · ")).append("<br>")
                else -> sb.append(x).append("<br>")
            }
        }
        return fromHtml(sb.toString())
    }

    // ---------- поиск аудиокниги на «Книге в ухе» ----------

    private fun disposeSearch() {
        val w = searchView ?: return
        searchView = null
        h.post {
            try {
                w.stopLoading()
                searchHolder.removeView(w)
                w.destroy()
            } catch (e: Exception) {
            }
        }
    }

    private fun findAudio(b: JSONObject) {
        val found = b.optString("audioUrl")
        val title = b.optString("title")
        val author = b.optString("author")
        if (found.startsWith("http")) {
            AlertDialog.Builder(act)
                .setTitle(title)
                .setMessage("Страница аудиокниги уже найдена:\n$found")
                .setPositiveButton("Открыть и выбрать файлы") { _, _ -> openPage(found) }
                .setNeutralButton("Искать заново") { _, _ -> search(b, true) }
                .setNegativeButton("Отмена", null)
                .show()
            return
        }
        search(b, true)
    }

    private fun queryOf(b: JSONObject, withAuthor: Boolean): String {
        val surname = b.optString("author").split(Regex("[\\s,]+")).lastOrNull { it.length > 1 } ?: ""
        return if (withAuthor && surname.isNotBlank()) "${b.optString("title")} $surname" else b.optString("title")
    }

    private fun search(b: JSONObject, withAuthor: Boolean) {
        searchToken++
        val token = searchToken
        disposeSearch()
        val q = queryOf(b, withAuthor)
        val url = "https://knigavuhe.org/search/?q=" + Uri.encode(q)
        dialog?.dismiss()
        dialog = AlertDialog.Builder(act)
            .setTitle(b.optString("title"))
            .setMessage("Ищу аудиокнигу на «Книге в ухе»…\n«$q»")
            .setNegativeButton("Отмена") { _, _ -> searchToken++; disposeSearch() }
            .show()

        val w = WebView(act)
        val s = w.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.blockNetworkImage = true
        CookieManager.getInstance().setAcceptCookie(true)
        var started = false
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val scheme = request?.url?.scheme ?: ""
                return !(scheme == "http" || scheme == "https")
            }

            override fun onPageFinished(view: WebView?, pageUrl: String?) {
                if (started || token != searchToken) return
                started = true
                h.postDelayed({ collect(token, b, withAuthor, url, 1) }, 700)
            }
        }
        searchView = w
        searchHolder.addView(w, FrameLayout.LayoutParams(1, 1))
        w.loadUrl(url)
        h.postDelayed({ if (token == searchToken && !started) { started = true; collect(token, b, withAuthor, url, 3) } }, 25000)
    }

    private val collectJs = """
        (function(){
          var out=[], seen={};
          var as=document.querySelectorAll('a[href*="/book/"]');
          for(var i=0;i<as.length;i++){
            var a=as[i], href=a.href.split('#')[0].split('?')[0];
            if(!/\/book\/[^\/]+\/?$/.test(href)) continue;
            var t=(a.textContent||'').replace(/\s+/g,' ').trim();
            var box=a.closest('[class*="bookkitem"],[class*="book_item"],[class*="bookitem"],[class*="book-item"],li,article')||a.parentElement;
            var meta=box?(box.innerText||'').replace(/\s+/g,' ').trim():'';
            if(seen[href]!==undefined){ var o=out[seen[href]]; if(t.length>o.title.length) o.title=t; if(meta.length>o.meta.length) o.meta=meta; continue; }
            if(!t && !meta) continue;
            seen[href]=out.length; out.push({url:href,title:t,meta:meta.slice(0,220)});
          }
          return JSON.stringify(out.filter(function(o){return o.title.length>1}).slice(0,15));
        })()
    """.trimIndent()

    private fun collect(token: Int, b: JSONObject, withAuthor: Boolean, page: String, n: Int) {
        if (token != searchToken) return
        val w = searchView ?: return
        w.evaluateJavascript(collectJs) { res ->
            if (token != searchToken) return@evaluateJavascript
            val list = parse(res)
            when {
                list.isNotEmpty() -> { disposeSearch(); choose(b, list) }
                n < 3 -> h.postDelayed({ collect(token, b, withAuthor, page, n + 1) }, 1500)
                withAuthor -> search(b, false)        // с фамилией не нашлось — ищем только по названию
                else -> { disposeSearch(); notFound(b, page) }
            }
        }
    }

    private fun parse(res: String?): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        try {
            val inner = JSONTokener(res ?: "null").nextValue()
            val arr = JSONArray(if (inner is String) inner else "[]")
            for (i in 0 until arr.length()) out.add(arr.getJSONObject(i))
        } catch (e: Exception) {
        }
        return out
    }

    private fun choose(b: JSONObject, list: List<JSONObject>) {
        dialog?.dismiss()
        val surname = b.optString("author").split(Regex("[\\s,]+")).lastOrNull { it.length > 2 }?.lowercase() ?: ""
        // сначала — где совпадает автор
        val sorted = list.sortedByDescending { if (surname.isNotBlank() && it.optString("meta").lowercase().contains(surname)) 1 else 0 }
        val items = sorted.map { o ->
            val meta = o.optString("meta").replace(o.optString("title"), "").trim(' ', '·', '-', '—')
            fromHtml("<b>${TextUtils.htmlEncode(o.optString("title"))}</b>" +
                if (meta.isNotBlank()) "<br><small>${TextUtils.htmlEncode(meta.take(140))}</small>" else "")
        }.toTypedArray()
        dialog = AlertDialog.Builder(act)
            .setTitle("Какая аудиокнига? — ${b.optString("title")}")
            .setItems(items) { _, which ->
                val url = sorted[which].optString("url")
                LibraryHook.strategyFound(act, b.optInt("id"), url)
                b.put("audioUrl", url)
                if (b.optString("state") == "todo" || b.optString("state") == "queued") b.put("state", "found")
                render()
                openPage(url)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun notFound(b: JSONObject, page: String) {
        dialog?.dismiss()
        dialog = AlertDialog.Builder(act)
            .setTitle(b.optString("title"))
            .setMessage("На «Книге в ухе» не нашлось. Можно открыть поиск в браузере и поделиться найденной страницей с «Аудиополкой».")
            .setPositiveButton("Открыть в браузере") { _, _ ->
                try { act.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(page))) } catch (e: Exception) {}
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }
}
