package local.qwenchat;

import android.app.Application;

import java.util.ArrayList;
import java.util.List;

public final class App extends Application {
    Prefs prefs;
    Api api;
    /** The model that runs on the phone itself, its files, and the chats kept on the phone. */
    Phone phone;
    /** The microphone and the voice that reads answers aloud, both on the phone itself. */
    Voice voice;
    /** Files picked for the next message. Kept here so they survive the screen being rebuilt. */
    final List<Attach> files = new ArrayList<>();

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = new Prefs(this);
        api = new Api(prefs);
        phone = new Phone(this);
        voice = new Voice(this);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (phone != null) phone.trim(level);
        if (voice != null && level >= 40) voice.trim(); // 40: TRIM_MEMORY_BACKGROUND
    }
}
