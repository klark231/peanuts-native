package dev.peanuts.hub;

import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Joins games hosted by Yuzu-family players in a room: each network the room's LDN scan finds appears to Peanuts co-op as a host
 * on 127.0.0.1. Room addresses become co-op's 169.254.7.(node+1) and back.
 */
final class YuzuBridge {
    interface Room {
        void ldn(int type, int rip, boolean broadcast, byte[] data);
        void proxy(int sport, int dip, int dport, boolean broadcast, byte[] data);
        byte[] next();
        default void say(String text) { }
        /** A packet for a room member from a player who is not in the room, under the address the room's list gives it */
        default void proxyFrom(int sip, int sport, int dip, int dport, byte[] data) { }
        void close();
    }

    private static final int SCAN = 0, SCAN_RESP = 1, CONNECT = 2, SYNC = 3, DISCONNECT = 4, DESTROY = 5;
    private static final int NET = 0xA9FE0700, INFO = HubCore.INFO, NODES = 0x68;

    private final Room room;
    private final int ownIp;
    private final Map<String, Net> nets = new ConcurrentHashMap<>();
    private volatile boolean closed, lost;
    private volatile Net active;   // the network the game is joining or in
    private volatile HubRecomp.Link game;
    private volatile byte[] synced;
    private volatile int[] ips = new int[8];   // room address of each node

    // ---- hosting: room players join this device's game, each through its own co-op station link
    private volatile int hostPort;
    private volatile byte[] hosted;   // the game's NetworkInfo, co-op's addresses
    private final Map<Integer, Member> members = new ConcurrentHashMap<>();   // by room address

    private static final class Member {
        volatile HubRecomp.Link link;
        volatile int node = -1;
        volatile long heard = System.currentTimeMillis();
    }

    private final class Net {
        ServerSocket listener;
        volatile byte[] info;
        volatile long seen;
    }

    YuzuBridge(Room room, int ownIp) {
        this.room = room;
        this.ownIp = ownIp;
        HubCore.thread(this::pump);
    }

    /** The game is hosting on this port: answer the room's searches and joins */
    synchronized void host(int port) {
        if (hostPort == port) return;
        hostPort = port;
        for (Net n : nets.values()) HubCore.quiet(n.listener);
        nets.clear();
        HubCore.thread(() -> {
            byte[] uid = new byte[16];
            uid[0] = 0x59;
            while (!closed && hostPort == port) {
                try {
                    HubRecomp.Station st = HubRecomp.station(port, uid);
                    st.link.close();
                    hosted = st.info();
                } catch (IOException ignored) { }
                try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
            }
        });
    }

    synchronized void unhost() {
        if (hostPort == 0) return;
        hostPort = 0;
        hosted = null;
        for (Map.Entry<Integer, Member> e : members.entrySet()) {
            room.ldn(DESTROY, e.getKey(), false, new byte[0]);
            drop(e.getKey(), e.getValue());
        }
    }

    volatile HubCore.Chat chat;   // the room's text chat

    void say(String text) { room.say(text); }

    boolean alive() { return !closed && !lost; }

    int found() { return nets.size(); }

    /** The node's host lines */
    String lines() {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, Net> e : nets.entrySet())
            out.append("hub-y").append(e.getKey()).append("\t127.0.0.1\t").append(e.getValue().listener.getLocalPort()).append('\n');
        return out.toString();
    }

    private static int le(byte[] b, int at) { return ByteBuffer.wrap(b, at, 4).order(ByteOrder.LITTLE_ENDIAN).getInt(); }

    private static void putLe(byte[] b, int at, int v) { ByteBuffer.wrap(b, at, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(v); }

    /** The room's NetworkInfo with co-op's addresses */
    private static byte[] local(byte[] info) {
        byte[] i = info.clone();
        for (int k = 0; k < 8; k++) {
            int n = NODES + 0x40 * k;
            if (i[n + 0xB] == 0) continue;
            putLe(i, n, NET | (k + 1));
            i[n + 0xA] = (byte) k;
            i[n + 0xC + 32] = 0;
        }
        return i;
    }

    /** This device's NetworkInfo with room addresses: ours for the host, each member's own; others get an unused one */
    private byte[] outward(byte[] info) {
        byte[] i = info.clone();
        for (int k = 0; k < 8; k++) {
            int n = NODES + 0x40 * k;
            if (i[n + 0xB] == 0) continue;
            int ip = k == 0 ? ownIp : (ownIp & 0xFFFFFF00) | (200 + k);
            for (Map.Entry<Integer, Member> m : members.entrySet())
                if (m.getValue().node == k) ip = m.getKey();
            putLe(i, n, ip);
        }
        return i;
    }

    private void drop(int ip, Member m) {
        members.remove(ip, m);
        HubRecomp.Link l = m.link;
        if (l != null) {
            try { l.send(HubRecomp.M_LEAVE, new byte[0]); } catch (IOException ignored) { }
            l.close();
        }
    }

    /** A room member joins the hosted game */
    private void admit(int ip, byte[] node, Member m) {
        try {
            byte[] uid = new byte[16];
            uid[0] = 0x5A;
            ByteBuffer.wrap(uid, 1, 4).putInt(ip);
            HubRecomp.Station st = HubRecomp.station(hostPort, uid);
            m.link = st.link;
            byte[] info = st.info();
            if (info == null) throw new IOException("no network");
            ByteBuffer j = HubRecomp.le(0x5A + 24);
            j.put(info, 0, 0x20);
            j.position(0x20);
            j.put(node, 0xC, 32);
            j.position(0x50);
            j.put(info, NODES + 0x2E, 2);
            j.position(0x5A);
            j.put(st.scan, 1, 24);
            st.link.send(HubRecomp.M_JOIN, j.array());
            st.link.s.setSoTimeout(30000);
            byte[] a = st.link.await(HubRecomp.M_ACCEPT, HubRecomp.M_REFUSE);
            m.node = a[0] & 0xFF;
            hosted = Arrays.copyOfRange(a, 9, 9 + INFO);
            syncMembers();
            HubRecomp.Link l = st.link;
            Thread ping = HubCore.thread(() -> {
                try {
                    while (true) { Thread.sleep(1000); l.send(HubRecomp.M_PING, new byte[0]); }
                } catch (IOException | InterruptedException ignored) { }
            });
            try {
                while (!closed) {
                    byte[] f = l.read();
                    if (f[0] == HubRecomp.M_PING) l.send(HubRecomp.M_PONG, new byte[0]);
                    else if (f[0] == HubRecomp.M_SYNC && f.length == 1 + INFO) {
                        hosted = Arrays.copyOfRange(f, 1, f.length);
                        syncMembers();
                    } else if (f[0] == HubRecomp.M_KICK) {
                        room.ldn(DESTROY, ip, false, new byte[0]);
                        break;
                    } else if (f[0] == HubRecomp.M_DGRAM && f.length >= 13) {
                        ByteBuffer b = ByteBuffer.wrap(f, 1, 12).order(ByteOrder.LITTLE_ENDIAN);
                        int src = b.getInt();
                        b.getInt();
                        int sport = b.getShort() & 0xFFFF, dport = b.getShort() & 0xFFFF;
                        // room members reach each other through the room; lobby and LAN players only through this device
                        int from = (src & 0xFF) - 1;
                        if (from == 0) room.proxy(sport, ip, dport, false, Arrays.copyOfRange(f, 13, f.length));
                        else if (from > 0 && from < 8 && !isMember(from))
                            room.proxyFrom((ownIp & 0xFFFFFF00) | (200 + from), sport, ip, dport, Arrays.copyOfRange(f, 13, f.length));
                    }
                }
            } finally {
                ping.interrupt();
            }
        } catch (IOException e) {
            if (m.node < 0) room.ldn(DESTROY, ip, false, new byte[0]);
        }
        drop(ip, m);
    }

    private boolean isMember(int node) {
        for (Member m : members.values())
            if (m.node == node) return true;
        return false;
    }

    private void syncMembers() {
        byte[] info = hosted;
        if (info == null) return;
        for (Map.Entry<Integer, Member> m : members.entrySet())
            if (m.getValue().node > 0) room.ldn(SYNC, m.getKey(), false, outward(info));
    }

    private static int[] addresses(byte[] info) {
        int[] a = new int[8];
        for (int k = 0; k < 8; k++)
            if (info[NODES + 0x40 * k + 0xB] != 0) a[k] = le(info, NODES + 0x40 * k);
        return a;
    }

    private void pump() {
        long scanned = 0;
        while (!closed) {
            try {
                byte[] e = room.next();
                long now = System.currentTimeMillis();
                for (Map.Entry<Integer, Member> m : members.entrySet())
                    if (now - m.getValue().heard > 30000) drop(m.getKey(), m.getValue());
                if (now - scanned > 3000 && active == null && hostPort == 0) {
                    scanned = now;
                    room.ldn(SCAN, -1, true, new byte[0]);
                    for (Iterator<Net> it = nets.values().iterator(); it.hasNext(); ) {
                        Net n = it.next();
                        if (now - n.seen > 12000) { HubCore.quiet(n.listener); it.remove(); }
                    }
                }
                if (e == null) Thread.sleep(2);
                else handle(e, now);
            } catch (IOException ignored) {
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void handle(byte[] e, long now) throws IOException {
        if (e[0] == 3) {
            HubCore.Chat c = chat;
            if (c != null) c.line(new String(e, 1, e.length - 1, java.nio.charset.StandardCharsets.UTF_8));
        } else if (e[0] == 2) {
            lost = true;
            kick();
        } else if (e[0] == 0 && e.length >= 7) {
            int type = e[1], from = ByteBuffer.wrap(e, 2, 4).getInt();
            byte[] data = Arrays.copyOfRange(e, 7, e.length);
            if (hostPort != 0) {
                byte[] info = hosted;
                Member m = members.get(from);
                if (type == SCAN && info != null) room.ldn(SCAN_RESP, from, false, outward(info));
                else if (type == CONNECT && data.length >= 0x40) {
                    if (m == null && members.size() < 7) {
                        Member added = new Member();
                        members.put(from, added);
                        HubCore.thread(() -> admit(from, data, added));
                    } else if (m != null) syncMembers();
                } else if (type == DISCONNECT && m != null) drop(from, m);
                return;
            }
            if ((type == SCAN_RESP || type == SYNC) && data.length >= INFO) {
                byte[] info = Arrays.copyOf(data, INFO);
                if (info[NODES + 0xB] == 0) return;
                String id = Long.toHexString(ByteBuffer.wrap(info, 0x10, 8).getLong()) + Integer.toHexString(le(info, NODES));
                if (type == SCAN_RESP) {
                    Net n = nets.get(id);
                    if (n == null) {
                        if (nets.size() >= HubCore.MAX_PROXIES) return;
                        n = new Net();
                        n.info = info;
                        n.listener = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
                        nets.put(id, n);
                        Net net = n;
                        HubCore.thread(() -> accept(net));
                    }
                    n.info = info;
                    n.seen = now;
                } else if (active != null && from == le(active.info, NODES)) {
                    synced = info;
                    ips = addresses(info);
                    HubRecomp.Link g = game;
                    if (g != null) g.send(HubRecomp.M_SYNC, local(info));
                }
            } else if (type == DESTROY && active != null && from == le(active.info, NODES)) kick();
        } else if (e[0] == 1 && e.length >= 15 && hostPort != 0) {
            if (e[13] != 4) return;
            ByteBuffer b = ByteBuffer.wrap(e, 1, 14);
            int src = b.getInt(), sport = b.getShort() & 0xFFFF, dst = b.getInt(), dport = b.getShort() & 0xFFFF;
            Member m = members.get(src);
            byte[] info = hosted;
            if (m == null || m.node < 0 || info == null) return;
            m.heard = now;
            int net = le(info, NODES) & 0xFFFFFF00;
            ByteBuffer out = HubRecomp.le(12 + e.length - 15);
            // a lobby player's alias in the room, if the room delivers to it
            int alias = (dst & 0xFFFFFF00) == (ownIp & 0xFFFFFF00) && (dst & 0xFF) > 200 && (dst & 0xFF) < 208 ? (dst & 0xFF) - 200 : 0;
            out.putInt(net | (m.node + 1)).putInt(dst == ownIp ? net | 1 : alias > 0 ? net | (alias + 1) : net | 0xFF).putShort((short) sport).putShort((short) dport);
            out.put(e, 15, e.length - 15);
            m.link.send(HubRecomp.M_DGRAM, out.array());
        } else if (e[0] == 1 && e.length >= 15) {
            HubRecomp.Link g = game;
            if (g == null || e[13] != 4) return;
            ByteBuffer b = ByteBuffer.wrap(e, 1, 14);
            int src = b.getInt(), sport = b.getShort() & 0xFFFF, dst = b.getInt(), dport = b.getShort() & 0xFFFF;
            int[] a = ips;
            for (int k = 0; k < 8; k++) {
                if (a[k] != src) continue;
                ByteBuffer out = HubRecomp.le(12 + e.length - 15);
                out.putInt(NET | (k + 1)).putInt(dst == ownIp ? mine(a) : NET | 0xFF).putShort((short) sport).putShort((short) dport);
                out.put(e, 15, e.length - 15);
                g.send(HubRecomp.M_DGRAM, out.array());
                return;
            }
        }
    }

    private int mine(int[] a) {
        for (int k = 0; k < 8; k++)
            if (a[k] == ownIp) return NET | (k + 1);
        return NET | 0xFF;
    }

    private void kick() {
        HubRecomp.Link g = game;
        if (g != null) try { g.send(HubRecomp.M_KICK, new byte[] {3}); } catch (IOException ignored) { }
    }

    private void accept(Net net) {
        while (!closed && !net.listener.isClosed()) {
            try {
                Socket s = net.listener.accept();
                HubCore.thread(() -> serve(net, s));
            } catch (IOException e) {
                return;
            }
        }
    }

    /** One link from the game's co-op node, for which we are the host */
    private void serve(Net net, Socket s) {
        HubRecomp.Link link = null;
        byte[] node = null;
        Thread ping = null;
        try {
            s.setSoTimeout(30000);
            link = new HubRecomp.Link(s);
            if (link.read()[0] != HubRecomp.M_HELLO) return;
            link.send(HubRecomp.M_WELCOME, HubRecomp.le(32).putInt(HubRecomp.MAGIC).putShort((short) 2).array());
            HubRecomp.Link l = link;
            ping = HubCore.thread(() -> {
                try {
                    while (true) { Thread.sleep(1000); l.send(HubRecomp.M_PING, new byte[0]); }
                } catch (IOException | InterruptedException ignored) { }
            });
            while (!closed) {
                byte[] f = link.read();
                if (f[0] == HubRecomp.M_PING) link.send(HubRecomp.M_PONG, new byte[0]);
                else if (f[0] == HubRecomp.M_SCAN_REQ) {
                    ByteBuffer r = HubRecomp.le(25 + INFO);
                    r.put((byte) 1).put(new byte[24]).put(local(net.info));
                    link.send(HubRecomp.M_SCAN_RESP, r.array());
                } else if (f[0] == HubRecomp.M_JOIN && f.length >= 1 + 0x5A && active == null) {
                    node = new byte[0x40];
                    putLe(node, 0, ownIp);
                    node[4] = 2;
                    ByteBuffer.wrap(node, 6, 4).putInt(ownIp);
                    node[0xB] = 1;
                    System.arraycopy(f, 1 + 0x20, node, 0xC, 32);
                    System.arraycopy(f, 1 + 0x50, node, 0x2E, 2);
                    synced = null;
                    active = net;
                    room.ldn(CONNECT, le(net.info, NODES), false, node);
                    int me = -1;
                    for (int w = 0; w < 300 && me < 0; w++) {
                        Thread.sleep(10);
                        if (synced != null)
                            for (int k = 1; k < 8; k++)
                                if (ips[k] == ownIp) me = k;
                    }
                    if (me < 0) {
                        link.send(HubRecomp.M_REFUSE, HubRecomp.le(4).putInt(1).array());
                        active = null;
                        continue;
                    }
                    ByteBuffer a = HubRecomp.le(9 + INFO);
                    a.put((byte) me).putLong(System.nanoTime() | 1).put(local(synced));
                    link.send(HubRecomp.M_ACCEPT, a.array());
                    game = link;
                } else if (f[0] == HubRecomp.M_DGRAM && game == link && f.length >= 13) {
                    ByteBuffer b = ByteBuffer.wrap(f, 1, 12).order(ByteOrder.LITTLE_ENDIAN);
                    b.getInt();
                    int dst = b.getInt(), sport = b.getShort() & 0xFFFF, dport = b.getShort() & 0xFFFF;
                    int k = (dst & 0xFF) - 1;
                    boolean all = dst == -1 || (dst & 0xFF) == 0xFF || k < 0 || k > 7 || ips[k] == 0;
                    room.proxy(sport, all ? -1 : ips[k], dport, all, Arrays.copyOfRange(f, 13, f.length));
                } else if (f[0] == HubRecomp.M_LEAVE) break;
            }
        } catch (IOException | InterruptedException ignored) {
        } finally {
            if (ping != null) ping.interrupt();
            if (node != null && active == net) {
                room.ldn(DISCONNECT, le(net.info, NODES), false, node);
                active = null;
                game = null;
            }
            HubCore.quiet(s);
        }
    }

    void close() {
        unhost();
        closed = true;
        kick();
        for (Net n : nets.values()) HubCore.quiet(n.listener);
        nets.clear();
        room.close();
    }
}
