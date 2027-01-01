package dev.peanuts.hub;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/** The whole chat: the floating bubble, the lines that pop up, and the window that sends. All on the UI thread */
final class ChatUi {
    private ChatUi() {}

    static final int HUB = 0, ROOM = 1;
    static final String[] FILTERS = {"All", "Lobby", "Yuzu"};

    private static final List<int[]> FROM = new ArrayList<>();
    private static final List<String> LINES = new ArrayList<>();
    private static Button bubble;
    private static TextView popup, window;
    private static int unread;
    private static final Runnable HIDE = () -> { if (popup != null) popup.setVisibility(View.GONE); };

    static boolean on(Context c) { return HubPrefs.get(c).getBoolean("chat", true); }

    static void toggle(Context c) { HubPrefs.get(c).edit().putBoolean("chat", !on(c)).commit(); }

    /** 0 all, 1 hub only, 2 Yuzu rooms only */
    static int filter(Context c) { return HubPrefs.get(c).getInt("chat_filter", 0); }

    static void filter(Context c, int f) { HubPrefs.get(c).edit().putInt("chat_filter", f).commit(); }

    static final String[] PLACES = {"Bottom", "Top left", "Top"}, TIMES = {"5 s", "10 s", "20 s"};

    static boolean flag(Context c, String id) { return HubPrefs.get(c).getBoolean(id, true); }

    static void flip(Context c, String id) { HubPrefs.get(c).edit().putBoolean(id, !flag(c, id)).commit(); }

    static int number(Context c, String id) { return HubPrefs.get(c).getInt(id, 0); }

    static void number(Context c, String id, int v) { HubPrefs.get(c).edit().putInt(id, v).commit(); }

    private static boolean shows(Context c, int source) { return filter(c) == 0 || filter(c) == source + 1; }

    private static String text(Context c) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < LINES.size(); i++)
            if (shows(c, FROM.get(i)[0])) b.append(FROM.get(i)[0] == HUB ? "[Lobby] " : "[Yuzu] ").append(LINES.get(i)).append('\n');
        return b.toString();
    }

    static void add(Activity a, int source, String line) {
        FROM.add(new int[] {source});
        LINES.add(line);
        if (LINES.size() > 150) {
            LINES.remove(0);
            FROM.remove(0);
        }
        if (a == null || !on(a) || !shows(a, source)) return;
        if (window != null && window.isShown()) {
            window.setText(text(a));
            return;
        }
        unread++;
        if (!flag(a, "chat:popup")) return;
        if (popup == null || popup.getContext() != a) {   // bottom left; touches pass through it
            popup = new TextView(a);
            popup.setTextColor(0xFFFFFFFF);
            popup.setBackgroundColor(0x99000000);
            popup.setPadding(20, 10, 20, 10);
            a.addContentView(popup, new FrameLayout.LayoutParams(-2, -2));
        }
        int place = number(a, "chat:pos");
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2,
                place == 0 ? Gravity.BOTTOM | Gravity.START : place == 1 ? Gravity.TOP | Gravity.START : Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.setMargins(40, 40, 40, 40);
        popup.setLayoutParams(lp);
        popup.setText((source == HUB ? "[Lobby] " : "[Yuzu] ") + line);
        popup.setVisibility(View.VISIBLE);
        popup.removeCallbacks(HIDE);
        int time = number(a, "chat:time");
        popup.postDelayed(HIDE, time == 0 ? 5000 : time == 1 ? 10000 : 20000);
    }

    /** Called about once a second: keeps the bubble there while chat is on */
    static void tick(Activity a) {
        if (bubble != null && bubble.getContext() != a) bubble = null;
        if (!on(a) || !flag(a, "chat:bubble")) {
            if (bubble != null) bubble.setVisibility(View.GONE);
            HIDE.run();
            return;
        }
        if (bubble == null) {
            if (a.isFinishing()) return;
            bubble = new Button(a);
            bubble.setFocusable(false);
            bubble.setAlpha(0.6f);
            bubble.setOnTouchListener(new View.OnTouchListener() {
                private float x, y, fromX, fromY;
                private boolean moved;

                @Override public boolean onTouch(View v, MotionEvent e) {
                    if (e.getAction() == MotionEvent.ACTION_DOWN) {
                        x = e.getRawX();
                        y = e.getRawY();
                        fromX = v.getTranslationX();
                        fromY = v.getTranslationY();
                        moved = false;
                    } else if (e.getAction() == MotionEvent.ACTION_MOVE) {
                        float dx = e.getRawX() - x, dy = e.getRawY() - y;
                        moved |= Math.abs(dx) > 20 || Math.abs(dy) > 20;
                        if (moved) {
                            v.setTranslationX(fromX + dx);
                            v.setTranslationY(fromY + dy);
                        }
                    } else if (e.getAction() == MotionEvent.ACTION_UP && !moved) open(a, a);
                    return true;
                }
            });
            a.addContentView(bubble, new FrameLayout.LayoutParams(140, 140, Gravity.END | Gravity.CENTER_VERTICAL));
        }
        bubble.setVisibility(View.VISIBLE);
        bubble.setText(unread > 0 ? "💬" + Math.min(unread, 99) : "💬");
    }

    static void open(Activity a, Context c) {
        unread = 0;
        HIDE.run();
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(32, 16, 32, 0);
        ScrollView scroll = new ScrollView(c);
        window = new TextView(c);
        window.setText(text(c));
        scroll.addView(window);
        box.addView(scroll, new LinearLayout.LayoutParams(-1, 300));
        EditText edit = new EditText(c);
        edit.setSingleLine(true);
        boolean hub = HubGame.canChatHub() && shows(c, HUB), room = HubGame.canChatRoom() && shows(c, ROOM);
        edit.setHint(hub && room ? "To lobby and Yuzu room" : hub ? "To this lobby" : room ? "To Yuzu room" : "Join a lobby or room to send");
        box.addView(edit);
        AlertDialog d = new AlertDialog.Builder(c).setTitle("Chat").setView(box)
                .setPositiveButton("Send", null).setNeutralButton("Show: " + FILTERS[filter(c)], null).setNegativeButton("Close", null).create();
        d.show();
        d.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
            String line = edit.getText().toString().trim();
            if (line.isEmpty()) return;
            boolean toHub = HubGame.canChatHub() && shows(c, HUB), toRoom = HubGame.canChatRoom() && shows(c, ROOM);
            if (!toHub && !toRoom) return;
            HubGame.send(line, toHub, toRoom);
            edit.setText("");
        });
        d.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener(v -> {
            filter(c, (filter(c) + 1) % 3);
            d.dismiss();
            open(a, c);
        });
    }
}
