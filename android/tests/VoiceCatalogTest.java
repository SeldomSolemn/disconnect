package com.seldomsolemn.disconnect;

import java.util.Arrays;
import java.util.List;

/** Tries the voices page's list of voices, their words and the search and filters: javac, then java com.seldomsolemn.disconnect.VoiceCatalogTest */
public final class VoiceCatalogTest {
    private static int failures, checks;

    private static void check(boolean ok, String what) {
        checks++;
        if (ok) return;
        failures++;
        System.out.println("FAIL " + what);
    }

    private static void same(String what, Object want, Object got) {
        check(want == null ? got == null : want.equals(got), what + ": wanted " + want + ", got " + got);
    }

    private static final List<String> ALL = Arrays.asList("default", "Alfie", "Azgorath", "Brooklyn", "Bryony", "Captain Silas Blackwater",
            "Delia", "Easton", "Edwin", "Elodie-Rose", "Everly", "Fairy Godmother", "Fennick the Young Elf", "Freya", "Grub the Ogre",
            "Hadley", "Harper", "Hugh", "Imogen", "Juniper", "Lottie", "Maeve", "Marlowe", "Master Aldric", "Micah", "Miles",
            "Morwenna of the Deep", "Old Mortlake", "Pippa", "Preston", "Reuben", "Russell", "Sir Bramwell", "Spencer", "Sterling",
            "Teddy", "The Snow Queen", "The Thing Under the Stairs", "Tilly", "Toby", "Trevor", "Vyrmathrax the Ancient", "Zoey");

    private static String found(String query, String accent, String gender, String tone) {
        return String.join("|", VoiceCatalog.filter(ALL, query, new String[] {accent, gender, tone}));
    }

    public static void main(String[] args) {
        int known = 0, toned = 0;
        for (String name : ALL) {
            if ("default".equals(name)) continue;
            if (VoiceCatalog.subtitle(name) != null) known++;
            int n = VoiceCatalog.tones(name).size();
            if (n >= 1 && n <= 2) toned++;
        }
        same("every English voice of the file is known", 42, known);
        same("every English voice, characters too, has one or two tone words", 42, toned);
        same("the facets", "[Accent, Gender, Tone]", Arrays.toString(VoiceCatalog.FACETS));

        same("Harper", "Female, English (US), Confident, Friendly", VoiceCatalog.subtitle("Harper"));
        same("Tilly", "Female, English (UK), Bright, Warm", VoiceCatalog.subtitle("Tilly"));
        same("Alfie", "Male, English (UK), Punchy, Crisp", VoiceCatalog.subtitle("Alfie"));
        same("Juniper, one tone word", "Female, English (US), Cheerful", VoiceCatalog.subtitle("Juniper"));
        same("a character", "Character, Gruff, Warm", VoiceCatalog.subtitle("Grub the Ogre"));
        same("another character", "Character, Deep, Gravelly", VoiceCatalog.subtitle("Captain Silas Blackwater"));
        same("default", "Default voice", VoiceCatalog.subtitle("default"));
        same("a voice that is not known", null, VoiceCatalog.subtitle("Someone Else"));
        same("no tones for default", "[]", VoiceCatalog.tones("default").toString());

        same("accents", "[en-us, en-gb, characters]", VoiceCatalog.values(ALL, VoiceCatalog.ACCENT).toString());
        same("genders", "[female, male]", VoiceCatalog.values(ALL, VoiceCatalog.GENDER).toString());
        List<String> tones = VoiceCatalog.values(ALL, VoiceCatalog.TONE);
        same("tone words, A to Z", 44, tones.size());
        same("first tone word", "Airy", tones.get(0));
        same("last tone word", "Warm", tones.get(tones.size() - 1));
        check(tones.contains("Deep") && tones.contains("Raspy") && tones.contains("Gravelly") && tones.contains("Calm"), "tone words of the characters are offered");
        same("no tone word twice", tones.size(), new java.util.HashSet<>(tones).size());
        same("no facets without known voices", "[]", VoiceCatalog.values(Arrays.asList("default"), VoiceCatalog.TONE).toString());

        same("nothing filtered", 43, VoiceCatalog.filter(ALL, "", new String[3]).size());
        same("null query", 43, VoiceCatalog.filter(ALL, null, null).size());
        same("name, any case", "Harper", found("  hARPer ", null, null, null));
        same("part of a name", "Elodie-Rose", found("rose", null, null, null));
        same("a word under the name", 15, VoiceCatalog.filter(ALL, "english (us)", null).size());
        same("words from name and words under it", "Tilly", found("tilly uk", null, null, null));
        same("a tone word searched for", "Old Mortlake|Azgorath|Vyrmathrax the Ancient", found("raspy", null, null, null) + "|" + found("calm", null, null, null));
        same("accent UK", 15, VoiceCatalog.filter(ALL, null, new String[] {"en-gb", null, null}).size());
        same("characters", 12, VoiceCatalog.filter(ALL, null, new String[] {"characters", null, null}).size());
        same("female", 16, VoiceCatalog.filter(ALL, null, new String[] {null, "female", null}).size());
        same("male and US", "Easton|Micah|Miles|Preston|Russell|Sterling|Trevor", found(null, "en-us", "male", null));
        same("tone Warm, first or second word", "Brooklyn|Fairy Godmother|Fennick the Young Elf|Grub the Ogre|Marlowe|Master Aldric|Sterling|Tilly",
                found(null, null, null, "Warm"));
        same("tone Deep, characters", "Azgorath|Captain Silas Blackwater|Vyrmathrax the Ancient", found(null, null, null, "Deep"));
        same("tone Crisp", "Alfie|Easton|Elodie-Rose", found(null, null, null, "Crisp"));
        same("tone and accent", "Imogen", found(null, "en-gb", null, "Friendly"));
        same("tone Upbeat", "Pippa|Reuben|Zoey", found(null, null, null, "Upbeat"));
        same("a filter leaves out default and unknown voices", "[]",
                VoiceCatalog.filter(Arrays.asList("default", "Someone Else"), null, new String[] {null, null, "Warm"}).toString());
        same("unknown voices stay without filters", "[default, Someone Else]",
                VoiceCatalog.filter(Arrays.asList("default", "Someone Else"), "", null).toString());
        same("nothing matches", "", found("zzz", null, null, null));

        System.out.println(failures == 0 ? "all " + checks + " checks passed" : failures + " of " + checks + " failed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
