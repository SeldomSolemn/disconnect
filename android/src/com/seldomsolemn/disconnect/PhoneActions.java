package com.seldomsolemn.disconnect;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.ContentUris;
import android.database.Cursor;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.location.Location;
import android.location.LocationManager;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.AlarmClock;
import android.provider.CalendarContract;
import android.provider.ContactsContract;
import android.telephony.SmsManager;
import android.text.format.DateFormat;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicReference;

/**
 * What the model on the phone can do on the phone for you: start a timer, set an alarm, put an event into the
 * calendar, open directions or an app, look a number up in your contacts, start a call, write a text message, read
 * and answer the messages waiting in your notifications, pause the music, change its volume, switch the light.
 *
 * Each of these is handed to an app that is on the phone already (the clock, the calendar, the maps app, the
 * dialer, the messaging app, the player) or read from the phone itself (contacts, calendar, battery, connection,
 * notifications). One of them opens a connection: the weather is asked of open-meteo.com, which is told the place
 * it is asked about and nothing else.
 *
 * A call of the model goes two steps. {@link #plan} reads what the model wrote and says in a line what would be
 * done, which is what you are shown before anything happens. Then it is done, once you have allowed it (or at
 * once, for a tool set to "Allow"), and what happened is reported for the model to read: by {@link #fill}, from
 * the screen, where another app is opened or Android may have to be asked for a permission (contacts, calls,
 * text messages: asked for only then, by Android itself), and by {@link #run} on the reply's own thread where
 * nothing of the screen is needed (the player, the volume, the light, the notifications).
 */
final class PhoneActions {
    static final int REQUEST = 72;
    /** A text message that was handed to the phone gets this long to be reported as sent. */
    private static final long SMS_WAIT_MS = 12_000;
    private static final int MAX_CONTACTS = 5;
    /** So many numbers or apps are offered when a name fits several. */
    private static final int MAX_CHOICES = 8;
    /** A player gets this long to say that it plays, or has stopped. */
    private static final long PLAYER_WAIT_MS = 1500;
    /** What the model reads under messages that can be answered. Said there and not in the tool's description, which it reads every time. */
    static final String REPLY_HINT = "To answer one, call reply_message with the sender's name.";
    private static final int MAX_EVENTS = 15, MAX_EVENTS_CHARS = 1200;
    /** The weather service waits this long for a connection and for an answer. */
    private static final int WEATHER_TIMEOUT_MS = 10_000;
    /** A position older than this says little about where the phone is. */
    private static final long POSITION_MAX_AGE_MS = 24 * 3600_000L;
    private static final String MAPS = "com.google.android.apps.maps";
    private static final String[] DAY_NAMES = {"sun", "mon", "tue", "wed", "thu", "fri", "sat"}; // Calendar.SUNDAY is 1
    private static final String[] DAY_SHOWN = {"Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"};

    /**
     * The tools as the model calls them, each with its key in {@link Phone#TOOLS}. A third word is what the tool does
     * where that is not the key: answering a message is governed by the same choice as writing one.
     */
    private static final String[][] NAMES = {
            {"set_timer", "timer"},
            {"set_alarm", "alarm"},
            {"create_event", "event"},
            {"open_directions", "directions"},
            {"lookup_contact", "contacts"},
            {"call_phone", "call"},
            {"start_call", "call"}, // its name before 0.16: still read where a chat has it
            {"send_sms", "sms"},
            {"reply_message", "sms", "reply"},
            {"read_messages", "messages"},
            {"get_weather", "weather"},
            {"read_calendar", "calendar"},
            {"get_device_status", "device"},
            {"media_control", "media"},
            {"set_volume", "volume"},
            {"set_flashlight", "flashlight"},
            {"open_app", "app"},
            // these four have their own code in Phone.java; they are listed for offered() to be asked by one key
            {"get_time", "time"},
            {"get_location", "location"},
            {"web_search", "web"},
            {"ask_desktop", "desktop"},
    };
    /** What {@link #plan}, {@link #fill} and {@link #run} know how to do: the keys above without the last four. */
    private static final Set<String> ACTIONS = new LinkedHashSet<>(java.util.Arrays.asList(
            "timer", "alarm", "event", "directions", "contacts", "call", "sms", "messages", "weather", "calendar", "device",
            "media", "volume", "flashlight", "app"));

    /** A call of the model as it was understood. */
    static final class Plan {
        /** The tool's key in {@link Phone#TOOLS}. */
        String key;
        /** What it does, as {@link #fill} and {@link #run} know it: the key, but for the one key that has two tools. */
        String action;
        /** What would be done, as you are shown it: "Set timer: 10 minutes (Pasta)". */
        String title;
        /** What allowing it leads to, where the title does not say it all. May be null. */
        String note;
        /** Why the call cannot be made as the model wrote it. Null when it can; then the rest is set. */
        String problem;
        /** What is done, checked and in order. */
        JSONObject args = new JSONObject();
        /** It is asked about every time: no "Always in this chat" for a call or a message to somebody. */
        boolean everyTime;
        /**
         * It is done from the screen ({@link #fill}): another app is opened, or Android may have to be asked for a
         * permission. False for what the reply does on its own thread: the weather of a named place, the battery,
         * and what {@link #run} does.
         */
        boolean screen = true;
        /** Set by {@link #run}: what was read was written by other people (messages), not by you or the phone. */
        boolean foreign;
        /** Set by {@link #run}: one of the messages that were read can be answered with reply_message. */
        boolean answerable;
    }

    private interface Done {
        /** One of the two is null: what was done, as the model reads it, or why nothing was. */
        void done(String result, String problem);
    }

    /** What happens once Android's permission question has been answered. */
    private static Runnable pending;

    private PhoneActions() {}

    /** The key in {@link Phone#TOOLS} of a tool by the name the model calls it, or null when it is not one of these. */
    static String keyOf(String tool) {
        for (String[] name : NAMES) if (name[0].equals(tool) && ACTIONS.contains(name[1])) return name[1];
        return null;
    }

    private static String actionOf(String tool) {
        for (String[] name : NAMES) if (name[0].equals(tool)) return name[name.length - 1];
        return null;
    }

    static boolean isAction(String key) {
        return ACTIONS.contains(key);
    }

    // ---- what the model is told there is -------------------------------------------------------
    /**
     * A tool of the phone's model as it is offered to the model, by its key in {@link Phone#TOOLS}. "reply" is the
     * second tool of the key "sms": answering a message that read_messages returned. The model reads all of these
     * before the first word of every conversation, on a phone, so each says what it is in one short sentence and
     * names its arguments in a few words.
     *
     * The words are chosen by what a model of one billion parameters does with them, counted with
     * tests/tool-requests.txt (android/README.md says how). It picks a tool by the words a request shares with
     * the tool's name and description, so these use the words you would say ("skip", "launch", "like Mom"), and it
     * takes a name as a contact's only when it is told that a name will do. "start_call" it would not call at all.
     */
    static JSONObject offered(String key) {
        switch (key) {
            case "time":
                return function("get_time", "Get the current date and time.", new String[0]);
            case "location":
                return function("get_location", "Get the phone's coordinates and time zone.", new String[0]);
            case "web":
                return function("web_search", "Search the web for current news, facts, or general information.",
                        new String[]{"query"},
                        "query", string("Search words"));
            case "desktop":
                // when to call it is said in things a small model can tell: the kind of task, not how able it is itself
                return function("ask_desktop", "Hand off to the much smarter desktop model for code, scripts, technical comparisons, system design, "
                                + "math proofs, research, or detailed multi-step explanations. It sees only your prompt.",
                        new String[]{"prompt"},
                        "prompt", string("Full question with context"));
            case "timer":
                return function("set_timer", "Start a countdown timer.",
                        new String[]{"seconds"},
                        "seconds", integer("Length in seconds"),
                        "label", string("Optional name"));
            case "alarm":
                return function("set_alarm", "Set an alarm.",
                        new String[]{"hour", "minute"},
                        "hour", integer("Hour, 0-23"),
                        "minute", integer("Minute, 0-59"),
                        "label", string("Optional name"),
                        "days", Api.json("type", "array", "items", Api.json("type", "string", "enum", new JSONArray(java.util.Arrays.asList(
                                "mon", "tue", "wed", "thu", "fri", "sat", "sun"))), "description", "Repeat days, optional"));
            case "directions":
                return function("open_directions", "Open directions in the maps app.",
                        new String[]{"destination"},
                        "destination", string("Place or address"),
                        "mode", Api.json("type", "string", "enum", new JSONArray(java.util.Arrays.asList("driving", "walking", "bicycling", "transit")),
                                "description", "Optional, default driving"));
            case "contacts":
                return function("lookup_contact", "Get the phone number of a contact, like Mom or Sam.",
                        new String[]{"query"},
                        "query", string("Name or part"));
            case "call":
                return function("call_phone", "Call someone by name, like Mom, or by phone number.",
                        new String[]{"to"},
                        "to", string("Name or phone number"));
            case "sms":
                return function("send_sms", "Text someone by name, like Mom, or by phone number.",
                        new String[]{"to", "message"},
                        "to", string("Name or phone number"),
                        "message", string("Message text"));
            case "reply":
                return function("reply_message", "Reply to a message that read_messages returned.",
                        new String[]{"to", "message"},
                        "to", string("Sender's name"),
                        "message", string("Reply text"));
            case "messages":
                return function("read_messages", "Read the user's new unread messages.", new String[0]);
            case "event":
                return function("create_event", "Add an event to the calendar.",
                        new String[]{"title", "start"},
                        "title", string("Event name"),
                        // in your words, which the phone reads against its own clock: the model does not know the date
                        "start", string("Day and time as said, like tomorrow 15:00 or 9 march 15:00"),
                        "minutes", integer("Length, default 60"));
            case "media":
                // more words than there are things to do: the model takes the one your request has in it
                return function("media_control", "Pause, play or skip the music or video that is playing, or get what song is playing.",
                        new String[]{"action"},
                        "action", Api.json("type", "string", "enum", new JSONArray(java.util.Arrays.asList(
                                "pause", "play", "skip", "next", "previous", "back", "song"))));
            case "volume":
                return function("set_volume", "Set the media volume.",
                        new String[]{"level"},
                        "level", string("0-100, or up, down, mute"));
            case "flashlight":
                return function("set_flashlight", "Turn the flashlight on or off.",
                        new String[]{"on"},
                        "on", Api.json("type", "boolean"));
            case "app":
                return function("open_app", "Open or launch an app by name, like Spotify or Camera.",
                        new String[]{"name"},
                        "name", string("App name"));
            case "weather":
                return function("get_weather", "Get current weather and forecast for a city, coordinates, or the phone's current location (omit location for here).",
                        new String[0],
                        "location", string("City, or coordinates like 30.43, -87.22; omit for here"));
            case "calendar":
                return function("read_calendar", "List upcoming calendar events.",
                        new String[0],
                        "days_ahead", integer("0-14, default 1"));
            case "device":
                return function("get_device_status", "Get battery level, charging and network status.", new String[0]);
            default:
                return null;
        }
    }

    private static JSONObject string(String description) {
        return Api.json("type", "string", "description", description);
    }

    private static JSONObject integer(String description) {
        return Api.json("type", "integer", "description", description);
    }

    /** {@code parameters}: name, schema, name, schema, ... */
    private static JSONObject function(String name, String description, String[] required, Object... parameters) {
        JSONObject properties = new JSONObject();
        JSONArray needed = new JSONArray();
        try {
            for (int i = 0; i + 1 < parameters.length; i += 2) properties.put((String) parameters[i], parameters[i + 1]);
        } catch (JSONException ignored) {
            // a name and an object are always accepted
        }
        for (String one : required) needed.put(one);
        return Api.json("type", "function", "function", Api.json("name", name, "description", description,
                "parameters", Api.json("type", "object", "properties", properties, "required", needed)));
    }

    // ---- what a call would do ------------------------------------------------------------------
    /**
     * Reads a call of the model. Nothing is done here, and nothing is given to the model: where a name has to be
     * found first (a contact, an app, a conversation), it is looked for on the phone so that you are shown who or
     * what is meant, and the model learns of it only once the call has been allowed and made. {@code directSms}:
     * text messages are sent by the app itself ("Send without the messaging app" in the tools sheet) instead of
     * being written into the messaging app. {@code asked}: your message that the model is answering, for the one
     * place where your own words are heard beside the model's (the player). Called on the reply's thread, never on
     * the main one.
     */
    static Plan plan(Context c, String tool, JSONObject args, boolean directSms, String asked) {
        Plan p = new Plan();
        p.key = keyOf(tool);
        if (p.key == null) {
            p.problem = "there is no such tool";
            return p;
        }
        p.action = actionOf(tool);
        try {
            switch (p.action) {
                case "timer": {
                    Long seconds = number(args, "seconds");
                    if (seconds == null && number(args, "minutes") != null) seconds = number(args, "minutes") * 60;
                    if (seconds == null && number(args, "hours") != null) seconds = number(args, "hours") * 3600;
                    if (seconds == null || seconds < 1 || seconds > 86_400) {
                        p.problem = "a timer needs \"seconds\", a whole number from 1 to 86400 (24 hours)";
                        break;
                    }
                    String label = words(args, "label", 60);
                    p.args.put("seconds", seconds);
                    p.args.put("label", label);
                    p.title = "Set timer: " + length(seconds) + (label.isEmpty() ? "" : " (" + label + ")");
                    break;
                }
                case "alarm": {
                    Long hour = number(args, "hour"), minute = number(args, "minute");
                    if (minute == null) minute = number(args, "minutes");
                    if (hour == null || hour < 0 || hour > 23 || minute == null || minute < 0 || minute > 59) {
                        p.problem = "an alarm needs \"hour\" from 0 to 23 and \"minute\" from 0 to 59";
                        break;
                    }
                    Set<Integer> days = days(args.opt("days"));
                    if (days == null) {
                        p.problem = "\"days\" must be a list of mon, tue, wed, thu, fri, sat, sun";
                        break;
                    }
                    String label = words(args, "label", 60);
                    p.args.put("hour", hour);
                    p.args.put("minute", minute);
                    p.args.put("label", label);
                    JSONArray list = new JSONArray();
                    StringBuilder shown = new StringBuilder();
                    for (int day : days) {
                        list.put(day);
                        shown.append(shown.length() == 0 ? "" : ", ").append(DAY_SHOWN[day - 1]);
                    }
                    p.args.put("days", list);
                    p.title = "Alarm: " + clock(c, hour.intValue(), minute.intValue())
                            + (days.size() == 7 ? " · every day" : days.isEmpty() ? "" : " · " + shown)
                            + (label.isEmpty() ? "" : " (" + label + ")");
                    break;
                }
                case "directions": {
                    String destination = words(args, "destination", 200);
                    if (destination.isEmpty()) {
                        p.problem = "directions need a \"destination\"";
                        break;
                    }
                    String mode = args.optString("mode", "driving").trim().toLowerCase(Locale.ROOT);
                    if (mode.startsWith("walk")) mode = "walking";
                    else if (mode.startsWith("bic") || mode.startsWith("bik") || mode.startsWith("cycl")) mode = "bicycling";
                    else if (mode.startsWith("transit") || mode.startsWith("public") || mode.startsWith("bus") || mode.startsWith("train")) mode = "transit";
                    else mode = "driving";
                    p.args.put("destination", destination);
                    p.args.put("mode", mode);
                    p.title = "Directions to " + destination + ("driving".equals(mode) ? "" : " (" + ("transit".equals(mode) ? "public transport" : mode) + ")");
                    p.note = "If you allow it, the maps app opens. Whatever it looks up, it looks up itself.";
                    break;
                }
                case "contacts": {
                    String query = words(args, "query", 80);
                    if (query.isEmpty()) query = words(args, "name", 80);
                    if (query.isEmpty()) {
                        p.problem = "a lookup needs a \"query\": the name or a part of it";
                        break;
                    }
                    p.args.put("query", query);
                    p.title = "Look up contact: " + query;
                    p.note = "If you allow it, at most " + MAX_CONTACTS + " matching names with their numbers are given to the model on this phone. They stay in this chat.";
                    break;
                }
                case "call": {
                    if (!recipient(c, args, p, false)) break;
                    p.title = "Call " + whom(p.args);
                    String then = granted(c, Manifest.permission.CALL_PHONE) ? "the call is placed at once."
                            : "Android asks whether this app may place calls. Without that the dialer opens with the number, and you place the call.";
                    p.note = unsettled(p.args, false, "If you allow it, " + then, "Then " + then);
                    p.everyTime = true;
                    break;
                }
                case "event": {
                    String title = words(args, "title", 100);
                    for (String key : new String[]{"name", "summary", "event"}) if (title.isEmpty()) title = words(args, key, 100);
                    if (title.isEmpty()) {
                        p.problem = "an event needs a \"title\"";
                        break;
                    }
                    String said = words(args, "start", 60);
                    for (String key : new String[]{"when", "start_time", "datetime"}) if (said.isEmpty()) said = words(args, key, 60);
                    if (said.isEmpty()) said = (words(args, "date", 30) + " " + words(args, "time", 30)).trim();
                    Calendar now = Calendar.getInstance();
                    When when = When.parse(said, now);
                    if (when == null) {
                        Calendar example = (Calendar) now.clone();
                        example.add(Calendar.DAY_OF_YEAR, 1);
                        p.problem = "an event needs \"start\": a day and a time, written like " + new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(example.getTime())
                                + " 15:00, or like tomorrow 15:00";
                        break;
                    }
                    Calendar today = (Calendar) now.clone();
                    today.set(Calendar.HOUR_OF_DAY, 0);
                    today.set(Calendar.MINUTE, 0);
                    today.set(Calendar.SECOND, 0);
                    today.set(Calendar.MILLISECOND, 0);
                    if (when.start.before(today)) {
                        // the model does not know the date, and one it makes up is in a year gone by: it is told today's
                        p.problem = "that day is past: today is " + new SimpleDateFormat("EEEE, d MMMM yyyy", Locale.US).format(now.getTime())
                                + ". Give \"start\" as the day was said, like tomorrow 15:00";
                        break;
                    }
                    Long minutes = number(args, "minutes");
                    for (String key : new String[]{"duration", "length", "duration_minutes"}) if (minutes == null) minutes = number(args, key);
                    When until = When.parse(words(args, "end", 60), when.start); // "end": "16:30" is the next 16:30 after the start
                    if (minutes == null && until != null && !until.allDay && !when.allDay && until.start.after(when.start)) {
                        minutes = (until.start.getTimeInMillis() - when.start.getTimeInMillis()) / 60_000;
                    }
                    // "minutes": 0 is how a small model writes that no length was said
                    long length = minutes == null || minutes <= 0 ? 60 : Math.max(5, Math.min(7 * 24 * 60, minutes));
                    String location = words(args, "location", 120);
                    long begin = when.start.getTimeInMillis(), end = begin + length * 60_000;
                    if (when.allDay) {
                        // a calendar keeps a whole day as that day in UTC. Noon of it in UTC is that day whichever
                        // way the calendar app reads the time, in UTC or in the phone's own zone.
                        Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
                        utc.clear();
                        utc.set(when.start.get(Calendar.YEAR), when.start.get(Calendar.MONTH), when.start.get(Calendar.DAY_OF_MONTH), 12, 0, 0);
                        begin = end = utc.getTimeInMillis();
                    }
                    p.args.put("title", title);
                    p.args.put("begin", begin);
                    p.args.put("end", end);
                    p.args.put("all_day", when.allDay);
                    p.args.put("location", location);
                    Calendar last = (Calendar) when.start.clone();
                    last.add(Calendar.MINUTE, (int) length);
                    String span = new SimpleDateFormat("EEE d MMM yyyy", Locale.US).format(when.start.getTime()) + (when.allDay ? ", all day"
                            : ", " + clock(c, when.start.get(Calendar.HOUR_OF_DAY), when.start.get(Calendar.MINUTE)) + "–"
                            + clock(c, last.get(Calendar.HOUR_OF_DAY), last.get(Calendar.MINUTE)));
                    p.args.put("span", span);
                    p.title = "New event: " + title + " · " + span + (location.isEmpty() ? "" : " · " + location);
                    p.note = "If you allow it, the calendar app opens with this event filled in. You save it there.";
                    break;
                }
                case "media": {
                    String said = words(args, "action", 30);
                    for (String key : new String[]{"command", "control"}) if (said.isEmpty()) said = words(args, key, 30);
                    String action = Meant.mediaAction(said);
                    // "Next track" is often answered with "play" by a small model: where your own words name
                    // one thing plainly, that is what is done. You are shown it before, like every call.
                    String heard = Meant.mediaSaid(asked == null ? "" : asked);
                    if (heard != null) action = heard;
                    if (action == null) {
                        p.problem = "\"action\" must be pause, play, next, previous or song";
                        break;
                    }
                    p.args.put("action", action);
                    p.screen = false;
                    p.title = "play".equals(action) ? "Resume playback" : "pause".equals(action) ? "Pause playback" : "next".equals(action) ? "Skip to the next track"
                            : "previous".equals(action) ? "Go back a track" : "toggle".equals(action) ? "Play or pause" : "Check what is playing";
                    if ("now_playing".equals(action)) {
                        p.note = Notices.granted(c) ? "If you allow it, the title that is playing is given to the model on this phone. It stays in this chat."
                                : "Without notification access the app can only tell whether something is playing, not what. Tools on this phone has the switch.";
                    }
                    break;
                }
                case "volume": {
                    String said = words(args, "level", 20);
                    for (String key : new String[]{"volume", "percent", "value"}) if (said.isEmpty()) said = words(args, key, 20);
                    int level = Meant.volumeLevel(said);
                    if (level == Meant.VOLUME_UNKNOWN) {
                        p.problem = "\"level\" must be a number from 0 to 100, or up, down or mute";
                        break;
                    }
                    p.args.put("level", level);
                    p.screen = false;
                    p.title = level == Meant.VOLUME_UP ? "Turn the media volume up" : level == Meant.VOLUME_DOWN ? "Turn the media volume down"
                            : level == 0 ? "Mute the media volume" : "Set the media volume to " + level + "%";
                    break;
                }
                case "flashlight": {
                    Boolean on = null;
                    for (String key : new String[]{"on", "state", "enabled", "turn_on", "value"}) if (on == null) on = Meant.truth(args.opt(key));
                    if (on == null) {
                        p.problem = "\"on\" must be true or false";
                        break;
                    }
                    p.args.put("on", on);
                    p.screen = false;
                    p.title = on ? "Turn the flashlight on" : "Turn the flashlight off";
                    break;
                }
                case "app": {
                    String said = words(args, "name", 60);
                    for (String key : new String[]{"app", "app_name", "query"}) if (said.isEmpty()) said = words(args, key, 60);
                    String name = Names.appName(said);
                    if (name.isEmpty()) {
                        p.problem = "\"name\" must be the app's name";
                        break;
                    }
                    List<String[]> apps;
                    try {
                        apps = apps(c);
                    } catch (RuntimeException e) {
                        p.problem = "the phone's apps could not be listed";
                        break;
                    }
                    List<String> labels = new ArrayList<>();
                    for (String[] app : apps) labels.add(app[0]);
                    List<Integer> found = Names.best(labels, name);
                    if (found.isEmpty()) {
                        p.problem = "no app named \"" + name + "\" is installed on this phone";
                        break;
                    }
                    JSONArray choices = new JSONArray();
                    for (int i = 0; i < found.size() && i < MAX_CHOICES; i++) {
                        String[] app = apps.get(found.get(i));
                        choices.put(Api.json("name", app[0], "package", app[1], "activity", app[2]));
                    }
                    p.args.put("choices", choices);
                    p.title = "Open " + (choices.length() == 1 ? choices.optJSONObject(0).optString("name") : name);
                    if (choices.length() > 1) p.note = choices.length() + " apps on this phone fit that name. You choose which one after allowing.";
                    break;
                }
                case "messages": {
                    String from = words(args, "from", 60);
                    for (String key : new String[]{"sender", "name"}) if (from.isEmpty()) from = words(args, key, 60);
                    p.args.put("from", from);
                    p.screen = false;
                    p.title = from.isEmpty() ? "Read your unread messages" : "Read your unread messages from " + from;
                    p.note = "If you allow it, the messages waiting in your notifications (the newest, at most 10) are given to the model on this phone. They stay in this chat.";
                    if (!Notices.granted(c)) p.problem = "this app has no notification access, which reading messages needs. The user can give it in Tools on this phone";
                    break;
                }
                case "reply": {
                    String to = words(args, "to", 80), message = args.optString("message").trim();
                    for (String key : new String[]{"name", "sender", "conversation"}) if (to.isEmpty()) to = words(args, key, 80);
                    if (message.isEmpty()) message = args.optString("text").trim();
                    if (to.isEmpty() || message.isEmpty()) {
                        p.problem = to.isEmpty() ? "a reply needs \"to\": the name of the sender" : "a reply needs its text in \"message\"";
                        break;
                    }
                    if (message.length() > 1000) {
                        p.problem = "the message is longer than 1000 characters";
                        break;
                    }
                    // the conversations that wait in the notifications and take an answer: one fits the name, or it is not sent
                    List<Notices.Message> waiting;
                    try {
                        waiting = Notices.messages(c);
                    } catch (Notices.NoAccess none) {
                        p.problem = none.getMessage();
                        break;
                    }
                    List<Notices.Message> chats = new ArrayList<>();
                    List<Integer> ranks = new ArrayList<>();
                    int top = Names.NONE;
                    for (Notices.Message m : waiting) {
                        if (!m.canReply) continue;
                        int rank = Math.max(Names.rank(m.chat, to), Names.rank(m.from, to)), at = -1;
                        for (int i = 0; i < chats.size(); i++) if (chats.get(i).key.equals(m.key)) at = i;
                        if (at < 0) {
                            chats.add(m);
                            ranks.add(rank);
                        } else if (rank > ranks.get(at)) {
                            ranks.set(at, rank);
                        }
                        top = Math.max(top, rank);
                    }
                    Notices.Message chat = null;
                    int fitting = 0;
                    for (int i = 0; top != Names.NONE && i < chats.size(); i++) {
                        if (ranks.get(i) != top) continue;
                        chat = chats.get(i);
                        fitting++;
                    }
                    if (fitting != 1) {
                        // which conversations there are is not said here: that is what read_messages is asked for
                        p.problem = fitting == 0 ? "no unread message from \"" + to + "\" is waiting to be answered. Call send_sms to write to a contact instead"
                                : "more than one unread conversation fits \"" + to + "\". Call read_messages and give the sender's full name";
                        break;
                    }
                    p.args.put("key", chat.key);
                    p.args.put("chat", chat.chat);
                    p.args.put("app", chat.app);
                    p.args.put("message", message);
                    p.screen = false;
                    p.title = "Reply to " + chat.chat + " in " + chat.app + ": " + message;
                    p.note = "If you allow it, " + chat.app + " sends this as your answer in that conversation.";
                    p.everyTime = true;
                    break;
                }
                case "weather": {
                    String place = words(args, "location", 80);
                    if (place.isEmpty()) place = words(args, "city", 80);
                    if (place.isEmpty()) place = words(args, "place", 80);
                    double[] given = latLon(args);
                    if (place.isEmpty() && given != null) place = coordinatesText(given);
                    if (WeatherPlace.here(place)) place = "";
                    double[] coordinates = WeatherPlace.coordinates(place);
                    if (coordinates != null) place = coordinatesText(coordinates); // written one way, so that it is shown and sent as it was read
                    p.args.put("location", place);
                    p.screen = place.isEmpty(); // the phone's own position: Android may have to be asked
                    p.title = place.isEmpty() ? "Check weather (current location)" : "Check weather: " + place;
                    p.note = place.isEmpty()
                            ? "If you allow it, this phone's approximate position, rounded to about a kilometre, goes to open-meteo.com, a free weather service. Nothing else is sent."
                            : coordinates != null
                            ? "If you allow it, these coordinates go to open-meteo.com, a free weather service. Nothing else is sent."
                            : "If you allow it, this place name goes to open-meteo.com, a free weather service. Nothing else is sent.";
                    break;
                }
                case "calendar": {
                    Long days = number(args, "days_ahead");
                    if (days == null) days = number(args, "days");
                    int ahead = days == null ? 1 : (int) Math.max(0, Math.min(14, days));
                    p.args.put("days_ahead", ahead);
                    p.title = "Read calendar (" + (ahead == 0 ? "today" : "next " + (ahead + 1) + " days") + ")";
                    p.note = "If you allow it, at most " + MAX_EVENTS + " events from now on are given to the model on this phone. They stay in this chat.";
                    break;
                }
                case "device": {
                    p.screen = false;
                    p.title = "Check battery and network";
                    break;
                }
                default: { // a text message
                    String message = args.optString("message").trim();
                    for (String key : new String[]{"text", "body", "content"}) if (message.isEmpty()) message = args.optString(key).trim();
                    if (!recipient(c, args, p, true)) break;
                    if (message.isEmpty()) {
                        p.problem = "a message needs its text in \"message\"";
                        break;
                    }
                    if (message.length() > 1000) {
                        p.problem = "the message is longer than 1000 characters";
                        break;
                    }
                    p.args.put("message", message);
                    p.args.put("direct", directSms);
                    p.title = "Text " + whom(p.args) + ": " + message;
                    String then = !directSms ? "the messaging app opens with this message written. You send it there."
                            : granted(c, Manifest.permission.SEND_SMS) ? "the message is sent at once."
                            : "Android asks whether this app may send text messages. Without that the messaging app opens with the message written.";
                    p.note = unsettled(p.args, true, "If you allow it, " + then, "Then " + then);
                    p.everyTime = true;
                    break;
                }
            }
        } catch (JSONException e) {
            p.problem = "its arguments could not be read";
        }
        return p;
    }

    /**
     * Who a call or a message goes to, put into the plan: "phone_number" and "name" once that is settled. A number
     * is taken as it was written. A name is looked up in your contacts: one number that fits is the one; of several,
     * you choose ("choices", shown when you allow the call); and while the app may not read the contacts yet, the
     * name is kept ("lookup") and found once Android has let it. False, with the plan's problem set, when nobody
     * can be reached that way.
     */
    private static boolean recipient(Context c, JSONObject args, Plan p, boolean forText) throws JSONException {
        String number = null, name = "";
        for (String key : new String[]{"to", "phone_number", "number", "phone", "recipient", "contact", "name"}) {
            String said = words(args, key, 80);
            if (said.isEmpty()) continue;
            String digits = Meant.asNumber(said);
            if (digits != null && number == null) number = digits;
            else if (digits == null && name.isEmpty()) name = said.length() > 60 ? said.substring(0, 60).trim() : said;
        }
        if (number != null) {
            p.args.put("phone_number", number);
            p.args.put("name", name);
            return true;
        }
        if (name.isEmpty()) {
            p.problem = (forText ? "a message" : "a call") + " needs \"to\": a contact's name or a phone number";
            return false;
        }
        p.args.put("to", name);
        if (!granted(c, Manifest.permission.READ_CONTACTS)) {
            p.args.put("lookup", true);
            return true;
        }
        List<Names.Number> found;
        try {
            found = Names.numbers(people(c, name), name, forText);
        } catch (RuntimeException e) {
            p.problem = "the contacts could not be read";
            return false;
        }
        if (found.isEmpty()) {
            p.problem = nobody(name);
            return false;
        }
        if (found.size() == 1) {
            p.args.put("phone_number", found.get(0).number);
            p.args.put("name", found.get(0).name);
        } else {
            p.args.put("choices", choices(found));
        }
        return true;
    }

    private static String nobody(String name) {
        return "no contact named \"" + name + "\" has a phone number. Ask the user for the number";
    }

    private static JSONArray choices(List<Names.Number> found) {
        JSONArray out = new JSONArray();
        for (int i = 0; i < found.size() && i < MAX_CHOICES; i++) {
            Names.Number one = found.get(i);
            out.put(Api.json("name", one.name, "phone", one.number, "kind", one.kind));
        }
        return out;
    }

    /** "Sam Lee (212-555-0134)", the number alone, or while it is not settled the name as the model gave it. */
    private static String whom(JSONObject args) {
        String number = args.optString("phone_number"), name = args.optString("name");
        if (number.isEmpty()) return args.optString("to");
        return name.isEmpty() ? number : name + " (" + number + ")";
    }

    /** What is said under a call or a message: {@code settled} when the number is known, and otherwise how it gets to be. */
    private static String unsettled(JSONObject args, boolean forText, String settled, String then) {
        JSONArray choices = args.optJSONArray("choices");
        if (choices != null) return choices.length() + " numbers in your contacts fit that name. You choose which one after allowing. " + then;
        if (args.optBoolean("lookup")) {
            return "If you allow it, Android asks whether this app may read your contacts, to find the number. You are shown it before "
                    + (forText ? "anything is sent. " : "any call is placed. ") + then;
        }
        return settled;
    }

    /**
     * The rows of your contacts whose name or number fits, each with a phone number. Read on the phone; what becomes
     * of them is {@link Names#numbers}'s to say. A name of several words is also asked for by its first word alone,
     * since the contacts' own search wants every word to begin a name.
     */
    private static List<Names.Number> people(Context c, String query) {
        List<Names.Number> rows = new ArrayList<>();
        String first = query.trim().split("\\s+")[0];
        String[] columns = {ContactsContract.CommonDataKinds.Phone.CONTACT_ID, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.LABEL,
                ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY};
        for (String asked : first.equals(query.trim()) ? new String[]{query} : new String[]{query, first}) {
            Uri uri = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(asked));
            try (Cursor found = c.getContentResolver().query(uri, columns, null, null, null)) {
                while (found != null && found.moveToNext() && rows.size() < 200) {
                    String name = found.getString(1), number = found.getString(2);
                    if (name == null || number == null || number.trim().isEmpty()) continue;
                    int type = found.getInt(3);
                    CharSequence kind = ContactsContract.CommonDataKinds.Phone.getTypeLabel(c.getResources(), type, found.getString(4));
                    boolean mobile = type == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE || type == ContactsContract.CommonDataKinds.Phone.TYPE_WORK_MOBILE
                            || type == ContactsContract.CommonDataKinds.Phone.TYPE_MMS;
                    rows.add(new Names.Number(found.getLong(0), name, number.trim(), kind == null ? "" : kind.toString(), mobile, found.getInt(5) != 0));
                }
            }
            if (!rows.isEmpty()) break;
        }
        return rows;
    }

    /** The apps that have an icon in the launcher, this one left out: {name, package, activity}. */
    private static List<String[]> apps(Context c) {
        PackageManager manager = c.getPackageManager();
        List<String[]> out = new ArrayList<>();
        for (ResolveInfo one : manager.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)) {
            if (one.activityInfo == null || c.getPackageName().equals(one.activityInfo.packageName)) continue;
            CharSequence label = one.loadLabel(manager);
            if (label == null || label.toString().trim().isEmpty()) continue;
            out.add(new String[]{label.toString().trim(), one.activityInfo.packageName, one.activityInfo.name});
        }
        return out;
    }

    /** A whole number the model gave as a number or in a string, or null. */
    private static Long number(JSONObject args, String key) {
        Object value = args.opt(key);
        if (value instanceof Number) {
            double d = ((Number) value).doubleValue();
            return Double.isNaN(d) || Double.isInfinite(d) ? null : Math.round(d);
        }
        if (value instanceof String) {
            try {
                return Math.round(Double.parseDouble(((String) value).trim()));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /** A short text in one line, cut to {@code most} characters. */
    private static String words(JSONObject args, String key, int most) {
        Object value = args.opt(key);
        if (value == null || value == JSONObject.NULL) return "";
        String text = String.valueOf(value).replaceAll("\\s+", " ").trim();
        return text.length() > most ? text.substring(0, most).trim() : text;
    }

    /** The days as Calendar numbers, in the order of the week; empty for none; null when one is not a day. */
    private static Set<Integer> days(Object given) {
        Set<Integer> found = new LinkedHashSet<>();
        if (given == null || given == JSONObject.NULL) return found;
        JSONArray list = given instanceof JSONArray ? (JSONArray) given : new JSONArray();
        if (given instanceof String) for (String part : ((String) given).split("[,;\\s]+")) list.put(part);
        else if (!(given instanceof JSONArray)) return null;
        boolean[] on = new boolean[8];
        for (int i = 0; i < list.length(); i++) {
            String word = String.valueOf(list.opt(i)).trim().toLowerCase(Locale.ROOT);
            if (word.isEmpty()) continue;
            if (word.equals("daily") || word.equals("everyday") || word.equals("every day") || word.equals("all")) {
                for (int d = 1; d <= 7; d++) on[d] = true;
            } else if (word.equals("weekdays")) {
                for (int d = Calendar.MONDAY; d <= Calendar.FRIDAY; d++) on[d] = true;
            } else if (word.equals("weekend") || word.equals("weekends")) {
                on[Calendar.SATURDAY] = on[Calendar.SUNDAY] = true;
            } else {
                int day = 0;
                for (int d = 0; d < DAY_NAMES.length; d++) if (word.startsWith(DAY_NAMES[d])) day = d + 1;
                if (day == 0) return null;
                on[day] = true;
            }
        }
        for (int d = Calendar.MONDAY; d <= Calendar.SATURDAY; d++) if (on[d]) found.add(d);
        if (on[Calendar.SUNDAY]) found.add(Calendar.SUNDAY);
        return found;
    }

    /** "10 minutes", "1 hour 30 minutes", "45 seconds". */
    static String length(long seconds) {
        long h = seconds / 3600, m = seconds % 3600 / 60, s = seconds % 60;
        StringBuilder out = new StringBuilder();
        if (h > 0) out.append(h).append(h == 1 ? " hour" : " hours");
        if (m > 0) out.append(out.length() == 0 ? "" : " ").append(m).append(m == 1 ? " minute" : " minutes");
        if (s > 0 || out.length() == 0) out.append(out.length() == 0 ? "" : " ").append(s).append(s == 1 ? " second" : " seconds");
        return out.toString();
    }

    /** The time the way the phone shows times: "6:30 AM", or "06:30" on a phone set to 24 hours. */
    static String clock(Context c, int hour, int minute) {
        if (DateFormat.is24HourFormat(c)) return String.format(Locale.US, "%02d:%02d", hour, minute);
        return String.format(Locale.US, "%d:%02d %s", hour % 12 == 0 ? 12 : hour % 12, minute, hour < 12 ? "AM" : "PM");
    }

    private static boolean granted(Context c, String permission) {
        return c.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    // ---- doing it ------------------------------------------------------------------------------
    static boolean needed(JSONObject asking) {
        return asking != null && "action".equals(asking.optString("needs"));
    }

    /**
     * Does what the call asks for ({@code asking} is the model's request as the phone's reply sent it) and then
     * runs {@code send}: the body gets "result", what was done, or "problem" with why nothing was.
     *
     * The call is taken from the reply first, which gives it out once: a request that is seen a second time, when
     * the chat is opened again, say, places no second call. False when it was not this one's to do; then nothing
     * is done and nothing is to be sent.
     */
    static boolean fill(Activity a, Phone phone, String chatId, JSONObject asking, JSONObject body, Runnable send) {
        int index = asking.optInt("i", -1);
        if (!phone.claim(chatId, index)) return false;
        JSONObject args = asking.optJSONObject("args");
        Done done = (result, problem) -> {
            try {
                if (result != null) body.put("result", result);
                else body.put("problem", problem == null ? "the phone did not do it" : problem);
            } catch (JSONException ignored) {
                // both are always accepted
            }
            send.run();
        };
        if (args == null) {
            done.done(null, "the call did not say what to do");
            return true;
        }
        switch (asking.optString("action")) {
            case "timer":
                timer(a, args, done);
                break;
            case "alarm":
                alarm(a, args, done);
                break;
            case "directions":
                directions(a, args, done);
                break;
            case "contacts":
                withPermission(a, Manifest.permission.READ_CONTACTS, phone, chatId, index, ok -> {
                    if (ok) contacts(a, args, done);
                    else done.done(null, "the app was not given the contacts permission on the phone");
                });
                break;
            case "call":
                settle(a, phone, chatId, index, args, false, done,
                        () -> withPermission(a, Manifest.permission.CALL_PHONE, phone, chatId, index, ok -> call(a, args, ok, done)));
                break;
            case "sms":
                settle(a, phone, chatId, index, args, true, done, () -> {
                    if (args.optBoolean("direct")) withPermission(a, Manifest.permission.SEND_SMS, phone, chatId, index, ok -> sms(a, args, ok, done));
                    else sms(a, args, false, done);
                });
                break;
            case "event":
                event(a, args, done);
                break;
            case "app":
                app(a, phone, chatId, index, args, done);
                break;
            case "weather":
                // only the position comes from here; the reply asks the weather service itself
                withPermission(a, Manifest.permission.ACCESS_COARSE_LOCATION, phone, chatId, index, ok -> {
                    String position = ok ? position(a) : null;
                    done.done(position, !ok ? "the app was not given the approximate location permission" : "the phone has no recent position");
                });
                break;
            case "calendar":
                withPermission(a, Manifest.permission.READ_CALENDAR, phone, chatId, index, ok -> {
                    if (ok) calendar(a, args, done);
                    else done.done(null, "the app was not given the calendar permission on the phone");
                });
                break;
            default:
                done.done(null, "the phone does not know how to do that");
                break;
        }
        return true;
    }

    private interface Answered {
        void answered(boolean granted);
    }

    /** Runs {@code next} with whether the app has the permission, asking Android for it first when it has not. */
    private static void withPermission(Activity a, String permission, Phone phone, String chatId, int index, Answered next) {
        if (granted(a, permission)) {
            next.answered(true);
            return;
        }
        pending = () -> {
            // Android's question can stay open for long: a reply that was stopped meanwhile has nothing done for it
            if (phone.held(chatId, index)) next.answered(granted(a, permission));
        };
        try {
            a.requestPermissions(new String[]{permission}, REQUEST);
        } catch (RuntimeException e) {
            pending = null;
            next.answered(false);
        }
    }

    /** From the activity's onRequestPermissionsResult. True when the request was this class's. */
    static boolean permissionAnswered(int requestCode) {
        if (requestCode != REQUEST) return false;
        Runnable next = pending;
        pending = null;
        if (next != null) next.run();
        return true;
    }

    /**
     * Settles who a call or a message goes to, then runs {@code next}: at once when the plan found the number,
     * after you have chosen when the name fits several, and when the contacts could not be read before, after
     * Android has let the app and you have seen the number that was found.
     */
    private static void settle(Activity a, Phone phone, String chatId, int index, JSONObject args, boolean forText, Done done, Runnable next) {
        if (!args.optString("phone_number").isEmpty()) {
            next.run();
            return;
        }
        JSONArray known = args.optJSONArray("choices");
        if (known != null) {
            choose(a, phone, chatId, index, args, known, forText, done, next);
            return;
        }
        String name = args.optString("to");
        withPermission(a, Manifest.permission.READ_CONTACTS, phone, chatId, index, ok -> {
            if (!ok) {
                done.done(null, "the app was not given the contacts permission on the phone. Ask the user for the phone number");
                return;
            }
            List<Names.Number> found;
            try {
                found = Names.numbers(people(a, name), name, forText);
            } catch (RuntimeException e) {
                done.done(null, "the contacts could not be read");
                return;
            }
            if (found.isEmpty()) done.done(null, nobody(name));
            else choose(a, phone, chatId, index, args, choices(found), forText, done, next); // one number too: you have not seen it yet
        });
    }

    /** Asks you which number is meant. Putting the question away sends and calls nothing. */
    private static void choose(Activity a, Phone phone, String chatId, int index, JSONObject args, JSONArray choices, boolean forText, Done done, Runnable next) {
        String[][] rows = new String[choices.length()][];
        for (int i = 0; i < rows.length; i++) {
            JSONObject one = choices.optJSONObject(i);
            String kind = one.optString("kind");
            rows[i] = new String[]{one.optString("name"), (kind.isEmpty() ? "" : kind + " · ") + one.optString("phone")};
        }
        try {
            Ask.pick(a, forText ? "Who gets this message?" : "Who do you want to call?", forText ? args.optString("message") : null, rows, picked -> {
                if (!phone.held(chatId, index)) return; // the reply was stopped while the question was open
                JSONObject one = picked < 0 ? null : choices.optJSONObject(picked);
                if (one == null) {
                    done.done(null, "the user did not choose a number");
                    return;
                }
                try {
                    args.put("phone_number", one.optString("phone"));
                    args.put("name", one.optString("name"));
                } catch (JSONException ignored) {
                    // texts are always accepted
                }
                next.run();
            });
        } catch (RuntimeException e) {
            done.done(null, "the question could not be shown"); // the screen was closed meanwhile
        }
    }

    private static void event(Activity a, JSONObject args, Done done) {
        String title = args.optString("title"), location = args.optString("location");
        Intent intent = new Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, args.optLong("begin"))
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, args.optLong("end"))
                .putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, args.optBoolean("all_day"))
                .putExtra(CalendarContract.Events.TITLE, title);
        if (!location.isEmpty()) intent.putExtra(CalendarContract.Events.EVENT_LOCATION, location);
        String problem = start(a, intent, "no calendar app on this phone takes new events");
        done.done(problem != null ? null : "The calendar app was opened with the event filled in: " + title + ", " + args.optString("span")
                + (location.isEmpty() ? "" : ", at " + location) + ". It is not saved yet: the user has to press save.", problem);
    }

    private static void app(Activity a, Phone phone, String chatId, int index, JSONObject args, Done done) {
        JSONArray choices = args.optJSONArray("choices");
        if (choices == null || choices.length() == 0) {
            done.done(null, "the call did not say which app");
            return;
        }
        if (choices.length() == 1) {
            open(a, choices.optJSONObject(0), done);
            return;
        }
        String[][] rows = new String[choices.length()][];
        for (int i = 0; i < rows.length; i++) rows[i] = new String[]{choices.optJSONObject(i).optString("name"), null};
        try {
            Ask.pick(a, "Which app?", null, rows, picked -> {
                if (!phone.held(chatId, index)) return;
                if (picked < 0 || choices.optJSONObject(picked) == null) done.done(null, "the user did not choose an app");
                else open(a, choices.optJSONObject(picked), done);
            });
        } catch (RuntimeException e) {
            done.done(null, "the question could not be shown");
        }
    }

    private static void open(Activity a, JSONObject app, Done done) {
        Intent launch = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(app.optString("package"), app.optString("activity"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        String problem = start(a, launch, "that app is not on this phone any more");
        done.done(problem != null ? null : app.optString("name") + " was opened.", problem);
    }

    /** Hands an intent to the app that takes it. Null when that worked, otherwise why not. */
    private static String start(Activity a, Intent intent, String nobody) {
        try {
            a.startActivity(intent);
            return null;
        } catch (ActivityNotFoundException e) {
            return nobody;
        } catch (RuntimeException e) {
            return "the phone refused it" + (e.getMessage() == null ? "" : " (" + e.getMessage() + ")");
        }
    }

    private static void timer(Activity a, JSONObject args, Done done) {
        long seconds = args.optLong("seconds");
        String label = args.optString("label");
        Intent intent = new Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, (int) seconds)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true); // the clock app starts it without showing itself
        if (!label.isEmpty()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label);
        String problem = start(a, intent, "no clock app on this phone takes timers");
        done.done(problem != null ? null : "The timer was started: " + length(seconds) + (label.isEmpty() ? "" : ", named " + label) + ".", problem);
    }

    private static void alarm(Activity a, JSONObject args, Done done) {
        int hour = args.optInt("hour"), minute = args.optInt("minute");
        String label = args.optString("label");
        JSONArray days = args.optJSONArray("days");
        Intent intent = new Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, hour)
                .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true);
        if (!label.isEmpty()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label);
        StringBuilder repeats = new StringBuilder();
        if (days != null && days.length() > 0) {
            ArrayList<Integer> list = new ArrayList<>();
            for (int i = 0; i < days.length(); i++) {
                int day = days.optInt(i);
                if (day < 1 || day > 7) continue;
                list.add(day);
                repeats.append(repeats.length() == 0 ? "" : ", ").append(DAY_SHOWN[day - 1]);
            }
            intent.putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, list);
        }
        String problem = start(a, intent, "no clock app on this phone takes alarms");
        done.done(problem != null ? null : "The alarm was set for " + clock(a, hour, minute)
                + (repeats.length() == 0 ? "" : ", repeating on " + repeats) + (label.isEmpty() ? "" : ", named " + label) + ".", problem);
    }

    private static void directions(Activity a, JSONObject args, Done done) {
        String destination = args.optString("destination"), mode = args.optString("mode", "driving");
        String place = Uri.encode(destination);
        // Google Maps where it is installed: it takes the way of travelling along. Its navigation has no public
        // transport, so that goes to its route planner. Any other maps app gets the place and nothing else.
        Intent maps = "transit".equals(mode)
                ? new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/dir/?api=1&destination=" + place + "&travelmode=transit"))
                : new Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + place + "&mode=" + ("walking".equals(mode) ? "w" : "bicycling".equals(mode) ? "b" : "d")));
        maps.setPackage(MAPS); // never a browser
        String problem = start(a, maps, "none");
        boolean other = problem != null;
        if (other) problem = start(a, new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + place)), "no maps app is installed on this phone");
        done.done(problem != null ? null : "The maps app was opened with " + (other ? "the place " + destination + "; the user starts the route there."
                : "directions to " + destination + ("driving".equals(mode) ? "" : ", " + ("transit".equals(mode) ? "by public transport" : mode)) + "."), problem);
    }

    /** The first few people whose name (or number) matches, with a number each. Read here, given to the model, kept nowhere else. */
    private static void contacts(Activity a, JSONObject args, Done done) {
        String query = args.optString("query");
        JSONArray found = new JSONArray();
        Set<String> seen = new LinkedHashSet<>();
        Uri uri = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(query));
        String[] columns = {ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER};
        try (Cursor rows = a.getContentResolver().query(uri, columns, null, null, null)) {
            while (rows != null && rows.moveToNext() && found.length() < MAX_CONTACTS) {
                String name = rows.getString(0), number = rows.getString(1);
                if (name == null || number == null || number.trim().isEmpty()) continue;
                // the same number written twice (with and without spaces) is one number
                if (!seen.add(name + "|" + number.replaceAll("[^0-9+]", ""))) continue;
                found.put(Api.json("name", name, "phone", number.trim()));
            }
        } catch (RuntimeException e) {
            done.done(null, "the contacts could not be read");
            return;
        }
        done.done(found.length() == 0 ? "No contact with a phone number matches \"" + query + "\"." : found.toString(), null);
    }

    private static void call(Activity a, JSONObject args, boolean direct, Done done) {
        String number = args.optString("phone_number"), name = args.optString("name");
        String whom = name.isEmpty() ? number : name + " (" + number + ")";
        Uri tel = Uri.fromParts("tel", number, null);
        if (direct) {
            String problem = start(a, new Intent(Intent.ACTION_CALL, tel), "no phone app is installed on this phone");
            if (problem == null) {
                done.done("The call to " + whom + " was started.", null);
                return;
            }
        }
        String problem = start(a, new Intent(Intent.ACTION_DIAL, tel), "no phone app is installed on this phone");
        done.done(problem != null ? null : "The dialer was opened with the number of " + whom + ". The call is not placed yet: the user has to press call.", problem);
    }

    private static void sms(Activity a, JSONObject args, boolean direct, Done done) {
        String number = args.optString("phone_number"), name = args.optString("name"), message = args.optString("message");
        String whom = name.isEmpty() ? number : name + " (" + number + ")";
        if (direct) {
            send(a, number, message, (out, problem) -> {
                if (problem != null) done.done(null, problem);
                else if (out) done.done("The message to " + whom + " was sent.", null);
                else done.done("The message to " + whom + " was handed to the phone for sending. The phone has not said yet that it went out.", null);
            });
            return;
        }
        Intent write = new Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", number, null)).putExtra("sms_body", message);
        String problem = start(a, write, "no messaging app is installed on this phone");
        done.done(problem != null ? null : "The messaging app was opened with the message to " + whom + " written. It is not sent yet: the user has to press send.", problem);
    }

    private interface Sent {
        /** {@code out}: the phone says the message went out. {@code problem}: why it did not, or null. */
        void sent(boolean out, String problem);
    }

    /**
     * Sends a text message through the phone's own SMS service and waits a while for the phone to say that it
     * went out. A message that is still on its way after that is reported as handed over, not as sent.
     */
    private static void send(Activity a, String number, String message, Sent sent) {
        Context app = a.getApplicationContext();
        String action = "com.seldomsolemn.disconnect.SMS_SENT." + System.nanoTime();
        Handler main = new Handler(Looper.getMainLooper());
        boolean[] over = {false};
        BroadcastReceiver[] receiver = new BroadcastReceiver[1];
        Runnable[] late = new Runnable[1];
        Sent once = (out, problem) -> {
            if (over[0]) return;
            over[0] = true;
            main.removeCallbacks(late[0]);
            try {
                app.unregisterReceiver(receiver[0]);
            } catch (RuntimeException ignored) {
                // it was never registered
            }
            sent.sent(out, problem);
        };
        late[0] = () -> once.sent(false, null);
        receiver[0] = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                int code = getResultCode();
                once.sent(code == Activity.RESULT_OK, code == Activity.RESULT_OK ? null
                        : code == SmsManager.RESULT_ERROR_NO_SERVICE || code == SmsManager.RESULT_ERROR_RADIO_OFF ? "the phone has no mobile network right now"
                        : "the phone could not send the message (code " + code + ")");
            }
        };
        try {
            // 4 is Context.RECEIVER_NOT_EXPORTED, which Android 13 and later want said: only this app may send it
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver[0], new IntentFilter(action), 4);
            else app.registerReceiver(receiver[0], new IntentFilter(action));
            SmsManager manager = Build.VERSION.SDK_INT >= 31 ? app.getSystemService(SmsManager.class) : SmsManager.getDefault();
            ArrayList<String> parts = manager.divideMessage(message);
            ArrayList<PendingIntent> reports = new ArrayList<>();
            // the last part's report stands for the message
            for (int i = 0; i < parts.size(); i++) {
                reports.add(i < parts.size() - 1 ? null : PendingIntent.getBroadcast(app, 0, new Intent(action).setPackage(app.getPackageName()),
                        PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_IMMUTABLE));
            }
            if (parts.size() == 1) manager.sendTextMessage(number, null, message, reports.get(0), null);
            else manager.sendMultipartTextMessage(number, null, parts, reports, null);
            main.postDelayed(late[0], SMS_WAIT_MS);
        } catch (RuntimeException e) {
            once.sent(false, "the phone refused to send the message" + (e.getMessage() == null ? "" : " (" + e.getMessage() + ")"));
        }
    }

    // ---- the player, the volume, the light, the notifications ------------------------------------
    /**
     * Does what a call asks for where nothing of the screen is needed, on the reply's own thread, and returns what
     * the model reads: {what was done, null} or {null, why nothing was}. A call that changes what plays waits a
     * moment for the player, so that what is reported is what happened and not what was asked for.
     */
    static String[] run(Context c, Plan p) {
        try {
            switch (p.action) {
                case "media":
                    return media(c, p.args.optString("action"));
                case "volume":
                    return volume(c, p.args.optInt("level", Meant.VOLUME_UNKNOWN));
                case "flashlight":
                    return flashlight(c, p.args.optBoolean("on"));
                case "messages":
                    return messages(c, p);
                case "reply":
                    Notices.reply(c, p.args.optString("key"), p.args.optString("message"));
                    return new String[]{"Your answer to " + p.args.optString("chat") + " was handed to " + p.args.optString("app") + ", which sends it.", null};
                default:
                    return new String[]{null, "the phone does not know how to do that"};
            }
        } catch (Notices.NoAccess none) {
            return new String[]{null, none.getMessage()};
        } catch (RuntimeException e) {
            return new String[]{null, "the phone refused it" + (e.getMessage() == null ? "" : " (" + e.getMessage() + ")")};
        }
    }

    /**
     * Play, pause, next and previous are the keys of a headset, given to Android, which passes them to the player
     * that has the say right now (and for "play" with nothing open, to the one that played last). No permission is
     * needed for that. What is playing is another matter: see {@link Notices#players}.
     */
    private static String[] media(Context c, String action) {
        AudioManager audio = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) return new String[]{null, "this phone has no sound"};
        if ("now_playing".equals(action)) return new String[]{nowPlaying(c, audio), null};
        boolean was = audio.isMusicActive();
        int code = "play".equals(action) ? KeyEvent.KEYCODE_MEDIA_PLAY : "pause".equals(action) ? KeyEvent.KEYCODE_MEDIA_PAUSE
                : "next".equals(action) ? KeyEvent.KEYCODE_MEDIA_NEXT : "previous".equals(action) ? KeyEvent.KEYCODE_MEDIA_PREVIOUS : KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
        long now = SystemClock.uptimeMillis();
        audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0));
        audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0));
        // what should come of it: sound for play, silence for pause, and for the others what there was before
        boolean want = "play".equals(action) || !"pause".equals(action) && ("toggle".equals(action) ? !was : was);
        boolean skip = "next".equals(action) || "previous".equals(action);
        long until = SystemClock.uptimeMillis() + PLAYER_WAIT_MS;
        boolean plays = was;
        do {
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                break;
            }
            plays = audio.isMusicActive();
        } while (SystemClock.uptimeMillis() < until && (skip ? SystemClock.uptimeMillis() < until - PLAYER_WAIT_MS / 2 : plays != want));
        String title = title(c);
        if (skip) {
            return new String[]{("next".equals(action) ? "Skipped to the next track." : "Went back a track.") + (title == null ? "" : " Now: " + title + ".")
                    + (plays ? "" : " Nothing is playing right now, so a player may not have taken it."), null};
        }
        if (plays != want) {
            return new String[]{null, want ? "play was sent, but nothing started playing. A music or video app has to be open first"
                    : "pause was sent, but something is still playing"};
        }
        // a pause with nothing to hear was sent all the same: what plays on a speaker elsewhere is not heard from here
        if (!plays && !was) return new String[]{"Pause was sent. Nothing seemed to be playing on this phone.", null};
        return new String[]{plays ? "Playback is on." + (title == null ? "" : " Playing: " + title + ".") : "Playback is paused.", null};
    }

    /** "Song by Artist in App", when a player says and the app may ask; else null. */
    private static String title(Context c) {
        List<Notices.Playing> players = Notices.players(c);
        if (players == null || players.isEmpty() || players.get(0).title.isEmpty()) return null;
        Notices.Playing p = players.get(0);
        return p.title + (p.artist.isEmpty() ? "" : " by " + p.artist) + " in " + p.app;
    }

    private static String nowPlaying(Context c, AudioManager audio) {
        List<Notices.Playing> players = Notices.players(c);
        if (players == null) {
            return audio.isMusicActive() ? "Something is playing, but this app cannot see what: it has no notification access. The user can give it in Tools on this phone."
                    : "Nothing is playing right now.";
        }
        if (players.isEmpty()) return "Nothing is playing right now.";
        Notices.Playing p = players.get(0);
        if (p.title.isEmpty()) return p.playing ? "Something is playing in " + p.app + ". It does not say what." : p.app + " is open and paused.";
        return (p.playing ? "Playing: " : "Paused: ") + p.title + (p.artist.isEmpty() ? "" : " by " + p.artist) + (p.album.isEmpty() ? "" : ", from " + p.album)
                + ", in " + p.app + ".";
    }

    /** The volume of music and video, not of the ringer: changing that one can switch Do Not Disturb, which is not an app's to do. */
    private static String[] volume(Context c, int level) {
        AudioManager audio = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null || audio.isVolumeFixed()) return new String[]{null, "this device's volume cannot be changed by an app"};
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC), was = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        if (max <= 0 || level < Meant.VOLUME_DOWN || level > 100) return new String[]{null, "this device's volume cannot be changed by an app"};
        int step = Math.max(1, Math.round(max / 10f));
        int to = level == Meant.VOLUME_UP ? was + step : level == Meant.VOLUME_DOWN ? was - step : Math.round(max * level / 100f);
        if (level > 0 && to == 0) to = 1; // a few percent is quiet, not silent
        to = Math.max(0, Math.min(max, to));
        try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, to, AudioManager.FLAG_SHOW_UI);
        } catch (SecurityException e) {
            return new String[]{null, "Android did not let the app change the volume"};
        }
        int now = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        if (now == was && to != was) {
            // Android 17 lets an app change the volume only while it is on the screen or has a service in the
            // foreground, and says nothing when it does not: the model is told what is, not what was asked for
            return new String[]{null, "Android left the media volume at " + Math.round(100f * was / max) + "%. The user can change it with the volume buttons"};
        }
        return new String[]{"The media volume is now " + Math.round(100f * now / max) + "%" + (now == was ? ", as before." : " (it was " + Math.round(100f * was / max) + "%)."), null};
    }

    /** The light beside the camera on the back. It needs no permission; it goes out when the camera is used, and with this app. */
    private static String[] flashlight(Context c, boolean on) {
        CameraManager cameras = (CameraManager) c.getSystemService(Context.CAMERA_SERVICE);
        try {
            String light = null;
            for (String id : cameras == null ? new String[0] : cameras.getCameraIdList()) {
                CameraCharacteristics about = cameras.getCameraCharacteristics(id);
                Integer facing = about.get(CameraCharacteristics.LENS_FACING);
                if (!Boolean.TRUE.equals(about.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) continue;
                if (light == null || facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) light = id;
            }
            if (light == null) return new String[]{null, "this phone has no flashlight"};
            cameras.setTorchMode(light, on);
            return new String[]{on ? "The flashlight is on." : "The flashlight is off.", null};
        } catch (CameraAccessException e) {
            return new String[]{null, "the camera is in use, so the light cannot be switched right now"};
        } catch (RuntimeException e) {
            return new String[]{null, "the flashlight could not be switched"};
        }
    }

    /** The messages that wait in your notifications, one line each, newest first. Read here, given to the model, kept nowhere else. */
    private static String[] messages(Context c, Plan p) throws Notices.NoAccess {
        String from = p.args.optString("from");
        List<Notices.Message> all = Notices.messages(c), kept = new ArrayList<>();
        Set<String> apps = new LinkedHashSet<>();
        for (Notices.Message m : all) {
            if (!from.isEmpty() && Names.rank(m.chat, from) == Names.NONE && Names.rank(m.from, from) == Names.NONE) continue;
            kept.add(m);
            apps.add(m.app);
            p.answerable |= m.canReply;
        }
        if (kept.isEmpty()) {
            p.answerable = false;
            return new String[]{"No unread messages" + (from.isEmpty() ? "" : " from " + from) + " are waiting in the notifications.", null};
        }
        p.foreign = true;
        SimpleDateFormat time = new SimpleDateFormat("HH:mm", Locale.US), day = new SimpleDateFormat("EEE HH:mm", Locale.US);
        long today = System.currentTimeMillis() - 20 * 3600_000L;
        StringBuilder out = new StringBuilder(kept.size() == 1 ? "1 unread message:" : kept.size() + " unread messages, newest first:");
        for (int i = 0; i < kept.size(); i++) {
            Notices.Message m = kept.get(i);
            // who, in which conversation when that is not the same, in which app when there is more than one, and when
            out.append('\n').append(i + 1).append(". ").append(oneLine(m.from, 40));
            if (!m.chat.equals(m.from)) out.append(" in ").append(oneLine(m.chat, 40));
            if (apps.size() > 1) out.append(" (").append(oneLine(m.app, 24)).append(')');
            out.append(", ").append((m.when >= today ? time : day).format(new Date(m.when))).append(": ").append(m.text);
        }
        return new String[]{out.toString(), null};
    }

    // ---- calendar, battery, weather ------------------------------------------------------------
    /** The next events in the phone's calendars, one line each. Read here, given to the model, kept nowhere else. */
    private static void calendar(Activity a, JSONObject args, Done done) {
        int ahead = Math.max(0, Math.min(14, args.optInt("days_ahead", 1)));
        long now = System.currentTimeMillis();
        Calendar until = Calendar.getInstance();
        until.add(Calendar.DAY_OF_YEAR, ahead);
        until.set(Calendar.HOUR_OF_DAY, 23);
        until.set(Calendar.MINUTE, 59);
        until.set(Calendar.SECOND, 59);
        Uri.Builder range = CalendarContract.Instances.CONTENT_URI.buildUpon();
        ContentUris.appendId(range, now);
        ContentUris.appendId(range, until.getTimeInMillis());
        String[] columns = {CalendarContract.Instances.BEGIN, CalendarContract.Instances.END, CalendarContract.Instances.TITLE,
                CalendarContract.Instances.EVENT_LOCATION, CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.STATUS,
                CalendarContract.Instances.SELF_ATTENDEE_STATUS};
        SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.US), time = new SimpleDateFormat("HH:mm", Locale.US);
        SimpleDateFormat wholeDay = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        wholeDay.setTimeZone(TimeZone.getTimeZone("UTC")); // an event for a whole day is kept as that day in UTC
        StringBuilder out = new StringBuilder();
        int count = 0;
        boolean more = false;
        try (Cursor rows = a.getContentResolver().query(range.build(), columns, CalendarContract.Instances.VISIBLE + "=1", null,
                CalendarContract.Instances.BEGIN + " ASC")) {
            while (rows != null && rows.moveToNext()) {
                if (rows.getInt(5) == CalendarContract.Events.STATUS_CANCELED) continue;
                if (rows.getInt(6) == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED) continue;
                long begin = rows.getLong(0), end = rows.getLong(1);
                String title = oneLine(rows.getString(2), 80), where = oneLine(rows.getString(3), 60);
                String line = (rows.getInt(4) != 0 ? wholeDay.format(new Date(begin)) + " all day"
                        : day.format(new Date(begin)) + " " + time.format(new Date(begin)) + "–" + time.format(new Date(end)))
                        + " | " + (title.isEmpty() ? "(no title)" : title) + (where.isEmpty() ? "" : " | " + where);
                if (count >= MAX_EVENTS || out.length() + line.length() + 1 > MAX_EVENTS_CHARS) {
                    more = true;
                    break;
                }
                out.append(out.length() == 0 ? "" : "\n").append(line);
                count++;
            }
        } catch (RuntimeException e) {
            done.done(null, "the calendar could not be read");
            return;
        }
        if (count == 0) done.done("No events from now through " + day.format(until.getTime()) + ".", null);
        else done.done(out + (more ? "\n(more events follow)" : ""), null);
    }

    private static String oneLine(String text, int most) {
        if (text == null) return "";
        String line = text.replaceAll("\\s+", " ").replace('|', '/').trim();
        return line.length() > most ? line.substring(0, most).trim() + "…" : line;
    }

    /** The battery and the connection, as Android says them. Nothing is asked of anybody else. */
    static String device(Context c) {
        StringBuilder out = new StringBuilder();
        Intent battery = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED)); // the last one sent stays readable
        if (battery != null) {
            int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1), plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            if (level >= 0 && scale > 0) out.append("Battery ").append(Math.round(100f * level / scale)).append("%");
            String by = plugged == BatteryManager.BATTERY_PLUGGED_AC ? "wall charger" : plugged == BatteryManager.BATTERY_PLUGGED_USB ? "USB"
                    : plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS ? "wireless" : "";
            out.append(out.length() == 0 ? "Battery: " : ", ")
                    .append(status == BatteryManager.BATTERY_STATUS_FULL ? "full" : status == BatteryManager.BATTERY_STATUS_CHARGING ? "charging" : plugged != 0 ? "plugged in, not charging" : "not charging")
                    .append(by.isEmpty() ? "" : " (" + by + ")").append(". ");
        }
        String network;
        try {
            ConnectivityManager manager = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network active = manager == null ? null : manager.getActiveNetwork();
            NetworkCapabilities caps = active == null ? null : manager.getNetworkCapabilities(active);
            if (caps == null) network = "offline";
            else {
                network = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "Wi-Fi" : caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "cellular"
                        : caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? "cable" : "other";
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) network += " through a VPN";
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) network += ", without internet access";
            }
        } catch (RuntimeException e) {
            network = "unknown";
        }
        return out + "Network: " + network + ".";
    }

    /**
     * Where the phone last was, as "latitude,longitude" rounded to two decimals (about a kilometre), or null. Only
     * what Android already knows is read: no position is asked for anew, and the satellite receiver is neither
     * turned on nor asked. ("fused" is Android's own mix of its sources, there since Android 12.)
     */
    private static String position(Context c) {
        LocationManager manager = (LocationManager) c.getApplicationContext().getSystemService(Context.LOCATION_SERVICE);
        Location best = null;
        for (String provider : new String[]{LocationManager.NETWORK_PROVIDER, "fused", LocationManager.PASSIVE_PROVIDER}) {
            try {
                Location known = manager == null ? null : manager.getLastKnownLocation(provider);
                if (known != null && (best == null || known.getTime() > best.getTime())) best = known;
            } catch (RuntimeException ignored) {
                // a phone without that provider, or without the permission after all
            }
        }
        if (best == null || System.currentTimeMillis() - best.getTime() > POSITION_MAX_AGE_MS) return null;
        return String.format(Locale.US, "%.2f,%.2f", best.getLatitude(), best.getLongitude());
    }

    /** What went wrong with the weather, in words the model can pass on. */
    static final class NoWeather extends Exception {
        NoWeather(String why) {
            super(why);
        }
    }

    /**
     * The weather now and for today and tomorrow, in two or three short sentences, from open-meteo.com: no account,
     * no key, and nothing sent but the place asked about. {@code place}: a name to look up, or "" with
     * {@code position} ("latitude,longitude") for where the phone is. Blocking, for the reply's thread;
     * {@code holder} is given each connection so that a stop can end the wait.
     */
    static String weather(String place, String position, AtomicReference<HttpURLConnection> holder) throws NoWeather {
        try {
            String name = "Current location";
            double lat, lon;
            double[] coordinates;
            if (place.isEmpty()) {
                String[] parts = position == null ? new String[0] : position.split(",");
                if (parts.length != 2) throw new NoWeather("the phone's position is not known. Call get_location, or ask the user for a city name");
                lat = Double.parseDouble(parts[0]);
                lon = Double.parseDouble(parts[1]);
            } else if ((coordinates = WeatherPlace.coordinates(place)) != null) {
                // coordinates, as get_location gives them: used as they are, not looked up as the name of a town
                lat = coordinates[0];
                lon = coordinates[1];
                name = coordinatesText(coordinates);
            } else {
                JSONObject found = geocode(place, holder);
                if (found == null) throw new NoWeather("no place named \"" + place + "\" was found. Ask the user for the city's name");
                lat = found.optDouble("latitude");
                lon = found.optDouble("longitude");
                name = placeName(found);
            }
            JSONObject forecast = fetch("https://api.open-meteo.com/v1/forecast?latitude=" + String.format(Locale.US, "%.4f", lat)
                    + "&longitude=" + String.format(Locale.US, "%.4f", lon)
                    + "&current=temperature_2m,apparent_temperature,weather_code,wind_speed_10m"
                    + "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max"
                    + "&temperature_unit=fahrenheit&wind_speed_unit=mph&precipitation_unit=inch&forecast_days=2&timezone=auto", holder);
            String text = weatherText(name, forecast);
            if (text == null) throw new NoWeather("the weather service sent an answer that could not be read");
            return text;
        } catch (NumberFormatException e) {
            throw new NoWeather("the phone's position could not be read. Ask the user for a city name");
        } catch (java.net.SocketTimeoutException e) {
            throw new NoWeather("the weather service did not answer within " + WEATHER_TIMEOUT_MS / 1000 + " seconds");
        } catch (IOException | JSONException e) {
            throw new NoWeather("the weather service could not be reached");
        }
    }

    /** "30.4300" as "30.43", "30.0000" as "30". */
    private static String trim(String number) {
        return number.indexOf('.') < 0 ? number : number.replaceAll("0+$", "").replaceAll("[.]$", "");
    }

    /** "30.43, -87.22" */
    private static String coordinatesText(double[] coordinates) {
        return trim(String.format(Locale.US, "%.4f", coordinates[0])) + ", " + trim(String.format(Locale.US, "%.4f", coordinates[1]));
    }

    /** Separate "lat" and "lon" (or "latitude" and "longitude") arguments as coordinates, or null. */
    private static double[] latLon(JSONObject args) {
        String lat = "", lon = "";
        for (String key : new String[]{"lat", "latitude"}) if (lat.isEmpty()) lat = words(args, key, 20);
        for (String key : new String[]{"lon", "lng", "longitude"}) if (lon.isEmpty()) lon = words(args, key, 20);
        return lat.isEmpty() || lon.isEmpty() ? null : WeatherPlace.coordinates(lat + ", " + lon);
    }

    /**
     * The place a name stands for, as the service's search gives it: {"name", "admin1", "country_code", "latitude",
     * "longitude"}, or null. "Springfield, IL" is first asked for as it is; the search knows towns by their name
     * alone, so after that the part before the comma is asked for and the rest picks among what comes back.
     */
    private static JSONObject geocode(String place, AtomicReference<HttpURLConnection> holder) throws IOException, JSONException {
        String search = "https://geocoding-api.open-meteo.com/v1/search?format=json&language=en&name=";
        JSONArray results = fetch(search + URLEncoder.encode(place, "UTF-8") + "&count=1", holder).optJSONArray("results");
        if (results != null && results.optJSONObject(0) != null) return results.optJSONObject(0);
        int comma = place.indexOf(',');
        if (comma <= 0) return null;
        results = fetch(search + URLEncoder.encode(place.substring(0, comma).trim(), "UTF-8") + "&count=10", holder).optJSONArray("results");
        return results == null ? null : pick(results, place.substring(comma + 1));
    }

    /** Of several places with one name, the one in the region or country that was named with it; else the first. */
    static JSONObject pick(JSONArray results, String rest) {
        String want = rest.replace(".", "").trim().toLowerCase(Locale.ROOT);
        if (want.contains(",")) want = want.substring(0, want.indexOf(',')).trim(); // "Springfield, IL, USA": the state decides
        String state = usState(want);
        for (int i = 0; i < results.length(); i++) {
            JSONObject one = results.optJSONObject(i);
            if (one == null) continue;
            String region = one.optString("admin1").toLowerCase(Locale.ROOT), country = one.optString("country").toLowerCase(Locale.ROOT);
            String code = one.optString("country_code").toLowerCase(Locale.ROOT);
            if (state != null ? "us".equals(code) && region.equals(state) : !want.isEmpty() && (region.equals(want) || country.equals(want) || code.equals(want))) return one;
        }
        return results.optJSONObject(0);
    }

    private static final String US_STATES = "al=alabama,ak=alaska,az=arizona,ar=arkansas,ca=california,co=colorado,ct=connecticut,de=delaware,"
            + "fl=florida,ga=georgia,hi=hawaii,id=idaho,il=illinois,in=indiana,ia=iowa,ks=kansas,ky=kentucky,la=louisiana,me=maine,md=maryland,"
            + "ma=massachusetts,mi=michigan,mn=minnesota,ms=mississippi,mo=missouri,mt=montana,ne=nebraska,nv=nevada,nh=new hampshire,nj=new jersey,"
            + "nm=new mexico,ny=new york,nc=north carolina,nd=north dakota,oh=ohio,ok=oklahoma,or=oregon,pa=pennsylvania,ri=rhode island,"
            + "sc=south carolina,sd=south dakota,tn=tennessee,tx=texas,ut=utah,vt=vermont,va=virginia,wa=washington,wv=west virginia,wi=wisconsin,"
            + "wy=wyoming,dc=district of columbia";

    /** The name of the state of the USA that two letters stand for, in small letters, or null. */
    private static String usState(String letters) {
        if (letters.length() != 2) return null;
        for (String pair : US_STATES.split(",")) if (pair.startsWith(letters + "=")) return pair.substring(3);
        return null;
    }

    static String placeName(JSONObject found) {
        String name = found.optString("name"), region = found.optString("admin1"), code = found.optString("country_code");
        return name + (region.isEmpty() || region.equals(name) ? "" : ", " + region) + (code.isEmpty() ? "" : ", " + code);
    }

    /** "Springfield, Illinois, US: 78°F (feels 82°F), partly cloudy, wind 9 mph. Today: 84°/71°F, rain 40%. Tomorrow: 80°/69°F, thunderstorm, rain 70%." */
    static String weatherText(String place, JSONObject forecast) {
        JSONObject now = forecast.optJSONObject("current"), daily = forecast.optJSONObject("daily");
        if (now == null || now.isNull("temperature_2m")) return null;
        StringBuilder out = new StringBuilder(place).append(": ").append(Math.round(now.optDouble("temperature_2m"))).append("°F");
        if (!now.isNull("apparent_temperature")) out.append(" (feels ").append(Math.round(now.optDouble("apparent_temperature"))).append("°F)");
        if (!now.isNull("weather_code")) out.append(", ").append(sky(now.optInt("weather_code")));
        if (!now.isNull("wind_speed_10m")) out.append(", wind ").append(Math.round(now.optDouble("wind_speed_10m"))).append(" mph");
        out.append('.');
        JSONArray high = daily == null ? null : daily.optJSONArray("temperature_2m_max"), low = daily == null ? null : daily.optJSONArray("temperature_2m_min");
        JSONArray code = daily == null ? null : daily.optJSONArray("weather_code"), rain = daily == null ? null : daily.optJSONArray("precipitation_probability_max");
        for (int i = 0; i < 2 && high != null && low != null && i < high.length() && i < low.length(); i++) {
            if (high.isNull(i) || low.isNull(i)) continue;
            out.append(i == 0 ? " Today: " : " Tomorrow: ").append(Math.round(high.optDouble(i))).append("°/").append(Math.round(low.optDouble(i))).append("°F");
            if (i == 1 && code != null && !code.isNull(i)) out.append(", ").append(sky(code.optInt(i)));
            if (rain != null && !rain.isNull(i)) out.append(", rain ").append(Math.round(rain.optDouble(i))).append('%');
            out.append('.');
        }
        return out.toString();
    }

    /** The weather codes of the World Meteorological Organization that the service uses, in words. */
    static String sky(int code) {
        switch (code) {
            case 0: return "clear";
            case 1: return "mostly clear";
            case 2: return "partly cloudy";
            case 3: return "overcast";
            case 45: case 48: return "fog";
            case 51: case 53: case 55: return "drizzle";
            case 56: case 57: return "freezing drizzle";
            case 61: return "light rain";
            case 63: return "rain";
            case 65: return "heavy rain";
            case 66: case 67: return "freezing rain";
            case 71: return "light snow";
            case 73: return "snow";
            case 75: return "heavy snow";
            case 77: return "snow grains";
            case 80: case 81: return "rain showers";
            case 82: return "heavy rain showers";
            case 85: case 86: return "snow showers";
            case 95: return "thunderstorm";
            case 96: case 99: return "thunderstorm with hail";
            default: return "weather code " + code;
        }
    }

    /** One answer of the weather service. It gets no cookie, no account and nothing about the phone. */
    private static JSONObject fetch(String address, AtomicReference<HttpURLConnection> holder) throws IOException, JSONException {
        HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
        try {
            holder.set(c);
            c.setConnectTimeout(WEATHER_TIMEOUT_MS);
            c.setReadTimeout(WEATHER_TIMEOUT_MS);
            c.setUseCaches(false);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("User-Agent", "qwen-chat-android/" + Version.NAME);
            if (c.getResponseCode() != 200) throw new IOException("status " + c.getResponseCode());
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && bytes.size() < 256 * 1024) bytes.write(buf, 0, n);
            }
            return new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
        } finally {
            holder.set(null);
            c.disconnect();
        }
    }
}
