package dev.peanuts.hub;

import java.io.*;
import java.math.BigInteger;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.*;
import java.util.regex.*;
import javax.net.ssl.*;

/**
 * OpenPak account sign-in, the chain Harbor (openpak/harbor, core/openpak/session.cpp) makes: website token, then on the console
 * server dauth, the BAAS application token, a device account and federation with the account. Plain Java.
 */
final class OpenPak {
    interface Store {
        String get(String key);
        void put(String key, String value);
    }

    static final String SITE = "https://openpak.org";
    private static final String DAUTH = "dauth-lp1.ndas.srv.nintendo.net";
    private static final String AAUTH = "aauth-lp1.ndas.srv.nintendo.net";
    private static final String BAAS = "e0d67c509fb203858ebcb2fe3f88c2aa.baas.nintendo.com";
    private static final String BAAS_CLIENT = "8f849b5d34778d8e", LINK_CLIENT = "6ffd70c434d303c8";
    private static final String JSON = "application/json", FORM = "application/x-www-form-urlencoded";

    private final Store store;
    private final String site;
    int port = 443;   // the console server's (tests change it)
    private String server, nat;
    private byte[] ca;
    private SSLSocketFactory tls;
    private final String session = hex(random(16));

    OpenPak(Store store, String site) { this.store = store; this.site = site; }

    boolean signedIn() { return !store.get("bearer").isEmpty(); }

    void signOut() {
        store.put("bearer", "");
        store.put("nickname", "");
        store.put("friend_code", "");
    }

    /** The website's token; the password is not kept */
    void signIn(String email, String password) throws IOException {
        Reply r = site("POST", "/api/v1/token", null, "{\"email\":" + quote(email) + ",\"password\":" + quote(password) + "}");
        if (r.body.contains("\"two_factor_required\":true") || r.body.contains("\"two_factor_required\": true"))
            throw new IOException("This account uses two-step verification, which this build cannot do yet");
        r.ok("Account sign-in");
        String token = field(r.body, "token");
        if (token.isEmpty()) throw new IOException("Account sign-in: no token in the answer");
        store.put("bearer", token);
    }

    /** Device sign-in and account link; returns the account's nickname. Each failure names its step. */
    String connect() throws Exception {
        connect(null, 0);
        return store.get("nickname");
    }

    /** What a game's start needs */
    static final class Game {
        String idToken, nsaId, server, nat, country, refusal = "";
        byte[] ca;
    }

    /** application is the game's 16-hex title ID (null: account test only), version its title version */
    Game connect(String application, long version) throws Exception {
        if (!signedIn()) throw new IOException("Sign in first");
        profile();
        Reply r = console(DAUTH, "/v8/challenge", null, FORM, "").ok("Device challenge");
        String challenge = field(r.body, "challenge");
        String device = field(console(DAUTH, "/v8/device_auth_tokens", null, JSON,
                "{\"system_version\":\"22.2.0-0.0\",\"fw_revision\":\"0\",\"key_generation\":11,\"challenge\":" + quote(challenge)
                        + ",\"mac\":" + quote(Base64.getEncoder().encodeToString(random(32)))   // the server has no key to check it
                        + ",\"ist\":false,\"token_requests\":[{\"client_id\":\"" + BAAS_CLIENT + "\"}]}").ok("Device token").body, "device_auth_token");
        if (device.isEmpty()) throw new IOException("Device token: none in the answer");
        Game game = new Game();
        String bound = "";   // aauth ties the token to this title; an outdated version is refused
        if (application != null) {
            Reply a = console(AAUTH, "/v5/application_auth_token", device, FORM,
                    form("application_id", application.toLowerCase(Locale.ROOT), "application_version", String.format("%08x", version)));
            bound = field(a.body, "application_auth_token");
            if (bound.isEmpty()) game.refusal = field(a.body, "code").equals("0111") ? "OpenPak only takes the latest version of this game: update to it"
                    : "OpenPak refused the game: HTTP " + a.status + " code " + field(a.body, "code");
        }
        String app = field(console(BAAS, "/1.0.0/application/token", null, FORM,
                form("assertion", device, "grant_type", "urn:ietf:params:oauth:grant-type:token-exchange")).ok("Application token").body, "accessToken");
        String id = store.get("device_id"), pw = store.get("device_password");
        if (id.isEmpty()) {
            String made = console(BAAS, "/1.0.0/users", app, JSON, "{}").ok("Device account").body;
            int at = made.indexOf("\"deviceAccounts\"");
            if (at < 0) throw new IOException("Device account: none in the answer");
            id = field(made.substring(at), "id");
            pw = field(made.substring(at), "password");
            store.put("device_id", id);
            store.put("device_password", pw);
        }
        String link = field(site("POST", "/api/v1/me/switch/link", store.get("bearer"), "{\"client_id\":\"" + LINK_CLIENT + "\"}")
                .ok("Account link").body, "id_token");
        if (link.isEmpty()) throw new IOException("Account link: no token (is the email address verified?)");
        String login = console(BAAS, "/1.0.0/federation", app, FORM, bound.isEmpty() ? form("id", id, "password", pw, "idToken", link)
                : form("id", id, "password", pw, "idToken", link, "appAuthNToken", bound)).ok("Federation").body;
        if (field(login, "idToken").isEmpty()) throw new IOException("Federation: no game token in the answer");
        String name = field(login, "nickname");
        int at = login.indexOf("\"friendCode\"");
        store.put("nickname", name);
        store.put("friend_code", at < 0 ? "" : field(login.substring(at), "id"));
        game.idToken = field(login, "idToken");
        int user = login.indexOf("\"user\":");
        game.nsaId = user < 0 ? "" : field(login.substring(user), "id");
        game.country = field(login, "country");
        game.server = server;
        game.nat = nat;
        game.ca = ca;
        return game;
    }

    /** The console server's address and certificate authority, from openpak.org */
    private void profile() throws Exception {
        String p = site("GET", "/api/v1/network/profile?platform=switch", null, null).ok("Network profile").body;
        int s = p.indexOf("\"server\""), c = p.indexOf("\"ca\"");
        if (s < 0 || c < 0) throw new IOException("Network profile: unexpected answer");
        server = field(p.substring(s), "address");
        nat = field(p, "nncs2-lp1.n.n.srv.nintendo.net");
        if (nat.isEmpty()) nat = server;
        String url = field(p.substring(c), "url"), sha = field(p.substring(c), "sha256");
        byte[] pem = site("GET", url.startsWith(site) ? url.substring(site.length()) : "/api/v1/network/ca.pem", null, null)
                .ok("Certificate").body.getBytes(StandardCharsets.UTF_8);
        if (!hex(MessageDigest.getInstance("SHA-256").digest(pem)).equalsIgnoreCase(sha)) throw new IOException("Certificate: does not match the profile");
        ca = pem;

        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null);
        trust.setCertificateEntry("openpak", CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(pem)));
        TrustManagerFactory tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init(trust);
        KeyStore own = KeyStore.getInstance(KeyStore.getDefaultType());
        own.load(null);
        identity(own);
        KeyManagerFactory km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(own, new char[0]);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(km.getKeyManagers(), tm.getTrustManagers(), null);
        tls = ctx.getSocketFactory();
    }

    // ---- this install's device certificate: self-signed, made once; the server knows the device by it

    private void identity(KeyStore into) throws Exception {
        if (store.get("key").isEmpty() || store.get("cert").isEmpty()) {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            KeyPair k = g.generateKeyPair();
            store.put("key", Base64.getEncoder().encodeToString(k.getPrivate().getEncoded()));
            store.put("cert", Base64.getEncoder().encodeToString(selfSigned(k)));
        }
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(store.get("key"))));
        Certificate cert = CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(Base64.getDecoder().decode(store.get("cert"))));
        into.setKeyEntry("device", key, new char[0], new Certificate[] {cert});
    }

    static byte[] selfSigned(KeyPair k) throws Exception {
        byte[] algorithm = der(0x30, der(6, new byte[] {0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 1, 1, 11}), der(5));
        byte[] name = der(0x30, der(0x31, der(0x30, der(6, new byte[] {0x55, 4, 3}), der(0x0C, "OpenPak Peanuts device".getBytes(StandardCharsets.UTF_8)))));
        byte[] validity = der(0x30, der(0x17, "260101000000Z".getBytes()), der(0x17, "360101000000Z".getBytes()));
        byte[] body = der(0x30, der(0xA0, der(2, new byte[] {2})), der(2, new byte[] {1}), algorithm, name, validity, name, k.getPublic().getEncoded());
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(k.getPrivate());
        s.update(body);
        return der(0x30, body, algorithm, der(3, new byte[] {0}, s.sign()));
    }

    private static byte[] der(int tag, byte[]... parts) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (byte[] p : parts) body.write(p, 0, p.length);
        int n = body.size();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        if (n < 128) out.write(n);
        else if (n < 256) { out.write(0x81); out.write(n); }
        else { out.write(0x82); out.write(n >> 8); out.write(n); }
        out.write(body.toByteArray(), 0, n);
        return out.toByteArray();
    }

    // ---- HTTP

    static final class Reply {
        final int status;
        final String body;

        Reply(int status, String body) { this.status = status; this.body = body; }

        Reply ok(String step) throws IOException {
            if (status / 100 == 2) return this;
            String why = field(body, "detail");
            if (why.isEmpty()) why = field(body, "error");
            if (why.isEmpty()) why = field(body, "message");
            throw new IOException(step + " refused: HTTP " + status + (why.isEmpty() ? "" : " " + why));
        }
    }

    /** openpak.org itself: the phone's own certificate store */
    private Reply site(String method, String path, String bearer, String json) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(site + path).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod(method);
        c.setRequestProperty("Accept", JSON);
        c.setRequestProperty("User-Agent", "PeanutsHub");
        if (bearer != null) c.setRequestProperty("Authorization", "Bearer " + bearer);
        try {
            if (json != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", JSON);
                c.getOutputStream().write(json.getBytes(StandardCharsets.UTF_8));
            }
            int status = c.getResponseCode();
            InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
            return new Reply(status, in == null ? "" : new String(all(in), StandardCharsets.UTF_8));
        } finally {
            c.disconnect();
        }
    }

    /** A console host: the Nintendo name in SNI and Host, the socket to OpenPak's server, its CA only */
    private Reply console(String host, String path, String bearer, String type, String body) throws IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        Socket raw = new Socket();
        try {
            raw.connect(new InetSocketAddress(server, port), 10000);
            raw.setSoTimeout(15000);
            try (SSLSocket s = (SSLSocket) tls.createSocket(raw, host, port, true)) {
                SSLParameters p = s.getSSLParameters();
                p.setEndpointIdentificationAlgorithm("HTTPS");
                s.setSSLParameters(p);
                String head = "POST " + path + " HTTP/1.1\r\nHost: " + host + "\r\nAccept: " + JSON + "\r\nContent-Type: " + type
                        + "\r\nContent-Length: " + data.length + "\r\nConnection: close\r\nUser-Agent: PeanutsHub\r\n"
                        + (bearer == null ? "" : "Authorization: Bearer " + bearer + "\r\n")
                        + (host.equals(DAUTH) ? "X-OpenPak-Console-Session: " + session + "\r\n" : "") + "\r\n";
                OutputStream out = s.getOutputStream();
                out.write(head.getBytes(StandardCharsets.UTF_8));
                out.write(data);
                out.flush();
                return parse(new BufferedInputStream(s.getInputStream()));
            }
        } finally {
            raw.close();
        }
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int c; (c = in.read()) >= 0 && c != '\n' && b.size() < 8192; ) if (c != '\r') b.write(c);
        return b.toString("UTF-8");
    }

    private static Reply parse(InputStream in) throws IOException {
        String[] first = line(in).split(" ");
        if (first.length < 2) throw new IOException("The console server did not answer");
        int status = Integer.parseInt(first[1]), length = -1;
        boolean chunked = false;
        for (String h; !(h = line(in)).isEmpty(); ) {
            String l = h.toLowerCase(Locale.ROOT);
            if (l.startsWith("content-length:")) length = Integer.parseInt(l.substring(15).trim());
            if (l.startsWith("transfer-encoding:") && l.contains("chunked")) chunked = true;
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        if (chunked) {
            for (int n; (n = Integer.parseInt(line(in).split(";")[0].trim(), 16)) > 0 && body.size() < 1 << 20; line(in)) body.write(exactly(in, n));
        } else body.write(length < 0 ? all(in) : exactly(in, Math.min(length, 1 << 20)));
        return new Reply(status, body.toString("UTF-8"));
    }

    private static byte[] exactly(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        new DataInputStream(in).readFully(b);
        return b;
    }

    private static byte[] all(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        for (int n; (n = in.read(b)) > 0 && out.size() < 1 << 20; ) out.write(b, 0, n);
        return out.toByteArray();
    }

    // ---- small helpers (org.json is Android's only)

    /** The first string value of a name in JSON text */
    static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(json);
        return m.find() ? m.group(1).replace("\\/", "/").replace("\\\"", "\"").replace("\\\\", "\\") : "";
    }

    private static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 32) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    private static String form(String... pairs) throws UnsupportedEncodingException {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < pairs.length; i += 2)
            b.append(i == 0 ? "" : "&").append(pairs[i]).append('=').append(URLEncoder.encode(pairs[i + 1], "UTF-8"));
        return b.toString();
    }

    private static byte[] random(int n) {
        byte[] b = new byte[n];
        new SecureRandom().nextBytes(b);
        return b;
    }

    private static String hex(byte[] b) { return String.format("%0" + 2 * b.length + "x", new BigInteger(1, b)); }
}
