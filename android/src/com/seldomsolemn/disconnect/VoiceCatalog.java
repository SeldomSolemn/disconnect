package com.seldomsolemn.disconnect;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * What is known of the English voices of {@code gradium/phonon-voices} (voices.jsonl there): the locale and the
 * gender of each, and one or two words for its tone taken from its description there. It is kept in the app so that
 * the voices page needs no network. A voice that is not listed here, such as "default" or one added to the voices
 * file later, is still offered, without these words.
 */
final class VoiceCatalog {
    /** The facets a filter chip stands for, in the order they are shown. */
    static final int ACCENT = 0, GENDER = 1, TONE = 2;
    static final String[] FACETS = {"Accent", "Gender", "Tone"};

    /** Name, locale, gender, tone, second tone; null where voices.jsonl has null, or where there is no second tone. */
    private static final String[][] KNOWN = {
        {"Zoey", "en-us", "female", "Playful", "Upbeat"},
        {"Juniper", "en-us", "female", "Cheerful", null},
        {"Everly", "en-us", "female", "Soft", "Relaxed"},
        {"Harper", "en-us", "female", "Confident", "Friendly"},
        {"Hadley", "en-us", "female", "Kind", null},
        {"Delia", "en-us", "female", "Low", "Grounded"},
        {"Easton", "en-us", "male", "Punchy", "Crisp"},
        {"Micah", "en-us", "male", "Buoyant", "Playful"},
        {"Trevor", "en-us", "male", "Buoyant", "Energetic"},
        {"Russell", "en-us", "male", "Energetic", null},
        {"Preston", "en-us", "male", "Focused", "Steady"},
        {"Miles", "en-us", "male", "Resonant", "Decisive"},
        {"Sterling", "en-us", "male", "Warm", "Energetic"},
        {"Marlowe", "en-us", "female", "Bubbly", "Warm"},
        {"Brooklyn", "en-us", "female", "Warm", "Effusive"},
        {"Maeve", "en-gb", "female", "Sparky", "Attentive"},
        {"Freya", "en-gb", "female", "Confident", "Bubbly"},
        {"Pippa", "en-gb", "female", "Confident", "Upbeat"},
        {"Elodie-Rose", "en-gb", "female", "Enthusiastic", "Crisp"},
        {"Imogen", "en-gb", "female", "Bubbly", "Friendly"},
        {"Lottie", "en-gb", "female", "Sparky", null},
        {"Alfie", "en-gb", "male", "Punchy", "Crisp"},
        {"Hugh", "en-gb", "male", "Soft", "Sincere"},
        {"Edwin", "en-gb", "male", "Firm", "Sincere"},
        {"Spencer", "en-gb", "male", "Airy", "Patient"},
        {"Toby", "en-gb", "male", "Sparky", "Attentive"},
        {"Teddy", "en-gb", "male", "Sparky", null},
        {"Bryony", "en-gb", "female", "Rich", "Relaxed"},
        {"Reuben", "en-gb", "male", "Confident", "Upbeat"},
        {"Tilly", "en-gb", "female", "Bright", "Warm"},
        {"Captain Silas Blackwater", "characters", null, "Deep", "Gravelly"},
        {"Morwenna of the Deep", "characters", null, "Sultry", "Husky"},
        {"Old Mortlake", "characters", null, "Raspy", "Melancholic"},
        {"Azgorath", "characters", null, "Deep", "Calm"},
        {"Fennick the Young Elf", "characters", null, "Warm", "Soft"},
        {"The Thing Under the Stairs", "characters", null, "Gravelly", "Breathy"},
        {"Vyrmathrax the Ancient", "characters", null, "Deep", "Calm"},
        {"Grub the Ogre", "characters", null, "Gruff", "Warm"},
        {"Master Aldric", "characters", null, "Rich", "Warm"},
        {"The Snow Queen", "characters", null, "Cool", "Elegant"},
        {"Sir Bramwell", "characters", null, "Booming", "Theatrical"},
        {"Fairy Godmother", "characters", null, "Warm", "Soothing"},
    };

    private VoiceCatalog() {}

    private static String[] known(String name) {
        for (String[] row : KNOWN) if (row[0].equals(name)) return row;
        return null;
    }

    /** The value of a facet for a voice, as voices.jsonl has it; null when it has none or the voice is unknown. For the tone, the first of its words. */
    static String value(String name, int facet) {
        String[] row = known(name);
        if (row == null) return null;
        return row[facet == ACCENT ? 1 : facet == GENDER ? 2 : 3];
    }

    /** The tone words of a voice, one or two; empty when it is unknown or has none. */
    static List<String> tones(String name) {
        List<String> out = new ArrayList<>();
        String[] row = known(name);
        if (row != null) for (int i = 3; i < row.length; i++) if (row[i] != null) out.add(row[i]);
        return out;
    }

    /** Whether a voice has {@code value} for a facet: for the tone, whether it is one of its tone words. */
    static boolean has(String name, int facet, String value) {
        if (facet == TONE) return tones(name).contains(value);
        return value.equals(value(name, facet));
    }

    /** A value as it is shown. */
    static String label(int facet, String value) {
        if (value == null) return null;
        if (facet == ACCENT) {
            if ("en-us".equals(value)) return "English (US)";
            if ("en-gb".equals(value)) return "English (UK)";
            if ("characters".equals(value)) return "Character";
            return value;
        }
        if (facet == GENDER) {
            if ("female".equals(value)) return "Female";
            if ("male".equals(value)) return "Male";
        }
        return value;
    }

    /**
     * The line under a voice's name: "Female, English (US), Confident, Friendly"; "Character, Deep, Gravelly";
     * "Default voice"; null when unknown.
     */
    static String subtitle(String name) {
        if ("default".equals(name)) return "Default voice";
        if (known(name) == null) return null;
        StringBuilder out = new StringBuilder();
        for (int facet : new int[] {GENDER, ACCENT}) {
            String text = label(facet, value(name, facet));
            if (text == null) continue;
            if (out.length() > 0) out.append(", ");
            out.append(text);
        }
        for (String tone : tones(name)) {
            if (out.length() > 0) out.append(", ");
            out.append(tone);
        }
        return out.length() == 0 ? null : out.toString();
    }

    /** The values a facet takes among {@code voices}, in a fixed order, each once; the tone words A to Z. */
    static List<String> values(List<String> voices, int facet) {
        if (facet == TONE) {
            Set<String> tones = new TreeSet<>();
            for (String name : voices) tones.addAll(tones(name));
            return new ArrayList<>(tones);
        }
        String[] order = facet == ACCENT ? new String[] {"en-us", "en-gb", "characters"} : new String[] {"female", "male"};
        Set<String> have = new LinkedHashSet<>();
        for (String name : voices) {
            String v = value(name, facet);
            if (v != null) have.add(v);
        }
        List<String> out = new ArrayList<>();
        for (String v : order) if (have.remove(v)) out.add(v);
        out.addAll(have); // a value this order does not know yet
        return out;
    }

    /**
     * The voices that stay with the search {@code query} and the chosen filter of each facet ({@code chosen[facet]}
     * null: all). The search looks, without regard to case, in the name and in the words under it, and every word
     * of it has to be found.
     */
    static List<String> filter(List<String> voices, String query, String[] chosen) {
        List<String> out = new ArrayList<>();
        String trimmed = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String[] words = trimmed.isEmpty() ? new String[0] : trimmed.split("\\s+");
        for (String name : voices) {
            boolean ok = true;
            for (int facet = 0; facet < FACETS.length && ok; facet++) {
                if (chosen != null && chosen[facet] != null && !has(name, facet, chosen[facet])) ok = false;
            }
            if (ok && words.length > 0) {
                String sub = subtitle(name);
                String text = (name + " " + (sub == null ? "" : sub)).toLowerCase(Locale.ROOT);
                for (String word : words) if (!text.contains(word)) ok = false;
            }
            if (ok) out.add(name);
        }
        return out;
    }
}
