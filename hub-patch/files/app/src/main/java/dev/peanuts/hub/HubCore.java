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
    static final int HUBS = 16, HOSTED = 17, INCOMING = 18, SPLICED = 19, HUBS4 = 21;

    private final String host;
    private final int port;
    private final byte[] room;
    private final Chat chat;
    private final Map<Long, ServerSocket> proxies = new LinkedHashMap<>();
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

    private byte[] request(byte[] extra) {
        ByteBuffer b = le(24 + extra.length);
        b.put("MHGS".getBytes(StandardCharsets.US_ASCII)).putShort((short) 1).putShort((short) PROTO).put(room).put(extra);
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
        StringBuilder out = new StringBuilder();
        synchronized (proxies) {
            for (Iterator<Map.Entry<Long, ServerSocket>> it = proxies.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<Long, ServerSocket> e = it.next();
                if (!ids.contains(e.getKey())) { quiet(e.getValue()); it.remove(); }
            }
            for (long id : ids) {
                ServerSocket ss = proxies.get(id);
                if (ss == null) {
                    if (closed) break;
                    ss = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
                    proxies.put(id, ss);
                    ServerSocket l = ss;
                    thread(() -> accept(l, id));
                }
                out.append("hub-").append(Long.toHexString(id)).append("\t127.0.0.1\t").append(ss.getLocalPort()).append('\n');
            }
        }
        return out.toString();
    }

    public void stopLooking() {
        synchronized (proxies) {
            for (ServerSocket s : proxies.values()) quiet(s);
            proxies.clear();
        }
    }

    private void accept(ServerSocket listener, long id) {
        while (!closed && !listener.isClosed()) {
            try {
                Socket local = listener.accept();
                thread(() -> {
                    Socket remote = null;
                    try {
                        remote = dial();
                        send(remote, JOIN, request(u64(id)));
                        if (read(new DataInputStream(remote.getInputStream()))[0] != SPLICED) throw new IOException("room gone or full");
                        new Tunnel(local, remote, false).start();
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
            if (read(new DataInputStream(remote.getInputStream()))[0] != SPLICED) throw new IOException("not spliced");
            local = new Socket("127.0.0.1", localPort);
            local.setTcpNoDelay(true);
            new Tunnel(local, remote, true).start();
        } catch (IOException e) {
            quiet(remote);
            quiet(local);
        }
    }

    /** Whether the hub server lists this device's room now */
    public boolean listed() { return control != null; }

    /** How many of this game's rooms the last search found */
    public int rooms() { synchronized (proxies) { return proxies.size(); } }

    // ---- the tunnel and chat

    private final class Tunnel {
        final Socket local, remote;
        final boolean isHost;

        Tunnel(Socket local, Socket remote, boolean isHost) { this.local = local; this.remote = remote; this.isHost = isHost; }

        void start() throws IOException {
            remote.setSoTimeout(60000);
            tunnels.add(this);
            thread(() -> {
                try {
                    InputStream in = local.getInputStream();
                    byte[] b = new byte[16384];
                    for (int n; (n = in.read(b)) > 0; ) chunk(0, b, n);
                } catch (IOException ignored) { }
                close();
            });
            thread(() -> {
                try {
                    DataInputStream in = new DataInputStream(remote.getInputStream());
                    OutputStream out = local.getOutputStream();
                    while (true) {
                        int type = in.readUnsignedByte();
                        byte[] d = new byte[in.readUnsignedShort()];
                        in.readFully(d);
                        if (type == 0) out.write(d);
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

    private static Thread thread(Runnable r) {
        Thread t = new Thread(r, "pn-hub");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static void quiet(Closeable c) {
        if (c != null) try { c.close(); } catch (IOException ignored) { }
    }
}
