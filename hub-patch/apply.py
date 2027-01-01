#!/usr/bin/env python3
"""Adds the hub to a peanuts-native checkout: copies files/ and makes a few one-line hooks."""
import pathlib, shutil, sys

repo = pathlib.Path(sys.argv[1])
here = pathlib.Path(__file__).parent
edits = {}

def edit(path, old, new):
    text = edits.get(path) or (repo / path).read_bytes().decode()
    if new in text and (old not in text or old in new):
        edits[path] = text
        return
    if text.count(old) != 1:
        sys.exit(f"STOP: upstream changed, anchor not found once in {path}: {old!r}. Nothing was modified.")
    edits[path] = text.replace(old, new)

J = "app/src/main/java/dev/peanuts/local/"
edit(J + "LocalGame.java", "private static void push() { dev.peanuts.Bridge.localHostsSafe(spec(rooms(), typed)); }",
     "public static void push() { dev.peanuts.Bridge.localHostsSafe(spec(rooms(), typed) + dev.peanuts.hub.HubGame.lines()); }")
edit(J + "LocalGame.java", 'if (was && !looking) dev.peanuts.Bridge.localHostsSafe("");',
     'if (was && !looking) dev.peanuts.Bridge.localHostsSafe(dev.peanuts.hub.HubGame.lines());')
edit(J + "LocalStart.java", "        if (ready) { LocalGame.start(a,",
     "        dev.peanuts.hub.HubGame.attach(a, titleId);\n        if (ready) { LocalGame.start(a,")
M = "app/src/main/AndroidManifest.xml"
edit(M, "    <application\n", '    <application\n        android:usesCleartextTraffic="true"\n')
G = "app/build.gradle"
edit(G, "def signStore = System.getenv('NX_SIGN_STORE')",
     "def nxFork = providers.gradleProperty('nxFork').getOrElse('false') == 'true'   // a fork's own signed build\ndef signStore = System.getenv('NX_SIGN_STORE')")
edit(G, "if (nxRelease) live {", "if (nxRelease || nxFork) live {")
edit(G, "debuggable !nxRelease ", "debuggable !(nxRelease || nxFork) ")
edit(G, "signingConfig nxRelease ?", "signingConfig = (nxRelease || nxFork) ?")

edit(G, 'applicationId nxApp ? "dev.nxnative.android.$nxAppId" : \'dev.nxnative.android\'',
     'applicationId providers.gradleProperty(\'nxPackage\').getOrElse(nxApp ? "dev.nxnative.android.$nxAppId" : \'dev.nxnative.android\')')
# the packer finds the running game by process name; Android shows an app only its own processes
edit("engine/peanuts/pack_worker/pack_worker.c", ' && strstr(cmd, "dev.nxnative.android")) found = 1;', ') found = 1;')

T = "app/src/main/java/dev/peanuts/ingame/PlayersTab.java"
edit(T, 'LanAddress.of(getContext()) != null;', 'LanAddress.of(getContext()) != null || dev.peanuts.hub.HubGame.online();')
edit(T, '+ resultBad + "\\n" + joined;', '+ resultBad + "\\n" + joined + dev.peanuts.hub.HubGame.key();')
BACK = '        if (f != null) {\n            View back = at != null'
edit(T, BACK, '''        if (!playing && !dev.peanuts.hub.HubGame.menu().isEmpty()) {
            if (dev.peanuts.hub.HubGame.page() != 0) removeAllViews();
            // the quick menu's own cards, switches and choices (Cards, Row), as the Display page has them
            Cards cards = new Cards(c, this, 1f, 0, getWidth() > 0 ? getWidth() : Look.dp(c, 320), s -> { });
            Runnable again = () -> post(() -> {
                shownKey = null;
                read();
            });
            boolean started = false;
            for (String[] h : dev.peanuts.hub.HubGame.menu()) {
                String id = h[0];
                if (id.equals("head")) {
                    cards.section(h[1]);
                    started = true;
                    continue;
                }
                if (!started) {
                    cards.section(null);
                    started = true;
                }
                Runnable run = () -> {
                    dev.peanuts.hub.HubGame.pick(c, id);
                    again.run();
                };
                Row row;
                if (dev.peanuts.hub.HubGame.choices(id) != null) row = cards.choice(0, dev.peanuts.hub.HubGame.icon(id), h[1], "", dev.peanuts.hub.HubGame.choices(id), dev.peanuts.hub.HubGame.chosen(c, id), i -> {
                    dev.peanuts.hub.HubGame.choose(c, id, i);
                    again.run();
                });
                else if (dev.peanuts.hub.HubGame.isSwitch(id))
                    row = cards.toggle(0, dev.peanuts.hub.HubGame.icon(id), h[1], "", dev.peanuts.hub.HubGame.isOn(c, id), on -> run.run());
                else row = cards.open(0, dev.peanuts.hub.HubGame.icon(id), h[1], "", "", run);
                row.sub(h[2]);
                if (id.equals("none")) row.leads(false);
                row.setTag("hub:" + id);
            }
        }
''' + BACK)

# co-op's first Scan waits for hosts the app listed (it only waited for DNS-SD ones), long enough for a link through the hub
L = "engine/peanuts/coop/coop_ldn.c"
edit(L, "#define SCAN_LINK_MS 500 ", "#define SCAN_LINK_MS 2500 ")
edit(L, "#define BROWSE_GRACE_MS 1500 ", "#define BROWSE_GRACE_MS 3000 ")
edit(L, "if (n->cfg.role == COOP_ROLE_AUTO && n->cfg.discovery && n->browse_t0", "if (n->cfg.role == COOP_ROLE_AUTO && n->browse_t0")
edit(L, "int grace = n->cfg.role == COOP_ROLE_AUTO && n->cfg.discovery && now", "int grace = n->cfg.role == COOP_ROLE_AUTO && now")

# the crossplay translator joins the local game as a station: it cannot know the room's passphrase (loopback only)
edit(L, "if (sec_hash != n->sec_hash || n->policy == 1)",
     "if ((sec_hash != n->sec_hash && !(c->platform == 0xE5 && c->peer_ip == 0x7F000001u)) || n->policy == 1)")

# MH Rise 16.0.1 (mhrise-recomp's build) is not in the profile: the game was told it is version 1.0.0
V = "engine/host/hle_sdk16.c"
edit(V, '''    memset(v, 0, 16); strlcpy(v, ver, 16);
}
''', '''    for (int i = 0; i < g_nmod; i++) if (!strcmp(g_mod[i].name, "main") && !strncasecmp(g_mod[i].build_id, "55d50ca1805e9c5b", 16)) ver = "16.0.1";
    memset(v, 0, 16); strlcpy(v, ver, 16);
}
''')

# Android 12: lift the launch block and build the phone-side native pieces for API 31 (experimental)
edit("app/src/main/java/dev/peanuts/app/Readiness.java", 'new Req(true, "android.sdk", "33", ', 'new Req(true, "android.sdk", "31", ')
for path in ("packer/android/build.sh", "engine/peanuts/pack_worker/build.sh", "packer/dmsh_xlate_android/build.sh",
             "packer/dmsh_xlate_android/build_spirv_tools.sh"):
    text = edits.get(path) or (repo / path).read_bytes().decode()
    edits[path] = text.replace("aarch64-linux-android33", "aarch64-linux-android31").replace("ANDROID_PLATFORM=android-33", "ANDROID_PLATFORM=android-31")

# OpenPak: sign in at a game's start; the host trusts OpenPak's CA and hands the game OpenPak's own id_token
edit("app/src/main/java/dev/peanuts/app/GameActivity.java", '            String[] args = {"nxhost", packDir.getPath()};',
     '            dev.peanuts.hub.OpenPakLaunch.env(this, id, pack.version, env);\n            String[] args = {"nxhost", packDir.getPath()};')
edit("engine/peanuts/net/pn_trust.c", "mbedtls_x509_crt_parse(&g_nextendo, (const unsigned char *)pn_nextendo_ca_pem, sizeof pn_nextendo_ca_pem);\n",
     'mbedtls_x509_crt_parse(&g_nextendo, (const unsigned char *)pn_nextendo_ca_pem, sizeof pn_nextendo_ca_pem);\n'
     '    { const char *ca = getenv("PN_NEXTENDO_CA"); if (ca && *ca) mbedtls_x509_crt_parse_file(&g_nextendo, ca); }\n')
edit("engine/peanuts/net/pn_account.c", "char *t = malloc(8192); int k = t ? make_token(t, 8192) : -1;",
     'const char *op = getenv("PN_NEXTENDO_IDTOKEN");\n    char *t = malloc(8192); int k = !t ? -1 : op && *op ? snprintf(t, 8192, "%s", op) : make_token(t, 8192);\n    if (k >= 8192) k = -1;')

# the built-in certificate calls, appended to the online TLS file
B = "engine/peanuts/net/pn_ssl.c"
text = edits.get(B) or (repo / B).read_bytes().decode()
if "pn_bi_info" not in text:
    edits[B] = text + (here / "files" / "pn_builtin.inc").read_text()

# the inline keyboard waits for the text on its own thread: the game keeps running (and its online session alive) while you type
K = "engine/host/hle_swkbd.c"
text = edits.get(K) or (repo / K).read_bytes().decode()
if "ikb_job" not in text:
    calc = 'HLE_FORCE("_ZN2nn5swkbd14InlineKeyboard4CalcEv"'
    start = '    if (!ask) return i >= 0 ? g_ikb[i].state : 0;\n'
    end = '    LOG("swkbd: inline keyboard %p \u2192 %s'
    if text.count(calc) != 1 or text.count(start) != 1 or text.count(end) != 1:
        sys.exit("STOP: upstream changed the inline keyboard. Nothing was modified.")
    a, b = text.index(start), text.index(end)
    text = text[:a] + (here / "files" / "ikb_calc.inc").read_text() + text[b:]
    c = text.index(calc)
    edits[K] = text[:c] + (here / "files" / "ikb_job.inc").read_text() + text[c:]

# the OpenPak sign-in happens before the start, off the UI thread (waiting there made Android report "not responding")
H = "if (dev.peanuts.play.PlayMode.hold(this, id, overlay, this::start)) return;"
edit("app/src/main/java/dev/peanuts/app/GameActivity.java", H,
     H + "\n            if (dev.peanuts.hub.OpenPakLaunch.hold(this, id, pack.version, Prefs.gameEnv(this, id), this::start)) return;")

for path, text in edits.items():
    (repo / path).write_bytes(text.encode())
shutil.copytree(here / "files", repo, dirs_exist_ok=True)
print("hub added")
