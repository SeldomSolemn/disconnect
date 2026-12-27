package com.seldomsolemn.disconnect;

import java.util.Calendar;
import java.util.Locale;

/**
 * When a calendar event starts, read from what the model wrote: "2026-12-24 15:00", "tomorrow 3pm", "friday 9:30",
 * "dec 24", "in 2 hours". A small model is better at copying your words for a day than at working out its date, so
 * the words are understood here, on the phone, against the phone's own clock. What was understood is shown to you
 * before anything is done.
 *
 * Nothing of Android is used, so that it can be tried on any computer (tests/WhenTest.java).
 */
final class When {
    /** The start, in the fields of {@code now}'s time zone. For a whole day: that day at 00:00. */
    final Calendar start;
    /** No time of day was given: the event is for the whole day. */
    final boolean allDay;

    private When(Calendar start, boolean allDay) {
        this.start = start;
        this.allDay = allDay;
    }

    private static final String[] DAYS = {"sun", "mon", "tue", "wed", "thu", "fri", "sat"}; // Calendar.SUNDAY is 1
    private static final String[] DAYS_FULL = {"sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday"};
    private static final String[] MONTHS = {"jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"};
    private static final String[] MONTHS_FULL = {"january", "february", "march", "april", "may", "june", "july", "august", "september", "october",
            "november", "december"};
    private static final int MORNING = 1, AFTERNOON = 2, EVENING = 3;

    /** Null when {@code text} names no day and no time, or has a word in it that is not understood. {@code now} is not changed. */
    static When parse(String text, Calendar now) {
        if (text == null) return null;
        String plain = text.toLowerCase(Locale.ROOT).replace(',', ' ').replace('@', ' ')
                .replaceAll("(\\d)t(\\d)", "$1 $2") // 2026-12-24T15:00
                .replaceAll("(\\d)\\s*(a\\.?m\\.?|p\\.?m\\.?)(?![a-z])", "$1 $2") // 3pm, 3 p.m.
                .replaceAll("(\\d)(st|nd|rd|th)\\b", "$1") // 24th
                .replaceAll("\\s+", " ").trim();
        if (plain.isEmpty()) return null;
        String[] words = plain.split(" ");

        Calendar day = null; // the day, once a word has said it
        int hour = -1, minute = 0, part = 0;
        boolean sure = false; // the hour is meant as written: "15:00", "3 pm"
        boolean sameWeekday = false; // "friday", said on a Friday
        for (int i = 0; i < words.length; i++) {
            String w = words[i], next = i + 1 < words.length ? words[i + 1] : "", after = i + 2 < words.length ? words[i + 2] : "";
            if (w.equals("at") || w.equals("on") || w.equals("next") || w.equals("this") || w.equals("the") || w.equals("of")) {
                // "on friday at 3", "next friday", "the 24th of december": the upcoming one either way
            } else if (w.equals("in") && count(next) > 0 && unit(after) != 0) {
                // "in 2 hours": from this minute on
                day = (Calendar) now.clone();
                day.add(unit(after), count(next) * (after.startsWith("week") ? 7 : 1));
                if (unit(after) != Calendar.DAY_OF_YEAR) {
                    hour = day.get(Calendar.HOUR_OF_DAY);
                    minute = day.get(Calendar.MINUTE);
                    sure = true;
                }
                i += 2;
            } else if (w.equals("today")) {
                day = (Calendar) now.clone();
            } else if (w.equals("now")) {
                day = (Calendar) now.clone();
                hour = now.get(Calendar.HOUR_OF_DAY);
                minute = now.get(Calendar.MINUTE);
                sure = true;
            } else if (w.equals("tonight")) {
                day = (Calendar) now.clone();
                part = EVENING;
            } else if (w.equals("tomorrow") || w.equals("tmrw")) {
                day = (Calendar) now.clone();
                day.add(Calendar.DAY_OF_YEAR, 1);
            } else if (w.equals("morning")) {
                part = MORNING;
            } else if (w.equals("afternoon")) {
                part = AFTERNOON;
            } else if (w.equals("evening") || w.equals("night")) {
                part = EVENING;
            } else if (w.equals("noon") || w.equals("midday")) {
                hour = 12;
                minute = 0;
                sure = true;
            } else if (w.equals("midnight")) {
                hour = 0;
                minute = 0;
                sure = true;
            } else if (w.matches("\\d{4}-\\d{1,2}-\\d{1,2}")) {
                String[] p = w.split("-");
                day = date(now, Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]));
                if (day == null) return null;
            } else if (w.matches("\\d{1,2}/\\d{1,2}(/\\d{2}|/\\d{4})?")) {
                // month/day, as it is written where the app's other units (°F, mph) are used; a first number over 12 is the day
                String[] p = w.split("/");
                int a = Integer.parseInt(p[0]), b = Integer.parseInt(p[1]);
                int year = p.length < 3 ? -1 : Integer.parseInt(p[2]) + (p[2].length() == 2 ? 2000 : 0);
                day = a > 12 ? date(now, year, b, a) : date(now, year, a, b);
                if (day == null) return null;
            } else if (weekday(w) != 0) {
                int ahead = (weekday(w) - now.get(Calendar.DAY_OF_WEEK) + 7) % 7;
                day = (Calendar) now.clone();
                day.add(Calendar.DAY_OF_YEAR, ahead);
                sameWeekday = ahead == 0;
            } else if (month(w) >= 0 && number(next) >= 1 && number(next) <= 31) {
                // "dec 24", "december 24 2026"
                int year = after.matches("\\d{4}") ? Integer.parseInt(after) : -1;
                day = date(now, year, month(w) + 1, number(next));
                if (day == null) return null;
                i += year < 0 ? 1 : 2;
            } else if (number(w) >= 1 && number(w) <= 31 && month(next.equals("of") ? after : next) >= 0) {
                // "24 december", "24 dec 2026", "24 of december"
                int at = next.equals("of") ? i + 2 : i + 1;
                String last = at + 1 < words.length ? words[at + 1] : "";
                int year = last.matches("\\d{4}") ? Integer.parseInt(last) : -1;
                day = date(now, year, month(words[at]) + 1, number(w));
                if (day == null) return null;
                i = year < 0 ? at : at + 1;
            } else if (w.matches("\\d{1,2}(:\\d{2}){1,2}") || number(w) >= 0 && number(w) <= 23) {
                // "15:00", "9:30 am", "3 pm", and the bare hour of "at 3"
                String[] p = w.split(":");
                hour = Integer.parseInt(p[0]);
                minute = p.length > 1 ? Integer.parseInt(p[1]) : 0;
                if (hour > 23 || minute > 59) return null;
                sure = hour > 12 || hour == 0 || p[0].length() == 2 && p[0].charAt(0) == '0'; // "15:00", "0:30", "09:30"
                if (half(next) != 0) {
                    if (hour < 1 || hour > 12 && half(next) == 1) return null;
                    if (hour <= 12) hour = hour % 12 + (half(next) == 2 ? 12 : 0); // "15:00 pm" is 15:00
                    sure = true;
                    i++;
                }
            } else {
                return null; // a word that is not understood: better none than a wrong day
            }
        }
        if (hour < 0 && part != 0) {
            hour = part == MORNING ? 9 : part == AFTERNOON ? 15 : 19;
            minute = 0;
        } else if (hour > 0 && hour < 12 && !sure) {
            // an hour without morning or afternoon: the words around it decide, and without any, "at 3" is the afternoon
            // and "at 9" the morning, as people mean them
            if (part == AFTERNOON || part == EVENING || part == 0 && hour <= 7) hour += 12;
        }
        if (day == null && hour < 0) return null;
        boolean allDay = hour < 0;
        Calendar start = day != null ? (Calendar) day.clone() : (Calendar) now.clone();
        start.set(Calendar.HOUR_OF_DAY, allDay ? 0 : hour);
        start.set(Calendar.MINUTE, allDay ? 0 : minute);
        start.set(Calendar.SECOND, 0);
        start.set(Calendar.MILLISECOND, 0);
        // a time alone that has passed today is tomorrow's; "friday at 9", said on a Friday after 9, is next week's
        if (!allDay && day == null && start.before(now)) start.add(Calendar.DAY_OF_YEAR, 1);
        else if (!allDay && sameWeekday && start.before(now)) start.add(Calendar.DAY_OF_YEAR, 7);
        return new When(start, allDay);
    }

    /** A date of the calendar, or null when there is no such day. Without a year ({@code -1}): this year, or the next when it has passed. */
    private static Calendar date(Calendar now, int year, int month, int dayOfMonth) {
        if (month < 1 || month > 12 || dayOfMonth < 1 || dayOfMonth > 31) return null;
        Calendar c = (Calendar) now.clone();
        c.setLenient(false);
        try {
            c.set(year < 0 ? now.get(Calendar.YEAR) : year, month - 1, dayOfMonth);
            c.getTimeInMillis();
            if (year < 0) {
                Calendar endOfThatDay = (Calendar) c.clone();
                endOfThatDay.set(Calendar.HOUR_OF_DAY, 23);
                endOfThatDay.set(Calendar.MINUTE, 59);
                if (endOfThatDay.before(now)) {
                    c.set(now.get(Calendar.YEAR) + 1, month - 1, dayOfMonth);
                    c.getTimeInMillis();
                }
            }
        } catch (IllegalArgumentException e) {
            return null; // 31 February
        }
        c.setLenient(true);
        return c;
    }

    private static int number(String word) {
        return word.matches("\\d{1,4}") ? Integer.parseInt(word) : -1;
    }

    /** "2", "a", "an", "two": how many, or -1. */
    private static int count(String word) {
        if (number(word) > 0) return number(word);
        String[] few = {"", "one", "two", "three", "four", "five", "six"};
        for (int n = 1; n < few.length; n++) if (word.equals(few[n])) return n;
        return word.equals("a") || word.equals("an") ? 1 : -1;
    }

    /** 1 for am, 2 for pm, 0 for neither. */
    private static int half(String word) {
        String w = word.replace(".", "");
        return w.equals("am") ? 1 : w.equals("pm") ? 2 : 0;
    }

    private static int unit(String word) {
        if (word.startsWith("min")) return Calendar.MINUTE;
        if (word.startsWith("hour") || word.equals("hr") || word.equals("hrs")) return Calendar.HOUR_OF_DAY;
        if (word.startsWith("day") || word.startsWith("week")) return Calendar.DAY_OF_YEAR;
        return 0;
    }

    /** Calendar's number of the day of the week, or 0. */
    private static int weekday(String word) {
        for (int d = 0; d < DAYS.length; d++) {
            if (word.equals(DAYS[d]) || word.equals(DAYS_FULL[d]) || word.equals(DAYS_FULL[d] + "s")) return d + 1;
        }
        return word.equals("tues") ? Calendar.TUESDAY : word.equals("thur") || word.equals("thurs") ? Calendar.THURSDAY : 0;
    }

    /** 0 for January, or -1. */
    private static int month(String word) {
        for (int m = 0; m < MONTHS.length; m++) if (word.equals(MONTHS[m]) || word.equals(MONTHS_FULL[m])) return m;
        return word.equals("sept") ? 8 : -1;
    }
}
