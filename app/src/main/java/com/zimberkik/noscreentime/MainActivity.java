package com.zimberkik.noscreentime;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;

import android.view.View;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.text.HtmlCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.snackbar.Snackbar;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "NoScreenTime";
    private static final long REFRESH_MS = 30_000L;
    private static final int REQ_BACKUP = 1001;

    private TextView tvTodayValue, tvTodayPercent, tvWeekValue, tvWeekPercent, tvTotalValue, tvTotalDays;
    private ImageButton btnRefresh, btnInfo, btnExport;
    private SharedPreferences prefs;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy = new AtomicBoolean(false);

    private boolean settingsOpened = false;
    private boolean awaitingBattery = false;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refreshAsync();
            handler.postDelayed(this, REFRESH_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvTodayValue = findViewById(R.id.tv_today_value);
        tvTodayPercent = findViewById(R.id.tv_today_percent);
        tvWeekValue = findViewById(R.id.tv_week_value);
        tvWeekPercent = findViewById(R.id.tv_week_percent);
        tvTotalValue = findViewById(R.id.tv_total_value);
        tvTotalDays = findViewById(R.id.tv_total_days);
        btnRefresh = findViewById(R.id.btn_refresh);
        btnInfo = findViewById(R.id.btn_info);

        btnInfo.setOnClickListener(v -> showInfo());

        btnExport = findViewById(R.id.btn_export);
        btnExport.setOnClickListener(v -> exportAsync());

        // Кнопки не должны уезжать под строку статуса (edge-to-edge на новых Android).
        applyStatusBarInset(findViewById(R.id.top_bar));

        prefs = getSharedPreferences("TimeTracker", Context.MODE_PRIVATE);

        if (prefs.getLong("first_launch_day", 0L) == 0L) {
            prefs.edit().putLong("first_launch_day", TimeCore.startOfDay(System.currentTimeMillis())).apply();
        }

        // Фоновый досчёт, чтобы итог не проседал, когда приложение закрыто.
        SyncWorker.schedule(this);

        // Сразу показываем сохранённые цифры — без них экран "висит в нулях",
        // пока идёт тяжёлый пересчёт событий.
        renderQuick();

        btnRefresh.setOnClickListener(v -> {
            if (TimeCore.hasPermission(this)) {
                refreshAsync();
                Toast.makeText(this, "Данные обновлены", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "Нет разрешения на статистику", Toast.LENGTH_SHORT).show();
                openUsageSettings();
            }
        });

        // Долгое нажатие на кнопку — повторить просьбу про фон (если раньше отказался).
        btnRefresh.setOnLongClickListener(v -> {
            if (!isIgnoringBattery()) {
                prefs.edit().putBoolean("battery_asked", false).apply();
                maybeAskBatteryExemption();
            } else {
                Toast.makeText(this, "Фон уже разрешён", Toast.LENGTH_SHORT).show();
            }
            return true;
        });
    }

    @Override
    protected void onResume() {
        super.onResume();

        if (!TimeCore.hasPermission(this)) {
            if (!settingsOpened) {
                settingsOpened = true;
                Toast.makeText(this, "Нужно разрешение на статистику!", Toast.LENGTH_LONG).show();
                openUsageSettings();
            }
            return;
        }

        handler.removeCallbacks(ticker);
        handler.post(ticker);
        renderQuick();

        if (awaitingBattery) {
            awaitingBattery = false;
            if (isIgnoringBattery()) {
                Toast.makeText(this,
                        "Готово! На XOS ещё включи «Автозапуск» в настройках приложения.",
                        Toast.LENGTH_LONG).show();
            }
        }

        maybeAskBatteryExemption();
    }

    private void applyStatusBarInset(View topBar) {
        final int baseTop = topBar.getPaddingTop();
        ViewCompat.setOnApplyWindowInsetsListener(topBar, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(v.getPaddingLeft(), baseTop + bars.top, v.getPaddingRight(), v.getPaddingBottom());
            return insets;
        });
        ViewCompat.requestApplyInsets(topBar);
    }

    /** Что это за приложение и откуда цифры. */
    private void showInfo() {
        if (isFinishing() || isDestroyed()) return;

        String html =
                "NoScreenTime считает, сколько времени твой экран был <b>выключен</b> — "
                        + "то есть сколько ты не смотрел в телефон. Это время — твои «сэкономленные» часы."
                        + "<br><br>"
                        + "<font color='#4CAF50'><b>СЕГОДНЯ</b></font><br>"
                        + "суммарно с 00:00 до сейчас, пока экран лежал потухшим.<br><br>"
                        + "<font color='#4CAF50'><b>НА ЭТОЙ НЕДЕЛЕ</b></font><br>"
                        + "с понедельника 00:00 до сейчас.<br><br>"
                        + "<font color='#4CAF50'><b>ВСЕГО ЗА ВСЁ ВРЕМЯ</b></font><br>"
                        + "сумма всего времени с выключенным экраном <b>+ 1 месяц в подарок</b> "
                        + "<font color='#FFCA28'>(30 × 24 ч)</font>. "
                        + "<font color='#FFCA28'>Подпись под числом</font> — это и есть та самая сумма."
                        + "<br><br>"
                        + "<font color='#4CAF50'><b>Источник данных</b></font><br>"
                        + "системная статистика Android "
                        + "(Настройки → Цифровое благополучие). Само приложение ничего не следит "
                        + "и никуда не отправляет.<br><br>"
                        + "<font color='#4CAF50'><b>Свой журнал</b></font><br>"
                        + "Android хранит свою статистику только ~2–4 недели и потом стирает. Поэтому "
                        + "каждый посчитанный день мы сразу записываем в собственный журнал "
                        + "<font color='#03A9F4'>journal.json</font> — он никогда не чистится и только растёт. "
                        + "Сейчас в нём: <b>" + TimeCore.journalInfo(this) + "</b>."
                        + "<br><br>"
                        + "<font color='#4CAF50'><b>Данные переживут удаление</b></font><br>"
                        + "Копия журнала лежит отдельно, в папке "
                        + "<font color='#03A9F4'>Download/NoScreenTime</font>, и обновляется сама. "
                        + "Удалишь приложение и поставишь заново — оно предложит вернуть историю "
                        + "из этой копии (один тап на файл). "
                        + "Можно и вручную: кнопка <b>Восстановить из файла</b> ниже. "
                        + "Ещё раз в 6 часов фоновый чекпоинт сам досчитывает дни, даже если "
                        + "приложение не открывать."
                        + "<br><br>"
                        + "<font color='#4CAF50'><b>Экспорт в TXT</b></font><br>"
                        + "Кнопка <b>↓</b> сверху молча кладёт файл в "
                        + "<font color='#03A9F4'>Download/NoScreenTime</font> и показывает плашку "
                        + "<b>«Сохранено»</b>. Внутри — то же, что на экране, и подпись даты словами, "
                        + "например: <font color='#FFCA28'>26 год, 11 декабря, 20:57</font>. "
                        + "Каждый экспорт — новый файл, старые не затираются. "
                        + "Только выгрузка — импорта нет."
                        + "<br><br>"
                        + "Цифры обновляются сами <font color='#03A9F4'>раз в 30 секунд</font>, "
                        + "пока приложение открыто. Когда оно закрыто — ничего не теряется: "
                        + "при следующем открытии дни досчитаются из системного журнала."
                        + "<font color='#4CAF50'><b>↻</b></font> сверху — обновить вручную.<br>"
                        + "Долгое нажатие на <font color='#4CAF50'><b>↻</b></font> — повторить "
                        + "запрос на работу в фоне.";

        new AlertDialog.Builder(this)
                .setTitle("Как это работает")
                .setMessage(HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_LEGACY))
                .setPositiveButton("Понятно", null)
                .setNeutralButton("Восстановить из файла", (d, w) -> pickBackupFile())
                .show();
    }

    // ------------------------------------------------------------- экспорт

    /** Сохраняет .txt с теми же цифрами, что на экране, в Download/NoScreenTime. */
    private void exportAsync() {
        if (!TimeCore.hasPermission(this)) {
            Toast.makeText(this, "Нет разрешения на статистику", Toast.LENGTH_SHORT).show();
            openUsageSettings();
            return;
        }
        if (!busy.compareAndSet(false, true)) return;

        executor.execute(() -> {
            boolean ok = false;
            try {
                // Свежие цифры перед выгрузкой (досчитываем сегодняшний день).
                TimeCore.sync(this, System.currentTimeMillis());
                ok = TextExport.save(this) != null;
            } catch (Throwable t) {
                Log.w(TAG, "export failed", t);
            }
            busy.set(false);
            final boolean saved = ok;
            handler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                renderQuick();
                Snackbar bar = Snackbar.make(findViewById(android.R.id.content),
                        saved ? "Сохранено" : "Не удалось сохранить",
                        Snackbar.LENGTH_SHORT);
                bar.setBackgroundTint(0xFF2A2A2E);
                bar.setTextColor(0xFFEDEDED);
                bar.show();
            });
        });
    }

    // ------------------------------------------------------- работа в фоне

    /** Итоги из памяти — без обращения к UsageStats, мгновенно. */
    private void renderQuick() {
        try {
            render(TimeCore.quickTotals(this, System.currentTimeMillis()));
        } catch (Throwable t) {
            Log.w(TAG, "quick render", t);
        }
    }

    private boolean isIgnoringBattery() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    private void maybeAskBatteryExemption() {
        if (prefs.getBoolean("battery_asked", false)) return;
        prefs.edit().putBoolean("battery_asked", true).apply();
        if (isIgnoringBattery() || isFinishing() || isDestroyed()) return;

        new AlertDialog.Builder(this)
                .setTitle("Разрешить работу в фоне?")
                .setMessage("Без этого система усыпляет приложение, и счётчик "
                        + "досчитывает только когда ты сам его откроешь.\n\n"
                        + "Одно разрешение — и дни перестанут теряться.")
                .setPositiveButton("Разрешить", (d, w) -> requestIgnoreBattery())
                .setNegativeButton("Позже", null)
                .show();
    }

    private void requestIgnoreBattery() {
        awaitingBattery = true;
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Throwable t2) {
                awaitingBattery = false;
                Log.w(TAG, "Настройки батареи не открылись", t2);
            }
        }
    }

    private void openUsageSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS));
        } catch (Throwable t) {
            Log.w(TAG, "Не открылись настройки статистики", t);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(ticker);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        handler.removeCallbacks(ticker);
        executor.shutdown();
    }

    private void refreshAsync() {
        if (!busy.compareAndSet(false, true)) return;
        executor.execute(() -> {
            long[] data = null;
            long started = android.os.SystemClock.elapsedRealtime();
            try {
                data = TimeCore.sync(this, System.currentTimeMillis());
            } catch (Throwable t) {
                Log.w(TAG, "sync failed", t);
            }
            Log.i(TAG, "sync " + (android.os.SystemClock.elapsedRealtime() - started) + " ms");
            if (data != null) Log.i(TAG, "today=" + data[0] + " week=" + data[1] + " total=" + data[2]);
            busy.set(false);
            final long[] d = data;
            handler.post(() -> {
                if (d != null) render(d);
                maybeOfferRestore();
            });
        });
    }

    /** После установки журнал пуст, а история есть в копии — предлагаем вернуть. */
    private void maybeOfferRestore() {
        if (isFinishing() || isDestroyed()) return;
        if (TimeCore.journalDays(this) > 0) return;
        if (prefs.getBoolean("restore_prompted", false)) return;
        prefs.edit().putBoolean("restore_prompted", true).apply();

        new AlertDialog.Builder(this)
                .setTitle("Восстановить историю?")
                .setMessage("Если ты раньше пользовался NoScreenTime, копия журнала лежит в папке "
                        + "Download/NoScreenTime. Выбери файл NoScreenTime-journal.json — "
                        + "и все посчитанные дни вернутся.")
                .setPositiveButton("Выбрать файл", (d, w) -> pickBackupFile())
                .setNegativeButton("Позже", null)
                .show();
    }

    private void pickBackupFile() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            Uri start = BackupStore.pickerStartUri();
            if (start != null) i.putExtra("android.provider.extra.INITIAL_URI", start);
            startActivityForResult(i, REQ_BACKUP);
        } catch (Throwable t) {
            Toast.makeText(this, "Не удалось открыть выбор файла", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_BACKUP || resultCode != RESULT_OK || data == null) return;

        String json = BackupStore.readUri(this, data.getData());
        int days = TimeCore.importJournal(this, json);
        if (days > 0) {
            Toast.makeText(this, "История восстановлена: " + days + " дн.", Toast.LENGTH_LONG).show();
            renderQuick();
            refreshAsync();
        } else {
            Toast.makeText(this, "Это не файл журнала NoScreenTime", Toast.LENGTH_LONG).show();
        }
    }

    private void render(long[] d) {
        long now = System.currentTimeMillis();
        long todayMs = Math.min(d[0], TimeCore.DAY_MS);
        long weekMs = Math.min(d[1], 7L * TimeCore.DAY_MS);
        // Реальные данные + 1 месяц «в чистом виде» (30 × 24 ч).
        long totalWithBonus = d[2] + Snapshot.BONUS_MONTH_MS;

        tvTodayValue.setText(Snapshot.todayValue(todayMs));
        tvTodayPercent.setText("(" + Snapshot.todayPercent(todayMs) + "%)");
        tvWeekValue.setText(Snapshot.weekValue(weekMs));
        tvWeekPercent.setText("(" + Snapshot.weekPercent(weekMs, now) + "%)");
        tvTotalValue.setText(Snapshot.totalValue(totalWithBonus));
        tvTotalDays.setText("Ты сэкономил " + Snapshot.savedText(totalWithBonus) + " своей жизни");
    }
}