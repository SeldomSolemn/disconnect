package com.seldomsolemn.disconnect;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Tries {@link Names} on this computer: javac, then java com.seldomsolemn.disconnect.NamesTest */
public final class NamesTest {
    private static int failures;

    private static void check(boolean ok, String what) {
        if (ok) return;
        failures++;
        System.out.println("FAIL " + what);
    }

    private static void rank(String name, String query, int want) {
        check(Names.rank(name, query) == want, "rank(" + name + ", " + query + "): " + Names.rank(name, query) + ", wanted " + want);
    }

    private static void best(String query, String want, String... names) {
        List<String> list = Arrays.asList(names);
        StringBuilder got = new StringBuilder();
        for (int i : Names.best(list, query)) got.append(got.length() == 0 ? "" : "|").append(list.get(i));
        check(got.toString().equals(want), "best(" + query + "): " + got + ", wanted " + want);
    }

    private static Names.Number row(long contact, String name, String number, String kind, boolean preferred) {
        return new Names.Number(contact, name, number, kind, "Mobile".equals(kind), preferred);
    }

    private static void numbers(String query, boolean forText, String want, Names.Number... rows) {
        StringBuilder got = new StringBuilder();
        for (Names.Number n : Names.numbers(new ArrayList<>(Arrays.asList(rows)), query, forText)) {
            got.append(got.length() == 0 ? "" : "|").append(n.name).append(' ').append(n.number);
        }
        check(got.toString().equals(want), "numbers(" + query + (forText ? ", text" : ", call") + "): " + got + ", wanted " + want);
    }

    public static void main(String[] args) {
        check(Names.plain("Zoë O'Neil-Lee").equals("zoe o neil lee"), "plain: " + Names.plain("Zoë O'Neil-Lee"));
        check(Names.plain("  José   ").equals("jose"), "plain trims");
        check(Names.plain(null).isEmpty(), "plain(null)");

        rank("Sam Lee", "sam lee", Names.EXACT);
        rank("Sam Lee", "SAM  LEE", Names.EXACT);
        rank("YouTube", "you tube", Names.EXACT);
        rank("Sam Lee", "sam", Names.WORDS);
        rank("Sam Lee", "lee sam", Names.WORDS);
        rank("Samantha Roe", "sam", Names.STARTS);
        rank("Bob Samson", "sam", Names.STARTS);
        rank("Sam Lee", "sam l", Names.STARTS);
        rank("YouTube", "tube", Names.INSIDE);
        rank("Sam Lee", "alex", Names.NONE);
        rank("Sam Lee", "sam park", Names.NONE);
        rank("José Álvarez", "jose alvarez", Names.EXACT);
        rank("Sam Lee", "", Names.NONE);
        rank("", "sam", Names.NONE);

        // the closest kind of match wins; equally close ones all stay
        best("sam", "Sam Lee|Sam Park", "Sam Lee", "Samantha Roe", "Sam Park", "Alex");
        best("sam lee", "Sam Lee", "Sam Lee", "Samantha Roe", "Sam Park");
        best("samantha", "Samantha Roe", "Sam Lee", "Samantha Roe");
        best("sa", "Sam Lee|Samantha Roe", "Sam Lee", "Samantha Roe", "Alex");
        best("mom", "Mom", "Mom", "Mom's work", "Momo");
        best("nobody", "", "Sam Lee", "Alex");
        best("youtube", "YouTube", "YouTube", "YouTube Music", "YouTube TV");
        best("youtube music", "YouTube Music", "YouTube", "YouTube Music");
        best("music", "YouTube Music|Amazon Music", "YouTube Music", "Amazon Music", "Musicolet");
        best("maps", "Maps", "Maps", "Organic Maps");
        best("play store", "Google Play Store", "Google Play Store", "Play Games", "Play Books");
        best("tube", "YouTube", "YouTube", "Clock");

        check(Names.appName("the camera app").equals("camera"), "appName the camera app");
        check(Names.appName("Open Spotify").equals("Spotify"), "appName Open Spotify");
        check(Names.appName("my calendar application").equals("calendar"), "appName my calendar application");
        check(Names.appName("App Store").equals("App Store"), "appName App Store");
        check(Names.appName("app").equals("app"), "appName app");
        check(Names.appName(null).isEmpty(), "appName(null)");

        check(Names.sameNumber("+1 (212) 555-0134", "212-555-0134"), "one number written two ways");
        check(Names.sameNumber("2125550134", "212 555 0134"), "one number with and without spaces");
        check(!Names.sameNumber("212-555-0134", "212-555-0135"), "two numbers");
        check(!Names.sameNumber("0134", "212-555-0134"), "a few last digits are not the same number");
        check(!Names.sameNumber("", ""), "no number");

        // one person, one number
        numbers("sam", true, "Sam Lee 212-555-0134", row(1, "Sam Lee", "212-555-0134", "Mobile", false));
        // the same number written twice is one
        numbers("sam", true, "Sam Lee 212-555-0134", row(1, "Sam Lee", "212-555-0134", "Mobile", false), row(1, "Sam Lee", "+1 212 555 0134", "Mobile", false));
        // two people of one name: both, you choose
        numbers("sam", true, "Sam Lee 212-555-0134|Sam Park 212-555-0199",
                row(1, "Sam Lee", "212-555-0134", "Mobile", false), row(2, "Sam Park", "212-555-0199", "Mobile", false),
                row(3, "Samantha Roe", "212-555-0111", "Mobile", false));
        // the full name settles it
        numbers("sam park", true, "Sam Park 212-555-0199",
                row(1, "Sam Lee", "212-555-0134", "Mobile", false), row(2, "Sam Park", "212-555-0199", "Mobile", false));
        // several numbers of one person: a text goes to the mobile one, a call asks
        numbers("alex", true, "Alex Kim 212-555-0170",
                row(4, "Alex Kim", "212-555-0100", "Home", false), row(4, "Alex Kim", "212-555-0170", "Mobile", false), row(4, "Alex Kim", "212-555-0190", "Work", false));
        numbers("alex", false, "Alex Kim 212-555-0100|Alex Kim 212-555-0170|Alex Kim 212-555-0190",
                row(4, "Alex Kim", "212-555-0100", "Home", false), row(4, "Alex Kim", "212-555-0170", "Mobile", false), row(4, "Alex Kim", "212-555-0190", "Work", false));
        // the number you marked as the one to use decides, for a call and for a text
        numbers("alex", false, "Alex Kim 212-555-0190",
                row(4, "Alex Kim", "212-555-0100", "Home", false), row(4, "Alex Kim", "212-555-0170", "Mobile", false), row(4, "Alex Kim", "212-555-0190", "Work", true));
        numbers("alex", true, "Alex Kim 212-555-0190",
                row(4, "Alex Kim", "212-555-0100", "Home", false), row(4, "Alex Kim", "212-555-0170", "Mobile", false), row(4, "Alex Kim", "212-555-0190", "Work", true));
        // no mobile number: a text may go to any of them, so you choose
        numbers("pat", true, "Pat 212-555-0100|Pat 212-555-0190", row(5, "Pat", "212-555-0100", "Home", false), row(5, "Pat", "212-555-0190", "Work", false));
        // the same person kept twice, with the same number, is one choice
        numbers("sam", true, "Sam Lee 212-555-0134", row(1, "Sam Lee", "212-555-0134", "Mobile", false), row(9, "Sam Lee", "(212) 555-0134", "Mobile", false));
        // what the contacts' own search returns for a number is not a name that fits
        numbers("sam", true, "", row(6, "Alex Kim", "726-555-0100", "Mobile", false));
        numbers("sam", true, "");
        // a row without a real number is no way to reach anybody
        numbers("sam", true, "", row(1, "Sam Lee", "-", "Mobile", false));

        System.out.println(failures == 0 ? "ok" : failures + " failed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
