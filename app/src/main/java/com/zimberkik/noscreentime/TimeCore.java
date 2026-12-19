package com.zimberkik.noscreentime;

import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Вся математика по «времени без экрана» (экран выключен = время сэкономлено).
 *
 * Главное отличие от старой версии:
 *  - суточные значения больше не «замораживаются» на моменте первого запуска дня;
 *    каждый запуск пересчитывает последние дни из системных событий и берёт максимум;
 *  - окно пересчёта расширяется, если приложение не открывали несколько дней;
 *  - один раз после обновления делается глубокая перестройка истории (до 60 дней),
 *    чтобы подлечить старые обрезанные значения.
 */
final class TimeCore {

    static final long DAY_MS = 24L * 60L * 60L * 1000L;

    private static final String PREFS = "TimeTracker";
    private static final String KEY_INSTALL = "first_launch_day";
    private static final String KEY_LAST_RUN = "last_run";
    private static final String KEY_LAST_DEEP = "last_deep";
    private static final String KEY_REBUILD = "rebuilt_v8";

    /**
     * Внутренний журнал: journal.json в приватной папке приложения.
     * Системную статистику Android ОС чистит сама, а этот файл не удаляется никогда —
     * каждый день сохраняется навсегда и только растёт.
     */
    private static final String JOURNAL_FILE = "journal.json";
    private static final String KEY_LAST_BACKUP = "last_backup";
    private static final long BACKUP_INTERVAL_MS = 30L * 60L * 1000L;
    private static final Object JOURNAL_LOCK = new Object();
    private static Map<String, Long> journalCache;

    /** Сколько последних дней пересчитываем при каждом запуске. */
    private static final int DEEP_DAYS = 14;
    /** Глубина разовой перестройки истории после обновления. */
    private static final int REBUILD_DAYS = 30;
    /** Шаг перестройки, чтобы не тащить в память месяц событий сразу. */
    private static final int REBUILD_CHUNK_DAYS = 7;
    /** Окно блока «ВСЕГО» — всё время с момента установки. */
    static final int MONTH_DAYS = 30;

    /** Как часто делаем полный пересчёт. */
    private static final long DEEP_INTERVAL_MS = 10L * 60L * 1000L;

    /** Сколько дней назад смотрим, чтобы понять состояние экрана в начале окна. */
    private static final int PROBE_DEEP = 7;
    private static final int PROBE_LIGHT = 1;

    private TimeCore() {
    }

    // ------------------------------------------------------------------ права

    /**
     * На XOS (Infinix) и некоторых других прошивках checkOpNoThrow возвращает
     * MODE_DEFAULT даже когда доступ уже выдан, поэтому проверяем ещё и реальные события.
     */
    static boolean hasPermission(Context ctx) {
        AppOpsManager ops = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
        if (ops != null) {
            try {
                int mode = ops.checkOpNoThrow(
                        AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.getPackageName());
                if (mode == AppOpsManager.MODE_ALLOWED) return true;
            } catch (Throwable ignored) {
            }
        }
        UsageStatsManager usm = (UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) return false;
        long now = System.currentTimeMillis();
        try {
            UsageEvents ev = usm.queryEvents(now - DAY_MS, now);
            return ev != null && ev.hasNextEvent();
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ синк

    /** @return {сегодня, неделя, всего} в миллисекундах */
    static long[] sync(Context ctx, long now) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);

        if (prefs.getLong(KEY_INSTALL, 0L) == 0L) {
            prefs.edit().putLong(KEY_INSTALL, startOfDay(now)).apply();
        }
        long install = prefs.getLong(KEY_INSTALL, startOfDay(now));

        // Разовая миграция в собственный журнал + чистка старых ключей.
        if (!prefs.contains(KEY_REBUILD)) {
            journal(ctx);   // заодно перенесёт старые off_ из SharedPreferences
            SharedPreferences.Editor ed = prefs.edit();
            for (String k : prefs.getAll().keySet()) {
                if (k.startsWith("day_") || k.startsWith("on_")) ed.remove(k);
            }
            ed.apply();
            rebuildHistory(ctx, prefs, install, now);
            prefs.edit().putBoolean(KEY_REBUILD, true).apply();
        }

        long lastRun = prefs.getLong(KEY_LAST_RUN, 0L);
        boolean deep = now - prefs.getLong(KEY_LAST_DEEP, 0L) >= DEEP_INTERVAL_MS;

        if (deep) {
            int windowDays = DEEP_DAYS;
            if (lastRun > 0L) {
                long gap = (startOfDay(now) - startOfDay(lastRun)) / DAY_MS;
                if (gap + 1 > windowDays) {
                    windowDays = (int) Math.min(gap + 1, REBUILD_DAYS);
                }
            }
            long from = addDays(startOfDay(now), -windowDays);
            mergeWindow(ctx, prefs, from, now, PROBE_DEEP);
            prefs.edit().putLong(KEY_LAST_DEEP, now).apply();
        } else {
            mergeWindow(ctx, prefs, startOfDay(now), now, PROBE_LIGHT);
        }

        prefs.edit().putLong(KEY_LAST_RUN, now).apply();
        // Страховка: если сегодня ничего не менялось, копия всё равно обновится.
        backupJournal(ctx);
        return totals(ctx, now);
    }

    private static void rebuildHistory(Context ctx, SharedPreferences prefs, long install, long now) {
        long from = addDays(startOfDay(now), -REBUILD_DAYS);
        while (from < now) {
            long to = Math.min(addDays(from, REBUILD_CHUNK_DAYS), now);
            if (to <= from) break;
            mergeWindow(ctx, prefs, from, to);
            from = to;
        }
    }

    private static void mergeWindow(Context ctx, SharedPreferences prefs, long from, long to) {
        mergeWindow(ctx, prefs, from, to, PROBE_DEEP);
    }

    private static void mergeWindow(Context ctx, SharedPreferences prefs, long from, long to, int probeDays) {
        if (to <= from) return;
        Map<String, Long> days = screenOffByDay(ctx, from, to, probeDays);
        if (days.isEmpty()) return;

        Map<String, Long> j = journal(ctx);
        boolean dirty = false;
        for (Map.Entry<String, Long> en : days.entrySet()) {
            long fresh = en.getValue() == null ? 0L : en.getValue();
            String day = en.getKey().startsWith("off_") ? en.getKey().substring(4) : en.getKey();
            Long old = j.get(day);
            // Только вверх: уже сохранённый день никогда не уменьшается.
            if (old == null || fresh > old) {
                j.put(day, fresh);
                dirty = true;
            }
        }
        if (dirty) writeJournal(ctx, j);
    }

    // ------------------------------------------------- внутренний журнал

    /** Загружает журнал (один раз на процесс) и переносит старые ключи off_ в него. */
    private static Map<String, Long> journal(Context ctx) {
        synchronized (JOURNAL_LOCK) {
            if (journalCache != null) return journalCache;

            LinkedHashMap<String, Long> map = new LinkedHashMap<>();
            File f = new File(ctx.getFilesDir(), JOURNAL_FILE);
            boolean existed = f.exists();
            if (existed) {
                try {
                    parseInto(map, new String(readBytes(f), StandardCharsets.UTF_8));
                } catch (Throwable ignored) {
                }
                // Файл битый/пустой — поднимаем историю из копии.
                if (map.isEmpty()) {
                    String backup = BackupStore.load(ctx);
                    if (backup != null) parseInto(map, backup);
                }
            } else {
                // Приложение только что установлено (или данные очищены) —
                // пробуем поднять историю из копии в Download/NoScreenTime.
                String backup = BackupStore.load(ctx);
                if (backup != null) parseInto(map, backup);
            }

            // Разовая миграция из SharedPreferences (ключи вида off_yyyy-MM-dd).
            SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            SharedPreferences.Editor ed = null;
            for (Map.Entry<String, ?> en : prefs.getAll().entrySet()) {
                String k = en.getKey();
                if (!k.startsWith("off_")) continue;
                if (ed == null) ed = prefs.edit();
                ed.remove(k);
                Object v = en.getValue();
                if (!(v instanceof Long)) continue;
                String day = k.substring(4);
                Long old = map.get(day);
                if (old == null || (Long) v > old) map.put(day, (Long) v);
            }
            if (ed != null) ed.apply();

            journalCache = map;
            // Файла не было — создаём его (в т.ч. из восстановленной копии).
            if (!existed) writeJournal(ctx, map);
            return journalCache;
        }
    }

    private static void parseInto(Map<String, Long> map, String json) {
        try {
            if (json != null && json.startsWith("\uFEFF")) json = json.substring(1);
            JSONObject o = new JSONObject(json);
            for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                long v = o.optLong(k, 0L);
                if (v > 0L) map.put(k, v);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Текст журнала — тот же, что лежит в journal.json и в резервной копии. */
    static String journalJson(Context ctx) {
        return journalJson(journal(ctx));
    }

    private static String journalJson(Map<String, Long> map) {
        StringBuilder sb = new StringBuilder("{\n");
        boolean first = true;
        for (Map.Entry<String, Long> en : new TreeMap<>(map).entrySet()) {
            if (!first) sb.append(",\n");
            sb.append("  \"").append(en.getKey()).append("\": ").append(en.getValue());
            first = false;
        }
        sb.append("\n}\n");
        return sb.toString();
    }

    private static void writeJournal(Context ctx, Map<String, Long> map) {
        String json = journalJson(map);

        File dir = ctx.getFilesDir();
        File f = new File(dir, JOURNAL_FILE);
        File tmp = new File(dir, JOURNAL_FILE + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Throwable ignored) {
            return;
        }
        if (f.exists() && !f.delete()) return;
        //noinspection ResultOfMethodCallIgnored
        tmp.renameTo(f);

        backupJournal(ctx);
    }

    /** Копия журнала в Download/NoScreenTime — не чаще раза в 30 минут. */
    private static void backupJournal(Context ctx) {
        long now = System.currentTimeMillis();
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (now - prefs.getLong(KEY_LAST_BACKUP, 0L) < BACKUP_INTERVAL_MS) return;
        if (BackupStore.save(ctx, journalJson(journal(ctx)))) {
            prefs.edit().putLong(KEY_LAST_BACKUP, now).apply();
        }
    }

    /** Принудительная копия (для ежедневного чекпоинта и ручного обновления). */
    static boolean backupNow(Context ctx) {
        boolean ok = BackupStore.save(ctx, journalJson(journal(ctx)));
        if (ok) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putLong(KEY_LAST_BACKUP, System.currentTimeMillis()).apply();
        }
        return ok;
    }

    /**
     * Восстановление из файла, выбранного пользователем (после переустановки).
     * Дни сливаются по максимуму — ничего своего не теряем.
     * @return сколько дней стало в журнале (0 — файл не подошёл)
     */
    static int importJournal(Context ctx, String json) {
        if (json == null || json.isEmpty()) return 0;
        LinkedHashMap<String, Long> incoming = new LinkedHashMap<>();
        parseInto(incoming, json);
        if (incoming.isEmpty()) return 0;

        Map<String, Long> j = journal(ctx);
        boolean dirty = false;
        for (Map.Entry<String, Long> en : incoming.entrySet()) {
            Long old = j.get(en.getKey());
            if (old == null || en.getValue() > old) {
                j.put(en.getKey(), en.getValue());
                dirty = true;
            }
        }
        if (dirty) writeJournal(ctx, j);
        backupNow(ctx);
        return j.size();
    }

    /** Ежедневный чекпоинт: досчитать дни и обновить копию. */
    static void checkpoint(Context ctx) {
        sync(ctx, System.currentTimeMillis());
        backupNow(ctx);
    }

    private static byte[] readBytes(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.max(16L, f.length())];
            int n = 0;
            int r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            if (n == buf.length) return buf;
            byte[] out = new byte[n];
            System.arraycopy(buf, 0, out, 0, n);
            return out;
        }
    }

    // --------------------------------------------------- подсчёт по событиям

    /**
     * Разбивает время «экран выключен» на календарные дни.
     * Ключ — day_yyyy-MM-dd, значение — миллисекунды.
     */
    static Map<String, Long> screenOffByDay(Context ctx, long fromMs, long toMs) {
        return screenOffByDay(ctx, fromMs, toMs, PROBE_DEEP);
    }

    static Map<String, Long> screenOffByDay(Context ctx, long fromMs, long toMs, int probeDays) {
        LinkedHashMap<String, Long> days = new LinkedHashMap<>();
        if (toMs <= fromMs) return days;

        UsageStatsManager usm = (UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) return days;

        long probeFrom = Math.max(0L, fromMs - Math.max(0, probeDays) * DAY_MS);

        UsageEvents events;
        try {
            events = usm.queryEvents(probeFrom, toMs);
        } catch (Throwable t) {
            return days;
        }
        if (events == null) return days;

        UsageEvents.Event e = new UsageEvents.Event();
        boolean knownBefore = false;
        boolean offBefore = false;
        boolean entered = false;
        long offStart = -1L;

        while (events.hasNextEvent()) {
            events.getNextEvent(e);
            boolean isOff = isScreenOff(e.getEventType());
            boolean isOn = isScreenOn(e.getEventType());
            if (!isOff && !isOn) continue;

            long t = e.getTimeStamp();
            if (t < fromMs) {
                knownBefore = true;
                offBefore = isOff;
                continue;
            }
            if (t > toMs) break;

            if (!entered) {
                entered = true;
                // экран уже был выключен до начала окна — считаем с его начала
                if (knownBefore && offBefore) offStart = fromMs;
            }

            if (isOff) {
                if (offStart < 0L) offStart = t;
            } else if (offStart >= 0L) {
                addRange(days, offStart, t);
                offStart = -1L;
            }
        }

        if (!entered && knownBefore && offBefore) offStart = fromMs;
        if (offStart >= 0L && offStart < toMs) addRange(days, offStart, toMs);

        return days;
    }

    private static boolean isScreenOff(int type) {
        return type == UsageEvents.Event.SCREEN_NON_INTERACTIVE
                || type == UsageEvents.Event.DEVICE_SHUTDOWN;
    }

    private static boolean isScreenOn(int type) {
        return type == UsageEvents.Event.SCREEN_INTERACTIVE
                || type == UsageEvents.Event.DEVICE_STARTUP;
    }

    private static void addRange(Map<String, Long> days, long a, long b) {
        if (b <= a) return;
        while (a < b) {
            long segEnd = Math.min(b, addDays(startOfDay(a), 1));
            if (segEnd <= a) segEnd = b;
            String key = dayKey(a);
            Long prev = days.get(key);
            days.put(key, (prev == null ? 0L : prev) + (segEnd - a));
            a = segEnd;
        }
    }

    // -------------------------------------------------------------- итоги

    /** Мгновенные итоги из сохранённых дней — без опроса UsageStats. */
    /** Диагностика 2: самые длинные интервалы «экран горит» за сегодня + сумма. */
    static String debugIntervals(Context ctx) {
        long now = System.currentTimeMillis();
        long from = startOfDay(now);
        UsageStatsManager usm = (UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) return "no usm";
        UsageEvents ev;
        try {
            ev = usm.queryEvents(from, now);
        } catch (Throwable t) {
            return "err " + t;
        }
        if (ev == null) return "no events";

        UsageEvents.Event e = new UsageEvents.Event();
        long onStart = -1L;
        long sum = 0L;
        int n = 0;
        long max1 = 0, max2 = 0, max3 = 0;
        int shortCount = 0;
        StringBuilder sb = new StringBuilder();
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e);
            int type = e.getEventType();
            boolean isOn = type == UsageEvents.Event.SCREEN_INTERACTIVE
                    || type == UsageEvents.Event.DEVICE_STARTUP;
            boolean isOff = type == UsageEvents.Event.SCREEN_NON_INTERACTIVE
                    || type == UsageEvents.Event.DEVICE_SHUTDOWN;
            if (!isOn && !isOff) continue;
            long t = e.getTimeStamp();
            if (isOn) {
                if (onStart < 0L) onStart = t;
            } else if (onStart >= 0L) {
                long d = t - onStart;
                if (d > 0) {
                    sum += d;
                    n++;
                    if (d <= 1000L) shortCount++;
                    if (d > max1) { max3 = max2; max2 = max1; max1 = d; }
                    else if (d > max2) { max3 = max2; max2 = d; }
                    else if (d > max3) { max3 = d; }
                }
                onStart = -1L;
            }
        }
        sb.append("ivl n=").append(n).append(" sum=").append(sum / 60000L).append("min")
                .append(" short<1s=").append(shortCount)
                .append(" top=").append(max1 / 60000L).append("/")
                .append(max2 / 60000L).append("/").append(max3 / 60000L).append("min");
        return sb.toString();
    }

    /** Диагностика: сколько событий экрана за сегодня реально отдаёт система. */
    static String debugToday(Context ctx) {
        long now = System.currentTimeMillis();
        long from = startOfDay(now);
        UsageStatsManager usm = (UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) return "no usm";
        UsageEvents ev;
        try {
            ev = usm.queryEvents(from, now);
        } catch (Throwable t) {
            return "err " + t;
        }
        if (ev == null) return "no events";
        UsageEvents.Event e = new UsageEvents.Event();
        int on = 0, off = 0, other = 0;
        long firstT = -1L, lastT = -1L;
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e);
            int type = e.getEventType();
            long t = e.getTimeStamp();
            if (type == UsageEvents.Event.SCREEN_INTERACTIVE) {
                on++;
                if (firstT < 0) firstT = t;
                lastT = t;
            } else if (type == UsageEvents.Event.SCREEN_NON_INTERACTIVE) {
                off++;
                if (firstT < 0) firstT = t;
                lastT = t;
            } else if (type == UsageEvents.Event.DEVICE_STARTUP
                    || type == UsageEvents.Event.DEVICE_SHUTDOWN) {
                other++;
            }
        }
        SimpleDateFormat f = new SimpleDateFormat("HH:mm:ss", Locale.US);
        String s = "events on=" + on + " off=" + off + " boot=" + other;
        if (firstT >= 0L) {
            s += " first=" + f.format(new Date(firstT)) + " last=" + f.format(new Date(lastT));
        }
        return s;
    }

    static long[] quickTotals(Context ctx, long now) {
        return totals(ctx, now);
    }

    private static long[] totals(Context ctx, long now) {
        long todayStart = startOfDay(now);
        long weekStart = startOfWeek(now);
        Map<String, Long> j = journal(ctx);

        long total = 0L;
        for (Long v : j.values()) {
            if (v != null) total += v;
        }

        long today = j.get(dayPart(todayStart)) == null ? 0L : j.get(dayPart(todayStart));

        long week = 0L;
        long d = weekStart;
        int guard = 0;
        while (d <= todayStart && guard++ < 400) {
            Long v = j.get(dayPart(d));
            if (v != null) week += v;
            d = addDays(d, 1);
        }

        if (today > DAY_MS) today = DAY_MS;
        if (week > 7 * DAY_MS) week = 7 * DAY_MS;

        return new long[]{today, week, total};
    }

    /** Первый день, за который есть данные (00:00). */
    static long firstDataDay(Context ctx) {
        Map<String, Long> j = journal(ctx);
        String min = null;
        for (String k : j.keySet()) {
            if (min == null || k.compareTo(min) < 0) min = k;
        }
        if (min == null) return startOfDay(System.currentTimeMillis());
        try {
            Date d = new SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(min);
            return d == null ? startOfDay(System.currentTimeMillis()) : startOfDay(d.getTime());
        } catch (Exception ignored) {
            return startOfDay(System.currentTimeMillis());
        }
    }

    /** Короткая сводка журнала: сколько дней и за какой период. */
    static String journalInfo(Context ctx) {
        Map<String, Long> j = journal(ctx);
        if (j.isEmpty()) return "пока пусто";
        TreeMap<String, Long> sorted = new TreeMap<>(j);
        return sorted.size() + " дн. (" + ruDay(sorted.firstKey()) + " — " + ruDay(sorted.lastKey()) + ")";
    }

    static int journalDays(Context ctx) {
        return journal(ctx).size();
    }

    /** Копия журнала (день -> мс) для отчётов и экспорта. */
    static TreeMap<String, Long> journalSnapshot(Context ctx) {
        return new TreeMap<>(journal(ctx));
    }

    private static String ruDay(String iso) {
        if (iso == null || iso.length() < 10) return "?";
        return iso.substring(8, 10) + "." + iso.substring(5, 7) + "." + iso.substring(0, 4);
    }

    // ---------------------------------------------------------- календарь

    static long startOfDay(long millis) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(millis);
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    static long addDays(long millis, int days) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(millis);
        cal.add(Calendar.DAY_OF_MONTH, days);
        return cal.getTimeInMillis();
    }

    /** Понедельник текущей недели, 00:00 (без сюрпризов Calendar с WEEK_OF_YEAR). */
    static long startOfWeek(long millis) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(millis);
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        int dow = cal.get(Calendar.DAY_OF_WEEK);           // SUNDAY = 1 ... SATURDAY = 7
        int diff = (dow + 7 - Calendar.MONDAY) % 7;        // сколько дней назад до понедельника
        cal.add(Calendar.DAY_OF_MONTH, -diff);
        return cal.getTimeInMillis();
    }

    static String dayKey(long millis) {
        return "off_" + dayPart(millis);
    }

    private static String dayPart(long millis) {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(millis));
    }
}