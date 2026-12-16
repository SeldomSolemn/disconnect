package local.qwenchat;

import android.app.Application;

import java.util.ArrayList;
import java.util.List;

public final class App extends Application {
    Prefs prefs;
    Api api;
    /** Files picked for the next message. Kept here so they survive the screen being rebuilt. */
    final List<Attach> files = new ArrayList<>();

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = new Prefs(this);
        api = new Api(prefs);
    }
}
