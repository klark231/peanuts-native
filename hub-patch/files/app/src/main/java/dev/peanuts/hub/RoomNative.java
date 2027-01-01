package dev.peanuts.hub;

/** libhubroom (hubroom/): gu-native's Yuzu room client */
final class RoomNative implements YuzuBridge.Room {
    static { System.loadLibrary("hubroom"); }

    static native String join(String server, String nick, String password, String game, long title);
    static native void leave();
    static native void sendLdn(int type, int rip, boolean broadcast, byte[] data);
    static native void sendProxy(int sport, int dip, int dport, boolean broadcast, byte[] data);
    static native byte[] poll();

    public void ldn(int type, int rip, boolean bc, byte[] data) { sendLdn(type, rip, bc, data); }
    public void proxy(int sport, int dip, int dport, boolean bc, byte[] data) { sendProxy(sport, dip, dport, bc, data); }
    static native void sendChat(String text);
    static native void sendProxyFrom(int sip, int sport, int dip, int dport, byte[] data);

    public void proxyFrom(int sip, int sport, int dip, int dport, byte[] data) { sendProxyFrom(sip, sport, dip, dport, data); }

    public void say(String text) { sendChat(text); }
    public byte[] next() { return poll(); }
    public void close() { leave(); }
}
