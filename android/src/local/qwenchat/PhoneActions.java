package local.qwenchat;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.ContentUris;
import android.database.Cursor;
import android.location.Location;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.AlarmClock;
import android.provider.CalendarContract;
import android.provider.ContactsContract;
import android.telephony.SmsManager;
import android.text.format.DateFormat;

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
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicReference;

/**
 * What the model on the phone can do on the phone for you: start a timer, set an alarm, open directions, look a
 * number up in your contacts, start a call, write a text message.
 *
 * Each of these is handed to an app that is on the phone already (the clock, the maps app, the dialer, the
 * messaging app) or read from the phone itself (contacts, calendar, battery, connection). One of them opens a
 * connection: the weather is asked of open-meteo.com, which is told the place it is asked about and nothing else.
 *
 * A call of the model goes two steps. {@link #plan} reads what the model wrote and says in a line what would be
 * done, which is what you are shown before anything happens. {@link #fill} does it, from the screen, once you
 * have allowed it (or at once, for a tool set to "Allow"), and reports what happened for the model to read.
 * Android's permissions (contacts, calls, text messages) are asked for only then, by Android itself.
 */
final class PhoneActions {
    static final int REQUEST = 72;
    /** A text message that was handed to the phone gets this long to be reported as sent. */
    private static final long SMS_WAIT_MS = 12_000;
    private static final int MAX_CONTACTS = 5;
    private static final int MAX_EVENTS = 15, MAX_EVENTS_CHARS = 1200;
    /** The weather service waits this long for a connection and for an answer. */
    private static final int WEATHER_TIMEOUT_MS = 10_000;
    /** A position older than this says little about where the phone is. */
    private static final long POSITION_MAX_AGE_MS = 24 * 3600_000L;
    private static final String MAPS = "com.google.android.apps.maps";
    private static final String[] DAY_NAMES = {"sun", "mon", "tue", "wed", "thu", "fri", "sat"}; // Calendar.SUNDAY is 1
    private static final String[] DAY_SHOWN = {"Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"};

    /** The tools as the model calls them, each with its key in {@link Phone#TOOLS}. */
    private static final String[][] NAMES = {
            {"set_timer", "timer"},
            {"set_alarm", "alarm"},
            {"open_directions", "directions"},
            {"lookup_contact", "contacts"},
            {"start_call", "call"},
            {"send_sms", "sms"},
            {"get_weather", "weather"},
            {"read_calendar", "calendar"},
            {"get_device_status", "device"},
            // these two have their own code in Phone.java; they are listed for offered() to be asked by one key
            {"get_location", "location"},
            {"web_search", "web"},
            {"ask_desktop", "desktop"},
    };
    /** What {@link #plan} and {@link #fill} know how to do: the keys above without the last three. */
    private static final Set<String> ACTIONS = new LinkedHashSet<>(java.util.Arrays.asList(
            "timer", "alarm", "directions", "contacts", "call", "sms", "weather", "calendar", "device"));

    /** A call of the model as it was understood. */
    static final class Plan {
        /** The tool's key in {@link Phone#TOOLS}. */
        String key;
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
         * permission. False for what the reply does on its own thread: the weather of a named place, the battery.
         */
        boolean screen = true;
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

    static boolean isAction(String key) {
        return ACTIONS.contains(key);
    }

    // ---- what the model is told there is -------------------------------------------------------
    /**
     * A tool of the phone's model as it is offered to the model, by its key in {@link Phone#TOOLS}; null for a key
     * that is no tool of its own (the clock). The model reads all of these before the first word of every
     * conversation, on a phone, so each says what it is in one short sentence and names its arguments in a few words.
     */
    static JSONObject offered(String key) {
        switch (key) {
            case "location":
                return function("get_location", "Get the phone's coordinates and time zone.", new String[0]);
            case "web":
                return function("web_search", "Search the web; not for weather.",
                        new String[]{"query"},
                        "query", string("Search words"));
            case "desktop":
                // when to call it is said in things a small model can tell: the kind of task, not how able it is itself
                return function("ask_desktop", "Hand off to the much smarter desktop model. Always call this instead of answering yourself "
                                + "whenever the user asks for code or scripts, technical comparisons, system design, math proofs, "
                                + "research, or detailed multi-step explanations. Do not use for quick chat or phone tools. It sees only your prompt.",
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
                return function("lookup_contact", "Find a contact's phone number by name.",
                        new String[]{"query"},
                        "query", string("Name or part"));
            case "call":
                return function("start_call", "Call a number the user gave or lookup_contact returned.",
                        new String[]{"phone_number"},
                        "phone_number", string("Number to call"),
                        "name", string("Optional contact name"));
            case "sms":
                return function("send_sms", "Text a number the user gave or lookup_contact returned.",
                        new String[]{"phone_number", "message"},
                        "phone_number", string("Recipient's number"),
                        "message", string("Message text"),
                        "name", string("Optional contact name"));
            case "weather":
                return function("get_weather", "Get current weather and forecast; use this instead of web_search for weather. "
                                + "For local weather with no city named, omit the location or call get_location first: the time zone is not a city.",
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
     * Reads a call of the model. Nothing is done here. {@code directSms}: text messages are sent by the app
     * itself ("Direct SMS send" in the tools sheet) instead of being written into the messaging app.
     */
    static Plan plan(Context c, String tool, JSONObject args, boolean directSms) {
        Plan p = new Plan();
        p.key = keyOf(tool);
        if (p.key == null) {
            p.problem = "there is no such tool";
            return p;
        }
        try {
            switch (p.key) {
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
                    String number = phoneNumber(args);
                    if (number == null) {
                        p.problem = "a call needs a \"phone_number\" made of digits";
                        break;
                    }
                    String name = words(args, "name", 60);
                    p.args.put("phone_number", number);
                    p.args.put("name", name);
                    p.title = "Call " + (name.isEmpty() ? number : name + " (" + number + ")");
                    p.note = granted(c, Manifest.permission.CALL_PHONE) ? "If you allow it, the call is placed at once."
                            : "If you allow it, Android asks whether this app may place calls. Without that the dialer opens with the number, and you place the call.";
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
                    String number = phoneNumber(args);
                    String message = args.optString("message").trim();
                    if (message.isEmpty()) message = args.optString("text").trim();
                    if (number == null || message.isEmpty()) {
                        p.problem = number == null ? "a message needs a \"phone_number\" made of digits" : "a message needs its text in \"message\"";
                        break;
                    }
                    if (message.length() > 1000) {
                        p.problem = "the message is longer than 1000 characters";
                        break;
                    }
                    String name = words(args, "name", 60);
                    p.args.put("phone_number", number);
                    p.args.put("name", name);
                    p.args.put("message", message);
                    p.args.put("direct", directSms);
                    p.title = "Text " + (name.isEmpty() ? number : name + " (" + number + ")") + ": " + message;
                    p.note = !directSms ? "If you allow it, the messaging app opens with this message written. You send it there."
                            : granted(c, Manifest.permission.SEND_SMS) ? "If you allow it, the message is sent at once."
                            : "If you allow it, Android asks whether this app may send text messages. Without that the messaging app opens with the message written.";
                    p.everyTime = true;
                    break;
                }
            }
        } catch (JSONException e) {
            p.problem = "its arguments could not be read";
        }
        return p;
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

    /**
     * The number as it is dialled and shown: digits with the signs people write between them, or null when it is
     * not a phone number. Letters are not turned into digits: what you are shown is what is dialled.
     */
    private static String phoneNumber(JSONObject args) {
        String raw = words(args, "phone_number", 40);
        if (raw.isEmpty()) raw = words(args, "number", 40);
        if (raw.isEmpty()) raw = words(args, "phone", 40);
        if (raw.startsWith("tel:") || raw.startsWith("sms:")) raw = raw.substring(4);
        int digits = 0;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch >= '0' && ch <= '9') digits++;
            else if (!(ch == '+' && i == 0) && " -()./*#".indexOf(ch) < 0) return null;
        }
        return digits >= 2 && digits <= 20 ? raw : null;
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
                withPermission(a, Manifest.permission.CALL_PHONE, phone, chatId, index, ok -> call(a, args, ok, done));
                break;
            case "sms":
                if (args.optBoolean("direct")) withPermission(a, Manifest.permission.SEND_SMS, phone, chatId, index, ok -> sms(a, args, ok, done));
                else sms(a, args, false, done);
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
        String action = "local.qwenchat.SMS_SENT." + System.nanoTime();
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
