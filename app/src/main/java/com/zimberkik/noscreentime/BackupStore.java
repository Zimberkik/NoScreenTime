package com.zimberkik.noscreentime;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Резервная копия журнала в общей папке Download/NoScreenTime.
 *
 * Зачем: папка приложения стирается вместе с приложением, а эта копия остаётся.
 * На Android 10+ работает через MediaStore — без единого разрешения.
 *
 * Важно: после ПОЛНОГО удаления приложения Android сбрасывает «владение» файлом,
 * поэтому прочитать копию автоматически уже нельзя — тогда историю восстанавливаем
 * через системный выбор файла (см. MainActivity.pickBackupFile).
 */
final class BackupStore {

    static final String FILE_NAME = "NoScreenTime-journal.json";
    /** Имя файла при ручном сохранении через выбор файла. */
    static final String PICKER_MIME = "application/json";
    private static final String NAME_PREFIX = "NoScreenTime-journal";
    private static final String REL_PATH = Environment.DIRECTORY_DOWNLOADS + "/NoScreenTime/";

    private BackupStore() {
    }

    private static boolean supported() {
        return Build.VERSION.SDK_INT >= 29;
    }

    /** Самый крупный файл копии (если их несколько — берём где больше дней). */
    private static Uri findBest(Context ctx) {
        if (!supported()) return null;
        Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        try (Cursor c = ctx.getContentResolver().query(
                collection,
                new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE},
                MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? AND "
                        + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                new String[]{NAME_PREFIX + "%", REL_PATH},
                null)) {
            if (c == null) return null;
            long bestId = -1L;
            long bestSize = -1L;
            while (c.moveToNext()) {
                long id = c.getLong(0);
                long size = c.getLong(1);
                if (size > bestSize) {
                    bestSize = size;
                    bestId = id;
                }
            }
            if (bestId >= 0L) return ContentUris.withAppendedId(collection, bestId);
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Перезаписывает копию целиком (пустой журнал не пишем — чтобы не затереть хорошую копию). */
    static boolean save(Context ctx, String json) {
        if (!supported() || json == null || json.isEmpty()) return false;
        if (json.replaceAll("\\s", "").length() <= 2) return false;   // "{}" — не пишем
        ContentResolver cr = ctx.getContentResolver();
        try {
            Uri uri = findBest(ctx);
            if (uri == null) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, FILE_NAME);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH, REL_PATH);
                uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            }
            if (uri == null) return false;
            try (OutputStream os = cr.openOutputStream(uri, "wt")) {
                if (os == null) return false;
                os.write(json.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
            return true;
        } catch (Throwable t) {
            Log.w("NoScreenTime", "backup save failed", t);
            return false;
        }
    }

    /** Читает копию (или null, если её нет / нет доступа после переустановки). */
    static String load(Context ctx) {
        if (!supported()) return null;
        Uri uri = findBest(ctx);
        if (uri == null) return null;
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Читает файл, выбранный пользователем в системном диалоге. */
    static String readUri(Context ctx, Uri uri) {
        if (uri == null) return null;
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            Log.w("NoScreenTime", "backup read failed", t);
            return null;
        }
    }

    /** Куда открыть выбор файла по умолчанию. */
    static Uri pickerStartUri() {
        try {
            return android.provider.DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents", "primary:Download/NoScreenTime");
        } catch (Throwable t) {
            return null;
        }
    }
}
