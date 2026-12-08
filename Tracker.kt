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

    private const val DAY_MS = 24L * 60 * 60 * 1000

    private var day = ""
    private var secs = 0
    private var loaded = false
    private val synced = HashMap<String, String>()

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
        syncGoal(ctx)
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
        if (calId(ctx) > 0 && synced[b.id] != day) {
            synced[b.id] = day
            val app = ctx.applicationContext
            val id = b.id
            val title = b.title
            val today = day
            Thread { syncBook(app, id, title, today) }.start()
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
    private fun syncBook(ctx: Context, bookId: String, title: String, today: String) {
        try {
            if (!hasPerm(ctx)) {
                lastError = "нет разрешения на доступ к календарю"
                return
            }
            val cal = calId(ctx)
            if (cal <= 0) return
            val dir = Store.dirFor(ctx, bookId)
            if (!dir.exists()) return
            val f = File(dir, "cal.json")
            val o = if (f.exists()) JSONObject(f.readText()) else JSONObject()
            val oldCal = o.optLong("calId", 0)
            var eventId = o.optLong("eventId", 0)
            val first = o.optString("first", "").ifEmpty { today }
            val last = o.optString("last", "")

            val exists = eventId > 0 && oldCal == cal && eventExists(ctx, eventId)
            if (exists && last == today) return
            if (eventId > 0 && oldCal != cal) deleteEvent(ctx, eventId)

            val startMs = utcMidnight(first)
            val endMs = utcMidnight(today) + DAY_MS      // конец у all-day события не включается
            if (exists) {
                val v = ContentValues()
                v.put(CalendarContract.Events.DTEND, endMs)
                ctx.contentResolver.update(eventUri(eventId), v, null, null)
            } else {
                eventId = insertAllDay(ctx, cal, calTitle(title), startMs, endMs, null)
                if (eventId <= 0) {
                    lastError = "не удалось создать событие"
                    return
                }
            }
            o.put("calId", cal).put("eventId", eventId).put("first", first).put("last", today)
            Store.writeAtomic(f, o.toString())
            lastError = null
        } catch (e: Exception) {
            lastError = e.message ?: e.toString()
        }
    }

    /** Ежедневное событие «Читать N минут» — создаётся, переименовывается или удаляется по настройкам. */
    fun syncGoal(ctx: Context) {
        val app = ctx.applicationContext
        Thread { syncGoalNow(app) }.start()
    }

    @Synchronized
    private fun syncGoalNow(ctx: Context) {
        try {
            if (!hasPerm(ctx)) return
            val p = prefs(ctx)
            val cal = calId(ctx)
            val n = goalMin(ctx)
            val oldCal = p.getLong("goalCal", 0)
            var ev = p.getLong("goalEvent", 0)

            if (ev > 0 && (oldCal != cal || cal <= 0 || n <= 0)) {
                deleteEvent(ctx, ev)
                ev = 0
            }
            if (n > 0 && cal > 0) {
                val title = "Читать $n минут"
                if (ev > 0 && eventExists(ctx, ev)) {
                    val v = ContentValues()
                    v.put(CalendarContract.Events.TITLE, title)
                    ctx.contentResolver.update(eventUri(ev), v, null, null)
                } else {
                    ev = insertAllDay(ctx, cal, title, utcMidnight(LocalDate.now().toString()), 0, "FREQ=DAILY")
                    if (ev <= 0) {
                        lastError = "не удалось создать ежедневное событие цели"
                        ev = 0
                    }
                }
            }
            p.edit().putLong("goalCal", cal).putLong("goalEvent", ev).apply()
            if (ev > 0) lastError = null
        } catch (e: Exception) {
            lastError = e.message ?: e.toString()
        }
    }
}
