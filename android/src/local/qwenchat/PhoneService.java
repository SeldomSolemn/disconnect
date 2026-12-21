package local.qwenchat;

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
import android.os.PowerManager;

/**
 * Runs only while a model file is on its way to the phone or the model on the phone is writing a reply: Android
 * would otherwise freeze the app when it leaves the screen, and let the processor sleep. It holds a wake lock for
 * that time and shows what is going on. Nothing here talks to anything but your own server, and a reply written on
 * the phone talks to nothing at all.
 */
public final class PhoneService extends Service {
    private static final String CHANNEL = "phone", READY = "ready";
    private static final int ID = 3, ID_READY = 4;
    private static final long LONGEST = 3 * 60 * 60 * 1000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile PhoneService instance;
    private static PowerManager.WakeLock lock;

    private int lastStart;

    /** Call when a transfer or a reply begins (the app is on the screen then, which is when Android allows it). */
    static void start(Context c) {
        try {
            c.startForegroundService(new Intent(c, PhoneService.class));
        } catch (RuntimeException e) {
            // Android did not allow it this time: the work goes on for as long as the app stays on the screen
        }
    }

    /**
     * Call when what is going on has changed: the notice is brought up to date, and the service ends with the work.
     * It ends itself, on the main thread and only if no later start is still on its way, so that a start that
     * Android has not delivered yet is never met by a service that has just gone.
     */
    static void update(Context c) {
        MAIN.post(() -> {
            PhoneService service = instance;
            if (service != null) service.refresh(service.lastStart);
        });
    }

    /** A reply written on the phone has ended while the app was off the screen. */
    static void replyReady(Context c, String chatId, String title, String status) {
        String text = "error".equals(status) ? "The reply failed." : "stopped".equals(status) ? "The reply was stopped." : "The reply is ready.";
        tell(c, chatId, title, text);
    }

    /** The reply on the phone waits for an answer while the app is off the screen: a question about a tool, or the position. */
    static void asks(Context c, String chatId, String title, boolean question) {
        tell(c, chatId, title, question ? "The model asks to use a tool. Open the app to answer." : "The reply waits for the phone's position. Open the app.");
    }

    private static void tell(Context c, String chatId, String title, String text) {
        if (!ReplyService.allowed(c)) return;
        try {
            channels(c);
            c.getSystemService(NotificationManager.class).notify(ID_READY, notice(c, READY, title, text, false, chatId));
        } catch (RuntimeException e) {
            // no notification this time; the chat shows the same when it is opened
        }
    }

    /** Call when the app is on the screen again. */
    static void seen(Context c) {
        c.getSystemService(NotificationManager.class).cancel(ID_READY);
    }

    private static void channels(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        NotificationChannel progress = new NotificationChannel(CHANNEL, "On-device model", NotificationManager.IMPORTANCE_LOW);
        progress.setShowBadge(false);
        nm.createNotificationChannel(progress);
        nm.createNotificationChannel(new NotificationChannel(READY, "Reply ready", NotificationManager.IMPORTANCE_DEFAULT));
    }

    private static Notification notice(Context c, String channel, String title, String text, boolean ongoing, String chatId) {
        Intent intent = new Intent(c, MainActivity.class).setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (chatId != null) intent.putExtra("chat", chatId);
        PendingIntent open = PendingIntent.getActivity(c, ongoing ? 1 : 2, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(c, channel)
                .setSmallIcon(R.drawable.ic_stat)
                .setColor(Ui.color(c, R.color.accent)) // without one Android 16 draws the icon's badge as a blank white circle
                .setContentTitle(title == null || title.isEmpty() ? c.getString(R.string.app_name) : title)
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
                .setOnlyAlertOnce(true)
                .build();
    }

    /** The processor is kept awake while something is computed or received, and let go while a reply waits for you. */
    private static synchronized void hold(Context c, boolean on) {
        if (lock == null) {
            lock = ((PowerManager) c.getApplicationContext().getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "disconnect:phone-model");
            lock.setReferenceCounted(false);
        }
        if (on) lock.acquire(LONGEST); // let go when the work ends; the limit is for a service that Android never gets to end
        else if (lock.isHeld()) lock.release();
    }

    /** On the main thread: shows what is going on now, or ends the service when nothing is. */
    private void refresh(int startId) {
        App app = (App) getApplication();
        String text = app.phone.activity();
        if (text == null) {
            hold(this, false);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(startId); // does nothing when a later start is on its way: that one decides again
            return;
        }
        hold(this, !app.phone.waiting());
        try {
            getSystemService(NotificationManager.class).notify(ID, notice(this, CHANNEL, null, text, true, null));
        } catch (RuntimeException e) {
            // the notice keeps its earlier words
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        lastStart = startId;
        channels(this);
        App app = (App) getApplication();
        String text = app.phone.activity();
        Notification notice = notice(this, CHANNEL, null, text == null ? "Working…" : text, true, null);
        // always, and before anything else: Android ends an app whose service was started this way and does not say so
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            else startForeground(ID, notice);
        } catch (RuntimeException e) {
            // Android did not allow it after all: the work goes on for as long as the app stays on the screen
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        refresh(startId);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        hold(this, false);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
