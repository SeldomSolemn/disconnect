package com.seldomsolemn.disconnect;

/** Tries who may use the app without a session: javac, then java com.seldomsolemn.disconnect.OfflineGateTest */
public final class OfflineGateTest {
    private static int failures;

    private static void check(boolean got, boolean want, String what) {
        if (got != want) {
            failures++;
            System.out.println("FAIL " + what);
        }
    }

    public static void main(String[] args) {
        check(OfflineGate.usableWithoutSession(false, false), false, "first start, nothing chosen: the first screen");
        check(OfflineGate.usableWithoutSession(false, true), true, "Use offline chosen, no model yet: the app opens");
        check(OfflineGate.usableWithoutSession(true, false), true, "a model on the phone, signed out: the app stays");
        check(OfflineGate.usableWithoutSession(true, true), true, "offline with a model: the app stays");
        System.out.println(failures == 0 ? "OfflineGateTest: all passed" : failures + " failed");
        if (failures != 0) System.exit(1);
    }
}
