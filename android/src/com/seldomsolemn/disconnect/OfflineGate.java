package com.seldomsolemn.disconnect;

/** Whether the app may be used without a session with the server, and when the first screen is shown instead. */
final class OfflineGate {
    private OfflineGate() {}

    /**
     * Without a session the app is still usable when a model is on the phone, or when "Use offline" was chosen.
     * Otherwise the first screen ("Connect to your server") is shown.
     */
    static boolean usableWithoutSession(boolean modelOnPhone, boolean offlineChosen) {
        return modelOnPhone || offlineChosen;
    }
}
