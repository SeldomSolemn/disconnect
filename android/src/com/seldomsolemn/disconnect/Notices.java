package com.seldomsolemn.disconnect;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.os.Parcelable;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * What Android's "notification access" gives the model on the phone, for the two things that cannot be had without
 * it: which song or video is playing, and what the messages say that are waiting in your notifications (with a
 * reply written into one of them, the way a car or a watch does it).
 *
 * The access is yours to give, in Android's settings, and the app does nothing with it unless you have: both tools
 * are off until then. Android gives a listener every notification of the phone, so this one is built to hold as
 * little as it can. It keeps nothing and looks at nothing as notifications come and go. Whenever Android connects
 * it and nobody has asked for anything, it tells Android to let go of it again ({@link #requestUnbind}); it is
 * connected for the moment a call of the model reads the waiting messages, which you allowed, and let go right
 * after. What is playing is asked of Android's media sessions, which only want the access to be given, not held.
 */
public final class Notices extends NotificationListenerService {
    /** Android gets this long to connect the listener when a call needs it. */
    private static final long CONNECT_MS = 4000;
    private static final int MAX_MESSAGES = 10, MAX_PER_CHAT = 3, MAX_TEXT = 240;

    private static final Object LOCK = new Object();
    private static Notices connected;
    /** Calls that are using the listener right now, or waiting for it. */
    private static int users;

    @Override
    public void onListenerConnected() {
        synchronized (LOCK) {
            connected = this;
            LOCK.notifyAll();
            if (users == 0) letGo(this); // nobody asked: Android may take it back until somebody does
        }
    }

    @Override
    public void onListenerDisconnected() {
        synchronized (LOCK) {
            if (connected == this) connected = null;
        }
    }

    @Override
    public void onDestroy() {
        synchronized (LOCK) {
            if (connected == this) connected = null;
        }
        super.onDestroy();
    }

    /** With {@link #LOCK} held. The next call has Android connect a listener anew and waits for that one. */
    private static void letGo(Notices service) {
        if (connected == service) connected = null;
        try {
            service.requestUnbind();
        } catch (RuntimeException ignored) {
            // Android has it disconnected already
        }
    }

    private static ComponentName component(Context c) {
        return new ComponentName(c, Notices.class);
    }

    /** Whether you have given this app notification access in Android's settings. */
    static boolean granted(Context c) {
        String on = Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
        if (on == null) return false;
        ComponentName mine = component(c);
        for (String one : on.split(":")) {
            ComponentName name = ComponentName.unflattenFromString(one);
            if (mine.equals(name)) return true;
        }
        return false;
    }

    /** Android's page where the access is given: this app's own switch where Android has such a page, else the list of apps. */
    static Intent settings(Context c) {
        if (Build.VERSION.SDK_INT >= 30) {
            return new Intent("android.settings.NOTIFICATION_LISTENER_DETAIL_SETTINGS")
                    .putExtra("android.provider.extra.NOTIFICATION_LISTENER_COMPONENT_NAME", component(c).flattenToString());
        }
        return new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
    }

    /** Why a call could not look at the notifications. */
    static final class NoAccess extends Exception {
        NoAccess(String why) {
            super(why);
        }
    }

    private interface Use<T> {
        T with(Notices service) throws NoAccess;
    }

    /**
     * Has Android connect the listener, does {@code use} with it, and lets go of it again. Blocks while Android
     * connects, so never on the main thread, where the connection is announced.
     */
    private static <T> T with(Context c, Use<T> use) throws NoAccess {
        if (!granted(c)) throw new NoAccess("this app has no notification access. The user can give it in Tools on this phone");
        if (Looper.myLooper() == Looper.getMainLooper()) throw new NoAccess("the notifications cannot be read from here");
        Notices service;
        synchronized (LOCK) {
            users++;
            if (connected == null) {
                try {
                    requestRebind(component(c));
                } catch (RuntimeException ignored) {
                    // waited for below all the same: Android may be connecting it already
                }
                long until = SystemClock.elapsedRealtime() + CONNECT_MS;
                while (connected == null) {
                    long left = until - SystemClock.elapsedRealtime();
                    if (left <= 0) break;
                    try {
                        LOCK.wait(left);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
            service = connected;
        }
        try {
            if (service == null) throw new NoAccess("Android did not connect the notifications in time. Try again");
            return use.with(service);
        } catch (SecurityException e) {
            throw new NoAccess("Android did not let the app read the notifications");
        } finally {
            synchronized (LOCK) {
                if (--users <= 0) {
                    users = 0;
                    if (connected != null) letGo(connected);
                }
            }
        }
    }

    // ---- messages ------------------------------------------------------------------------------
    /** A message that waits in a notification. */
    static final class Message {
        /** The app it is in ("Messages"), the conversation ("Sam Lee", "Family") and who wrote it. */
        String app = "", chat = "", from = "", text = "";
        long when;
        /** Android's key of the notification, and whether an answer can be written into it. */
        String key = "";
        boolean canReply;
    }

    /**
     * The messages waiting in your notifications, newest first: at most {@link #MAX_MESSAGES}, of one conversation
     * the last {@link #MAX_PER_CHAT}. Only notifications that an app marked as messages between people count; mail,
     * news and everything else is not looked at.
     */
    static List<Message> messages(Context c) throws NoAccess {
        return with(c, service -> {
            StatusBarNotification[] all = service.getActiveNotifications();
            List<Message> out = new ArrayList<>();
            PackageManager apps = c.getPackageManager();
            for (int i = 0; all != null && i < all.length; i++) {
                StatusBarNotification posted = all[i];
                Notification n = posted == null ? null : posted.getNotification();
                if (n == null || n.extras == null || c.getPackageName().equals(posted.getPackageName())) continue;
                if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0 || posted.isOngoing()) continue;
                Bundle x = n.extras;
                Parcelable[] listed = x.getParcelableArray(Notification.EXTRA_MESSAGES);
                if (!Notification.CATEGORY_MESSAGE.equals(n.category) && (listed == null || listed.length == 0)) continue;
                String app = posted.getPackageName();
                try {
                    app = String.valueOf(apps.getApplicationLabel(apps.getApplicationInfo(posted.getPackageName(), 0)));
                } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
                    // an app this one cannot see: its package name says which it is
                }
                String title = text(x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE));
                if (title.isEmpty()) title = text(x.getCharSequence(Notification.EXTRA_TITLE));
                boolean canReply = replyAction(n) != null;
                List<Message> own = new ArrayList<>();
                for (int k = 0; listed != null && k < listed.length; k++) {
                    // one message as Notification.MessagingStyle keeps it; a message without a sender is one of your own
                    if (!(listed[k] instanceof Bundle)) continue;
                    Bundle one = (Bundle) listed[k];
                    String from = text(one.getCharSequence("sender")), said = text(one.getCharSequence("text"));
                    if (from.isEmpty() || said.isEmpty()) continue;
                    Message m = new Message();
                    m.from = from;
                    m.text = said;
                    m.when = one.getLong("time", posted.getPostTime());
                    own.add(m);
                }
                if (own.isEmpty()) {
                    String said = text(x.getCharSequence(Notification.EXTRA_BIG_TEXT));
                    if (said.isEmpty()) said = text(x.getCharSequence(Notification.EXTRA_TEXT));
                    if (said.isEmpty() || title.isEmpty()) continue;
                    Message m = new Message();
                    m.from = title;
                    m.text = said;
                    m.when = n.when > 0 ? n.when : posted.getPostTime();
                    own.add(m);
                }
                for (int k = Math.max(0, own.size() - MAX_PER_CHAT); k < own.size(); k++) {
                    Message m = own.get(k);
                    m.app = app;
                    m.chat = title.isEmpty() ? m.from : title;
                    m.text = m.text.length() > MAX_TEXT ? m.text.substring(0, MAX_TEXT).trim() + "…" : m.text;
                    m.key = posted.getKey();
                    m.canReply = canReply;
                    out.add(m);
                }
            }
            Collections.sort(out, (a, b) -> Long.compare(b.when, a.when));
            return out.size() > MAX_MESSAGES ? new ArrayList<>(out.subList(0, MAX_MESSAGES)) : out;
        });
    }

    private static String text(CharSequence words) {
        return words == null ? "" : words.toString().replaceAll("\\s+", " ").trim();
    }

    /** The action of a notification that takes a written answer, or null: among its own actions first, then those it has for a watch. */
    private static Notification.Action replyAction(Notification n) {
        List<Notification.Action> all = new ArrayList<>();
        if (n.actions != null) Collections.addAll(all, n.actions);
        try {
            all.addAll(new Notification.WearableExtender(n).getActions());
        } catch (RuntimeException ignored) {
            // extras this app cannot read: the notification's own actions are all there is
        }
        for (Notification.Action action : all) {
            RemoteInput[] inputs = action == null ? null : action.getRemoteInputs();
            if (inputs == null || action.actionIntent == null) continue;
            for (RemoteInput input : inputs) if (input.getAllowFreeFormInput()) return action;
        }
        return null;
    }

    /**
     * Writes {@code message} into the reply field of the notification with this key and sends it off, which is the
     * messaging app's doing from there on: it sends it the way it sends what you type under the notification.
     */
    static void reply(Context c, String key, String message) throws NoAccess {
        with(c, service -> {
            StatusBarNotification[] found = service.getActiveNotifications(new String[]{key});
            Notification n = found == null || found.length == 0 || found[0] == null ? null : found[0].getNotification();
            Notification.Action action = n == null ? null : replyAction(n);
            if (action == null) throw new NoAccess("that message's notification is gone, so it cannot be answered from here any more");
            Bundle typed = new Bundle();
            for (RemoteInput input : action.getRemoteInputs()) {
                if (input.getAllowFreeFormInput()) typed.putCharSequence(input.getResultKey(), message);
            }
            Intent fill = new Intent();
            RemoteInput.addResultsToIntent(action.getRemoteInputs(), fill, typed);
            try {
                action.actionIntent.send(c, 0, fill);
            } catch (PendingIntent.CanceledException e) {
                throw new NoAccess("the messaging app no longer takes an answer for that notification");
            }
            return null;
        });
    }

    // ---- what is playing -----------------------------------------------------------------------
    /** What a player says about itself. */
    static final class Playing {
        String app = "", title = "", artist = "", album = "";
        boolean playing;
    }

    /**
     * The players Android knows of, the one that is playing first. Null when this app may not ask: without
     * notification access Android tells no app what another one plays.
     */
    static List<Playing> players(Context c) {
        try {
            MediaSessionManager sessions = (MediaSessionManager) c.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (sessions == null || !granted(c)) return null;
            List<Playing> out = new ArrayList<>();
            PackageManager apps = c.getPackageManager();
            for (MediaController one : sessions.getActiveSessions(component(c))) {
                Playing p = new Playing();
                PlaybackState state = one.getPlaybackState();
                p.playing = state != null && (state.getState() == PlaybackState.STATE_PLAYING || state.getState() == PlaybackState.STATE_BUFFERING);
                MediaMetadata data = one.getMetadata();
                if (data != null) {
                    p.title = text(data.getText(MediaMetadata.METADATA_KEY_DISPLAY_TITLE));
                    if (p.title.isEmpty()) p.title = text(data.getText(MediaMetadata.METADATA_KEY_TITLE));
                    p.artist = text(data.getText(MediaMetadata.METADATA_KEY_ARTIST));
                    if (p.artist.isEmpty()) p.artist = text(data.getText(MediaMetadata.METADATA_KEY_ALBUM_ARTIST));
                    p.album = text(data.getText(MediaMetadata.METADATA_KEY_ALBUM));
                }
                p.app = one.getPackageName();
                try {
                    p.app = String.valueOf(apps.getApplicationLabel(apps.getApplicationInfo(one.getPackageName(), 0)));
                } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
                    // an app this one cannot see: its package name says which it is
                }
                if (p.playing) out.add(0, p);
                else out.add(p);
            }
            return out;
        } catch (RuntimeException e) {
            return null; // the access was taken back between the two questions
        }
    }
}
