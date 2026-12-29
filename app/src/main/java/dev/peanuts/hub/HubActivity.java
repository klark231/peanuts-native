package dev.peanuts.hub;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** "Peanuts Hub": mode, hub server, key, name, the two web APIs, and the public room list. */
public final class HubActivity extends Activity {
    private LinearLayout page;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(48, 48, 48, 48);
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(page);
        setContentView(scroll);

        label("Online mode");
        RadioGroup modes = new RadioGroup(this);
        String[] names = {"Hub server (default)", "Public rooms browser", "Mixed (both)"};
        for (int i = 0; i < names.length; i++) {
            RadioButton b = new RadioButton(this);
            b.setText(names[i]);
            b.setId(100 + i);
            modes.addView(b);
        }
        modes.check(100 + HubPrefs.mode(this));
        page.addView(modes);
        EditText server = field("Hub server (host or host:port)", "server", HubPrefs.SERVER);
        EditText key = field("Matchmaking key (empty = public)", "key", "");
        EditText nick = field("Chat name", "nick", "");
        EditText api1 = field("Web API 1", "api1", HubPrefs.API1);
        EditText api2 = field("Web API 2", "api2", HubPrefs.API2);

        button("Save", () -> {
            HubPrefs.get(this).edit().putInt("mode", modes.getCheckedRadioButtonId() - 100)
                    .putString("server", server.getText().toString()).putString("key", key.getText().toString())
                    .putString("nick", nick.getText().toString()).putString("api1", api1.getText().toString())
                    .putString("api2", api2.getText().toString()).commit();
            Toast.makeText(this, "Saved. Restart the game to apply.", Toast.LENGTH_LONG).show();
        });
        button("Reset to defaults", () -> {
            HubPrefs.get(this).edit().clear().commit();
            recreate();
        });
        button("Browse public rooms", () -> {
            if (modes.getCheckedRadioButtonId() == 100 + HubPrefs.HUB) {
                Toast.makeText(this, "Choose Public rooms or Mixed first.", Toast.LENGTH_SHORT).show();
                return;
            }
            browse(api1.getText().toString().trim(), api2.getText().toString().trim());
        });
        label("Public rooms are Citra/Azahar (3DS) rooms: you can look, but a Switch game cannot join them.");
    }

    private void label(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        page.addView(t);
    }

    private EditText field(String title, String key, String def) {
        label(title);
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setText(HubPrefs.value(this, key, def));
        page.addView(e);
        return e;
    }

    private void button(String text, Runnable action) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(v -> action.run());
        page.addView(b);
    }

    private void browse(String... apis) {
        AlertDialog d = new AlertDialog.Builder(this).setTitle("Public rooms").setMessage("Loading…").setPositiveButton("Close", null).show();
        new Thread(() -> {
            StringBuilder out = new StringBuilder();
            for (String api : apis) {
                if (api.isEmpty()) continue;
                out.append(api).append('\n');
                try {
                    JSONArray rooms = new JSONObject(get(api.replaceAll("/+$", "") + "/lobby")).getJSONArray("rooms");
                    for (int i = 0; i < rooms.length(); i++) {
                        JSONObject r = rooms.getJSONObject(i);
                        JSONArray players = r.optJSONArray("players");
                        out.append(r.optBoolean("hasPassword") ? "🔒 " : "• ").append(r.optString("name"))
                                .append("\n    ").append(r.optString("preferredGameName")).append("  ")
                                .append(players == null ? 0 : players.length()).append('/').append(r.optInt("maxPlayers")).append('\n');
                    }
                    if (rooms.length() == 0) out.append("No rooms.\n");
                } catch (Exception e) {
                    out.append("Could not load: ").append(e.getMessage()).append('\n');
                }
                out.append('\n');
            }
            runOnUiThread(() -> { if (d.isShowing()) d.setMessage(out.toString()); });
        }).start();
    }

    private static String get(String url) throws IOException {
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
}
