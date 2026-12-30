package dev.peanuts.hub;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * Crossplay with the MH Rise PC/phone recompilation (mhrise-recomp ldn.cpp): translates its hub links to Peanuts co-op's frames
 * (coop_mpnet.c). Both use the same 0x480 NetworkInfo and the same 169.254.x.(node+1) addresses, so only the framing changes.
 */
final class HubRecomp {
    private HubRecomp() {}

    static final String TITLE = "0100B04011742000";
    static final int PROTO = 0x5202, PROTO_HUB = 0x52, LINK_VERSION = 2, BRIDGE_PLATFORM = 0xE5;
    // co-op frames
    static final int M_HELLO = 1, M_WELCOME = 2, M_SCAN_REQ = 3, M_SCAN_RESP = 4, M_JOIN = 5, M_ACCEPT = 6, M_REFUSE = 7, M_SYNC = 8,
            M_LEAVE = 9, M_KICK = 10, M_DGRAM = 11, M_PING = 12, M_PONG = 13;
    // recomp frames
    static final int HELLO = 1, WELCOME = 2, INFO_FRAME = 3, DATA = 4, BYE = 5, LINK_PING = 6, REJECT = 7;
    static final int MAGIC = 0x31504350, INFO = HubCore.INFO;

    /** The recomp's room: SHA-256 of the key alone, zeros without one */
    static byte[] room(String key) {
        if (key.trim().isEmpty()) return new byte[16];
        try {
            return Arrays.copyOf(MessageDigest.getInstance("SHA-256").digest(key.trim().getBytes(StandardCharsets.UTF_8)), 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- framing: both sides use u32 length (type + body), u8 type, body, little endian

    static final class Link {
        final Socket s;
        final DataInputStream in;

        Link(Socket s) throws IOException {
            this.s = s;
            in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
        }

        synchronized void send(int type, byte[] body) throws IOException {
            ByteBuffer b = le(5 + body.length);
            b.putInt(body.length + 1).put((byte) type).put(body);
            s.getOutputStream().write(b.array());
        }

        /** [0] is the type, the rest the body */
        byte[] read() throws IOException {
            int n = Integer.reverseBytes(in.readInt());
            if (n < 1 || n > 1 << 16) throw new IOException("bad frame");
            byte[] p = new byte[n];
            in.readFully(p);
            return p;
        }

        /** The body of the next frame of this type, skipping others (pings are answered) */
        byte[] await(int type, int refuse) throws IOException {
            for (int i = 0; i < 200; i++) {
                byte[] p = read();
                if (p[0] == type) return Arrays.copyOfRange(p, 1, p.length);
                if (p[0] == refuse) break;
                if (p[0] == M_PING) send(M_PONG, new byte[0]);
            }
            throw new IOException("refused");
        }

        void close() { HubCore.quiet(s); }
    }

    static ByteBuffer le(int n) { return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN); }

    private static ByteBuffer body(byte[] frame) { return ByteBuffer.wrap(frame, 1, frame.length - 1).order(ByteOrder.LITTLE_ENDIAN); }

    /** co-op datagram (src, dst, sport, dport) to recomp DATA (from, fromPort, to, toPort) and back */
    static byte[] toData(byte[] f) {
        ByteBuffer in = body(f);
        int src = in.getInt(), dst = in.getInt();
        short sport = in.getShort(), dport = in.getShort();
        ByteBuffer out = le(f.length - 1);
        out.putInt(src).putShort(sport).putInt(dst).putShort(dport).put(in);
        return out.array();
    }

    /** A UDP packet's bytes with a type byte in front, as a frame has */
    static byte[] framed(byte[] body) {
        byte[] f = new byte[body.length + 1];
        System.arraycopy(body, 0, f, 1, body.length);
        return f;
    }

    static byte[] toDgram(byte[] f) {
        ByteBuffer in = body(f);
        int from = in.getInt();
        short fromPort = in.getShort();
        int to = in.getInt();
        short toPort = in.getShort();
        ByteBuffer out = le(f.length - 1);
        out.putInt(from).putInt(to).putShort(fromPort).putShort(toPort).put(in);
        return out.array();
    }

    // ---- a Peanuts player in a recomp lobby: we are the co-op host the game's node links to

    static final class Joined {
        final Socket socket;
        final byte[] spliced;
        final String host;
        final int port;

        Joined(Socket socket, byte[] spliced, String host, int port) { this.socket = socket; this.spliced = spliced; this.host = host; this.port = port; }
    }

    interface Dialer { Joined join() throws IOException; }

    interface Infos { byte[] get(); }

    static void asHost(Socket localSocket, Infos infos, Dialer dialer) {
        Link local = null, remote = null;
        Thread ping = null;
        HubUdp udp = null;
        try {
            localSocket.setSoTimeout(30000);
            local = new Link(localSocket);
            byte[] hello = local.read();
            if (hello[0] != M_HELLO || hello.length < 24) throw new IOException("no HELLO");
            byte[] uid = Arrays.copyOfRange(hello, 8, 24);
            // no build ID and no mods: the node then compares neither
            ByteBuffer w = le(32);
            w.putInt(MAGIC).putShort((short) 2);
            local.send(M_WELCOME, w.array());
            Link l = local;
            ping = HubCore.thread(() -> {
                try {
                    while (true) { Thread.sleep(1000); l.send(M_PING, new byte[0]); }
                } catch (IOException | InterruptedException ignored) { }
            });
            while (true) {
                byte[] f = local.read();
                if (f[0] == M_PING) local.send(M_PONG, new byte[0]);
                else if (f[0] == M_SCAN_REQ) {
                    byte[] info = infos.get();
                    ByteBuffer r = le(25 + (info == null ? 0 : INFO));
                    r.put((byte) (info == null ? 0 : 1)).put(new byte[24]);
                    if (info != null) r.put(info);
                    local.send(M_SCAN_RESP, r.array());
                } else if (f[0] == M_JOIN && remote == null && f.length >= 1 + 0x5A) {
                    Joined joined = dialer.join();
                    remote = new Link(joined.socket);
                    ByteBuffer h = le(11 + 33);
                    h.putShort((short) LINK_VERSION).put(f, 1 + 0x50, 2).put((byte) 0);
                    h.put((byte) 2).put(uid, 0, 5);   // a locally administered MAC from this device's Uid
                    h.put(f, 1 + 0x20, 32);
                    remote.send(HELLO, h.array());
                    byte[] a = remote.read();
                    if (a[0] != WELCOME || a.length < 1 + 5 + INFO) {
                        local.send(M_REFUSE, le(4).putInt(1).array());
                        remote.close();
                        remote = null;
                        continue;
                    }
                    ByteBuffer accept = le(9 + INFO);
                    accept.put(a[1]).putLong(System.nanoTime() | 1).put(a, 6, INFO);
                    local.send(M_ACCEPT, accept.array());
                    if (a.length >= 1 + 5 + INFO + 4)
                        udp = HubUdp.open(joined.host, joined.port, joined.spliced,
                                ByteBuffer.wrap(a, 6 + INFO, 4).order(ByteOrder.LITTLE_ENDIAN).getInt(), d -> l.send(M_DGRAM, toDgram(framed(d))));
                    Link r = remote;
                    HubCore.thread(() -> fromRecompHost(r, l));
                } else if (f[0] == M_DGRAM && remote != null && f.length >= 13) {
                    byte[] d = toData(f);
                    if (udp == null || !udp.data(d)) remote.send(DATA, d);
                }
                else if (f[0] == M_LEAVE) {
                    if (remote != null) remote.send(BYE, le(4).putInt(3).array());
                    break;
                }
            }
        } catch (IOException ignored) {
        } finally {
            if (ping != null) ping.interrupt();
            if (udp != null) udp.close();
            if (remote != null) remote.close();
            HubCore.quiet(localSocket);
        }
    }

    private static void fromRecompHost(Link remote, Link local) {
        Thread ping = HubCore.thread(() -> {
            try {
                while (true) { Thread.sleep(8000); remote.send(LINK_PING, new byte[0]); }
            } catch (IOException | InterruptedException ignored) { }
        });
        try {
            remote.s.setSoTimeout(40000);
            while (true) {
                byte[] f = remote.read();
                if (f[0] == DATA && f.length >= 13) local.send(M_DGRAM, toDgram(f));
                else if (f[0] == INFO_FRAME && f.length == 1 + INFO) local.send(M_SYNC, Arrays.copyOfRange(f, 1, f.length));
                else if (f[0] == BYE) break;
            }
        } catch (IOException ignored) { }
        ping.interrupt();
        try { local.send(M_KICK, new byte[] {3}); } catch (IOException ignored) { }   // destroyed by the host
        remote.close();
    }

    // ---- a recomp player in this device's room: we are a co-op station of the local node

    /** A link to the local node, past HELLO and SCAN: scan holds SCAN_RESP (have, build, mods, NetworkInfo) */
    static final class Station {
        Link link;
        byte[] scan;

        byte[] info() { return scan[0] == 0 || scan.length < 25 + INFO ? null : Arrays.copyOfRange(scan, 25, 25 + INFO); }
    }

    static Station station(int port, byte[] uid) throws IOException {
        Socket s = new Socket("127.0.0.1", port);
        s.setTcpNoDelay(true);
        s.setSoTimeout(15000);
        Station st = new Station();
        try {
            st.link = new Link(s);
            ByteBuffer h = le(23);
            h.putInt(MAGIC).putShort((short) 2).put((byte) BRIDGE_PLATFORM).put(uid);
            st.link.send(M_HELLO, h.array());
            st.link.await(M_WELCOME, -1);
            st.link.send(M_SCAN_REQ, new byte[0]);
            st.scan = st.link.await(M_SCAN_RESP, -1);
            return st;
        } catch (IOException e) {
            HubCore.quiet(s);
            throw e;
        }
    }

    static void asStation(Socket remoteSocket, int port, byte[] spliced, String host, int hubPort) {
        Link remote = null;
        Station st = null;
        Thread ping = null;
        HubUdp udp = null;
        try {
            remoteSocket.setSoTimeout(15000);
            remote = new Link(remoteSocket);
            byte[] h = remote.read();
            if (h[0] != HELLO || h.length < 1 + 11 + 33) return;
            if (body(h).getShort() != LINK_VERSION) {
                remote.send(REJECT, le(4).putInt(4).array());
                return;
            }
            byte[] uid = new byte[16];
            System.arraycopy(h, 6, uid, 0, 6);   // its MAC
            st = station(port, uid);
            byte[] info = st.info();
            if (info == null) {
                remote.send(REJECT, le(4).putInt(1).array());
                return;
            }
            if (h[5] != 0) {   // a search only
                remote.send(INFO_FRAME, info);
                return;
            }
            ByteBuffer j = le(0x5A + 24);
            j.put(info, 0, 0x20);
            j.position(0x20);
            j.put(h, 12, 32);
            j.position(0x50);
            j.put(info, 0x68 + 0x2E, 2);   // the host's communication version: the recomp's host does not check it either
            j.position(0x5A);
            j.put(st.scan, 1, 24);         // the host's build and mods
            st.link.send(M_JOIN, j.array());
            st.link.s.setSoTimeout(30000);
            byte[] a = st.link.await(M_ACCEPT, M_REFUSE);
            int node = a[0] & 0xFF;
            byte[] now = Arrays.copyOfRange(a, 9, 9 + INFO);
            int hostAddress = ByteBuffer.wrap(now, 0x68, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            int token = (int) (System.nanoTime() | 1);
            ByteBuffer w = le(5 + INFO + 4);
            w.put((byte) node).putInt((hostAddress & 0xFFFFFF00) | (node + 1)).put(now).putInt(token);
            remote.send(WELCOME, w.array());
            Link r = remote, l = st.link;
            udp = HubUdp.open(host, hubPort, spliced, token, d -> l.send(M_DGRAM, toDgram(framed(d))));
            HubUdp u = udp;
            ping = HubCore.thread(() -> {
                try {
                    for (int i = 1; ; i++) {
                        Thread.sleep(1000);
                        l.send(M_PING, new byte[0]);
                        if (i % 8 == 0) r.send(LINK_PING, new byte[0]);
                    }
                } catch (IOException | InterruptedException ignored) { }
            });
            HubCore.thread(() -> {
                try {
                    while (true) {
                        byte[] f = l.read();
                        if (f[0] == M_DGRAM && f.length >= 13) {
                            byte[] d = toData(f);
                            if (u == null || !u.data(d)) r.send(DATA, d);
                        }
                        else if (f[0] == M_SYNC && f.length == 1 + INFO) r.send(INFO_FRAME, Arrays.copyOfRange(f, 1, f.length));
                        else if (f[0] == M_PING) l.send(M_PONG, new byte[0]);
                        else if (f[0] == M_KICK) { r.send(BYE, le(4).putInt(3).array()); break; }
                    }
                } catch (IOException ignored) { }
                l.close();
                r.close();
            });
            remoteSocket.setSoTimeout(40000);
            while (true) {
                byte[] f = remote.read();
                if (f[0] == DATA && f.length >= 13) l.send(M_DGRAM, toDgram(f));
                else if (f[0] == BYE) { l.send(M_LEAVE, new byte[0]); break; }
            }
        } catch (IOException ignored) {
        } finally {
            if (ping != null) ping.interrupt();
            if (udp != null) udp.close();
            if (st != null) st.link.close();
            HubCore.quiet(remoteSocket);
        }
    }
}
