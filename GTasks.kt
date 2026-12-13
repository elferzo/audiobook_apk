package com.kvu.offline

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.Base64

/**
 * Ежедневная задача «Читать N минут» в Google Tasks.
 *
 * Вход — через браузер: приложение открывает страницу Google, а ответ принимает на локальном
 * адресе 127.0.0.1 (так же работают настольные программы). Нужен ключ типа «Приложение для ПК»
 * (client_id и client_secret) из вашего проекта в Google Cloud. Пароль приложение не видит.
 *
 * Задача ставится утром в выбранное время (будильник), а если телефон был без сети —
 * повторяется через 30 минут, при открытии приложения и при первом прослушивании за день.
 */
object GTasks {

    @Volatile var lastError: String? = null

    const val ACTION_MORNING = "com.kvu.offline.MORNING"

    private const val SCOPE = "https://www.googleapis.com/auth/tasks"
    private const val AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
    private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
    private const val LISTS = "https://tasks.googleapis.com/tasks/v1/users/@me/lists"
    private const val LIST_TITLE = "T"      // задача кладётся в список с таким названием (латинская T)

    private fun tasksUrl(listId: String) = "https://tasks.googleapis.com/tasks/v1/lists/$listId/tasks"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("gtasks", Context.MODE_PRIVATE)

    // ---------- состояние ----------

    fun hasKey(ctx: Context): Boolean {
        val p = prefs(ctx)
        return !p.getString("clientId", "").isNullOrEmpty() && !p.getString("clientSecret", "").isNullOrEmpty()
    }

    /** Задачу ведёт сервер библиотеки, а не телефон. */
    fun serverMode(ctx: Context): Boolean = LibraryHook.tasksViaServer(ctx)

    fun connected(ctx: Context): Boolean = !prefs(ctx).getString("refresh", "").isNullOrEmpty()

    fun hour(ctx: Context): Int = prefs(ctx).getInt("hour", 7)
    fun minute(ctx: Context): Int = prefs(ctx).getInt("minute", 0)

    fun todayTaskCreated(ctx: Context): Boolean {
        val p = prefs(ctx)
        return p.getString("taskDay", "") == LocalDate.now().toString() && !p.getString("taskId", "").isNullOrEmpty()
    }

    fun setTime(ctx: Context, h: Int, m: Int) {
        prefs(ctx).edit().putInt("hour", h).putInt("minute", m).apply()
        reschedule(ctx)
    }

    // ---------- чистые функции (проверяются тестами) ----------

    /** Принимает credentials.json, token.json или «client_id client_secret». Возвращает [id, secret, refresh] или null. */
    fun parseKey(raw: String): Array<String>? {
        val t = raw.trim()
        var id = ""
        var secret = ""
        var refresh = ""
        if (t.startsWith("{")) {
            try {
                val o = JSONObject(t)
                val c = o.optJSONObject("installed") ?: o.optJSONObject("web") ?: o
                id = c.optString("client_id")
                secret = c.optString("client_secret")
                refresh = c.optString("refresh_token")
            } catch (e: Exception) {
                return null
            }
        } else {
            val parts = t.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (parts.size >= 2) {
                id = parts[0]
                secret = parts[1]
            }
        }
        if (id.isEmpty() || secret.isEmpty()) return null
        return arrayOf(id, secret, refresh)
    }

    fun pkceChallenge(verifier: String): String =
        Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    private fun randomUrlSafe(bytes: Int): String {
        val b = ByteArray(bytes)
        SecureRandom().nextBytes(b)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    }

    fun minutesWord(n: Int): String {
        val m100 = n % 100
        val m10 = n % 10
        return when {
            m100 in 11..14 -> "минут"
            m10 == 1 -> "минуту"
            m10 in 2..4 -> "минуты"
            else -> "минут"
        }
    }

    fun taskTitle(goal: Int): String = "читать $goal " + minutesWord(goal)

    fun nextMorningMillis(hour: Int, minute: Int, now: ZonedDateTime): Long {
        var t = now.toLocalDate().atTime(hour, minute).atZone(now.zone)
        if (!t.isAfter(now)) t = t.plusDays(1)
        return t.toInstant().toEpochMilli()
    }

    // ---------- ключ и вход ----------

    /** Сохраняет ключ. Если вставлен token.json с refresh_token — вход выполнять не нужно. */
    fun saveKey(ctx: Context, raw: String): Boolean {
        val k = parseKey(raw) ?: return false
        val p = prefs(ctx)
        val e = p.edit()
        if (p.getString("clientId", "") != k[0]) e.remove("refresh").remove("access").remove("expiry")
        e.putString("clientId", k[0]).putString("clientSecret", k[1])
        if (k[2].isNotEmpty()) e.putString("refresh", k[2]).remove("access").remove("expiry")
        e.apply()
        lastError = null
        if (k[2].isNotEmpty()) {
            reschedule(ctx)
            ensureTodayAsync(ctx)
        }
        return true
    }

    fun logout(ctx: Context) {
        prefs(ctx).edit().remove("refresh").remove("access").remove("expiry").apply()
        lastError = null
        cancelAlarm(ctx.applicationContext)
    }

    /**
     * Открывает страницу входа Google в браузере и ждёт ответ на локальном адресе.
     * done вызывается из фонового потока: null — успех, иначе текст ошибки.
     */
    fun login(ctx: Context, done: (String?) -> Unit) {
        val p = prefs(ctx)
        val clientId = p.getString("clientId", "") ?: ""
        val secret = p.getString("clientSecret", "") ?: ""
        if (clientId.isEmpty() || secret.isEmpty()) {
            done("Сначала введите ключ Google")
            return
        }
        val app = ctx.applicationContext
        val verifier = randomUrlSafe(48)
        val state = randomUrlSafe(16)
        val server = try {
            ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        } catch (e: Exception) {
            done("Не удалось подготовить вход: ${e.message}")
            return
        }
        val redirect = "http://127.0.0.1:" + server.localPort
        val url = Uri.parse(AUTH_URL).buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_uri", redirect)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", SCOPE)
            .appendQueryParameter("access_type", "offline")
            .appendQueryParameter("prompt", "consent")
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", pkceChallenge(verifier))
            .appendQueryParameter("code_challenge_method", "S256")
            .build()
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            server.close()
            done("Не удалось открыть браузер: ${e.message}")
            return
        }

        Thread {
            var err: String? = null
            try {
                val deadline = System.currentTimeMillis() + 5 * 60 * 1000L
                var code: String? = null
                var oauthError: String? = null
                while (code == null && oauthError == null) {
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0) throw IOException("время ожидания входа истекло, попробуйте ещё раз")
                    server.soTimeout = left.toInt()
                    val s = try {
                        server.accept()
                    } catch (e: SocketTimeoutException) {
                        throw IOException("время ожидания входа истекло, попробуйте ещё раз")
                    }
                    try {
                        s.soTimeout = 5000
                        val line = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1)).readLine() ?: ""
                        val path = Regex("^GET\\s+(\\S+)").find(line)?.groupValues?.get(1)
                        val u = if (path != null) Uri.parse("http://127.0.0.1$path") else null
                        val c = u?.getQueryParameter("code")
                        val e = u?.getQueryParameter("error")
                        if (u == null || (c == null && e == null)) {
                            reply(s, 404, "<p>Нет данных</p>")
                        } else if (u.getQueryParameter("state") != state) {
                            reply(s, 400, "<h2>Ошибка</h2><p>Ответ не относится к этому входу. Начните вход заново в приложении.</p>")
                            oauthError = "ответ входа не прошёл проверку"
                        } else if (c != null) {
                            reply(s, 200, "<h2>Готово</h2><p>Можно закрыть эту вкладку и вернуться в Аудиополку.</p>")
                            code = c
                        } else {
                            reply(s, 200, "<h2>Вход отменён</h2><p>Вернитесь в Аудиополку.</p>")
                            oauthError = if (e == "access_denied") "доступ не разрешён" else e
                        }
                    } catch (e: Exception) {
                        // посторонний запрос браузера (предварительное соединение и т. п.) — ждём настоящий
                    } finally {
                        try {
                            s.close()
                        } catch (e: Exception) {
                        }
                    }
                }
                if (oauthError != null) throw IOException(oauthError)

                val body = "code=" + enc(code!!) +
                    "&client_id=" + enc(clientId) +
                    "&client_secret=" + enc(secret) +
                    "&redirect_uri=" + enc(redirect) +
                    "&grant_type=authorization_code" +
                    "&code_verifier=" + enc(verifier)
                val r = request("POST", TOKEN_URL, body, "application/x-www-form-urlencoded", null)
                val o = try {
                    JSONObject(r.second)
                } catch (e: Exception) {
                    JSONObject()
                }
                if (r.first != 200) {
                    val why = o.optString("error_description").ifEmpty { o.optString("error") }
                    throw IOException("Google отказал: " + why.ifEmpty { "код ${r.first}" })
                }
                val refresh = o.optString("refresh_token")
                if (refresh.isEmpty()) throw IOException("Google не выдал постоянный доступ, попробуйте ещё раз")
                prefs(app).edit()
                    .putString("refresh", refresh)
                    .putString("access", o.optString("access_token"))
                    .putLong("expiry", System.currentTimeMillis() + o.optLong("expires_in", 3600) * 1000)
                    .apply()
                lastError = null
                reschedule(app)
                ensureToday(app)       // сразу ставим сегодняшнюю задачу, ошибка (если будет) покажется в настройках
            } catch (e: Exception) {
                err = if (e is java.net.UnknownHostException)
                    "нет доступа к Google из приложения (не находится ${e.message}). Проверьте VPN для «Аудиополки» кнопкой «Проверить задачу»"
                else e.message ?: e.toString()
            } finally {
                try {
                    server.close()
                } catch (e: Exception) {
                }
            }
            done(err)
        }.start()
    }

    private fun reply(s: Socket, status: Int, html: String) {
        val page = "<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"></head>" +
            "<body style=\"font-family:sans-serif;padding:24px\">$html</body></html>"
        val bytes = page.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status ${if (status == 200) "OK" else "Error"}\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = s.getOutputStream()
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(bytes)
        out.flush()
    }

    // ---------- сеть ----------

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun request(method: String, url: String, body: String?, contentType: String?, bearer: String?): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 10000
            c.readTimeout = 15000
            if (bearer != null) c.setRequestProperty("Authorization", "Bearer $bearer")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", contentType ?: "application/json; charset=utf-8")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return Pair(code, text)
        } finally {
            c.disconnect()
        }
    }

    private fun apiError(code: Int, body: String): String {
        val msg = try {
            JSONObject(body).optJSONObject("error")?.optString("message") ?: ""
        } catch (e: Exception) {
            ""
        }
        return "Google Tasks, код $code" + if (msg.isNotEmpty()) ": $msg" else ""
    }

    private fun accessToken(ctx: Context): String {
        val p = prefs(ctx)
        val now = System.currentTimeMillis()
        val a = p.getString("access", "") ?: ""
        if (a.isNotEmpty() && p.getLong("expiry", 0) > now + 60000) return a
        val refresh = p.getString("refresh", "") ?: ""
        if (refresh.isEmpty()) throw IOException("не выполнен вход в Google")
        val body = "client_id=" + enc(p.getString("clientId", "") ?: "") +
            "&client_secret=" + enc(p.getString("clientSecret", "") ?: "") +
            "&refresh_token=" + enc(refresh) +
            "&grant_type=refresh_token"
        val r = request("POST", TOKEN_URL, body, "application/x-www-form-urlencoded", null)
        val o = try {
            JSONObject(r.second)
        } catch (e: Exception) {
            JSONObject()
        }
        if (r.first != 200) {
            if (o.optString("error") == "invalid_grant") {
                p.edit().remove("refresh").remove("access").remove("expiry").apply()
                cancelAlarm(ctx)
                throw IOException("доступ Google истёк — войдите заново (в тестовом режиме проекта это бывает раз в неделю)")
            }
            throw IOException("Google: " + o.optString("error").ifEmpty { "код ${r.first}" })
        }
        val tok = o.optString("access_token")
        if (tok.isEmpty()) throw IOException("Google не выдал токен")
        p.edit().putString("access", tok).putLong("expiry", now + o.optLong("expires_in", 3600) * 1000).apply()
        return tok
    }

    // ---------- задача на сегодня ----------

    fun doneToday(ctx: Context): Boolean = prefs(ctx).getString("doneDay", "") == LocalDate.now().toString()

    private fun sameTitle(a: String, b: String): Boolean {
        // латинская T и похожая кириллическая Т считаются одной буквой
        fun norm(x: String) = x.trim().lowercase().replace('\u0442', 't')
        return norm(a) == norm(b)
    }

    /** Номер списка «T»: ищем по названию, если нет — создаём. Запоминаем. */
    private fun listId(ctx: Context, tok: String): String {
        val p = prefs(ctx)
        val cached = p.getString("listId", "") ?: ""
        if (cached.isNotEmpty()) return cached
        val r = request("GET", "$LISTS?maxResults=100", null, null, tok)
        if (r.first !in 200..299) throw IOException(apiError(r.first, r.second))
        val items = JSONObject(r.second).optJSONArray("items")
        var found = ""
        if (items != null) {
            for (i in 0 until items.length()) {
                val it = items.getJSONObject(i)
                if (sameTitle(it.optString("title"), LIST_TITLE)) {
                    found = it.optString("id")
                    break
                }
            }
        }
        if (found.isEmpty()) {
            val c = request("POST", LISTS, JSONObject().put("title", LIST_TITLE).toString(), null, tok)
            if (c.first !in 200..299) throw IOException(apiError(c.first, c.second))
            found = JSONObject(c.second).optString("id")
        }
        if (found.isEmpty()) throw IOException("не удалось найти список «$LIST_TITLE»")
        p.edit().putString("listId", found).apply()
        return found
    }

    private fun taskBody(ctx: Context, id: String?, goal: Int, today: String, done: Boolean): String {
        val o = JSONObject()
        if (id != null) o.put("id", id)
        o.put("title", taskTitle(goal)).put("due", "${today}T00:00:00.000Z").put("notes", "Аудиополка")
        if (done) o.put("status", "completed")
        return o.toString()
    }


    fun ensureTodayAsync(ctx: Context) {
        if (serverMode(ctx)) {
            LibraryHook.pushTasks(ctx, Tracker.todaySeconds(ctx), true)
            return
        }
        if (!connected(ctx)) return
        val app = ctx.applicationContext
        Thread { ensureToday(app) }.start()
    }

    /**
     * Приводит Google Tasks в соответствие с настройкой: на сегодня ровно одна задача «читать N минут»
     * в списке «T». Возвращает false, если не получилось (нет сети и т. п.) — тогда нужен повтор.
     */
    @Synchronized
    fun ensureToday(ctx: Context): Boolean {
        if (serverMode(ctx)) return LibraryHook.pushTasksNow(ctx, Tracker.todaySeconds(ctx), true)
        if (!connected(ctx)) return true
        val p = prefs(ctx)
        val goal = Tracker.goalMin(ctx)
        val today = LocalDate.now().toString()
        try {
            val tok = accessToken(ctx)
            var id = p.getString("taskId", "") ?: ""
            val day = p.getString("taskDay", "") ?: ""
            val oldList = p.getString("taskList", "") ?: "@default"
            val oldListId = if (oldList.isEmpty()) "@default" else oldList

            if (goal <= 0) {
                if (id.isNotEmpty() && day == today) {
                    val r = request("DELETE", "${tasksUrl(oldListId)}/$id", null, null, tok)
                    if (r.first !in 200..299 && r.first != 404) throw IOException(apiError(r.first, r.second))
                }
                p.edit().remove("taskId").remove("taskDay").remove("taskTitle").remove("taskList").apply()
                lastError = null
                return true
            }

            val lid = listId(ctx, tok)

            // сегодняшняя задача лежит не в том списке (например, в «My Tasks») — переносим
            if (id.isNotEmpty() && day == today && oldListId != lid) {
                val r = request("DELETE", "${tasksUrl(oldListId)}/$id", null, null, tok)
                if (r.first !in 200..299 && r.first != 404) throw IOException(apiError(r.first, r.second))
                p.edit().remove("taskId").remove("taskDay").remove("taskTitle").remove("taskList").apply()
                id = ""
            }

            val title = taskTitle(goal)
            val done = doneToday(ctx)
            if (id.isNotEmpty() && day == today) {
                if ((p.getString("taskTitle", "") ?: "") != title) {
                    val r = request("PUT", "${tasksUrl(lid)}/$id", taskBody(ctx, id, goal, today, done), null, tok)
                    if (r.first in 200..299) p.edit().putString("taskTitle", title).apply()
                    else if (r.first != 404) throw IOException(apiError(r.first, r.second))
                }
            } else {
                val r = request("POST", tasksUrl(lid), taskBody(ctx, null, goal, today, false), null, tok)
                if (r.first == 404) p.edit().remove("listId").apply()     // список удалили — найдём заново в следующий раз
                if (r.first !in 200..299) throw IOException(apiError(r.first, r.second))
                val newId = JSONObject(r.second).optString("id")
                if (newId.isEmpty()) throw IOException("Google Tasks не вернул номер задачи")
                p.edit().putString("taskId", newId).putString("taskDay", today).putString("taskTitle", title)
                    .putString("taskList", lid).apply()
            }
            lastError = null

            // цель уже выполнена, а галочка ещё не поставлена
            if (p.getString("wantDone", "") == today && !done) pushDone(ctx)
            return true
        } catch (e: Exception) {
            lastError = e.message ?: e.toString()
            return false
        }
    }

    /** Куда доходит сеть: разрешение имён Google и пробный запрос. */
    fun netReport(): String {
        val sb = StringBuilder()
        for (h in listOf("oauth2.googleapis.com", "tasks.googleapis.com", "accounts.google.com")) {
            sb.append(h).append(": ")
            try {
                val ips = InetAddress.getAllByName(h)
                sb.append(ips.first().hostAddress)
                try {
                    val c = URL("https://$h/").openConnection() as HttpURLConnection
                    c.connectTimeout = 7000
                    c.readTimeout = 7000
                    val code = c.responseCode
                    c.disconnect()
                    sb.append(" — отвечает (").append(code).append(")")
                } catch (e: Exception) {
                    sb.append(" — адрес есть, но соединение не вышло: ").append(e.javaClass.simpleName)
                }
            } catch (e: Exception) {
                sb.append("не находится (DNS)")
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    /** Проверка по кнопке: пробует поставить задачу прямо сейчас и рассказывает, что получилось. */
    fun check(ctx: Context): String {
        if (serverMode(ctx)) {
            val ok = LibraryHook.pushTasksNow(ctx, Tracker.todaySeconds(ctx), true, true)
            val st = when (LibraryHook.tasksStatus) {
                "no_key" -> "ключи Google на сервере не загружены (кнопка «Ключ Google»)"
                "no_goal" -> "цель не задана"
                "waiting" -> "задача ещё не поставлена"
                "created" -> "задача на сегодня поставлена"
                "done" -> "цель выполнена, галочка стоит"
                else -> "нет ответа"
            }
            return "Задачу ведёт сервер библиотеки.\nЦель: ${Tracker.goalMin(ctx)} мин\nПрослушано сегодня: ${Tracker.todaySeconds(ctx) / 60} мин\n" +
                "Состояние: $st" + if (!ok) "\nОшибка: " + (LibraryHook.tasksError ?: "неизвестна") else ""
        }
        val p = prefs(ctx)
        val sb = StringBuilder()
        sb.append("Сеть:\n").append(netReport()).append('\n')
        sb.append("Ключ: ").append(if (hasKey(ctx)) "есть" else "НЕТ").append('\n')
        sb.append("Вход в Google: ").append(if (connected(ctx)) "выполнен" else "НЕ выполнен").append('\n')
        val goal = Tracker.goalMin(ctx)
        sb.append("Цель: ").append(if (goal > 0) "$goal мин" else "не задана").append('\n')
        if (!connected(ctx) || goal <= 0) return sb.toString()
        val ok = ensureToday(ctx)
        if (ok) {
            sb.append("Список «T»: найден\n")
            sb.append("Задача на сегодня: ").append(p.getString("taskTitle", "")).append('\n')
            sb.append("Галочка: ").append(if (doneToday(ctx)) "стоит" else "не стоит (прослушано ")
                .append(if (doneToday(ctx)) "" else (Tracker.todaySeconds(ctx) / 60).toString() + " мин)")
        } else {
            sb.append("Не получилось: ").append(lastError ?: "причина неизвестна")
        }
        return sb.toString()
    }

    /** Ставит галочку на сегодняшней задаче. Вызывает ensureToday, если задачи ещё нет. */
    @Synchronized
    fun completeToday(ctx: Context): Boolean {
        if (serverMode(ctx)) return LibraryHook.pushTasksNow(ctx, Tracker.todaySeconds(ctx), true)
        if (!connected(ctx)) return true
        val p = prefs(ctx)
        val today = LocalDate.now().toString()
        if (doneToday(ctx)) return true
        p.edit().putString("wantDone", today).apply()
        if (!ensureToday(ctx)) return false
        return doneToday(ctx)
    }

    private fun pushDone(ctx: Context) {
        val p = prefs(ctx)
        val today = LocalDate.now().toString()
        val id = p.getString("taskId", "") ?: ""
        val goal = Tracker.goalMin(ctx)
        if (id.isEmpty() || goal <= 0) return
        val lid = p.getString("taskList", "") ?: ""
        if (lid.isEmpty()) return
        val tok = accessToken(ctx)
        val r = request("PUT", "${tasksUrl(lid)}/$id", taskBody(ctx, id, goal, today, true), null, tok)
        if (r.first in 200..299) {
            p.edit().putString("doneDay", today).apply()
        } else if (r.first == 404) {
            p.edit().remove("taskId").remove("taskDay").remove("taskTitle").apply()   // задачу удалили руками
            throw IOException(apiError(r.first, r.second))
        } else {
            throw IOException(apiError(r.first, r.second))
        }
    }

    // ---------- утренний будильник ----------

    private fun alarmIntent(ctx: Context): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, 77,
            Intent(ctx, MorningReceiver::class.java).setAction(ACTION_MORNING),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun setAlarm(ctx: Context, at: Long) {
        try {
            ctx.getSystemService(AlarmManager::class.java)
                .setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarmIntent(ctx))
        } catch (e: Exception) {
            lastError = "не удалось поставить будильник: ${e.message}"
        }
    }

    private fun cancelAlarm(ctx: Context) {
        try {
            ctx.getSystemService(AlarmManager::class.java).cancel(alarmIntent(ctx))
        } catch (e: Exception) {
        }
    }

    /** Утренний будильник есть, только если вход выполнен и цель задана. */
    fun reschedule(ctx: Context) {
        val app = ctx.applicationContext
        if (serverMode(app)) {
            cancelAlarm(app)
            LibraryHook.pushTasks(app, Tracker.todaySeconds(app), true)
            return
        }
        if (connected(app) && Tracker.goalMin(app) > 0) {
            setAlarm(app, nextMorningMillis(hour(app), minute(app), ZonedDateTime.now()))
        } else {
            cancelAlarm(app)
        }
    }

    /** Сработал утренний будильник. Сначала страховочный повтор через 30 минут, потом работа. */
    fun runMorning(ctx: Context) {
        val app = ctx.applicationContext
        if (serverMode(app)) {
            cancelAlarm(app)
            return
        }
        if (!connected(app) || Tracker.goalMin(app) <= 0) {
            cancelAlarm(app)
            return
        }
        setAlarm(app, System.currentTimeMillis() + 30 * 60 * 1000L)
        if (ensureToday(app)) reschedule(app)
    }

    /** После перезагрузки телефона или обновления приложения. */
    fun catchUp(ctx: Context) {
        val app = ctx.applicationContext
        if (serverMode(app)) {
            cancelAlarm(app)
            LibraryHook.pushTasks(app, Tracker.todaySeconds(app), true)
            return
        }
        if (!connected(app) || Tracker.goalMin(app) <= 0) {
            cancelAlarm(app)
            return
        }
        val now = ZonedDateTime.now()
        val due = now.toLocalDate().atTime(hour(app), minute(app)).atZone(now.zone)
        if (!now.isBefore(due)) runMorning(app) else reschedule(app)
    }
}
