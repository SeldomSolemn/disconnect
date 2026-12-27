package com.seldomsolemn.disconnect;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * The groups of the list of chats by the day each chat was last changed, in the phone's own time zone:
 * Today, Yesterday, Previous 7 days, Previous 30 days, and then one group for each month ("November 2026").
 */
final class ChatDates {
    private ChatDates() {}

    /** The key of the group: "today", "yesterday", "week", "month", or "m-YYYY-MM" for an older month. */
    static String key(double updated, long now, TimeZone zone) {
        int days = daysAgo(updated, now, zone);
        if (days <= 0) return "today";
        if (days == 1) return "yesterday";
        if (days < 7) return "week";
        if (days < 30) return "month";
        SimpleDateFormat month = new SimpleDateFormat("yyyy-MM", Locale.US);
        month.setTimeZone(zone);
        return "m-" + month.format(new Date(millis(updated, now)));
    }

    /** What the group is called in the list. */
    static String label(String key, double updated, long now, TimeZone zone) {
        switch (key) {
            case "today": return "Today";
            case "yesterday": return "Yesterday";
            case "week": return "Previous 7 days";
            case "month": return "Previous 30 days";
            default:
                SimpleDateFormat format = new SimpleDateFormat("MMMM yyyy", Locale.getDefault());
                format.setTimeZone(zone);
                return format.format(new Date(millis(updated, now)));
        }
    }

    /** Whether the group is open when the user has not opened or closed it: Today and Yesterday. */
    static boolean openByDefault(String key) {
        return "today".equals(key) || "yesterday".equals(key);
    }

    /** Calendar days between the day of {@code updated} (seconds) and today; a chat without a time counts as today. */
    static int daysAgo(double updated, long now, TimeZone zone) {
        Calendar then = midnight(millis(updated, now), zone), today = midnight(now, zone);
        long diff = today.getTimeInMillis() - then.getTimeInMillis();
        // the clocks may have changed in between: round to whole days
        return (int) Math.round(diff / 86_400_000.0);
    }

    private static long millis(double updated, long now) {
        return updated > 0 ? (long) (updated * 1000) : now;
    }

    private static Calendar midnight(long millis, TimeZone zone) {
        Calendar c = Calendar.getInstance(zone);
        c.setTimeInMillis(millis);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c;
    }
}
