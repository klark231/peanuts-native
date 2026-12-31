package dev.peanuts.hub;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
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

    /** Allowed by OpenPak for its users: MH Rise 16.0.1 is declared to it as 16.0.2. Off unless the user turns it on */
    static boolean asLatest(Context c) { return prefs(c).getBoolean("rise_as_1602", false); }

    static void toggleAsLatest(Context c) { prefs(c).edit().putBoolean("rise_as_1602", !asLatest(c)).commit(); }

    /** Peanuts' own network trace (PN_NET_TRACE): every socket call goes into the game log */
    static boolean trace(Context c) { return prefs(c).getBoolean("trace", false); }

    static void toggleTrace(Context c) { prefs(c).edit().putBoolean("trace", !trace(c)).commit(); }

    static String last(Context c) { return prefs(c).getString("last_start", ""); }

    // the sign-in's answer for the start that is waiting; all of this is touched on the UI thread only
    private static OpenPak.Game ready;
    private static String readyFor, failure, note = "";
    private static boolean waiting;

    /** True: the start returns now and runs again once OpenPak has answered. The network never runs on the UI thread */
    public static boolean hold(Activity a, String titleId, String packVersion, String gameEnv, Runnable resume) {
        if (!on(a) || !HubGame.openPak(a).signedIn() || titleId.equals(readyFor)) return false;
        if (waiting) return true;
        waiting = true;
        long version = 0;
        try { version = Long.parseLong(packVersion.trim()); } catch (RuntimeException ignored) { }
        // a merged folder dump says version 0: tell MH Rise's two known updates apart by the build ID saved for this game
        if (version == 0 && titleId.equalsIgnoreCase("0100B04011742000") && gameEnv != null) {
            if (gameEnv.contains("PN_BUILD_ID=55D50CA1805E9C5B")) version = 33 * 65536;        // 16.0.1
            else if (gameEnv.contains("PN_BUILD_ID=C9A3DD77")) version = 34 * 65536;           // 16.0.2
        }
        boolean declared = asLatest(a) && titleId.equalsIgnoreCase("0100B04011742000");   // whatever build is detected
        long v = declared ? 34 * 65536 : version;   // only what OpenPak is told: the game itself still reports 16.0.1
        note = " (sent v" + v + (declared ? ", spoofed 16.0.2)" : ")");
        Context app = a.getApplicationContext();
        Handler ui = new Handler(Looper.getMainLooper());
        boolean[] done = {false};
        ui.postDelayed(() -> finish(a, titleId, null, "OpenPak did not answer in time", resume, done), 25000);
        new Thread(() -> {
            try {
                OpenPak.Game g = HubGame.openPak(app).connect(titleId, v);
                ui.post(() -> finish(a, titleId, g, null, resume, done));
            } catch (Exception e) {
                ui.post(() -> finish(a, titleId, null, String.valueOf(e.getMessage()), resume, done));
            }
        }).start();
        return true;
    }

    private static void finish(Activity a, String titleId, OpenPak.Game g, String error, Runnable resume, boolean[] done) {
        if (done[0]) return;
        done[0] = true;
        waiting = false;
        if (a.isDestroyed() || a.isFinishing()) return;
        ready = g;
        failure = error;
        readyFor = titleId;
        resume.run();
    }

    /** Adds the answer's lines to the start's environment; no network here */
    public static void env(Context c, String titleId, String packVersion, List<String> env) {
        if (!titleId.equals(readyFor)) return;
        OpenPak.Game g = ready;
        String result;
        try {
            if (g == null) throw new java.io.IOException(failure);
            File ca = new File(c.getFilesDir(), "openpak-ca.pem");
            try (FileOutputStream out = new FileOutputStream(ca)) { out.write(g.ca); }
            String pid = Long.toUnsignedString(Long.parseUnsignedLong(g.nsaId, 16));
            env.removeIf(l -> l.startsWith("PN_ONLINE") || l.startsWith("PN_NEXTENDO_"));
            env.add("PN_ONLINE=1");
            if (trace(c)) env.add("PN_NET_TRACE=1");
            env.add("PN_NEXTENDO_PID=" + pid);
            env.add("PN_NEXTENDO_TOKEN=openpak");
            env.add("PN_NEXTENDO_IDTOKEN=" + g.idToken);
            env.add("PN_NEXTENDO_SERVER=" + g.server);
            env.add("PN_NEXTENDO_NAT=" + g.nat);
            env.add("PN_NEXTENDO_CA=" + ca.getPath());
            if (g.country.length() == 2) env.add("PN_NEXTENDO_COUNTRY=" + g.country);
            result = (g.refusal.isEmpty() ? "Started online" : g.refusal) + note;
        } catch (Exception e) {
            Log.w("pn-hub", "openpak start: " + e);
            result = "Started offline: " + e.getMessage();
        }
        prefs(c).edit().putString("last_start", result).commit();
        ready = null;
        readyFor = null;
    }
}
