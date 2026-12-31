package dev.peanuts.hub;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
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

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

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
    private static final String[] MODES = {"Hub server", "Yuzu rooms (hub off)", "Mixed"};
    private static Activity activity;
    private static HubCore core;
    private static String title, config;
    private static TextView chatView, overlay;
    private static volatile String lines = "";
    private static long lookedAt;
    private static boolean wasInRoom, ticking, hosting;
    private static int page;   // 0 the hub's rows on the Players tab, 1 settings, 2 public rooms
    private static volatile String status = "Not searched yet";
    private static volatile List<String[]> publicRooms = new ArrayList<>();
    private static final Runnable HIDE = () -> { if (overlay != null) overlay.setVisibility(android.view.View.GONE); };

    /** The hub rooms' host lines, added to the ones the co-op node gets while the game looks */
    public static String lines() {
        YuzuBridge y = yuzu;
        return y == null ? lines : lines + y.lines();
    }

    private static volatile YuzuBridge yuzu;
    private static volatile String roomState = "", joinedRoom = "";
    private static volatile String accountState = "";
    private static volatile boolean accountBusy;

    static OpenPak openPak(Context c) {
        android.content.SharedPreferences p = c.getApplicationContext().getSharedPreferences("peanuts_openpak", Context.MODE_MULTI_PROCESS);
        return new OpenPak(new OpenPak.Store() {
            public String get(String k) { return p.getString(k, ""); }
            public void put(String k, String v) { p.edit().putString(k, v).commit(); }
        }, OpenPak.SITE);
    }

    private static void accountRows(Activity a, List<String[]> rows) {
        rows.add(row("back", "Back", "To Players"));
        rows.add(row("head", "OpenPak account", ""));
        boolean in = openPak(a).signedIn();
        String name = a.getSharedPreferences("peanuts_openpak", Context.MODE_MULTI_PROCESS).getString("nickname", "");
        rows.add(row("none", !in ? "Not signed in" : name.isEmpty() ? "Signed in" : "Signed in as " + name, accountState));
        if (!in) rows.add(row("op:in", "Sign in", "Email and password; the password is not kept"));
        else {
            rows.add(row("op:check", "Test the game sign-in", "Device sign-in and account link"));
            rows.add(row("op:out", "Sign out", "Forgets this phone's sign-in"));
        }
        rows.add(row("head", "Games", ""));
        rows.add(row("op:games", "Play online", "Applies when a game next starts"));
        rows.add(row("op:latest", "Spoof 16.0.2", "Sends 16.0.2 to OpenPak. Next start"));
        rows.add(row("op:trace", "Network trace", "For bug reports. Makes a big log"));
        String last = OpenPakLaunch.last(a);
        if (!last.isEmpty()) rows.add(row("none", "Last game start", last));
    }

    /** Runs the sign-in (when email is given) and then the device chain, off the UI thread */
    private static void account(Context c, String email, String password) {
        if (accountBusy) return;
        accountBusy = true;
        accountState = "Working…";
        OpenPak op = openPak(c);
        new Thread(() -> {
            try {
                if (email != null) op.signIn(email, password);
                op.connect();
                accountState = "Game sign-in works";
            } catch (Exception e) {
                Log.w("pn-hub", "openpak: " + e);
                accountState = String.valueOf(e.getMessage());
            }
            accountBusy = false;
        }).start();
    }

    private static void signInDialog(Context c) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(48, 16, 48, 0);
        EditText email = new EditText(c);
        email.setSingleLine(true);
        email.setHint("Email");
        email.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        box.addView(email);
        EditText password = new EditText(c);
        password.setSingleLine(true);
        password.setHint("Password");
        password.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(password);
        new AlertDialog.Builder(c).setTitle("Sign in to OpenPak").setView(box)
                .setPositiveButton("Sign in", (d, w) -> account(c, email.getText().toString().trim(), password.getText().toString()))
                .setNegativeButton("Cancel", null).show();
    }
    private static volatile boolean joining;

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

    /** 0: the hub's part under the Players tab; else a page of its own there */
    public static int page() { return page; }

    public static String heading() { return ""; }

    private static String[] row(String id, String title, String sub) { return new String[] {id, title, sub}; }

    /** The quick menu's rows: id, title, line under it */
    public static List<String[]> menu() {
        List<String[]> rows = new ArrayList<>();
        Activity a = activity;
        if (a == null) return rows;
        int mode = HubPrefs.mode(a);
        if (page == 3) accountRows(a, rows);
        else if (page == 1) {
            rows.add(row("back", "Back", "To Players"));
            rows.add(row("head", "Hub settings", ""));
            rows.add(row("set:server", "Hub server", HubPrefs.value(a, "server", HubPrefs.SERVER)));
            rows.add(row("set:key", "Matchmaking key", HubPrefs.value(a, "key", "").isEmpty() ? "None: public" : "Set"));
            rows.add(row("set:nick", "Chat name", HubPrefs.value(a, "nick", Build.MODEL)));
            rows.add(row("set:yuzu_api", "Yuzu web API", HubPrefs.value(a, "yuzu_api", HubPrefs.API)));
            rows.add(row("reset", "Reset to defaults", "Server, key, name and web API"));
        } else if (page == 2) {
            rows.add(row("back", "Back", "To Players"));
            rows.add(row("head", "Yuzu rooms", ""));
            rows.add(row("rooms", "Refresh", roomState.isEmpty() ? "Tap a room to join it" : roomState));
            YuzuBridge y = yuzu;
            if (y != null) rows.add(row("leave", "Leave " + joinedRoom, "Games found in it: " + y.found()));
            String last = HubPrefs.value(a, "last_room", "");
            int top = rows.size();
            for (String[] r : publicRooms) {
                if (!last.isEmpty() && r[0].equals("join:" + last)) rows.add(top, row(r[0], "★ " + r[1], r[2]));
                else rows.add(r);
            }
        } else {
            rows.add(row("head", "Online hub", ""));
            rows.add(row("mode", "Online mode", mode == HubPrefs.ROOMS ? "Tap to change" : hosting ? status : "Tap to change. " + status));
            rows.add(row("settings", "Hub settings", "Server, key, name, web API"));
            rows.add(row("head", "Chat", ""));
            rows.add(row("overlay", "Chat overlay", "Room chat shown over the game"));
            if (mode != HubPrefs.ROOMS)
                rows.add(row("chat", "Room chat", wasInRoom ? "Send a message" : "Join or host a hub room first"));
            if (mode != HubPrefs.HUB) rows.add(row("head", "Rooms", ""));
            if (mode != HubPrefs.HUB) rows.add(row("rooms", "Yuzu rooms", yuzu == null ? "Join a room" : "In " + joinedRoom));
            rows.add(row("head", "Accounts", ""));
            rows.add(row("openpak", "OpenPak account", openPak(a).signedIn() ? "Signed in" : "Sign in"));
        }
        return rows;
    }

    public static final String[] MODE_NAMES = {"Hub", "Rooms", "Mixed"};

    public static int mode(Context c) { return HubPrefs.mode(c); }

    public static void mode(Context c, int m) { HubPrefs.get(c).edit().putInt("mode", m).commit(); }

    /** The rows drawn with a switch, and how each stands */
    public static boolean isSwitch(String id) { return id.equals("overlay") || id.equals("op:games") || id.equals("op:trace") || id.equals("op:latest"); }

    public static boolean isOn(Context c, String id) {
        if (id.equals("overlay")) return overlayOn(c);
        if (id.equals("op:latest")) return OpenPakLaunch.asLatest(c);
        if (id.equals("op:trace")) return OpenPakLaunch.trace(c);
        return id.equals("op:games") && OpenPakLaunch.on(c);
    }

    /** The quick menu's own line icon for a row */
    public static String icon(String id) {
        if (id.startsWith("join:")) return "lock";
        if (id.startsWith("set:")) return id.equals("set:key") ? "key" : "globe";
        switch (id) {
            case "mode": return "link";
            case "overlay": return "overlay";
            case "chat": return "users";
            case "rooms": return "search";
            case "settings": return "settings";
            case "openpak": return "user";
            case "back": return "undo";
            case "op:in": return "key";
            case "op:check": return "self_test";
            case "op:out": case "leave": return "close";
            case "op:games": return "globe";
            case "op:latest": return "swap_on";
            case "reset": return "undo";
            default: return "info";
        }
    }

    /** Changes when a row's words do, so the menu builds again */
    public static String key() {
        StringBuilder k = new StringBuilder().append(page);
        for (String[] r : menu()) {
            k.append(r[1]).append(r[2]);
            if (activity != null && isSwitch(r[0])) k.append(isOn(activity, r[0]));
            if (activity != null && r[0].equals("mode")) k.append(mode(activity));
        }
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
        else if (id.equals("settings")) page = 1;
        else if (id.equals("openpak")) page = 3;
        else if (id.equals("op:in")) signInDialog(c);
        else if (id.equals("op:check")) account(c, null, null);
        else if (id.equals("op:games")) OpenPakLaunch.toggle(c);
        else if (id.equals("op:trace")) OpenPakLaunch.toggleTrace(c);
        else if (id.equals("op:latest")) OpenPakLaunch.toggleAsLatest(c);
        else if (id.equals("op:out")) {
            openPak(c).signOut();
            accountState = "";
        }
        else if (id.equals("back")) page = 0;
        else if (id.equals("rooms")) {
            page = 2;
            fetchRooms(HubPrefs.value(a, "yuzu_api", HubPrefs.API));
        } else if (id.equals("leave")) leaveRoom();
        else if (id.startsWith("join:")) askPassword(c, id.substring(5));
        else if (id.equals("reset")) {
            HubPrefs.get(c).edit().remove("server").remove("key").remove("nick").remove("yuzu_api").commit();
        } else if (id.startsWith("set:")) edit(c, id.substring(4));
    }

    private static void edit(Context c, String name) {
        String def = name.equals("server") ? HubPrefs.SERVER : name.equals("yuzu_api") ? HubPrefs.API : "";
        EditText in = new EditText(c);
        in.setSingleLine(true);
        in.setText(HubPrefs.value(c, name, def));
        new AlertDialog.Builder(c).setTitle(name.equals("server") ? "Hub server (host or host:port)" : name).setView(in)
                .setPositiveButton("Save", (d, w) -> HubPrefs.get(c).edit().putString(name, in.getText().toString()).commit())
                .setNegativeButton("Cancel", null).show();
    }

    private static void askPassword(Context c, String address) {
        boolean locked = false;
        String name = address;
        for (String[] r : publicRooms)
            if (r[0].equals("join:" + address)) {
                locked = r[1].endsWith("🔒");
                name = r[1].replace(" 🔒", "");
            }
        String room = name;
        if (!locked) {
            join(c, address, room, "");
            return;
        }
        EditText in = new EditText(c);
        in.setSingleLine(true);
        in.setText(HubPrefs.value(c, "pw:" + address, ""));
        new AlertDialog.Builder(c).setTitle("Password for " + room).setView(in)
                .setPositiveButton("Join", (d, w) -> join(c, address, room, in.getText().toString()))
                .setNegativeButton("Cancel", null).show();
    }

    private static void join(Context c, String address, String name, String password) {
        if (joining) return;
        joining = true;
        leaveRoom();
        roomState = "Joining " + name + "…";
        Context app = c.getApplicationContext();
        String nick = HubPrefs.value(c, "nick", Build.MODEL), id = title;
        new Thread(() -> {
            try {
                String answer = RoomNative.join(address, nick, password, "Peanuts " + id, Long.parseUnsignedLong(id, 16));
                if (answer.startsWith("ok ")) {
                    byte[] a = java.net.InetAddress.getByName(answer.substring(3)).getAddress();
                    yuzu = new YuzuBridge(new RoomNative(), java.nio.ByteBuffer.wrap(a).getInt());
                    joinedRoom = name;
                    roomState = "Joined. Host or search in the game's local play.";
                    HubPrefs.get(app).edit().putString("last_room", address).putString("pw:" + address, password).commit();
                } else roomState = answer;
            } catch (Exception | UnsatisfiedLinkError e) {
                roomState = "Could not join: " + e.getMessage();
            }
            joining = false;
        }).start();
    }

    private static void leaveRoom() {
        YuzuBridge y = yuzu;
        yuzu = null;
        roomState = "";
        if (y != null) y.close();
    }

    private static void fetchRooms(String... apis) {
        List<String[]> loading = new ArrayList<>();
        loading.add(row("none", "Loading", ""));
        publicRooms = loading;
        new Thread(() -> {
            List<String[]> out = new ArrayList<>();
            for (String api : apis) {
                if (api.isEmpty()) continue;
                try {
                    JSONArray rooms = new JSONObject(get(api.replaceAll("/+$", "") + "/lobby")).getJSONArray("rooms");
                    for (int i = 0; i < rooms.length() && out.size() < 80; i++) {
                        JSONObject r = rooms.getJSONObject(i);
                        JSONArray players = r.optJSONArray("players");
                        out.add(row("join:" + r.optString("address") + ":" + r.optInt("port"), r.optString("name") + (r.optBoolean("hasPassword") ? " 🔒" : ""),
                                r.optString("preferredGameName") + "  " + (players == null ? 0 : players.length()) + "/" + r.optInt("maxPlayers")));
                    }
                } catch (Exception e) {
                    out.add(row("none", "Could not load " + api, String.valueOf(e.getMessage())));
                }
            }
            if (out.isEmpty()) out.add(row("none", "No rooms", ""));
            publicRooms = out;
        }).start();
    }

    private static String get(String url) throws java.io.IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(8000);
        c.setRequestProperty("api-version", "1");
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0 && out.size() < 4 << 20; ) out.write(b, 0, n);
            return out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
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
            leaveRoom();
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
        hosting = c != null && r.hosting();
        if (c != null) {
            if (r.hosting()) {
                c.host(r.port, r.count, r.max);
                status = c.listed() ? "Your room is listed on the hub" : "Listing your room…";
            } else c.unhost();
            // rooms are fetched all the time, not only while the game searches: a game such as MH Rise searches once and gives up at once
            if (!in && !r.hosting()) {
                if (System.currentTimeMillis() - lookedAt > 5000) {
                    lookedAt = System.currentTimeMillis();
                    NET.execute(() -> {
                        try {
                            String found = c.look();
                            UI.post(() -> {
                                if (c != core) return;
                                lines = found;
                                status = "Hub rooms for this game: " + c.rooms();
                            });
                        } catch (Exception e) {
                            Log.w("pn-hub", "search: " + e);
                            status = "Hub not reached: " + e.getMessage();
                        }
                    });
                }
            } else {
                lines = "";
                c.stopLooking();
            }
        }
        YuzuBridge y = yuzu;
        if (y != null && y.alive()) {
            if (r.hosting()) y.host(r.port);
            else y.unhost();
        }
        if (y != null && !y.alive()) {
            leaveRoom();
            roomState = "The room closed the connection";
        }
        if ((c != null || yuzu != null) && !in && !r.hosting()) dev.peanuts.local.LocalGame.push();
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
