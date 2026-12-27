package com.seldomsolemn.disconnect;

import android.content.Context;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Names where a position is, without asking anyone and without the network: the nearest town in a list that comes
 * with the app (res/raw/cities.tsv, the same list the chat server uses; places with more than 15,000 people, from
 * GeoNames, CC BY 4.0). Android's own Geocoder is not used: it sends the position to a Google service.
 */
final class Places {
    private static final String[] STATES = {
        "Alabama", "AL", "Alaska", "AK", "Arizona", "AZ", "Arkansas", "AR", "California", "CA", "Colorado", "CO",
        "Connecticut", "CT", "Delaware", "DE", "District of Columbia", "DC", "Florida", "FL", "Georgia", "GA", "Hawaii", "HI",
        "Idaho", "ID", "Illinois", "IL", "Indiana", "IN", "Iowa", "IA", "Kansas", "KS", "Kentucky", "KY", "Louisiana", "LA",
        "Maine", "ME", "Maryland", "MD", "Massachusetts", "MA", "Michigan", "MI", "Minnesota", "MN", "Mississippi", "MS",
        "Missouri", "MO", "Montana", "MT", "Nebraska", "NE", "Nevada", "NV", "New Hampshire", "NH", "New Jersey", "NJ",
        "New Mexico", "NM", "New York", "NY", "North Carolina", "NC", "North Dakota", "ND", "Ohio", "OH", "Oklahoma", "OK",
        "Oregon", "OR", "Pennsylvania", "PA", "Rhode Island", "RI", "South Carolina", "SC", "South Dakota", "SD",
        "Tennessee", "TN", "Texas", "TX", "Utah", "UT", "Vermont", "VT", "Virginia", "VA", "Washington", "WA",
        "West Virginia", "WV", "Wisconsin", "WI", "Wyoming", "WY"};
    /** Farther than this from every listed place, a position is not named. */
    private static final double FAR_KM = 150;

    private static List<String[]> places; // sorted by latitude: lat, lon, name, region, country
    private static double[] lats;

    private Places() {}

    private static synchronized void load(Context c) {
        if (places != null) return;
        List<String[]> list = new ArrayList<>();
        try (InputStream in = c.getResources().openRawResource(R.raw.cities);
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] cells = line.split("\t", -1);
                if (cells.length >= 5) list.add(new String[]{cells[0], cells[1], cells[2], cells[3], cells[4]});
            }
        } catch (IOException | RuntimeException e) {
            // no list: positions are then given as coordinates only
        }
        list.sort((a, b) -> Double.compare(Double.parseDouble(a[0]), Double.parseDouble(b[0])));
        double[] sorted = new double[list.size()];
        for (int i = 0; i < sorted.length; i++) sorted[i] = Double.parseDouble(list.get(i)[0]);
        lats = sorted;
        places = list;
    }

    private static double km(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double a = Math.pow(Math.sin((p2 - p1) / 2), 2)
                + Math.cos(p1) * Math.cos(p2) * Math.pow(Math.sin(Math.toRadians(lon2 - lon1) / 2), 2);
        return 12742.0 * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }

    /**
     * Where the position is, in words for the model: "in or near Springfield, IL", "about 20 km from ...", or null
     * when no listed place is within 150 km or the list cannot be read.
     */
    static String describe(Context c, double lat, double lon) {
        try {
            load(c.getApplicationContext());
        } catch (RuntimeException e) {
            return null;
        }
        if (places.isEmpty() || Double.isNaN(lat) || Double.isNaN(lon)) return null;
        String[] best = null;
        double bestKm = Double.POSITIVE_INFINITY;
        double span = 1.0; // degrees of latitude looked at; widened until what was found is closer than the edge of the band
        while (true) {
            int low = lowerBound(lat - span), high = upperBound(lat + span);
            for (int i = low; i < high; i++) {
                String[] p = places.get(i);
                double d = km(lat, lon, lats[i], Double.parseDouble(p[1]));
                if (d < bestKm) {
                    bestKm = d;
                    best = p;
                }
            }
            if (bestKm <= span * 111.0 || (low == 0 && high == places.size())) break;
            span *= 3;
        }
        if (best == null || bestKm > FAR_KM) return null;
        String region = best[3], country = best[4];
        if ("United States".equals(country)) {
            for (int i = 0; i < STATES.length; i += 2) if (STATES[i].equals(region)) region = STATES[i + 1];
        }
        StringBuilder name = new StringBuilder(best[2]);
        if (!region.isEmpty() && !region.equals(best[2])) name.append(", ").append(region);
        if (!country.isEmpty() && !"United States".equals(country)) name.append(", ").append(country);
        if (bestKm < 8) return "in or near " + name;
        return "about " + Math.round(bestKm) + " km from " + name + ", the nearest larger place";
    }

    private static int lowerBound(double v) {
        int lo = 0, hi = lats.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (lats[mid] < v) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    private static int upperBound(double v) {
        int lo = 0, hi = lats.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (lats[mid] <= v) lo = mid + 1; else hi = mid;
        }
        return lo;
    }
}
