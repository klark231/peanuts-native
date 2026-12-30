package dev.peanuts.hub;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;

/** A game start with OpenPak on: signs in and adds the lines the host's online code (engine/peanuts/net) reads */
public final class OpenPakLaunch {
    private OpenPakLaunch() {}

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("peanuts_openpak", Context.MODE_MULTI_PROCESS);
    }

    static boolean on(Context c) { return prefs(c).getBoolean("games", false); }

    static void toggle(Context c) { prefs(c).edit().putBoolean("games", !on(c)).commit(); }

    static String last(Context c) { return prefs(c).getString("last_start", ""); }

    public static void env(Context c, String titleId, String packVersion, List<String> env) {
        if (!on(c) || !HubGame.openPak(c).signedIn()) return;
        long version = 0;
        try { version = Long.parseLong(packVersion.trim()); } catch (RuntimeException ignored) { }
        // a merged folder dump says version 0: tell MH Rise's two known updates apart by the build that runs
        if (version == 0 && titleId.equalsIgnoreCase("0100B04011742000"))
            for (String l : env) {
                if (l.startsWith("PN_BUILD_ID=55D50CA1805E9C5B")) version = 33 * 65536;        // 16.0.1
                else if (l.startsWith("PN_BUILD_ID=C9A3DD77")) version = 34 * 65536;           // 16.0.2
            }
        long v = version;
        OpenPak.Game[] game = {null};
        String[] failed = {"OpenPak did not answer in time"};
        Thread t = new Thread(() -> {
            try { game[0] = HubGame.openPak(c).connect(titleId, v); }
            catch (Exception e) { failed[0] = String.valueOf(e.getMessage()); }
        });
        t.start();
        try { t.join(12000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        String result;
        try {
            OpenPak.Game g = t.isAlive() ? null : game[0];
            if (g == null) throw new java.io.IOException(failed[0]);
            File ca = new File(c.getFilesDir(), "openpak-ca.pem");
            try (FileOutputStream out = new FileOutputStream(ca)) { out.write(g.ca); }
            String pid = Long.toUnsignedString(Long.parseUnsignedLong(g.nsaId, 16));
            env.removeIf(l -> l.startsWith("PN_ONLINE") || l.startsWith("PN_NEXTENDO_"));
            env.add("PN_ONLINE=1");
            env.add("PN_NEXTENDO_PID=" + pid);
            env.add("PN_NEXTENDO_TOKEN=openpak");
            env.add("PN_NEXTENDO_IDTOKEN=" + g.idToken);
            env.add("PN_NEXTENDO_SERVER=" + g.server);
            env.add("PN_NEXTENDO_NAT=" + g.nat);
            env.add("PN_NEXTENDO_CA=" + ca.getPath());
            if (g.country.length() == 2) env.add("PN_NEXTENDO_COUNTRY=" + g.country);
            result = g.refusal.isEmpty() ? "Started online" : g.refusal;
        } catch (Exception e) {
            Log.w("pn-hub", "openpak start: " + e);
            result = "Started offline: " + e.getMessage();
        }
        prefs(c).edit().putString("last_start", result).commit();
    }
}
