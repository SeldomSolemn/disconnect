package com.seldomsolemn.disconnect;

import java.util.Calendar;
import java.util.TimeZone;

/** Tries {@link ChatDates} on this computer: javac, then java com.seldomsolemn.disconnect.ChatDatesTest */
public final class ChatDatesTest {
    private static int failures;

    private static void check(String want, String got, String what) {
        if (!want.equals(got)) {
            failures++;
            System.out.println("FAIL " + what + ": wanted " + want + ", got " + got);
        }
    }

    private static double at(TimeZone z, int y, int mo, int d, int h) {
        Calendar c = Calendar.getInstance(z);
        c.clear();
        c.set(y, mo - 1, d, h, 30, 0);
        return c.getTimeInMillis() / 1000.0;
    }

    public static void main(String[] args) {
        TimeZone z = TimeZone.getTimeZone("Europe/Berlin");
        long now = (long) (at(z, 2026, 12, 21, 10) * 1000);
        check("today", ChatDates.key(at(z, 2026, 12, 21, 0), now, z), "just after midnight");
        check("today", ChatDates.key(at(z, 2026, 12, 21, 9), now, z), "this morning");
        check("yesterday", ChatDates.key(at(z, 2026, 12, 20, 23), now, z), "late yesterday");
        check("week", ChatDates.key(at(z, 2026, 12, 19, 12), now, z), "2 days");
        check("week", ChatDates.key(at(z, 2026, 12, 15, 12), now, z), "6 days");
        check("month", ChatDates.key(at(z, 2026, 12, 14, 12), now, z), "7 days");
        check("month", ChatDates.key(at(z, 2026, 11, 22, 12), now, z), "29 days");
        check("m-2026-11", ChatDates.key(at(z, 2026, 11, 21, 12), now, z), "30 days");
        check("m-2026-10", ChatDates.key(at(z, 2026, 10, 3, 12), now, z), "October");
        check("today", ChatDates.key(0, now, z), "no time");
        check("today", ChatDates.key(at(z, 2026, 12, 22, 1), now, z), "clock ahead");
        // across the end of daylight saving time (1 November 2026)
        long nov = (long) (at(z, 2026, 11, 3, 10) * 1000);
        check("yesterday", ChatDates.key(at(z, 2026, 11, 2, 12), nov, z), "dst yesterday");
        check("week", ChatDates.key(at(z, 2026, 11, 1, 12), nov, z), "dst 2 days");
        java.util.Locale.setDefault(java.util.Locale.US);
        check("November 2026", ChatDates.label("m-2026-11", at(z, 2026, 11, 21, 12), now, z), "label");
        check("Previous 7 days", ChatDates.label("week", 0, now, z), "week label");
        if (failures == 0) System.out.println("ChatDatesTest: all passed");
        else System.exit(1);
    }
}
