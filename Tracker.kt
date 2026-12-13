package com.kvu.offline

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap

class Cal(val id: Long, val name: String, val account: String)

/**
 * Учёт прослушивания и запись в календарь телефона (он синхронизируется с Google Календарём).
 *
 *  - на каждую книгу — одно событие на несколько дней: от первого дня прослушивания до последнего;
 *  - цель «читать N минут» — ежедневное повторяющееся событие в том же календаре;
 *  - минуты за сегодня считаются по реальному времени воспроизведения.
 */
object Tracker {

    @Volatile var lastError: String? = null
    @Volatile var lastOk: String? = null      // «последняя запись в календарь: …» для экрана настроек

    private const val DAY_MS = 24L * 60 * 60 * 1000

    private var day = ""
    private var secs = 0
    private var loaded = false
    private val synced = ConcurrentHashMap<String, String>()
    private val lastTry = HashMap<String, Long>()
    private var lastDoneTry = 0L
    private var ensuredDay = ""

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("track", Context.MODE_PRIVATE)

    // ---------- настройки ----------

    fun calId(ctx: Context): Long = prefs(ctx).getLong("calId", 0)
    fun calName(ctx: Context): String = prefs(ctx).getString("calName", "") ?: ""
    fun goalMin(ctx: Context): Int = prefs(ctx).getInt("goal", 0)

    fun hasPerm(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
            ctx.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

    fun setCalendar(ctx: Context, c: Cal) {
        prefs(ctx).edit().putLong("calId", c.id).putString("calName", c.name + " (" + c.account + ")").apply()
        lastError = null
        syncGoal(ctx)
    }

    /** Отключение: ежедневное событие цели удаляется, записи о прочитанных книгах остаются. */
    fun disconnect(ctx: Context) {
        prefs(ctx).edit().putLong("calId", 0).putString("calName", "").apply()
        lastError = null
        syncGoal(ctx)
    }

    fun setGoal(ctx: Context, minutes: Int) {
        prefs(ctx).edit().putInt("goal", minutes).apply()
        GTasks.reschedule(ctx)
        GTasks.ensureTodayAsync(ctx)
    }

    /** Календари, в которые можно писать. */
    fun calendars(ctx: Context): List<Cal> {
        val out = ArrayList<Cal>()
        val c = ctx.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(
                CalendarContract.Calendars._ID,
                CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                CalendarContract.Calendars.ACCOUNT_NAME
            ),
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL + " >= ?",
            arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString()),
            CalendarContract.Calendars.ACCOUNT_NAME + " ASC"
        ) ?: return out
        c.use {
            while (it.moveToNext()) out.add(Cal(it.getLong(0), it.getString(1) ?: "", it.getString(2) ?: ""))
        }
        return out
    }

    // ---------- минуты за сегодня ----------

    private fun load(ctx: Context) {
        val p = prefs(ctx)
        if (!loaded) {
            day = p.getString("day", "") ?: ""
            secs = p.getInt("secs", 0)
            loaded = true
        }
        val t = LocalDate.now().toString()
        if (day != t) {
            day = t
            secs = 0
            p.edit().putString("day", day).putInt("secs", 0).apply()
        }
    }

    @Synchronized
    fun todaySeconds(ctx: Context): Int {
        load(ctx)
        return secs
    }

    @Synchronized
    fun flush(ctx: Context) {
        if (!loaded) return
        prefs(ctx).edit().putString("day", day).putInt("secs", secs).apply()
    }

    /** Вызывается плеером раз в секунду, пока играет книга. */
    @Synchronized
    fun tick(ctx: Context, b: Book) {
        load(ctx)
        secs++
        if (GTasks.serverMode(ctx)) {
            // сервер получает прослушанные секунды раз в минуту и сразу, когда цель выполнена
            val g = goalMin(ctx)
            if (g > 0 && (secs % 60 == 0 || secs == g * 60)) LibraryHook.pushTasks(ctx, secs, secs == g * 60)
        } else if (ensuredDay != day && GTasks.connected(ctx)) {
            ensuredDay = day
            GTasks.ensureTodayAsync(ctx)       // задача на сегодня, если утром её не удалось поставить
        }
        // цель выполнена — ставим галочку на задаче в Google Tasks (при неудаче повторяем раз в минуту)
        val goal = goalMin(ctx)
        val nowMs = System.currentTimeMillis()
        if (goal > 0 && secs >= goal * 60 && !GTasks.serverMode(ctx) && GTasks.connected(ctx) && !GTasks.doneToday(ctx) && nowMs - lastDoneTry > 60_000) {
            lastDoneTry = nowMs
            val app = ctx.applicationContext
            Thread { GTasks.completeToday(app) }.start()
        }
        // событие книги; если не вышло — повтор через минуту, а не «до завтра»
        if (calId(ctx) > 0 && synced[b.id] != day && nowMs - (lastTry[b.id] ?: 0L) > 60_000) {
            lastTry[b.id] = nowMs
            val app = ctx.applicationContext
            val id = b.id
            val title = b.title
            val today = day
            Thread { if (syncBook(app, id, title, today)) synced[id] = today }.start()
        }
    }

    // ---------- запись в календарь ----------

    fun calTitle(raw: String): String {
        var t = raw.trim()
        t = t.replace(Regex("\\s+[-—–]\\s+"), " ")
        t = t.replace(Regex("[^\\p{L}\\p{N}\\s_-]"), "")
        t = t.trim().replace(Regex("[\\s_]+"), "_")
        return t.ifEmpty { "Книга" }
    }

    fun utcMidnight(day: String): Long =
        LocalDate.parse(day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    private fun eventUri(id: Long) = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id)

    private fun eventExists(ctx: Context, id: Long): Boolean {
        val c = ctx.contentResolver.query(
            eventUri(id), arrayOf(CalendarContract.Events._ID, CalendarContract.Events.DELETED), null, null, null
        ) ?: return false
        c.use { return it.moveToFirst() && it.getInt(1) == 0 }
    }

    private fun deleteEvent(ctx: Context, id: Long) {
        try {
            ctx.contentResolver.delete(eventUri(id), null, null)
        } catch (e: Exception) {
        }
    }

    private fun insertAllDay(ctx: Context, cal: Long, title: String, startMs: Long, endMs: Long, rrule: String?): Long {
        val v = ContentValues()
        v.put(CalendarContract.Events.CALENDAR_ID, cal)
        v.put(CalendarContract.Events.TITLE, title)
        v.put(CalendarContract.Events.DESCRIPTION, "Аудиополка")
        v.put(CalendarContract.Events.DTSTART, startMs)
        if (rrule != null) {
            v.put(CalendarContract.Events.RRULE, rrule)
            v.put(CalendarContract.Events.DURATION, "P1D")
        } else {
            v.put(CalendarContract.Events.DTEND, endMs)
        }
        v.put(CalendarContract.Events.ALL_DAY, 1)
        v.put(CalendarContract.Events.EVENT_TIMEZONE, "UTC")
        v.put(CalendarContract.Events.HAS_ALARM, 0)
        v.put(CalendarContract.Events.AVAILABILITY, CalendarContract.Events.AVAILABILITY_FREE)
        val uri = ctx.contentResolver.insert(CalendarContract.Events.CONTENT_URI, v)
        return uri?.lastPathSegment?.toLongOrNull() ?: -1
    }

    /** Событие книги: создаётся в первый день прослушивания, потом растягивается до последнего дня. */
    private fun syncBook(ctx: Context, bookId: String, title: String, today: String): Boolean {
        try {
            if (!hasPerm(ctx)) {
                lastError = "нет разрешения на доступ к календарю"
                return false
            }
            val cal = calId(ctx)
            if (cal <= 0) return false
            val dir = Store.dirFor(ctx, bookId)
            if (!dir.exists()) return false
            val f = File(dir, "cal.json")
            val o = if (f.exists()) JSONObject(f.readText()) else JSONObject()
            val oldCal = o.optLong("calId", 0)
            var eventId = o.optLong("eventId", 0)
            val first = o.optString("first", "").ifEmpty { today }
            val last = o.optString("last", "")

            var exists = eventId > 0 && oldCal == cal && eventExists(ctx, eventId)
            if (exists && last == today) {
                lastError = null
                return true
            }
            if (eventId > 0 && oldCal != cal) deleteEvent(ctx, eventId)

            val startMs = utcMidnight(first)
            val endMs = utcMidnight(today) + DAY_MS      // конец у all-day события не включается
            if (exists) {
                val v = ContentValues()
                v.put(CalendarContract.Events.DTSTART, startMs)
                v.put(CalendarContract.Events.DTEND, endMs)
                v.put(CalendarContract.Events.ALL_DAY, 1)
                v.put(CalendarContract.Events.EVENT_TIMEZONE, "UTC")
                val n = ctx.contentResolver.update(eventUri(eventId), v, null, null)
                if (n <= 0) exists = false              // не обновилось — создадим заново
            }
            if (!exists) {
                eventId = insertAllDay(ctx, cal, calTitle(title), startMs, endMs, null)
                if (eventId <= 0) {
                    lastError = "не удалось создать событие"
                    return false
                }
            }
            o.put("calId", cal).put("eventId", eventId).put("first", first).put("last", today)
            Store.writeAtomic(f, o.toString())
            lastError = null
            lastOk = String.format("%02d:%02d", java.time.LocalTime.now().hour, java.time.LocalTime.now().minute) +
                " — " + calTitle(title)
            return true
        } catch (e: Exception) {
            lastError = e.message ?: e.toString()
            return false
        }
    }

    /** Проверка по кнопке: что выбрано, есть ли разрешение, получается ли записать событие прямо сейчас. */
    fun check(ctx: Context, bookId: String?, title: String?): String {
        val sb = StringBuilder()
        sb.append("Разрешение на календарь: ").append(if (hasPerm(ctx)) "есть" else "НЕТ").append('\n')
        val id = calId(ctx)
        sb.append("Календарь: ").append(if (id > 0) calName(ctx) else "не выбран").append('\n')
        if (id > 0 && hasPerm(ctx)) {
            val ok = calendars(ctx).any { it.id == id }
            if (!ok) sb.append("Выбранного календаря на телефоне больше нет — выберите заново\n")
        }
        sb.append("Прослушано сегодня: ").append(todaySeconds(ctx) / 60).append(" мин из ").append(goalMin(ctx)).append('\n')
        if (bookId == null || title == null) {
            sb.append("Книга: ещё ничего не играло")
            return sb.toString()
        }
        sb.append("Книга: ").append(calTitle(title)).append('\n')
        if (id <= 0 || !hasPerm(ctx)) return sb.toString()
        val today = LocalDate.now().toString()
        val ok = syncBook(ctx, bookId, title, today)
        if (ok) {
            val o = try { JSONObject(File(Store.dirFor(ctx, bookId), "cal.json").readText()) } catch (e: Exception) { JSONObject() }
            sb.append("Событие есть: ").append(o.optString("first")).append(" — ").append(o.optString("last"))
        } else {
            sb.append("Событие создать не вышло: ").append(lastError ?: "причина неизвестна")
        }
        return sb.toString()
    }

    /**
     * Раньше цель записывалась в календарь ежедневным повторяющимся событием. Теперь это задача
     * Google Tasks (см. GTasks), поэтому старое событие убираем из календаря целиком.
     */
    fun syncGoal(ctx: Context) {
        val app = ctx.applicationContext
        Thread { cleanupLegacyGoalEvent(app) }.start()
    }

    @Synchronized
    private fun cleanupLegacyGoalEvent(ctx: Context) {
        try {
            if (!hasPerm(ctx)) return
            val p = prefs(ctx)
            val ev = p.getLong("goalEvent", 0)
            if (ev > 0) {
                deleteEvent(ctx, ev)
                p.edit().remove("goalEvent").remove("goalCal").apply()
            }
        } catch (e: Exception) {
            lastError = e.message ?: e.toString()
        }
    }
}
