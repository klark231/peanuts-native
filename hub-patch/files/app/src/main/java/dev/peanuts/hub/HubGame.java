package dev.peanuts.hub;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import dev.peanuts.local.RoomState;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The hub in the game's process: lists or finds rooms as the game asks, and the in-game Online button and chat. */
public final class HubGame {
    private HubGame() {}

    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final ExecutorService NET = Executors.newSingleThreadExecutor();
    private static final List<String> LOG = new ArrayList<>();
    private static Activity activity;
    private static HubCore core;
    private static Button button;
    private static TextView chatView;
    private static volatile String lines = "";
    private static long lookedAt;
    private static boolean wasInRoom;

    /** The hub rooms' host lines, added to the ones the co-op node gets while the game looks */
    public static String lines() { return lines; }

    public static void attach(Activity a, String titleId) {
        UI.post(() -> {
            activity = a;
            button = null;
            if (core != null) return;
            if (HubPrefs.mode(a) != HubPrefs.ROOMS) {
                core = new HubCore(HubPrefs.value(a, "server", HubPrefs.SERVER), titleId, HubPrefs.value(a, "key", ""),
                        line -> UI.post(() -> received(line)));
            }
            tick();
        });
    }

    private static void received(String line) {
        LOG.add(line);
        if (LOG.size() > 100) LOG.remove(0);
        if (chatView != null && chatView.isShown()) chatView.setText(String.join("\n", LOG));
        else if (wasInRoom && activity != null) Toast.makeText(activity, line, Toast.LENGTH_SHORT).show();
    }

    private static void tick() {
        Activity a = activity;
        if (a == null || a.isDestroyed()) {
            if (core != null) core.close();
            core = null;
            lines = "";
            return;
        }
        RoomState r = dev.peanuts.Bridge.localRoomSafe();
        boolean in = r.inRoom();
        if (in && !wasInRoom && !r.host) LOG.clear();
        wasInRoom = in;
        HubCore c = core;
        if (c != null) {
            if (r.hosting()) c.host(r.port, r.count, r.max);
            else c.unhost();
            if (r.looking() && System.currentTimeMillis() - lookedAt > 4000) {
                lookedAt = System.currentTimeMillis();
                NET.execute(() -> {
                    try { lines = c.look(); }
                    catch (Exception e) { Log.w("pn-hub", "search: " + e); }
                });
            } else if (!r.looking()) {
                lines = "";
                c.stopLooking();
            }
        }
        if (button == null && !a.isFinishing()) {
            button = new Button(a);
            button.setText("Online");
            button.setAlpha(0.45f);
            button.setFocusable(false);
            button.setOnClickListener(v -> menu(a));
            a.addContentView(button, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END));
        }
        UI.postDelayed(HubGame::tick, 1000);
    }

    private static void menu(Activity a) {
        List<String> items = new ArrayList<>();
        if (core != null) items.add("Chat");
        items.add("Hub settings / public rooms");
        items.add("Hide this button");
        new AlertDialog.Builder(a).setItems(items.toArray(new String[0]), (d, i) -> {
            String s = items.get(i);
            if (s.equals("Chat")) chat(a);
            else if (s.startsWith("Hub")) a.startActivity(new Intent(a, HubActivity.class));
            else if (button != null) button.setVisibility(android.view.View.GONE);
        }).show();
    }

    private static void chat(Activity a) {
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
