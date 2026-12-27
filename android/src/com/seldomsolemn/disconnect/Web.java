package com.seldomsolemn.disconnect;

import java.util.Locale;
import java.util.regex.Pattern;

/** Web search rules that are decided by the app, never by the model. */
final class Web {
    private Web() {}

    // said anywhere in the message
    private static final Pattern ANYWHERE = Pattern.compile(
            "\\b(search (the |on the )?(web|internet|net)|search online|(do|run|make|use|try) (a |the )?web search"
                    + "|web search (for|on|about)|look (it|this|that|them) up"
                    + "|google (it|this|that)|check (online|the web|the internet))\\b");
    // said as the first words, after an optional "please" and the like
    private static final Pattern AT_START = Pattern.compile(
            "^(?:(?:please|can you|could you|would you|hey|ok|okay)[, ]+)*(?:search for|search|look up|google)\\b");
    // "don't search", "without looking it up", "no web search"
    private static final Pattern REFUSED = Pattern.compile(
            "\\b(don'?t|do not|never|no|not|without|skip)\\b[^.?!]{0,24}\\b(search|searching|google|googling|look|looking)\\b");

    /**
     * True when the message itself asks, in plain words, for a web search: "search the web for …",
     * "look up …", "google …". Such a message carries the permission for the searches of its own
     * reply. Anything less clear does not, and the model then has to ask.
     */
    static boolean asksForSearch(String message) {
        String text = message.toLowerCase(Locale.ROOT).replace('’', '\'').replaceAll("\\s+", " ").trim();
        if (text.isEmpty() || REFUSED.matcher(text).find()) return false;
        return ANYWHERE.matcher(text).find() || AT_START.matcher(text).find();
    }
}
