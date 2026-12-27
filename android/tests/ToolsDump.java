package com.seldomsolemn.disconnect;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Prints the tools of the phone's model as the app offers them with every one of them on, in the app's order:
 * what the model reads before a conversation. With "all" the two that need notification access are in it too.
 * It runs on a device, since the list is made with Android's own JSON classes: tests/tools-json.sh does that.
 */
public final class ToolsDump {
    public static void main(String[] args) throws Exception {
        boolean messages = args.length > 0 && args[0].equals("all");
        JSONArray out = new JSONArray();
        for (String[] one : Phone.TOOLS) {
            String key = one[0];
            if ("messages".equals(key) && !messages) continue;
            JSONObject tool = PhoneActions.offered(key);
            if (tool != null) out.put(tool);
            if ("sms".equals(key) && messages) out.put(PhoneActions.offered("reply"));
        }
        System.out.println(out.toString());
    }
}
