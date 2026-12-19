package com.zimberkik.noscreentime;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import java.util.concurrent.TimeUnit;

/**
 * Фоновый досчёт: раз в несколько часов сохраняет «сегодня»,
 * чтобы итог не терялся, даже если приложение давно не открывали.
 * WorkManager сам переживает перезагрузку устройства.
 */
public class SyncWorker extends Worker {

    private static final String UNIQUE_NAME = "noscreentime-sync";

    public SyncWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context ctx = getApplicationContext();
        if (!TimeCore.hasPermission(ctx)) return Result.success();
        try {
            // Досчитываем дни в журнал и обновляем резервную копию в Download.
            TimeCore.checkpoint(ctx);
        } catch (Throwable t) {
            return Result.retry();
        }
        return Result.success();
    }

    public static void schedule(Context ctx) {
        try {
            PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                    SyncWorker.class, 6, TimeUnit.HOURS, 1, TimeUnit.HOURS)
                    .setConstraints(new Constraints.Builder().build())
                    .build();
            WorkManager.getInstance(ctx)
                    .enqueueUniquePeriodicWork(UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP, request);
        } catch (Throwable ignored) {
        }
    }
}