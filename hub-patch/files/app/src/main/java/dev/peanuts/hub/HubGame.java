package dev.peanuts.hub;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import dev.peanuts.local.RoomState;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The hub in the game's process: lists or finds rooms as the game asks, and the quick menu's rows, room chat and its overlay. */
public final class HubGame {
    private HubGame() {}

    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final ExecutorService NET = Executors.newSingleThreadExecutor();
    private static final List<String> LOG = new ArrayList<>();
    private static final String[] MODES = {"Hub server", "Public rooms only (hub off)", "Mixed"};
    private static Activity activity;
    private static HubCore core;
    private static String title, config;
    private static TextView chatView, overlay;
    private static volatile String lines = "";
    private static long lookedAt;
    private static boolean wasInRoom, ticking;
    private static final Runnable HIDE = () -> { if (overlay != null) overlay.setVisibility(android.view.View.GONE); };

    /** The hub rooms' host lines, added to the ones the co-op node gets while the game looks */
    public static String lines() { return lines; }

    /** Whether the hub is on: the menu then does not ask for Wi-Fi */
    public static boolean online() { return activity != null && HubPrefs.mode(activity) != HubPrefs.ROOMS; }

    public static void attach(Activity a, String titleId) {
        UI.post(() -> {
            activity = a;
            title = titleId;
            if (!ticking) {
                ticking = true;
                tick();
            }
        });
    }

    private static boolean overlayOn(Context c) { return HubPrefs.get(c).getBoolean("overlay", true); }

    /** The quick menu's rows: id, title, line under it */
    public static List<String[]> menu() {
        List<String[]> rows = new ArrayList<>();
        Activity a = activity;
        if (a == null) return rows;
        int mode = HubPrefs.mode(a);
        rows.add(new String[] {"mode", "Online mode: " + MODES[mode], "Tap to change"});
        rows.add(new String[] {"overlay", "Chat overlay: " + (overlayOn(a) ? "On" : "Off"), "Room chat shown over the game"});
        if (mode != HubPrefs.ROOMS)
            rows.add(new String[] {"chat", "Room chat", wasInRoom ? "Send a message" : "Join or host a hub room first"});
        if (mode != HubPrefs.HUB) rows.add(new String[] {"rooms", "Public rooms", "3DS rooms, browse only"});
        rows.add(new String[] {"settings", "Hub settings", "Server, key, name, web APIs"});
        return rows;
    }

    /** Changes when a row's words do, so the menu builds again */
    public static String key() {
        StringBuilder k = new StringBuilder();
        for (String[] r : menu()) k.append(r[1]).append(r[2]);
        return k.toString();
    }

    public static void pick(Context c, String id) {
        Activity a = activity;
        if (a == null) return;
        if (id.equals("mode")) HubPrefs.get(c).edit().putInt("mode", (HubPrefs.mode(c) + 1) % 3).commit();
        else if (id.equals("overlay")) {
            HubPrefs.get(c).edit().putBoolean("overlay", !overlayOn(c)).commit();
            HIDE.run();
        } else if (id.equals("chat")) chat(c);
        else if (id.equals("rooms")) HubActivity.browse(a, HubPrefs.value(a, "api1", HubPrefs.API1), HubPrefs.value(a, "api2", HubPrefs.API2));
        else if (id.equals("settings")) a.startActivity(new Intent(a, HubActivity.class));
    }

    private static void received(String line) {
        LOG.add(line);
        if (LOG.size() > 100) LOG.remove(0);
        if (chatView != null && chatView.isShown()) chatView.setText(String.join("\n", LOG));
        Activity a = activity;
        if (a == null || !wasInRoom || !overlayOn(a)) return;
        if (overlay == null || overlay.getContext() != a) {   // bottom left, as MHGU's chat log; touches pass through it
            overlay = new TextView(a);
            overlay.setTextColor(0xFFFFFFFF);
            overlay.setBackgroundColor(0x99000000);
            overlay.setPadding(20, 10, 20, 10);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
            lp.setMargins(40, 0, 0, 40);
            a.addContentView(overlay, lp);
        }
        overlay.setText(String.join("\n", LOG.subList(Math.max(0, LOG.size() - 5), LOG.size())));
        overlay.setVisibility(android.view.View.VISIBLE);
        UI.removeCallbacks(HIDE);
        UI.postDelayed(HIDE, 10000);
    }

    private static void tick() {
        Activity a = activity;
        if (a == null || a.isDestroyed()) {
            if (core != null) core.close();
            core = null;
            config = null;
            lines = "";
            ticking = false;
            return;
        }
        RoomState r = dev.peanuts.Bridge.localRoomSafe();
        boolean in = r.inRoom();
        if (in && !wasInRoom) LOG.clear();
        if (!in) HIDE.run();
        wasInRoom = in;
        // settings changed in the menu apply at once, but never under a running room
        String server = HubPrefs.value(a, "server", HubPrefs.SERVER), key = HubPrefs.value(a, "key", "");
        String want = HubPrefs.mode(a) == HubPrefs.ROOMS ? "" : title + "\n" + server + "\n" + key;
        if (!want.equals(config) && !in) {
            if (core != null) core.close();
            core = want.isEmpty() ? null : new HubCore(server, title, key, line -> UI.post(() -> received(line)));
            config = want;
            lines = "";
        }
        HubCore c = core;
        if (c != null) {
            if (r.hosting()) c.host(r.port, r.count, r.max);
            else c.unhost();
            if (r.looking() && System.currentTimeMillis() - lookedAt > 4000) {
                lookedAt = System.currentTimeMillis();
                NET.execute(() -> {
                    try {
                        String found = c.look();
                        UI.post(() -> { if (c == core) lines = found; });
                    } catch (Exception e) { Log.w("pn-hub", "search: " + e); }
                });
            } else if (!r.looking()) {
                lines = "";
                c.stopLooking();
            }
        }
        UI.postDelayed(HubGame::tick, 1000);
    }

    private static void chat(Context a) {
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(32, 16, 32, 0);
        ScrollView scroll = new ScrollView(a);
        chatView = new TextView(a);
        chatView.setText(String.join("\n", LOG));
        scroll.addView(chatView);
        box.addView(scroll, new LinearLayout.LayoutParams(-1, 300));
        EditText edit = new EditText(a);
        edit.setSingleLine(true);
        edit.setHint(wasInRoom ? "Message" : "Join or host a hub room first");
        box.addView(edit);
        AlertDialog d = new AlertDialog.Builder(a).setTitle("Room chat").setView(box)
                .setPositiveButton("Send", null).setNegativeButton("Close", null).create();
        d.show();
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String text = edit.getText().toString().trim();
            HubCore c = core;
            if (text.isEmpty() || c == null || !wasInRoom) return;
            String line = HubPrefs.value(a, "nick", Build.MODEL) + ": " + text;
            new Thread(() -> c.say(line)).start();
            edit.setText("");
        });
    }
}
