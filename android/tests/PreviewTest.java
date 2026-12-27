package com.seldomsolemn.disconnect;

/** Tries the line a sample of a voice says: javac, then java com.seldomsolemn.disconnect.PreviewTest */
public final class PreviewTest {
    private static int failures, checks;

    private static void check(String name, String want) {
        checks++;
        String got = Voice.previewText(name);
        if (!want.equals(got)) {
            failures++;
            System.out.println("FAIL " + name + ":\n  wanted " + want + "\n  got    " + got);
        }
    }

    public static void main(String[] args) {
        check("default", "Hi, this is the default voice. Ready when you are.");
        check("Harper", "Hi, this is Harper. Ready when you are.");
        check("Tilly", "Hi, this is Tilly. Ready when you are.");
        check("Captain Silas Blackwater", "Hi, this is Captain Silas Blackwater. Ready when you are.");
        check("Default", "Hi, this is Default. Ready when you are.");
        System.out.println(failures == 0 ? "all " + checks + " checks passed" : failures + " of " + checks + " failed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
