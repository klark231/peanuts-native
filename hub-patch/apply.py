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
edit(J + "LocalGame.java", "localHostsSafe(spec(rooms(), typed)); }",
     "localHostsSafe(spec(rooms(), typed) + dev.peanuts.hub.HubGame.lines()); }")
edit(J + "LocalStart.java", "        if (ready) { LocalGame.start(a,",
     "        dev.peanuts.hub.HubGame.attach(a, titleId);\n        if (ready) { LocalGame.start(a,")
M = "app/src/main/AndroidManifest.xml"
edit(M, "    </application>", """        <activity android:name="dev.peanuts.hub.HubActivity" android:exported="true" android:label="Peanuts Hub">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>""")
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

for path, text in edits.items():
    (repo / path).write_bytes(text.encode())
shutil.copytree(here / "files", repo, dirs_exist_ok=True)
print("hub added")
