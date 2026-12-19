package com.zimberkik.noscreentime;

/**
 * Подписи для экрана и для txt-экспорта — одна и та же математика,
 * чтобы файл и приложение никогда не расходились.
 */
final class Snapshot {

    /** Бонусный месяц (30 × 24 ч), который прибавляется к блоку «ВСЕГО». */
    static final long BONUS_MONTH_MS = 30L * TimeCore.DAY_MS;

    private Snapshot() {
    }

    /** "15 ч 59 мин" */
    static String todayValue(long todayMs) {
        long mins = todayMs / 60000L;
        return (mins / 60L) + " ч " + (mins % 60L) + " мин";
    }

    static int todayPercent(long todayMs) {
        int p = (int) (((float) todayMs / TimeCore.DAY_MS) * 100f);
        return Math.min(p, 100);
    }

    /** "3 д. 5 ч" или "16 ч 20 мин" */
    static String weekValue(long weekMs) {
        long mins = weekMs / 60000L;
        long hours = mins / 60L;
        if (hours >= 24L) return (hours / 24L) + " д. " + (hours % 24L) + " ч";
        return hours + " ч " + (mins % 60L) + " мин";
    }

    static int weekPercent(long weekMs, long now) {
        long elapsed = now - TimeCore.startOfWeek(now);
        if (elapsed <= 0L) return 0;
        int p = (int) (((float) weekMs / elapsed) * 100f);
        return Math.min(p, 100);
    }

    /** "912 ч" */
    static String totalValue(long totalWithBonusMs) {
        return (totalWithBonusMs / 3600000L) + " ч";
    }

    /** "1 мес. 2 нед. 3 дн." — подпись под «ВСЕГО». */
    static String savedText(long totalWithBonusMs) {
        long totalMinutes = totalWithBonusMs / 60000L;
        long totalHours = totalMinutes / 60L;
        long totalDays = totalHours / 24L;

        if (totalDays > 0) {
            long years = totalDays / 365;
            totalDays %= 365;
            long months = totalDays / 30;
            totalDays %= 30;
            long weeks = totalDays / 7;
            long days = totalDays % 7;

            StringBuilder sb = new StringBuilder();
            if (years > 0) sb.append(years).append(" г. ");
            if (months > 0) sb.append(months).append(" мес. ");
            if (weeks > 0) sb.append(weeks).append(" нед. ");
            if (days > 0 || sb.length() == 0) sb.append(days).append(" дн. ");
            return sb.toString().trim();
        } else if (totalHours > 0) {
            return totalHours + " ч " + (totalMinutes % 60) + " мин";
        } else {
            return totalMinutes + " мин";
        }
    }
}
