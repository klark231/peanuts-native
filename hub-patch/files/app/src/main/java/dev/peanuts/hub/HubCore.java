package dev.peanuts.hub;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Hub server client (MHGU/GE3 "MHGS" protocol) bridging Peanuts Co-op, which only sees 127.0.0.1.
 * Games are told apart by the server's 16-byte room: SHA-256(title ID, key). Plain Java.
 * Between two Peanuts devices the spliced stream is chunked: u8 type (0 game, 1 chat), u16 length, data.
 */
public final class HubCore {
    public interface Chat { void line(String s); }

    static final int PROTO = 0x50, DEFAULT_PORT = 39510, INFO = 0x480, MAX_PROXIES = 8;
    static final int LIST = 1, HOST = 2, ATTACH = 3, JOIN = 4, UPDATE = 5, PING = 6;
    static final int HUBS = 16, HOSTED = 17, INCOMING = 18, SPLICED = 19, ERROR = 20, HUBS4 = 21, ERR_VERSION = 4;

    private final String host;
    private final int port;
    private final byte[] room, recompRoom;
    private final boolean recomp;   // MH Rise: also list and find the recompilation's lobbies
    private final Map<Long, byte[]> recompInfo = new java.util.concurrent.ConcurrentHashMap<>();
    private Thread recompHosting;
    private final Map<Long, Integer> recompProtocol = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile Socket recompControl;
    private volatile boolean recompCode;
    private final Chat chat;
    private final Map<String, ServerSocket> proxies = new LinkedHashMap<>();
    private final List<Tunnel> tunnels = new CopyOnWriteArrayList<>();
    private volatile boolean closed;

    private Thread hosting;
    private volatile Socket control;
    private volatile int localPort, count = 1, max = 8;

    public HubCore(String server, String titleId, String key, Chat chat) {
        String s = server.trim().replaceFirst("^[a-z]+://", "").replaceFirst("/.*$", "");
        int c = s.lastIndexOf(':'), p = DEFAULT_PORT;
        if (c > 0) {
            try { p = Integer.parseInt(s.substring(c + 1)); } catch (NumberFormatException ignored) { }
            s = s.substring(0, c);
        }
        this.host = s;
        this.port = p;
        this.room = room(titleId, key);
        this.chat = chat;
        this.recomp = titleId.equalsIgnoreCase(HubRecomp.TITLE);
        this.recompRoom = HubRecomp.room(key);
    }

    static byte[] room(String titleId, String key) {
        try {
            String id = "peanuts-hub/1\n" + titleId.toUpperCase(Locale.ROOT) + "\n" + key.trim();
            return Arrays.copyOf(MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8)), 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- protocol

    private static ByteBuffer le(int n) { return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN); }

    private static void send(Socket s, int type, byte[] body) throws IOException {
        ByteBuffer b = le(5 + body.length);
        b.putInt(body.length + 1).put((byte) type).put(body);
        synchronized (s) { s.getOutputStream().write(b.array()); }
    }

    /** A server frame: [0] is the type, the rest the payload. */
    private static byte[] read(DataInputStream in) throws IOException {
        int n = Integer.reverseBytes(in.readInt());
        if (n < 1 || n > 1 << 17) throw new IOException("bad frame");
        byte[] p = new byte[n];
        in.readFully(p);
        return p;
    }

    private Socket dial() throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), 4000);
            s.setTcpNoDelay(true);
            s.setSoTimeout(15000);
            return s;
        } catch (IOException e) {
            s.close();
            throw e;
        }
    }

    private byte[] request(byte[] extra) { return request(PROTO, room, extra); }

    private static byte[] request(int protocol, byte[] room, byte[] extra) {
        ByteBuffer b = le(24 + extra.length);
        b.put("MHGS".getBytes(StandardCharsets.US_ASCII)).putShort((short) 1).putShort((short) protocol).put(room).put(extra);
        return b.array();
    }

    private static byte[] u64(long v) { return le(8).putLong(v).array(); }

    // ---- looking for rooms

    /** Lists this game's rooms; returns the node's host lines ("name\t127.0.0.1\tport"). Blocks. */
    public String look() throws IOException {
        List<Long> ids = new ArrayList<>();
        try (Socket s = dial()) {
            send(s, LIST, request(new byte[0]));
            byte[] p = read(new DataInputStream(s.getInputStream()));
            if (p[0] != HUBS && p[0] != HUBS4) throw new IOException("hub server refused the search");
            ByteBuffer b = ByteBuffer.wrap(p, 1, p.length - 1).order(ByteOrder.LITTLE_ENDIAN);
            int n = b.getInt(), skip = (p[0] == HUBS4 ? 10 : 0) + INFO;
            for (int i = 0; i < n && b.remaining() >= 8 + skip && ids.size() < MAX_PROXIES; i++) {
                ids.add(b.getLong());
                b.position(b.position() + skip);
            }
        }
        List<String> names = new ArrayList<>();
        for (long id : ids) names.add(Long.toHexString(id));
        if (recomp) names.addAll(lookRecomp());
        StringBuilder out = new StringBuilder();
        synchronized (proxies) {
            for (Iterator<Map.Entry<String, ServerSocket>> it = proxies.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, ServerSocket> e = it.next();
                if (!names.contains(e.getKey())) { quiet(e.getValue()); it.remove(); }
            }
            for (String name : names) {
                ServerSocket ss = proxies.get(name);
                if (ss == null) {
                    if (closed) break;
                    ss = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
                    proxies.put(name, ss);
                    ServerSocket l = ss;
                    thread(() -> accept(l, name));
                }
                out.append("hub-").append(name).append("\t127.0.0.1\t").append(ss.getLocalPort()).append('\n');
            }
        }
        return out.toString();
    }

    /** The recompilation's lobbies, named "r<id>", under its link protocol and the short one it falls back to; keeps each NetworkInfo */
    private List<String> lookRecomp() throws IOException {
        List<String> names = new ArrayList<>();
        for (int protocol : new int[] {HubRecomp.PROTO, HubRecomp.PROTO_HUB}) {
            try (Socket s = dial()) {
                send(s, LIST, request(protocol, recompRoom, new byte[0]));
                byte[] p = read(new DataInputStream(s.getInputStream()));
                if (p[0] != HUBS && p[0] != HUBS4) continue;
                ByteBuffer b = ByteBuffer.wrap(p, 1, p.length - 1).order(ByteOrder.LITTLE_ENDIAN);
                int n = b.getInt(), extra = p[0] == HUBS4 ? 10 : 0;
                for (int i = 0; i < n && b.remaining() >= 8 + extra + INFO && names.size() < MAX_PROXIES; i++) {
                    long id = b.getLong();
                    b.position(b.position() + extra);
                    byte[] info = new byte[INFO];
                    b.get(info);
                    recompInfo.put(id, info);
                    recompProtocol.put(id, protocol);
                    names.add("r" + Long.toHexString(id));
                }
            }
        }
        return names;
    }

    public void stopLooking() {
        synchronized (proxies) {
            for (ServerSocket s : proxies.values()) quiet(s);
            proxies.clear();
        }
    }

    private void accept(ServerSocket listener, String name) {
        boolean theirs = name.startsWith("r");
        long id = Long.parseUnsignedLong(theirs ? name.substring(1) : name, 16);
        while (!closed && !listener.isClosed()) {
            try {
                Socket local = listener.accept();
                if (theirs) {
                    thread(() -> HubRecomp.asHost(local, () -> recompInfo.get(id), () -> {
                        Socket r = dial();
                        send(r, JOIN, request(recompProtocol.getOrDefault(id, HubRecomp.PROTO), recompRoom, u64(id)));
                        byte[] spliced = read(new DataInputStream(r.getInputStream()));
                        if (spliced[0] != SPLICED) { r.close(); throw new IOException("room gone or full"); }
                        return new HubRecomp.Joined(r, spliced, host, port);
                    }));
                    continue;
                }
                thread(() -> {
                    Socket remote = null;
                    try {
                        remote = dial();
                        send(remote, JOIN, request(u64(id)));
                        byte[] spliced = read(new DataInputStream(remote.getInputStream()));
                        if (spliced[0] != SPLICED) throw new IOException("room gone or full");
                        new Tunnel(local, remote, false).start(spliced);
                    } catch (IOException e) {
                        quiet(local);
                        quiet(remote);
                    }
                });
            } catch (IOException e) {
                return;
            }
        }
    }

    // ---- hosting

    /** Keeps this device's room listed while the game hosts; call about once a second. */
    public synchronized void host(int gamePort, int players, int maxPlayers) {
        int m = Math.max(1, Math.min(8, maxPlayers)), n = Math.max(1, Math.min(m, players));
        boolean changed = n != count || m != max;
        localPort = gamePort;
        count = n;
        max = m;
        if (hosting == null) {
            hosting = thread(this::serve);
            if (recomp) recompHosting = thread(this::serveRecomp);
        } else if (changed && control != null) {
            Socket c = control;
            thread(() -> { try { send(c, UPDATE, info()); } catch (IOException e) { quiet(c); } });
        }
    }

    public synchronized void unhost() {
        if (hosting == null) return;
        hosting.interrupt();
        hosting = null;
        quiet(control);
        control = null;
        if (recompHosting != null) recompHosting.interrupt();
        recompHosting = null;
        quiet(recompControl);
        recompControl = null;
    }

    /** The smallest NetworkInfo the server lists; joiners read the real one from the game through the tunnel. */
    private byte[] info() {
        byte[] i = new byte[INFO];
        i[0x4B] = 2;
        i[0x66] = (byte) max;
        i[0x67] = (byte) count;
        return i;
    }

    private void serve() {
        Thread me = Thread.currentThread();
        while (!closed && !me.isInterrupted()) {
            Socket s = null;
            try {
                s = dial();
                s.setSoTimeout(60000);
                send(s, HOST, request(info()));
                DataInputStream in = new DataInputStream(s.getInputStream());
                if (read(in)[0] != HOSTED) throw new IOException("not hosted");
                synchronized (this) {
                    if (hosting != me) { quiet(s); return; }
                    control = s;
                }
                while (true) {
                    byte[] p = read(in);
                    if (p[0] == PING) send(s, PING, new byte[0]);
                    else if (p[0] == INCOMING && p.length >= 9) {
                        long ticket = ByteBuffer.wrap(p, 1, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
                        thread(() -> attach(ticket));
                    }
                }
            } catch (IOException e) {
                quiet(s);
                try { Thread.sleep(5000); } catch (InterruptedException x) { return; }
            }
        }
    }

    private void attach(long ticket) {
        Socket remote = null, local = null;
        try {
            remote = dial();
            send(remote, ATTACH, request(u64(ticket)));
            byte[] spliced = read(new DataInputStream(remote.getInputStream()));
            if (spliced[0] != SPLICED) throw new IOException("not spliced");
            local = new Socket("127.0.0.1", localPort);
            local.setTcpNoDelay(true);
            new Tunnel(local, remote, true).start(spliced);
        } catch (IOException e) {
            quiet(remote);
            quiet(local);
        }
    }

    /** Whether the hub server lists this device's room now */
    public boolean listed() { return control != null; }

    /** How many of this game's rooms the last search found */
    public int rooms() { synchronized (proxies) { return proxies.size(); } }

    // ---- the same room listed for the recompilation's players

    private void serveRecomp() {
        Thread me = Thread.currentThread();
        byte[] uid = new byte[16];
        uid[0] = 0x71;
        int protocol = HubRecomp.PROTO;
        while (!closed && !me.isInterrupted()) {
            Socket s = null;
            try {
                HubRecomp.Station q = HubRecomp.station(localPort, uid);   // the game's own NetworkInfo, which their search shows
                q.link.close();
                byte[] info = q.info();
                if (info == null) throw new IOException("no room yet");
                s = dial();
                s.setSoTimeout(60000);
                send(s, HOST, request(protocol, recompRoom,
                        protocol == HubRecomp.PROTO ? info : Arrays.copyOf(info, INFO + 8)));   // the short one may carry a session code: none
                DataInputStream in = new DataInputStream(s.getInputStream());
                byte[] answer = read(in);
                if (answer[0] != HOSTED) {
                    if (answer[0] == ERROR && answer.length >= 5 && answer[1] == ERR_VERSION) protocol = HubRecomp.PROTO_HUB;
                    throw new IOException("not hosted");
                }
                synchronized (this) {
                    if (recompHosting != me) { quiet(s); return; }
                    recompControl = s;
                    recompCode = protocol != HubRecomp.PROTO;
                }
                Socket c = s;
                Thread updates = thread(() -> {
                    byte[] last = info;
                    while (!c.isClosed()) {
                        try {
                            Thread.sleep(3000);
                            HubRecomp.Station n = HubRecomp.station(localPort, uid);
                            n.link.close();
                            byte[] now = n.info();
                            if (now != null && !Arrays.equals(now, last)) {
                                last = now;
                                send(c, UPDATE, c == recompControl && recompCode ? Arrays.copyOf(now, INFO + 8) : now);
                            }
                        } catch (IOException ignored) {
                        } catch (InterruptedException e) { return; }
                    }
                });
                try {
                    while (true) {
                        byte[] p = read(in);
                        if (p[0] == PING) send(s, PING, new byte[0]);
                        else if (p[0] == INCOMING && p.length >= 9) {
                            long ticket = ByteBuffer.wrap(p, 1, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
                            thread(() -> {
                                try {
                                    Socket r = dial();
                                    send(r, ATTACH, request(recompCode ? HubRecomp.PROTO_HUB : HubRecomp.PROTO, recompRoom, u64(ticket)));
                                    byte[] spliced = read(new DataInputStream(r.getInputStream()));
                                    if (spliced[0] != SPLICED) r.close();
                                    else HubRecomp.asStation(r, localPort, spliced, host, port);
                                } catch (IOException ignored) { }
                            });
                        }
                    }
                } finally {
                    updates.interrupt();
                }
            } catch (IOException e) {
                quiet(s);
                try { Thread.sleep(3000); } catch (InterruptedException x) { return; }
            }
        }
    }

    // ---- the tunnel and chat

    private final class Tunnel {
        final Socket local, remote;
        final boolean isHost;

        Tunnel(Socket local, Socket remote, boolean isHost) { this.local = local; this.remote = remote; this.isHost = isHost; }

        HubUdp udp;

        void start(byte[] spliced) throws IOException {
            remote.setSoTimeout(60000);
            tunnels.add(this);
            OutputStream out = local.getOutputStream();
            // one co-op frame per chunk, so a game packet that came by UDP goes in between two of them
            udp = HubUdp.open(host, port, spliced, spliced.length >= 5 ? ByteBuffer.wrap(spliced, 1, 4).getInt() : 0,
                    d -> { synchronized (out) { out.write(d); } });
            thread(() -> {
                try {
                    DataInputStream in = new DataInputStream(local.getInputStream());
                    while (true) {
                        int head = in.readInt(), n = Integer.reverseBytes(head);
                        if (n < 1 || n > 0x4000) break;
                        byte[] f = new byte[4 + n];
                        ByteBuffer.wrap(f).putInt(head);
                        in.readFully(f, 4, n);
                        if (f[4] != HubRecomp.M_DGRAM || udp == null || !udp.data(f)) chunk(0, f, f.length);
                    }
                } catch (IOException ignored) { }
                close();
            });
            thread(() -> {
                try {
                    DataInputStream in = new DataInputStream(remote.getInputStream());
                    while (true) {
                        int type = in.readUnsignedByte();
                        byte[] d = new byte[in.readUnsignedShort()];
                        in.readFully(d);
                        if (type == 0) synchronized (out) { out.write(d); }
                        else if (type == 1 && d.length <= 1024) {
                            chat.line(new String(d, StandardCharsets.UTF_8));
                            if (isHost) relay(this, d);
                        }
                    }
                } catch (IOException ignored) { }
                close();
            });
        }

        void chunk(int type, byte[] d, int n) throws IOException {
            byte[] f = new byte[3 + n];
            f[0] = (byte) type;
            f[1] = (byte) (n >> 8);
            f[2] = (byte) n;
            System.arraycopy(d, 0, f, 3, n);
            synchronized (this) { remote.getOutputStream().write(f); }
        }

        void close() {
            tunnels.remove(this);
            if (udp != null) udp.close();
            quiet(local);
            quiet(remote);
        }
    }

    private void relay(Tunnel from, byte[] d) {
        for (Tunnel t : tunnels)
            if (t != from) try { t.chunk(1, d, d.length); } catch (IOException e) { t.close(); }
    }

    /** Sends one chat line to the room (the host passes it on). Blocks; not for the UI thread. */
    public void say(String line) {
        if (line.length() > 240) line = line.substring(0, 240);
        chat.line(line);
        relay(null, line.getBytes(StandardCharsets.UTF_8));
    }

    public void close() {
        closed = true;
        unhost();
        stopLooking();
        for (Tunnel t : tunnels) t.close();
    }

    static Thread thread(Runnable r) {
        Thread t = new Thread(r, "pn-hub");
        t.setDaemon(true);
        t.start();
        return t;
    }

    static void quiet(Closeable c) {
        if (c != null) try { c.close(); } catch (IOException ignored) { }
    }
}
