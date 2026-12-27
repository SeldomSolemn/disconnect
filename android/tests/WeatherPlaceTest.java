package com.seldomsolemn.disconnect;

/** Tries {@link WeatherPlace} on this computer: javac, then java com.seldomsolemn.disconnect.WeatherPlaceTest */
public final class WeatherPlaceTest {
    private static int failures;

    private static void coords(String place, Double lat, Double lon) {
        double[] got = WeatherPlace.coordinates(place);
        boolean ok = lat == null ? got == null : got != null && Math.abs(got[0] - lat) < 1e-9 && Math.abs(got[1] - lon) < 1e-9;
        if (!ok) {
            failures++;
            System.out.println("FAIL coordinates(" + place + "): " + (got == null ? "null" : got[0] + "," + got[1]));
        }
    }

    private static void here(String place, boolean want) {
        if (WeatherPlace.here(place) != want) {
            failures++;
            System.out.println("FAIL here(" + place + ")");
        }
    }

    public static void main(String[] args) {
        coords("30.43, -87.22", 30.43, -87.22);
        coords("30.43 -87.22", 30.43, -87.22);
        coords("30.43,-87.22", 30.43, -87.22);
        coords("30.43,-87.22 ", 30.43, -87.22);
        coords("(30.43, -87.22)", 30.43, -87.22);
        coords("30.43; -87.22", 30.43, -87.22);
        coords("lat 30.43, lon -87.22", 30.43, -87.22);
        coords("latitude: 30.43, longitude: -87.22", 30.43, -87.22);
        coords("30.43° N, 87.22° W", 30.43, -87.22);
        coords("30.43N 87.22W", 30.43, -87.22);
        coords("33.87 S, 151.21 E", -33.87, 151.21);
        coords("-33.87, 151.21", -33.87, 151.21);
        coords("0, 0", 0.0, 0.0);
        coords("90, 180", 90.0, 180.0);
        coords("-90,-180", -90.0, -180.0);
        coords("90.01, 10", null, null);
        coords("10, 180.5", null, null);
        coords("Springfield", null, null);
        coords("Springfield, IL", null, null);
        coords("Chicago", null, null);
        coords("District 9", null, null);
        coords("Route 66, 12", null, null);
        coords("30.43", null, null);
        coords("30.43, -87.22, 5", null, null);
        coords("30 N, 87 N", null, null);
        coords("-30 S, 87 W", null, null);
        coords("", null, null);
        coords(null, null, null);
        here("", true);
        here(null, true);
        here("current", true);
        here("Current location", true);
        here("here", true);
        here("my location", true);
        here("My  Location", true);
        here("Springfield", false);
        here("30.43, -87.22", false);
        System.out.println(failures == 0 ? "WeatherPlaceTest: all passed" : "WeatherPlaceTest: " + failures + " failed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
