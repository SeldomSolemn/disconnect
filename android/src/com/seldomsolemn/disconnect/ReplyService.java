package com.seldomsolemn.disconnect;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs only while the app is off the screen and a reply is still being written: it keeps the
 * connection alive (Android would otherwise freeze the app) and tells you when the reply is done.
 * Nothing but the phone and your server is involved; there is no push service.
 */
public final class ReplyService extends Service {
    private static final String PROGRESS = "progress", READY = "ready";
    private static final int ID_PROGRESS = 1, ID_READY = 2;
    private static final long LONGEST = 3 * 60 * 60 * 1000L;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private AtomicBoolean cancel;

    static boolean allowed(Context c) {
        App app = (App) c.getApplicationContext();
        return app.prefs.notifyReplies() && c.getSystemService(NotificationManager.class).areNotificationsEnabled();
    }

    /** Call when the app leaves the screen while a reply is being written. */
    static void watch(Context c, String chatId, String title, int seq) {
        if (!allowed(c)) return;
        Intent intent = new Intent(c, ReplyService.class).putExtra("chat", chatId).putExtra("title", title).putExtra("seq", seq);
        try {
            c.startForegroundService(intent);
        } catch (RuntimeException e) {
            // Android did not allow it this time: the reply is still written, there is just no notice
        }
    }

    /** Call when the app is on the screen again. */
    static void stop(Context c) {
        c.stopService(new Intent(c, ReplyService.class));
        c.getSystemService(NotificationManager.class).cancel(ID_READY);
    }

    private void channels() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel progress = new NotificationChannel(PROGRESS, "Reply being written", NotificationManager.IMPORTANCE_LOW);
        progress.setShowBadge(false);
        nm.createNotificationChannel(progress);
        nm.createNotificationChannel(new NotificationChannel(READY, "Reply ready", NotificationManager.IMPORTANCE_DEFAULT));
    }

    private PendingIntent open(String chatId) {
        Intent intent = new Intent(this, MainActivity.class)
                .setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("chat", chatId);
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification notice(String channel, String chatId, String title, String text, boolean ongoing) {
        return new Notification.Builder(this, channel)
                .setSmallIcon(R.drawable.ic_stat)
                .setColor(Ui.color(this, R.color.accent)) // without one Android 16 draws the icon's badge as a blank white circle
                .setContentTitle(title == null || title.isEmpty() ? getString(R.string.app_name) : title)
                .setContentText(text)
                .setContentIntent(open(chatId))
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
                .setOnlyAlertOnce(true)
                .build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        channels();
        String chatId = intent == null ? null : intent.getStringExtra("chat");
        String title = intent == null ? null : intent.getStringExtra("title");
        Notification progress = notice(PROGRESS, chatId, title, "Writing a reply…", true);
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID_PROGRESS, progress, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(ID_PROGRESS, progress);
        if (chatId == null) {
            finish();
            return START_NOT_STICKY;
        }
        if (cancel != null) cancel.set(true);
        App app = (App) getApplication();
        follow(chatId, title, Math.max(0, intent.getIntExtra("seq", 0)));
        ui.removeCallbacksAndMessages(null);
        ui.postDelayed(this::finish, LONGEST);
        return START_NOT_STICKY;
    }

    private void follow(String chatId, String title, int seq) {
        App app = (App) getApplication();
        cancel = app.api.follow(chatId, seq, event -> {
            String type = event.optString("t");
            String state = "s".equals(type) ? event.optString("state") : "";
            if ("ask".equals(state) || "need".equals(state)) {
                // the reply waits for an answer that only the open app can give: say so and stop watching
                String kind = event.optString("kind", "web");
                String text = "need".equals(state) ? "Open the chat to share your location"
                        : "location".equals(kind) ? "Asks for your location"
                        : "web".equals(kind) ? "Asks to search the web: " + event.optString("q")
                        : "code".equals(kind) ? "Asks to run " + event.optString("label") + ": " + event.optString("q")
                        : "Asks to use " + event.optString("label");
                getSystemService(NotificationManager.class).notify(ID_READY, notice(READY, chatId, title, text, false));
                finish();
                return true;
            }
            if (!"end".equals(type) && !"idle".equals(type)) return false;
            if (event.optBoolean("next")) {
                // a message that was waiting has been sent: its reply is the one to wait for now
                ui.post(() -> follow(chatId, title, 0));
                return true;
            }
            String status = event.optString("status", "done");
            String text = "error".equals(status) ? "The reply failed" : "stopped".equals(status) ? "The reply was stopped" : "The reply is ready";
            getSystemService(NotificationManager.class).notify(ID_READY, notice(READY, chatId, title, text, false));
            finish();
            return true;
        }, this::finish);
    }

    private void finish() {
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (cancel != null) cancel.set(true);
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
