package com.seldomsolemn.disconnect;

import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;

/** Tries {@link When} on this computer: javac, then java com.seldomsolemn.disconnect.WhenTest */
public final class WhenTest {
    private static int failures;

    /** Tuesday 22 December 2026, 14:05, in a zone west of Greenwich. */
    private static Calendar now() {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("America/Denver"), Locale.US);
        c.clear();
        c.set(2026, Calendar.DECEMBER, 22, 14, 5, 0);
        return c;
    }

    /** {@code want}: "2026-12-24 15:00", "2026-12-24" for a whole day, or null for not understood. */
    private static void is(String said, String want) {
        is(said, want, now());
    }

    private static void is(String said, String want, Calendar now) {
        When got = When.parse(said, now);
        String shown = got == null ? null : String.format(Locale.US, got.allDay ? "%04d-%02d-%02d" : "%04d-%02d-%02d %02d:%02d",
                got.start.get(Calendar.YEAR), got.start.get(Calendar.MONTH) + 1, got.start.get(Calendar.DAY_OF_MONTH),
                got.start.get(Calendar.HOUR_OF_DAY), got.start.get(Calendar.MINUTE));
        if (want == null ? shown != null : !want.equals(shown)) {
            failures++;
            System.out.println("FAIL parse(" + said + "): " + shown + ", wanted " + want);
        }
    }

    public static void main(String[] args) {
        // a date and a time as the tool's description asks for them
        is("2026-12-24 15:00", "2026-12-24 15:00");
        is("2026-12-24T15:00", "2026-12-24 15:00");
        is("2026-12-24T15:00:00", "2026-12-24 15:00");
        is("2026-12-24 09:30", "2026-12-24 09:30");
        is("2026-12-24 3pm", "2026-12-24 15:00");
        is("2026-12-24 3:30 PM", "2026-12-24 15:30");
        is("2026-12-24 at 12:15 am", "2026-12-24 00:15");
        is("2026-12-24", "2026-12-24");
        is("2027-01-05 08:00", "2027-01-05 08:00");
        is("2026-1-5 8:00", "2026-01-05 08:00");
        // the day in words: the phone works out the date
        is("tomorrow 15:00", "2026-12-23 15:00");
        is("Tomorrow at 3pm", "2026-12-23 15:00");
        is("tomorrow", "2026-12-23");
        is("today 18:30", "2026-12-22 18:30");
        is("today", "2026-12-22");
        is("tonight 8pm", "2026-12-22 20:00");
        is("tonight at 8", "2026-12-22 20:00");
        is("tonight", "2026-12-22 19:00");
        is("tomorrow morning", "2026-12-23 09:00");
        is("tomorrow morning at 7", "2026-12-23 07:00");
        is("tomorrow afternoon", "2026-12-23 15:00");
        is("tomorrow evening at 6:30", "2026-12-23 18:30");
        is("noon tomorrow", "2026-12-23 12:00");
        is("tomorrow at noon", "2026-12-23 12:00");
        is("midnight", "2026-12-23 00:00");
        // days of the week: the next one, and today's only while its time is still to come
        is("friday 15:00", "2026-12-25 15:00");
        is("Friday at 9:30am", "2026-12-25 09:30");
        is("next friday 3pm", "2026-12-25 15:00");
        is("on monday at 10", "2026-12-28 10:00");
        is("wed", "2026-12-23");
        is("tuesday 16:00", "2026-12-22 16:00");
        is("tuesday 09:00", "2026-12-29 09:00");
        is("tuesday", "2026-12-22");
        is("thurs 8pm", "2026-12-24 20:00");
        // months
        is("dec 24 3pm", "2026-12-24 15:00");
        is("December 24th at 15:00", "2026-12-24 15:00");
        is("24 december 2026 15:00", "2026-12-24 15:00");
        is("the 24th of december", "2026-12-24");
        is("jan 5 10:00", "2027-01-05 10:00"); // already past this year: the next one
        is("dec 22", "2026-12-22"); // today is not past
        is("dec 21", "2027-12-21");
        is("March 3, 2027 at 2 pm", "2027-03-03 14:00");
        is("12/24 3pm", "2026-12-24 15:00");
        is("12/24/2026 15:00", "2026-12-24 15:00");
        is("12/24/26", "2026-12-24");
        is("24/12 15:00", "2026-12-24 15:00");
        // from now
        is("in 2 hours", "2026-12-22 16:05");
        is("in 30 minutes", "2026-12-22 14:35");
        is("in an hour", "2026-12-22 15:05");
        is("in 3 days", "2026-12-25");
        is("in 2 weeks", "2027-01-05");
        is("now", "2026-12-22 14:05");
        // a time alone: today, or tomorrow when it has passed
        is("15:00", "2026-12-22 15:00");
        is("9:00", "2026-12-23 09:00");
        is("at 3", "2026-12-22 15:00");
        is("at 9", "2026-12-23 09:00");
        is("14:00", "2026-12-23 14:00");
        is("15:00 pm", "2026-12-22 15:00");
        // an hour as written when it says so itself
        is("tomorrow 03:30", "2026-12-23 03:30");
        is("tomorrow 3:30", "2026-12-23 15:30");
        is("tomorrow 0:30", "2026-12-23 00:30");
        is("tomorrow 12:30", "2026-12-23 12:30");
        is("tomorrow 12am", "2026-12-23 00:00");
        is("tomorrow 12pm", "2026-12-23 12:00");
        // not a day and time: better none than a wrong one
        is("", null);
        is(null, null);
        is("soon", null);
        is("dentist appointment", null);
        is("2026-02-30 10:00", null);
        is("2026-13-01", null);
        is("tomorrow 25:00", null);
        is("tomorrow 10:75", null);
        is("tomorrow 13am", null);
        is("next week sometime", null);
        is("2026", null);
        // the end of a year and of a month
        Calendar eve = now();
        eve.set(2026, Calendar.DECEMBER, 31, 23, 30, 0);
        is("tomorrow 10:00", "2027-01-01 10:00", eve);
        is("in an hour", "2027-01-01 00:30", eve);
        is("friday 10:00", "2027-01-01 10:00", eve);
        is("9:00", "2027-01-01 09:00", eve);
        // a leap day only in a leap year
        is("2028-02-29", "2028-02-29");
        is("2027-02-29", null);
        // `now` is left as it was
        Calendar kept = now();
        When.parse("tomorrow 15:00", kept);
        if (kept.getTimeInMillis() != now().getTimeInMillis()) {
            failures++;
            System.out.println("FAIL parse changed the time it was given");
        }
        System.out.println(failures == 0 ? "ok" : failures + " failed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
