package com.seldomsolemn.disconnect;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What {@code get_weather} was asked about, when that is not the name of a place: coordinates, as {@code get_location}
 * gives them and a model passes them on ("30.43, -87.22"), or words for where the phone is ("here").
 * Plain Java, so that it can be tried on this computer (tests in android/tests).
 */
final class WeatherPlace {
    /** A number with an optional sign, degree sign and hemisphere letter: "30.43", "-87.22", "87.22°W", "87.22 W". */
    private static final String NUMBER = "([-+]?)\\s*(\\d{1,3}(?:\\.\\d+)?|\\.\\d+)\\s*°?\\s*([NSEWnsew]?)";
    private static final Pattern PAIR = Pattern.compile(
            "^\\s*[({\\[]?\\s*(?:lat(?:itude)?\\s*[:=]?\\s*)?" + NUMBER
            + "\\s*(?:[,;/]|\\s|(?=[-+]))\\s*(?:lon(?:gitude)?|lng|long\\b)?\\s*[:=]?\\s*" + NUMBER
            + "\\s*[)}\\]]?\\s*$", Pattern.CASE_INSENSITIVE);

    private WeatherPlace() {}

    /**
     * {latitude, longitude} when {@code place} is a pair of coordinates within [-90, 90] and [-180, 180], else null.
     * A name of a place, even one with a number in it ("District 9"), is never read as coordinates.
     */
    static double[] coordinates(String place) {
        if (place == null) return null;
        Matcher m = PAIR.matcher(place.trim());
        if (!m.matches()) return null;
        Double lat = value(m.group(1), m.group(2), m.group(3), "NS", 90);
        Double lon = value(m.group(4), m.group(5), m.group(6), "EW", 180);
        return lat == null || lon == null ? null : new double[]{lat, lon};
    }

    private static Double value(String sign, String digits, String hemisphere, String axis, double limit) {
        double v;
        try {
            v = Double.parseDouble(digits);
        } catch (NumberFormatException e) {
            return null;
        }
        boolean negative = "-".equals(sign);
        if (!hemisphere.isEmpty()) {
            String h = hemisphere.toUpperCase(Locale.ROOT);
            if (axis.indexOf(h.charAt(0)) < 0) return null; // "30 N, 87 N": not a latitude and a longitude
            if (h.equals("S") || h.equals("W")) {
                if (negative) return null; // "-87 W" says the sign twice
                negative = true;
            }
        }
        if (negative) v = -v;
        return Math.abs(v) <= limit ? v : null;
    }

    /** Whether {@code place} is empty or names where the phone is: "current", "current location", "here", "my location". */
    static boolean here(String place) {
        if (place == null) return true;
        String lower = place.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
        return lower.isEmpty() || lower.equals("here") || lower.equals("current") || lower.equals("current location")
                || lower.equals("my location") || lower.equals("my current location") || lower.equals("my position")
                || lower.equals("current position") || lower.equals("this location");
    }
}
