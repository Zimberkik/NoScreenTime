package com.zimberkik.noscreentime;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/**
 * Текстовый экспорт того, что видно в приложении, в Download/NoScreenTime.
 * Только выгрузка — импорта нет, журнал этот файл не читает.
 */
final class TextExport {

    private static final String TAG = "NoScreenTime";
    private static final String MIME = "text/plain";
    private static final String REL_PATH = Environment.DIRECTORY_DOWNLOADS + "/NoScreenTime/";

    private static final String[] MONTHS = {
            "января", "февраля", "марта", "апреля", "мая", "июня",
            "июля", "августа", "сентября", "октября", "ноября", "декабря"
    };

    private TextExport() {
    }

    /** Подпись даты словами: "26 год, 12 декабря, 20:54". */
    private static String stamp(long now) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(now);
        String year = String.format(Locale.US, "%02d", c.get(Calendar.YEAR) % 100);
        String time = String.format(Locale.US, "%02d:%02d",
                c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE));
        return year + " год, " + c.get(Calendar.DAY_OF_MONTH) + " "
                + MONTHS[c.get(Calendar.MONTH)] + ", " + time;
    }

    /** Текст ровно как на экране: сегодня / неделя / всего. */
    static String build(Context ctx) {
        long now = System.currentTimeMillis();
        long[] t = TimeCore.quickTotals(ctx, now);
        long todayMs = Math.min(t[0], TimeCore.DAY_MS);
        long weekMs = Math.min(t[1], 7L * TimeCore.DAY_MS);
        long totalWithBonus = t[2] + Snapshot.BONUS_MONTH_MS;

        StringBuilder sb = new StringBuilder();
        sb.append(stamp(now)).append("\n\n");
        sb.append("СЕГОДНЯ\n");
        sb.append(Snapshot.todayValue(todayMs))
                .append(" (").append(Snapshot.todayPercent(todayMs)).append("%)\n\n");
        sb.append("НА ЭТОЙ НЕДЕЛЕ\n");
        sb.append(Snapshot.weekValue(weekMs))
                .append(" (").append(Snapshot.weekPercent(weekMs, now)).append("%)\n\n");
        sb.append("ВСЕГО ЗА ВСЁ ВРЕМЯ\n");
        sb.append(Snapshot.totalValue(totalWithBonus)).append('\n');
        sb.append("Ты сэкономил ").append(Snapshot.savedText(totalWithBonus))
                .append(" своей жизни\n");
        return sb.toString();
    }

    /** Сохраняет файл и возвращает его uri (null — не получилось). */
    static Uri save(Context ctx) {
        String name = "NoScreenTime-"
                + new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(new Date())
                + ".txt";
        return write(ctx, name, build(ctx));
    }

    /**
     * Пишет файл в Download/NoScreenTime (Android 10+ через MediaStore, без разрешений).
     */
    private static Uri write(Context ctx, String name, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);

        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = ctx.getContentResolver();
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, MIME);
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, REL_PATH);
            try {
                Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return null;
                try (OutputStream os = cr.openOutputStream(uri, "wt")) {
                    if (os == null) return null;
                    os.write(bytes);
                    os.flush();
                }
                return uri;
            } catch (Throwable t) {
                Log.w(TAG, "export save failed", t);
                return null;
            }
        }

        // Android 9 и ниже: внешняя папка приложения (тоже без разрешений).
        try {
            File dir = new File(ctx.getExternalFilesDir(null), "export");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File f = new File(dir, name);
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(bytes);
                out.flush();
            }
            return Uri.fromFile(f);
        } catch (Throwable t) {
            Log.w(TAG, "export save failed", t);
            return null;
        }
    }
}
