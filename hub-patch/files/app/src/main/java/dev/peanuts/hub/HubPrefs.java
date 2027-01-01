package dev.peanuts.hub;

import android.content.Context;
import android.content.SharedPreferences;

/** The hub settings, shared by the launcher and the game's process. */
final class HubPrefs {
    static final int HUB = 0, ROOMS = 1, MIXED = 2;   // shown as Lobby, Yuzu, Mixed
    static final String SERVER = "hunterhubid-gu-hub.duckdns.org";
    static final String API = "https://api.ynet-fun.xyz";

    static SharedPreferences get(Context c) { return c.getSharedPreferences("peanuts_hub", Context.MODE_MULTI_PROCESS); }

    static int mode(Context c) { return get(c).getInt("mode", HUB); }

    static String value(Context c, String key, String def) {
        String v = get(c).getString(key, "").trim();
        return v.isEmpty() ? def : v;
    }
}
