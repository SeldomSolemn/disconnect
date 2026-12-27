package com.seldomsolemn.disconnect;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Commands typed into the message box: a line that starts with "/" and a known name.
 * Anything else that starts with "/" (a file path, say) is sent as an ordinary message.
 */
final class Commands {
    private Commands() {}

    /** name, what it does, "arg" when tapping it should wait for more typing. */
    private static final String[][] BUILT_IN = {
            {"new", "New chat", ""},
            {"model", "Switch or stop the model", "arg"},
            {"think", "Thinking level", "arg"},
            {"web", "Web search", "arg"},
            {"tools", "Tools", ""},
            {"skill", "Use a skill", "arg"},
            {"instructions", "Instructions for this chat", "arg"},
            {"context", "What fills the context", ""},
            {"compact", "Shorten the chat with notes", ""},
            {"redo", "Redo the last reply", ""},
            {"stop", "Stop the reply", ""},
            {"prompts", "Saved prompts", ""},
            {"voice", "Voice", ""},
    };
    private static final int[] ICONS = {R.drawable.ic_new, R.drawable.ic_desktop, R.drawable.ic_think, R.drawable.ic_globe, R.drawable.ic_tools,
            R.drawable.ic_skill, R.drawable.ic_edit, R.drawable.ic_gauge, R.drawable.ic_note, R.drawable.ic_redo, R.drawable.ic_stop, R.drawable.ic_message, R.drawable.ic_mic};
    private static final int MOST = 60; // the list scrolls

    /** One row of the list: the command it stands for, what it does in plain words, and more about it when that is not enough. */
    static final class Item {
        final String command, title, hint;
        final int icon;
        final boolean on; // the value that holds now
        final Runnable run;

        Item(String command, int icon, String title, String hint, boolean on, Runnable run) {
            this.command = command;
            this.icon = icon;
            this.title = title;
            this.hint = hint;
            this.on = on;
            this.run = run;
        }
    }

    /** What the rows are values of, while the second part of a command is typed. */
    static String heading(String stage) {
        switch (stage) {
            case "arg:model": return "Switch to";
            case "arg:think": return "Thinking level";
            case "arg:web": return "Web search in this chat";
            case "arg:skill": return "Skill for your next message";
            default: return "";
        }
    }

    /** Whether a command can do anything now. One that cannot is not offered; typed out, it says why. */
    private static boolean useful(MainActivity a, String name) {
        switch (name) {
            case "stop": return a.writing();
            case "redo": return !a.messages.isEmpty() && !a.writing();
            case "context": case "compact": return !a.messages.isEmpty();
            case "web": return a.webAvailable && !a.toPhone();
            case "skill": return !a.skills().isEmpty() && !a.toPhone();
            default: return true;
        }
    }

    static boolean isBuiltIn(String name) {
        for (String[] command : BUILT_IN) if (command[0].equals(name)) return true;
        return false;
    }

    private static String firstLine(String text) {
        String line = text.trim();
        int end = line.indexOf('\n');
        if (end >= 0) line = line.substring(0, end);
        return line.length() > 60 ? line.substring(0, 60) + "…" : line;
    }

    private static String promptText(MainActivity a, String name) {
        JSONArray prompts = a.prompts;
        for (int i = 0; i < prompts.length(); i++) {
            JSONObject p = prompts.optJSONObject(i);
            if (p != null && name.equals(p.optString("name"))) return p.optString("text");
        }
        return null;
    }

    /** What to offer for the text typed so far; empty when it is not the start of a command. */
    static List<Item> suggest(MainActivity a, String text) {
        List<Item> out = new ArrayList<>();
        if (!text.startsWith("/") || text.indexOf('\n') >= 0) return out;
        String body = text.substring(1);
        int space = body.indexOf(' ');
        if (space < 0) {
            String typed = body.toLowerCase(Locale.ROOT);
            JSONArray prompts = a.prompts;
            // names that start with what was typed come first, then those that have it further in
            for (int pass = 0; pass < (typed.isEmpty() ? 1 : 2); pass++) {
                for (int i = 0; i < BUILT_IN.length; i++) {
                    String[] command = BUILT_IN[i];
                    boolean inside = command[0].contains(typed) || command[1].toLowerCase(Locale.ROOT).contains(typed);
                    if (pass == 0 ? !command[0].startsWith(typed) : command[0].startsWith(typed) || !inside) continue;
                    if (!useful(a, command[0])) continue;
                    String line = "/" + command[0];
                    out.add(new Item(line, ICONS[i], command[1], null, false, command[2].isEmpty() ? () -> run(a, line) : () -> a.setInput(line + " ")));
                }
                for (int i = 0; i < prompts.length() && out.size() < MOST; i++) {
                    JSONObject p = prompts.optJSONObject(i);
                    String name = p == null ? "" : p.optString("name").toLowerCase(Locale.ROOT);
                    if (p == null || (pass == 0 ? !name.startsWith(typed) : name.startsWith(typed) || !name.contains(typed))) continue;
                    String value = p.optString("text");
                    out.add(new Item("/" + p.optString("name"), R.drawable.ic_message, firstLine(value), "Saved prompt", false, () -> a.setInput(value)));
                }
            }
            return out;
        }
        String name = body.substring(0, space).toLowerCase(Locale.ROOT);
        String arg = body.substring(space + 1).toLowerCase(Locale.ROOT);
        if (arg.indexOf(' ') >= 0) return out;
        if ("model".equals(name)) {
            JSONArray models = a.models();
            boolean ready = "ready".equals(a.state());
            for (int i = 0; models != null && i < models.length(); i++) {
                JSONObject m = models.optJSONObject(i);
                if (m == null) continue;
                String id = m.optString("id"), label = m.optString("label", id);
                if (id.toLowerCase(Locale.ROOT).startsWith(arg) || label.toLowerCase(Locale.ROOT).startsWith(arg)) {
                    // it starts in its usual mode: that mode's graphics memory is what choosing it takes
                    String usual = Api.str(m, "default_mode");
                    out.add(new Item("/model " + id, 0, label, Sheets.cost(Sheets.needs(m, usual == null ? "" : usual)), ready && id.equals(Api.str(a.status, "model")),
                            () -> run(a, "/model " + id)));
                }
            }
            JSONArray modes = a.status == null ? null : a.status.optJSONArray("modes");
            for (int i = 0; modes != null && i < modes.length(); i++) {
                String mode = modes.optString(i), info = Sheets.modeInfo(mode);
                JSONObject model = modeOwner(a, mode);
                // said with the model the mode belongs to, when there are several models
                String owner = model == null || a.models() == null ? null : model.optString("label", model.optString("id"));
                String what = (owner == null ? "" : owner + ", ") + mode;
                boolean on = ready && mode.equals(Api.str(a.status, "mode")) && (owner == null || model.optString("id").equals(Api.str(a.status, "model")));
                if (mode.startsWith(arg)) out.add(new Item("/model " + mode, 0, Sheets.capital(what), with(info, Sheets.needs(model, mode)), on, () -> run(a, "/model " + mode)));
            }
            if ("off".startsWith(arg) && !"down".equals(a.state())) out.add(new Item("/model off", 0, "Stop the model", null, false, () -> run(a, "/model off")));
        } else if ("think".equals(name)) {
            for (String value : a.effortValues()) {
                String word = value.isEmpty() ? "default" : "none".equals(value) ? "off" : value;
                if (word.startsWith(arg)) {
                    out.add(new Item("/think " + word, 0, MainActivity.effortLabel(value), null, value.equals(a.currentEffort()), () -> run(a, "/think " + word)));
                }
            }
        } else if ("web".equals(name)) {
            String now = a.currentWeb();
            String[][] choices = {
                    {"ask", "Ask first", "You approve each search"},
                    {"on", "Allow", "Search words go to " + a.webServiceName()},
                    {"off", "Off", null},
            };
            for (String[] choice : choices) {
                if (!choice[0].startsWith(arg)) continue;
                boolean current = MainActivity.webLabel(now).equals(choice[0]);
                out.add(new Item("/web " + choice[0], 0, choice[1], choice[2], current, () -> run(a, "/web " + choice[0])));
            }
        } else if ("skill".equals(name)) {
            for (String[] skill : a.skills()) {
                if (skill[0].startsWith(arg)) out.add(new Item("/skill " + skill[0], 0, skill[0], skill[1], false, () -> run(a, "/skill " + skill[0])));
            }
            if (out.isEmpty() && a.skills().isEmpty()) out.add(new Item("/skill", 0, "No skills on the server", null, false, null));
        } else if ("instructions".equals(name) && arg.isEmpty()) {
            out.add(new Item("/instructions …", 0, "Type the instructions, then send", null, false, null));
            if (a.chat != null && Api.str(a.chat, "system_prompt") != null) {
                out.add(new Item("/instructions clear", 0, "Remove this chat's instructions", null, false, () -> run(a, "/instructions clear")));
            }
        }
        return out;
    }

    /** Runs the command in {@code text}. False when it is not a command and should be sent as a message. */
    static boolean run(MainActivity a, String text) {
        String line = text.trim();
        if (!line.startsWith("/") || line.length() < 2) return false;
        int cut = 1;
        while (cut < line.length() && !Character.isWhitespace(line.charAt(cut))) cut++;
        String name = line.substring(1, cut).toLowerCase(Locale.ROOT);
        String rest = line.substring(cut).trim();

        if (!isBuiltIn(name)) {
            String prompt = promptText(a, name);
            if (prompt == null) return false;
            String full = rest.isEmpty() ? prompt : prompt.trim() + "\n\n" + rest;
            a.setInput(full);
            a.sendText(full);
            return true;
        }
        a.setInput("");
        switch (name) {
            case "new":
                a.newChat();
                break;
            case "stop":
                if (a.writing()) a.stopReply();
                else Ui.toast(a, "No reply is being written.");
                break;
            case "redo":
                if (a.messages.isEmpty()) Ui.toast(a, "There is nothing to write again.");
                else if (a.writing()) Ui.toast(a, "Stop the reply first.");
                else a.regenerate();
                break;
            case "prompts":
                Sheets.prompts(a);
                break;
            case "voice":
                VoiceSheet.show(a);
                break;
            case "context":
                ContextSheet.show(a);
                break;
            case "compact":
                a.compact(rest); // anything typed after it is what the notes should attend to
                break;
            case "model":
                model(a, rest.toLowerCase(Locale.ROOT));
                break;
            case "think":
                think(a, rest.toLowerCase(Locale.ROOT).replace(" ", ""));
                break;
            case "web": {
                String arg = rest.toLowerCase(Locale.ROOT);
                if (arg.isEmpty()) Sheets.tools(a, false);
                else if ("on".equals(arg) || "auto".equals(arg)) a.setWeb("auto");
                else if ("ask".equals(arg) || "off".equals(arg)) a.setWeb(arg);
                else Ui.toast(a, "Use /web ask, /web on or /web off.");
                break;
            }
            case "tools":
                Sheets.tools(a, false);
                break;
            case "skill": {
                // "/skill name" and anything after it is the start of the message
                String[] parts = rest.split("\\s+", 2);
                String wanted = parts[0].toLowerCase(Locale.ROOT);
                boolean known = false;
                for (String[] skill : a.skills()) known |= skill[0].equals(wanted);
                if (!known) {
                    Ui.toast(a, wanted.isEmpty() ? "Type the name of a skill after /skill." : "There is no skill called \"" + wanted + "\".");
                } else {
                    a.useSkill(wanted);
                    if (parts.length > 1) a.setInput(parts[1]);
                }
                break;
            }
            case "instructions":
                if (rest.isEmpty()) {
                    if (a.chat != null) Sheets.chat(a);
                    else Ui.toast(a, "Type the instructions after /instructions.");
                } else {
                    boolean clear = "clear".equalsIgnoreCase(rest) || "none".equalsIgnoreCase(rest);
                    a.setInstructions(clear ? null : rest);
                }
                break;
            default:
                return false;
        }
        return true;
    }

    /** The model a mode starts (the first that has it, as the server chooses), or null when the server names none. */
    private static JSONObject modeOwner(MainActivity a, String mode) {
        JSONArray models = a.status == null ? null : a.status.optJSONArray("models");
        for (int i = 0; models != null && i < models.length(); i++) {
            JSONObject m = models.optJSONObject(i);
            JSONArray own = m == null ? null : m.optJSONArray("modes");
            for (int k = 0; own != null && k < own.length(); k++) {
                if (mode.equals(own.optString(k))) return m;
            }
        }
        return null;
    }

    /** What a suggestion says, with the graphics memory the choice takes when the server gives a figure. */
    private static String with(String what, long needs) {
        String cost = Sheets.cost(needs);
        return cost.isEmpty() ? what : what.isEmpty() ? cost : what + " · " + cost;
    }

    private static void model(MainActivity a, String arg) {
        if (arg.isEmpty()) {
            Sheets.model(a);
            return;
        }
        if ("off".equals(arg) || "stop".equals(arg)) {
            if ("down".equals(a.state())) Ui.toast(a, "The model is not running.");
            else a.stopModel();
            return;
        }
        JSONArray modes = a.status == null ? null : a.status.optJSONArray("modes");
        for (int i = 0; modes != null && i < modes.length(); i++) {
            if (arg.equals(modes.optString(i))) {
                a.startModel(arg);
                return;
            }
        }
        JSONArray models = a.models();
        for (int i = 0; models != null && i < models.length(); i++) {
            JSONObject m = models.optJSONObject(i);
            if (m == null) continue;
            String id = m.optString("id"), label = m.optString("label", id).toLowerCase(Locale.ROOT);
            if (arg.equals(id.toLowerCase(Locale.ROOT)) || arg.equals(label) || arg.equals(label.replace(" ", ""))) {
                if (id.equals(Api.str(a.status, "model")) && "ready".equals(a.state())) Ui.toast(a, m.optString("label", id) + " is already running.");
                else a.switchModel(id, null);
                return;
            }
        }
        Ui.toast(a, "There is no model or model mode called \"" + arg + "\".");
    }

    private static void think(MainActivity a, String arg) {
        if (arg.isEmpty()) {
            a.effortMenu();
            return;
        }
        for (String value : a.effortValues()) {
            String word = value.isEmpty() ? "default" : "none".equals(value) ? "off" : value;
            String label = MainActivity.effortLabel(value).toLowerCase(Locale.ROOT).replace(" ", "");
            if (arg.equals(word) || arg.equals(value) || arg.equals(label)) {
                a.setEffort(value);
                Ui.toast(a, "Thinking: " + MainActivity.effortLabel(value));
                return;
            }
        }
        Ui.toast(a, "There is no thinking level called \"" + arg + "\".");
    }
}
