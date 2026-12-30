package dev.peanuts.hub;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Game packets through the hub server's UDP relay, as mhrise-recomp does it: "MHGR" pair secret, which the server takes off, then
 * "MHRU" u32 token, u8 kind (0 data, 1 hello with "I hear you"). Used only while both ends hear each other; else TCP carries the packet.
 */
final class HubUdp {
    interface Sink { void data(byte[] body) throws IOException; }

    private static final int MAX = 1312;   // a DATA header and 1300 game bytes
    private final DatagramSocket socket;
    private final byte[] relay;   // u32 pair, u64 secret, as SPLICED gave them
    private final int token;
    private volatile long heard, heardByPeer;

    /** null when the server gave no relay pair: the link stays on TCP */
    static HubUdp open(String host, int port, byte[] spliced, int token, Sink sink) {
        if (spliced.length < 13 || ByteBuffer.wrap(spliced, 1, 4).getInt() == 0) return null;
        try {
            return new HubUdp(host, port, spliced, token, sink);
        } catch (IOException e) {
            return null;
        }
    }

    private HubUdp(String host, int port, byte[] spliced, int token, Sink sink) throws IOException {
        this.relay = java.util.Arrays.copyOfRange(spliced, 1, 13);
        this.token = token;
        socket = new DatagramSocket();
        socket.connect(new InetSocketAddress(host, port));
        HubCore.thread(() -> {
            try {
                while (!socket.isClosed()) {
                    send(1, new byte[] {(byte) (System.currentTimeMillis() - heard < 6000 ? 1 : 0)});
                    Thread.sleep(2000);
                }
            } catch (InterruptedException ignored) { }
        });
        HubCore.thread(() -> {
            byte[] b = new byte[65536];
            while (!socket.isClosed()) {
                try {
                    DatagramPacket p = new DatagramPacket(b, b.length);
                    socket.receive(p);
                    ByteBuffer d = ByteBuffer.wrap(b, 0, p.getLength()).order(ByteOrder.LITTLE_ENDIAN);
                    if (p.getLength() < 10 || b[0] != 'M' || b[1] != 'H' || b[2] != 'R' || b[3] != 'U' || d.getInt(4) != token) continue;
                    heard = System.currentTimeMillis();
                    if (b[8] == 1) { if (b[9] != 0) heardByPeer = heard; }
                    else sink.data(java.util.Arrays.copyOfRange(b, 9, p.getLength()));
                } catch (IOException e) {
                    if (socket.isClosed()) return;
                }
            }
        });
    }

    private boolean send(int kind, byte[] body) {
        ByteBuffer d = ByteBuffer.allocate(25 + body.length).order(ByteOrder.LITTLE_ENDIAN);
        d.put(new byte[] {'M', 'H', 'G', 'R'}).put(relay).put(new byte[] {'M', 'H', 'R', 'U'}).putInt(token).put((byte) kind).put(body);
        try {
            socket.send(new DatagramPacket(d.array(), d.capacity()));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** True when the packet went by UDP; false: send it down the TCP link */
    boolean data(byte[] body) {
        long now = System.currentTimeMillis();
        return body.length <= MAX && now - heard < 6000 && now - heardByPeer < 6000 && send(0, body);
    }

    void close() { socket.close(); }
}
