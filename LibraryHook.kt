package com.kvu.offline

import android.content.Context
import android.media.MediaMetadataRetriever
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.util.concurrent.Executors

/**
 * Связь с «Виртуальной библиотекой» (сервер с кабинетами прочитанных книг).
 *
 *  - начали слушать книгу → событие started: книга ложится на читальный стол («читаю сейчас»);
 *  - дослушали последнюю главу → finished: книга встаёт в шкаф с датой;
 *  - без сети события копятся в очереди и уходят при следующей возможности.
 *
 * Отметки «уже отправлено» лежат в папке книги (lib.json), поэтому повторов нет.
 */
object LibraryHook {
    private const val PREFS = "library"
    private val io = Executors.newSingleThreadExecutor()

    @Volatile var lastError: String? = null
    @Volatile var lastOk: String? = null
    @Volatile var owner: String? = null
    private val sentStart = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun url(ctx: Context): String = prefs(ctx).getString("url", "") ?: ""
    fun token(ctx: Context): String = prefs(ctx).getString("token", "") ?: ""
    fun configured(ctx: Context): Boolean = url(ctx).isNotBlank() && token(ctx).isNotBlank()
    fun queued(ctx: Context): Int = try { JSONArray(prefs(ctx).getString("queue", "[]")).length() } catch (e: Exception) { 0 }

    fun save(ctx: Context, url: String, token: String) {
        var u = url.trim().trimEnd('/')
        if (u.isNotEmpty() && !u.startsWith("http")) u = "http://$u"
        prefs(ctx).edit().putString("url", u).putString("token", token.trim()).apply()
        lastError = null
        owner = null
    }

    // ---------- название и автор ----------

    /** «Эрнест Хемингуэй - Старик и море (читает …)» → автор и название. */
    fun split(raw: String): Pair<String, String> {
        var t = raw.trim()
        t = t.replace(Regex("\\s*\\((читает|читают|чтец|исп\\.?)[^)]*\\)", RegexOption.IGNORE_CASE), "")
        t = t.replace(Regex("\\s*[,;]?\\s*(читает|читают)\\s+.*$", RegexOption.IGNORE_CASE), "")
        val parts = t.split(Regex("\\s+[-—–]\\s+"), limit = 2)
        return if (parts.size == 2) Pair(parts[0].trim(), parts[1].trim()) else Pair("", t.trim())
    }

    // ---------- события ----------

    private fun state(b: Book): JSONObject = try {
        JSONObject(File(b.dir, "lib.json").readText())
    } catch (e: Exception) {
        JSONObject()
    }

    private fun saveState(b: Book, o: JSONObject) {
        try { Store.writeAtomic(File(b.dir, "lib.json"), o.toString()) } catch (e: Exception) {}
    }

    /** Длительность скачанных глав, секунды (считается один раз и запоминается). */
    private fun durationSec(b: Book, st: JSONObject): Long {
        val cached = st.optLong("durationSec", 0)
        if (cached > 0) return cached
        var ms = 0L
        val r = MediaMetadataRetriever()
        try {
            for (i in b.tracks.indices) {
                if (!b.isDone(i)) continue
                try {
                    r.setDataSource(b.trackFile(i).absolutePath)
                    ms += r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                } catch (e: Exception) {}
            }
        } finally {
            try { r.release() } catch (e: Exception) {}
        }
        val s = ms / 1000
        if (s > 0) st.put("durationSec", s)
        return s
    }

    private fun event(type: String, b: Book, st: JSONObject, started: String, finished: String?): JSONObject {
        val (author, title) = split(b.title)
        val o = JSONObject()
            .put("event", type)
            .put("bookId", b.id)
            .put("url", b.page)
            .put("title", title.ifEmpty { b.title })
            .put("author", author)
            .put("startedAt", started)
        val d = durationSec(b, st)
        if (d > 0) o.put("durationSec", d)
        if (finished != null) o.put("finishedAt", finished)
        return o
    }

    /** Вызывается плеером каждую секунду воспроизведения: отправляет started один раз на книгу. */
    fun onTick(ctx: Context, b: Book) {
        if (!configured(ctx) || !sentStart.add(b.id)) return
        val app = ctx.applicationContext
        io.execute {
            val st = state(b)
            if (st.optBoolean("started")) return@execute
            val today = LocalDate.now().toString()
            enqueue(app, event("started", b, st, firstDay(b) ?: today, null))
            st.put("started", true).put("startedAt", firstDay(b) ?: today)
            saveState(b, st)
            flushNow(app)
        }
    }

    /** Последняя глава дослушана. */
    fun onFinished(ctx: Context, b: Book) {
        if (!configured(ctx)) return
        val app = ctx.applicationContext
        io.execute {
            val st = state(b)
            if (st.optBoolean("finished")) return@execute
            val today = LocalDate.now().toString()
            val started = st.optString("startedAt", "").ifEmpty { firstDay(b) ?: today }
            enqueue(app, event("finished", b, st, started, today))
            st.put("started", true).put("startedAt", started).put("finished", true)
            saveState(b, st)
            flushNow(app)
        }
    }

    /** «Отправить полку»: все книги, которые уже начинали слушать, уходят в библиотеку на стол. */
    fun sendShelf(ctx: Context, done: (Int) -> Unit) {
        val app = ctx.applicationContext
        io.execute {
            var n = 0
            for (b in Store.all(app)) {
                val st = state(b)
                if (st.optBoolean("started")) continue
                val first = firstDay(b) ?: continue        // ни разу не слушали — пропускаем
                enqueue(app, event("started", b, st, first, null))
                st.put("started", true).put("startedAt", first)
                saveState(b, st)
                n++
            }
            flushNow(app)
            done(n)
        }
    }

    /** Первый день прослушивания — из учёта календаря (cal.json) или по позиции в книге. */
    private fun firstDay(b: Book): String? {
        try {
            val f = File(b.dir, "cal.json")
            if (f.exists()) JSONObject(f.readText()).optString("first", "").takeIf { it.isNotEmpty() }?.let { return it }
        } catch (e: Exception) {}
        val pos = File(b.dir, "pos.json")
        return if (pos.exists()) java.time.Instant.ofEpochMilli(pos.lastModified())
            .atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString() else null
    }

    // ---------- очередь и отправка ----------

    @Synchronized
    private fun enqueue(ctx: Context, ev: JSONObject) {
        val p = prefs(ctx)
        val q = try { JSONArray(p.getString("queue", "[]")) } catch (e: Exception) { JSONArray() }
        q.put(ev)
        p.edit().putString("queue", q.toString()).apply()
    }

    fun flush(ctx: Context) {
        if (!configured(ctx) || queued(ctx) == 0) return
        val app = ctx.applicationContext
        io.execute { flushNow(app) }
    }

    private fun flushNow(ctx: Context) {
        if (!configured(ctx)) return
        val p = prefs(ctx)
        val q = synchronized(this) { try { JSONArray(p.getString("queue", "[]")) } catch (e: Exception) { JSONArray() } }
        if (q.length() == 0) return
        try {
            val (code, body) = request(ctx, "POST", "/api/hooks/audiopolka", q.toString())
            if (code in 200..299 || code == 422) {
                synchronized(this) {
                    val now = try { JSONArray(p.getString("queue", "[]")) } catch (e: Exception) { JSONArray() }
                    val rest = JSONArray()
                    for (i in q.length() until now.length()) rest.put(now.get(i))
                    p.edit().putString("queue", rest.toString()).apply()
                }
                if (code == 422) lastError = "сервер не принял часть событий: " + body.take(120)
                else {
                    lastError = null
                    lastOk = String.format("%02d:%02d", java.time.LocalTime.now().hour, java.time.LocalTime.now().minute) +
                        " — отправлено событий: ${q.length()}"
                }
            } else if (code == 401) {
                lastError = "токен не подходит — создайте новый в кабинете библиотеки"
            } else {
                lastError = "сервер ответил $code, повторю позже"
            }
        } catch (e: Exception) {
            lastError = "нет связи с библиотекой, события ждут в очереди"
        }
    }

    /** Проверка адреса и токена из настроек. */
    fun test(ctx: Context, callback: (Boolean, String) -> Unit) {
        val app = ctx.applicationContext
        io.execute {
            try {
                val (code, body) = request(app, "GET", "/api/hooks/ping", null)
                if (code == 200) {
                    owner = JSONObject(body).optString("user")
                    lastError = null
                    flushNow(app)
                    callback(true, "Подключено: библиотека «${owner}»")
                } else if (code == 401) callback(false, "Токен не подходит")
                else callback(false, "Сервер ответил $code")
            } catch (e: Exception) {
                callback(false, "Нет связи: " + (e.message ?: "сервер недоступен"))
            }
        }
    }

    private fun request(ctx: Context, method: String, path: String, body: String?): Pair<Int, String> {
        val conn = URL(url(ctx) + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 10_000
        conn.readTimeout = 20_000
        conn.setRequestProperty("Authorization", "Bearer " + token(ctx))
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        val text = (if (code < 400) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        return code to text
    }
}
