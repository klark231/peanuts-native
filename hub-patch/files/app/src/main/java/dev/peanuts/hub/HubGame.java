package dev.peanuts.hub;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.EditText;
import android.widget.LinearLayout;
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
    private static final String[] MODES = {"Hub server", "Yuzu rooms (hub off)", "Mixed"};
    private static Activity activity;
    private static HubCore core;
    private static String title, config;
    private static volatile String lines = "";
    private static long lookedAt;
    private static boolean wasInRoom, ticking, hosting;
    private static int page;   // 0 the hub's rows on the Players tab, 1 settings, 2 public rooms
    private static volatile String status = "Not searched yet";
    private static volatile List<String[]> publicRooms = new ArrayList<>();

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


    /** 0: the hub's part under the Players tab; else a page of its own there */
    public static int page() { return page; }

    public static String heading() { return ""; }

    private static String[] row(String id, String title, String sub) { return new String[] {id, title, sub}; }

    /** The quick menu's rows: id, title, line under it. Pages: 1 hub settings, 2 Yuzu, 3 OpenPak, 4 chat settings */
    public static List<String[]> menu() {
        List<String[]> rows = new ArrayList<>();
        Activity a = activity;
        if (a == null) return rows;
        int mode = HubPrefs.mode(a);
        if (page == 3) accountRows(a, rows);
        else if (page == 1) {
            rows.add(row("back", "Back", ""));
            rows.add(row("head", "Hub settings", ""));
            rows.add(row("set:server", "Hub server", HubPrefs.value(a, "server", HubPrefs.SERVER)));
            rows.add(row("set:key", "Matchmaking key", HubPrefs.value(a, "key", "").isEmpty() ? "None: public" : "Set"));
            rows.add(row("reset", "Reset to defaults", "Server, key, name and web API"));
        } else if (page == 2) {
            rows.add(row("back", "Back", ""));
            rows.add(row("head", "Yuzu", ""));
            rows.add(row("set:yuzu_api", "Web API", HubPrefs.value(a, "yuzu_api", HubPrefs.API)));
            rows.add(row("rooms", "Refresh rooms", roomState.isEmpty() ? "Tap a room to join it" : roomState));
            YuzuBridge y = yuzu;
            if (y != null) rows.add(row("leave", "Leave " + joinedRoom, "Games found in it: " + y.found()));
            String last = HubPrefs.value(a, "last_room", "");
            int top = rows.size();
            for (String[] r : publicRooms) {
                if (!last.isEmpty() && r[0].equals("join:" + last)) rows.add(top, row(r[0], "★ " + r[1], r[2]));
                else rows.add(r);
            }
        } else if (page == 4) {
            rows.add(row("back", "Back", ""));
            rows.add(row("head", "Chat settings", ""));
            rows.add(row("chat", "Chat", "Everything below"));
            rows.add(row("chat:bubble", "Chat bubble", "Drag it anywhere"));
            rows.add(row("chat:popup", "Messages on screen", "New lines over the game"));
            rows.add(row("chat:pos", "Message position", ""));
            rows.add(row("chat:time", "Message time", ""));
            rows.add(row("filter", "Show", mode == HubPrefs.MIXED ? "Both are shared while you host" : ""));
            rows.add(row("set:nick", "Chat name", HubPrefs.value(a, "nick", Build.MODEL)));
        } else {
            rows.add(row("head", "Online", ""));
            rows.add(row("mode", "Play with", mode == HubPrefs.MIXED ? "Host to link both sides. " + status : mode == HubPrefs.ROOMS ? "Yuzu rooms" : status));
            if (mode != HubPrefs.ROOMS) rows.add(row("settings", "Hub settings", "Server and key"));
            if (mode != HubPrefs.HUB) rows.add(row("yuzupage", "Yuzu rooms", yuzu == null ? "Web API and rooms" : "In " + joinedRoom));
            rows.add(row("head", "Chat", ""));
            if (ChatUi.on(a)) rows.add(row("chatopen", "Open chat", ""));
            rows.add(row("chatpage", "Chat settings", ChatUi.on(a) ? "On" : "Off"));
            rows.add(row("head", "Accounts", ""));
            rows.add(row("openpak", "OpenPak account", openPak(a).signedIn() ? "Signed in" : "Sign in"));
        }
        return rows;
    }

    public static final String[] MODE_NAMES = {"Lobby", "Yuzu", "Mixed"};

    public static int mode(Context c) { return HubPrefs.mode(c); }

    public static void mode(Context c, int m) { HubPrefs.get(c).edit().putInt("mode", m).commit(); }

    /** The rows drawn as a choice of a few: null for any other row */
    public static String[] choices(String id) {
        return id.equals("mode") ? MODE_NAMES : id.equals("filter") ? ChatUi.FILTERS : id.equals("chat:pos") ? ChatUi.PLACES
                : id.equals("chat:time") ? ChatUi.TIMES : null;
    }

    public static int chosen(Context c, String id) {
        return id.equals("mode") ? mode(c) : id.equals("filter") ? ChatUi.filter(c) : ChatUi.number(c, id);
    }

    public static void choose(Context c, String id, int i) {
        if (id.equals("mode")) mode(c, i);
        else if (id.equals("filter")) ChatUi.filter(c, i);
        else ChatUi.number(c, id, i);
    }

    /** The rows drawn with a switch, and how each stands */
    public static boolean isSwitch(String id) {
        return id.equals("chat") || id.equals("chat:bubble") || id.equals("chat:popup") || id.equals("op:games") || id.equals("op:trace")
                || id.equals("op:latest");
    }

    public static boolean isOn(Context c, String id) {
        if (id.equals("chat")) return ChatUi.on(c);
        if (id.startsWith("chat:")) return ChatUi.flag(c, id);
        if (id.equals("op:trace")) return OpenPakLaunch.trace(c);
        return id.equals("op:games") && OpenPakLaunch.on(c);
    }

    /** The quick menu's own line icon for a row */
    public static String icon(String id) {
        if (id.startsWith("join:")) return "lock";
        if (id.startsWith("set:")) return id.equals("set:key") ? "key" : id.equals("set:nick") ? "user" : "globe";
        if (id.startsWith("chat")) return id.equals("chatopen") ? "users" : id.equals("chatpage") ? "settings" : "overlay";
        switch (id) {
            case "mode": return "link";
            case "filter": return "overlay";
            case "yuzupage": case "rooms": return "search";
            case "settings": return "settings";
            case "openpak": return "user";
            case "back": case "reset": return "undo";
            case "op:in": return "key";
            case "op:check": return "self_test";
            case "op:out": case "leave": return "close";
            case "op:games": return "globe";
            case "op:latest": return "swap_on";
            default: return "info";
        }
    }

    /** Changes when a row's words do, so the menu builds again */
    public static String key() {
        StringBuilder k = new StringBuilder().append(page);
        for (String[] r : menu()) {
            k.append(r[1]).append(r[2]);
            if (activity != null && isSwitch(r[0])) k.append(isOn(activity, r[0]));
            if (activity != null && choices(r[0]) != null) k.append(chosen(activity, r[0]));
        }
        return k.toString();
    }

    public static void pick(Context c, String id) {
        Activity a = activity;
        if (a == null) return;
        if (id.equals("chat")) ChatUi.toggle(c);
        else if (id.equals("chat:bubble") || id.equals("chat:popup")) ChatUi.flip(c, id);
        else if (id.equals("chatopen")) ChatUi.open(a, c);
        else if (id.equals("chatpage")) page = 4;
        else if (id.equals("settings")) page = 1;
        else if (id.equals("yuzupage")) {
            page = 2;
            fetchRooms(HubPrefs.value(a, "yuzu_api", HubPrefs.API));
        }
        else if (id.equals("openpak")) page = 3;
        else if (id.equals("op:in")) signInDialog(c);
        else if (id.equals("op:check")) account(c, null, null);
        else if (id.equals("op:games")) OpenPakLaunch.toggle(c);
        else if (id.equals("op:trace")) OpenPakLaunch.toggleTrace(c);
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
                    yuzu.chat = line -> UI.post(() -> fromRoom(line));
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

    static boolean canChatHub() { return core != null && wasInRoom; }

    static boolean canChatRoom() { return yuzu != null; }

    static void send(String text, boolean toHub, boolean toRoom) {
        Activity a = activity;
        if (a == null) return;
        String name = HubPrefs.value(a, "nick", Build.MODEL), line = name + ": " + text;
        HubCore lobby = core;
        YuzuBridge room = yuzu;
        new Thread(() -> {
            if (toHub && lobby != null) lobby.say(line);
            if (toRoom && room != null) room.say(line);
        }).start();
        ChatUi.add(a, toHub ? ChatUi.HUB : ChatUi.ROOM, line);
    }

    private static boolean bridging() { return activity != null && HubPrefs.mode(activity) == HubPrefs.MIXED && hosting; }

    private static void fromLobby(String line) {
        if (activity == null || !wasInRoom) return;   // a player still searching holds tunnels too
        ChatUi.add(activity, ChatUi.HUB, line);
        YuzuBridge room = yuzu;
        if (room != null && bridging()) new Thread(() -> room.say("[Lobby] " + line)).start();
    }

    private static void fromRoom(String line) {
        ChatUi.add(activity, ChatUi.ROOM, line);
        HubCore lobby = core;
        if (lobby != null && bridging()) new Thread(() -> lobby.say("[Yuzu] " + line)).start();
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
        ChatUi.tick(a);
        if (HubPrefs.mode(a) == HubPrefs.HUB && yuzu != null) leaveRoom();
        wasInRoom = in;
        // settings changed in the menu apply at once, but never under a running room
        String server = HubPrefs.value(a, "server", HubPrefs.SERVER), key = HubPrefs.value(a, "key", "");
        String want = HubPrefs.mode(a) == HubPrefs.ROOMS ? "" : title + "\n" + server + "\n" + key;
        if (!want.equals(config) && !in) {
            if (core != null) core.close();
            core = want.isEmpty() ? null : new HubCore(server, title, key, line -> UI.post(() -> fromLobby(line)));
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
}
