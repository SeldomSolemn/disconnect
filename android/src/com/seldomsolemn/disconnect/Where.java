package com.seldomsolemn.disconnect;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.TimeZone;

/**
 * Where the phone is, for a model that asked and was allowed to know.
 *
 * The position comes from Android's own location service ({@link LocationManager}) and goes to the
 * chat server with the answer to the model's call, nowhere else. It is asked for only while the
 * app is open, and only then: nothing is tracked or kept on the phone.
 */
final class Where {
    static final int REQUEST = 71;
    /** A position this fresh is used as it is; an older one only when no new one arrives in time. */
    private static final long FRESH_MS = 2 * 60_000, WAIT_MS = 20_000;
    /** With a position from the last half hour to fall back on, a new one gets this long. */
    private static final long RECENT_MS = 30 * 60_000, SHORT_WAIT_MS = 6_000;

    interface Done {
        /** One of the two is null: the position {"lat", "lon", "accuracy", "age", "zone"}, or why there is none. */
        void got(JSONObject location, String problem);
    }

    /** What the activity does once Android's permission question has been answered. */
    private static Runnable pending;

    private Where() {}

    static boolean permitted(Context c) {
        return c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Finds the position and hands it over, asking for Android's permission first when the app
     * does not have it. {@code exact}: the model is to get coordinates, so a precise fix is asked for;
     * otherwise Android's approximate position (it blurs that itself, to a few kilometres) is enough.
     */
    static void answer(Activity a, boolean exact, Done done) {
        boolean precise = a.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        if (permitted(a) && (precise || !exact)) {
            find(a, done);
            return;
        }
        pending = () -> {
            if (permitted(a)) find(a, done);
            else done.got(null, "the app was not given the location permission on the phone");
        };
        a.requestPermissions(exact
                ? new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}
                : new String[]{Manifest.permission.ACCESS_COARSE_LOCATION}, REQUEST);
    }

    /**
     * Completes the answer to a call that needs the position ({@code asking} is the model's request as the
     * server sent it) and then runs {@code send}: the body gets "location", or "problem" with why there is none.
     */
    static void fill(Activity a, JSONObject asking, JSONObject body, Runnable send) {
        answer(a, asking.optBoolean("exact"), (location, problem) -> {
            try {
                if (location != null && location.has("lat") && location.has("lon")) body.put("location", location);
                else body.put("problem", problem == null ? "the phone gave no position" : problem);
            } catch (JSONException ignored) {
                // both are always accepted
            }
            send.run();
        });
    }

    static boolean needed(JSONObject asking) {
        return asking != null && "location".equals(asking.optString("needs"));
    }

    /** From the activity's onRequestPermissionsResult. True when the request was this class's. */
    static boolean permissionAnswered(int requestCode) {
        if (requestCode != REQUEST) return false;
        Runnable next = pending;
        pending = null;
        if (next != null) next.run();
        return true;
    }

    private static void find(Context c, Done done) {
        LocationManager manager = (LocationManager) c.getApplicationContext().getSystemService(Context.LOCATION_SERVICE);
        boolean gps = false, network = false;
        try {
            gps = manager.isProviderEnabled(LocationManager.GPS_PROVIDER);
            network = manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        } catch (RuntimeException ignored) {
            // a phone without that provider
        }
        if (!gps && !network) {
            done.got(null, "location is turned off on the phone");
            return;
        }
        Location known = lastKnown(manager);
        if (known != null && age(known) <= FRESH_MS) {
            done.got(json(known), null);
            return;
        }
        Handler ui = new Handler(Looper.getMainLooper());
        boolean[] over = {false};
        LocationListener[] listener = new LocationListener[1];
        Runnable stop = () -> {
            over[0] = true;
            try {
                manager.removeUpdates(listener[0]);
            } catch (RuntimeException ignored) {
                // it was never registered
            }
        };
        Runnable late = () -> {
            if (over[0]) return;
            stop.run();
            Location old = lastKnown(manager);
            if (old != null) done.got(json(old), null);
            else done.got(null, "the phone could not work out where it is");
        };
        listener[0] = new LocationListener() {
            @Override
            public void onLocationChanged(Location location) {
                if (over[0] || location == null) return;
                stop.run();
                ui.removeCallbacks(late);
                done.got(json(location), null);
            }

            @Override
            public void onStatusChanged(String provider, int status, Bundle extras) {}

            @Override
            public void onProviderEnabled(String provider) {}

            @Override
            public void onProviderDisabled(String provider) {}
        };
        int asked = 0;
        for (String provider : new String[]{LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER}) {
            try {
                if (!manager.isProviderEnabled(provider)) continue;
                manager.requestLocationUpdates(provider, 0, 0, listener[0], Looper.getMainLooper());
                asked++;
            } catch (SecurityException | IllegalArgumentException ignored) {
                // not with this permission (satellites need the precise one on older Androids), or no such provider
            }
        }
        if (asked == 0) late.run();
        else ui.postDelayed(late, known != null && age(known) <= RECENT_MS ? SHORT_WAIT_MS : WAIT_MS);
    }

    /** The newest position any provider remembers, or null. */
    private static Location lastKnown(LocationManager manager) {
        Location best = null;
        try {
            for (String provider : manager.getProviders(true)) {
                Location l = manager.getLastKnownLocation(provider);
                if (l != null && (best == null || l.getElapsedRealtimeNanos() > best.getElapsedRealtimeNanos())) best = l;
            }
        } catch (SecurityException | IllegalArgumentException ignored) {
            // the permission was taken away meanwhile
        }
        return best;
    }

    private static long age(Location l) {
        return Math.max(0, (SystemClock.elapsedRealtimeNanos() - l.getElapsedRealtimeNanos()) / 1_000_000);
    }

    private static JSONObject json(Location l) {
        JSONObject out = new JSONObject();
        try {
            out.put("lat", l.getLatitude());
            out.put("lon", l.getLongitude());
            if (l.hasAccuracy()) out.put("accuracy", (double) l.getAccuracy());
            out.put("age", age(l) / 1000);
            out.put("zone", TimeZone.getDefault().getID());
        } catch (JSONException ignored) {
            // a number that is not finite: the server then says there was no position
        }
        return out;
    }
}
