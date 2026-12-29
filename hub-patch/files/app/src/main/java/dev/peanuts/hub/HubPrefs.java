package dev.peanuts.hub;

import android.content.Context;
import android.content.SharedPreferences;

/** The hub settings, shared by the launcher and the game's process. */
final class HubPrefs {
    static final int HUB = 0, ROOMS = 1, MIXED = 2;
    static final String SERVER = "hunterhubid-gu-hub.duckdns.org";
    static final String API1 = "http://88.198.47.46:5000", API2 = "http://3ds.mgn.pub:3000";

    static SharedPreferences get(Context c) { return c.getSharedPreferences("peanuts_hub", Context.MODE_MULTI_PROCESS); }

    static int mode(Context c) { return get(c).getInt("mode", HUB); }

    static String value(Context c, String key, String def) {
        String v = get(c).getString(key, "").trim();
        return v.isEmpty() ? def : v;
    }
}
