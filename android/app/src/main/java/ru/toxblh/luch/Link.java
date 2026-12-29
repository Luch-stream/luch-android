// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;

/**
 * This phone's control connection to a receiver, as a sender (PROTOCOL.md 3, 3a): TLS with this phone's own
 * certificate when the receiver has a TLS port, paired once with the code the TV shows and pinned from then on, so a
 * paired phone is let in without a question on the TV; the plain port, asked about on the TV every time, only for a
 * receiver without TLS that was never paired. A paired receiver is never reached over the plain port: no TLS where
 * there was TLS is another device under its name. The protocol part is plain Java over any socket (JVM tests play
 * the receiver); {@link #open} is the Android part.
 */
final class Link implements TvLink {
    /** The sender's key in the keystore, apart from the receiver's own. */
    static final String ALIAS = "luch-sender";
    /** How long a plain connection waits for its Allow on the TV (the TV asks for 60 s). */
    static final long ALLOW_WAIT_MS = 65_000;
    /** How long a pairing may wait for the person: the Allow (60 s), then the code (2 min). */
    private static final long PAIR_WAIT_MS = 190_000;
    private static final long ANSWER_MS = 8_000;
    /** How long a show whose screen did not come up waits on the TV (a minute), and a little more. */
    static final long SCREEN_WAIT_MS = 70_000;

    /** What a connection needs from the person. */
    interface Ui {
        /** The TV asks its person first: a plain connection's Allow, or a pairing's Allow while something plays. */
        void allowOnTv();

        /** The six digits the TV shows, typed on this phone; null when the person gave up. */
        String code() throws InterruptedException;

        /**
         * The code an AirPlay TV shows after it was asked to (4 to 8 digits, cleaned by AirPlayCodes), or its AirPlay
         * password when {@code password}; null when the person gave up. {@code hint}: the digits the field hints at
         * (null: "Code from the TV"); {@code why}: why it is asked again ({@link AirPlayPlay#wrongAt},
         * {@link AirPlayPlay#FORGOTTEN}), else null.
         */
        default String airPlayCode(String tvName, boolean password, Integer hint, String why) throws InterruptedException {
            return null;
        }

        /**
         * {@link #airPlayCode(String, boolean, Integer, String)} while the TV still refuses tries for {@code waitMs}
         * (HomeKit's backoff at pair-setup M2, {@link AirPlayPlay#WAIT}, {@link AirPlayPlay#EARLY}): the code on its
         * screen stays the one to type, the field stays open and counts the wait down. 0: no wait.
         */
        default String airPlayCode(String tvName, boolean password, Integer hint, String why, long waitMs)
                throws InterruptedException {
            return airPlayCode(tvName, password, hint, why);
        }

        /**
         * An AirPlay TV's code asked for by another show is still on its screen, waiting to be typed: nothing new goes
         * to the TV (a new try would put another code there), the same code is asked for again (its window back), and
         * this show waits for that pairing (AirPlayGate, LUCH-6K).
         */
        default void airPlayCodeWaits(String tvName) {
        }

        /**
         * The 8 digits a Miracast sink on the network shows (MS-MICE's PIN), typed here; null when the person gave
         * up. {@code wrong}: the last one typed was wrong, and the TV shows a new one now.
         */
        default String micePin(String tvName, boolean wrong) throws InterruptedException {
            return null;
        }

        /** The other show's pairing is over ({@link #airPlayCodeWaits} before): this one connects now. */
        default void airPlayTryGoes(String tvName) {
        }

        /**
         * The TV did not bring its screen up ({@code screen_not_shown}, PROTOCOL.md 4): the show waits there a minute
         * for its person to open Luch; the request goes on waiting for the late ready.
         */
        default void screenNotShown() {
        }
    }

    /** The receivers' pinned certificates, by receiver id: SHA-256 of the DER, in hex. */
    interface Pins {
        String get(String receiverId);

        void put(String receiverId, String fingerprint);
    }

    /** The receiver (or the person) said no; {@code reason} as in pair_refused, or "not_allowed", "other_device". */
    static final class Refused extends IOException {
        final String reason;
        final int retryS;

        Refused(String reason, String detail, int retryS) {
            super(detail == null || detail.isEmpty() ? reason : detail);
            this.reason = reason;
            this.retryS = retryS;
        }
    }

    /** The receiver answered a request with an error. */
    static final class Failure extends IOException {
        final String code;
        /** The receiver's own words, null when it said none. */
        final String detail;

        /** The receiver's error as it came (its {@code why} and {@code format}: a TV that cannot decode, 4b); may be null. */
        final JSONObject said;

        Failure(String code, String detail) {
            this(code, detail, null);
        }

        Failure(JSONObject m) {
            this(m.optString("code"), m.optString("detail"), m);
        }

        Failure(String code, String detail, JSONObject said) {
            super(detail == null || detail.isEmpty() ? code : code + ": " + detail);
            this.code = code;
            this.detail = detail == null || detail.isEmpty() ? null : detail;
            this.said = said;
        }

        /** The codec the TV said it cannot decode ({@code "why":"cannot_decode"}), else null. */
        String cannotDecode() {
            return said != null && "cannot_decode".equals(said.optString("why")) ? Convert.failedCodec(said) : null;
        }
    }

    final boolean secure;
    final byte[] ownFp, peerFp;
    private final Socket socket;
    private final BufferedReader in;
    private final OutputStream out;
    private final ArrayDeque<JSONObject> held = new ArrayDeque<>();
    /** The receiver's welcome; whether it let this connection in (paired, or a request of a plain one answered). */
    volatile JSONObject welcome;
    volatile boolean letIn;
    /** Whether this connection paired just now (the person typed the code). */
    boolean pairedNow;
    /** Whether {@link #next} returns pongs too: for a sender that pings to measure the round trip. */
    volatile boolean passPongs;

    /** Over {@code s}; {@code peerFp} is the receiver's certificate as seen in the TLS handshake, null on the plain port. */
    Link(Socket s, byte[] ownFp, byte[] peerFp) throws IOException {
        this.socket = s;
        this.secure = peerFp != null;
        this.ownFp = ownFp;
        this.peerFp = peerFp;
        s.setTcpNoDelay(true);
        out = s.getOutputStream();
        in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
    }

    /**
     * Says {@code hello} (its t, id, name, app and want; v and pair are set here) and goes through the pairing when the
     * receiver asks for it; returns the welcome. {@code receiverId}: whose pin this connection is held to.
     */
    @Override
    public JSONObject hello(JSONObject hello, String receiverId, Pins pins, Ui ui)
            throws IOException, JSONException, InterruptedException {
        String pinned = pins.get(receiverId);
        if (!secure && pinned != null) {
            throw new Refused("other_device", "this TV was paired, and now it has no encryption: another device?", 0);
        }
        if (secure && pinned != null && !pinned.equals(Pairing.hex(peerFp))) {
            throw new Refused("other_device", "not the certificate this TV was paired with: another device?", 0);
        }
        hello.put("v", secure ? Luch.VERSION_TLS : Luch.VERSION);
        if (secure && pinned == null) hello.put("pair", true);
        send(hello);
        long wait = ANSWER_MS;
        while (true) {
            JSONObject m = next(wait);
            switch (m.optString("t")) {
                case "welcome":
                    welcome = m;
                    if (secure) {
                        letIn = true;
                        if (pairedNow) {
                            pins.put(receiverId, Pairing.hex(peerFp));
                            String id = m.optString("id", receiverId);
                            if (!id.equals(receiverId)) pins.put(id, Pairing.hex(peerFp));
                        }
                    }
                    return m;
                case "pair":
                    wait = PAIR_WAIT_MS;
                    if ("allow".equals(m.optString("step"))) {
                        ui.allowOnTv();
                    } else if ("code".equals(m.optString("step"))) {
                        String code = ui.code();
                        if (code == null) throw new Refused("cancelled", null, 0);
                        typeCode(code);
                        wait = ANSWER_MS;
                    }
                    break;
                case "paired":
                    pairedNow = true;
                    break;
                case "pair_refused":
                    throw new Refused(m.optString("reason"), m.optString("detail", null), m.optInt("retry_s"));
                case "error":
                    throw new Failure(m.optString("code"), m.optString("detail"));
                default:
                    break;
            }
        }
    }

    /** The sender's half of the code check: six rounds, each committed by both sides before the sender opens. */
    private void typeCode(String code) throws IOException, JSONException {
        Pairing p = new Pairing(Pairing.SENDER, code, ownFp, peerFp);
        for (int r = 0; r < Pairing.DIGITS; r++) {
            send(new JSONObject().put("t", "pair_commit").put("round", r).put("c", p.commit(r)));
            JSONObject c = pairing(next(ANSWER_MS), "pair_commit", r);
            send(new JSONObject().put("t", "pair_open").put("round", r).put("n", p.open(r)));
            JSONObject o = pairing(next(ANSWER_MS), "pair_open", r);
            if (!p.check(r, c.optString("c"), o.optString("n"))) {
                // The TV committed to another digit, or to other certificates: someone in the middle.
                throw new Refused("mismatch", "the TV's answer does not match: not the TV that shows the code", 0);
            }
        }
    }

    private static JSONObject pairing(JSONObject m, String t, int round) throws IOException {
        if ("pair_refused".equals(m.optString("t"))) {
            throw new Refused(m.optString("reason"), null, m.optInt("retry_s"));
        }
        if (!t.equals(m.optString("t")) || m.optInt("round", -1) != round) throw new IOException("pairing: " + m);
        return m;
    }

    /**
     * Sends {@code msg} and returns the receiver's {@code ok} answer. A plain connection's request is refused until the
     * person allows it on the TV: it is sent again every second meanwhile, and a refusal on the TV closes the
     * connection.
     */
    @Override
    public JSONObject request(JSONObject msg, String ok, Ui ui) throws IOException, JSONException {
        String t = msg.optString("t");
        send(msg);
        long deadline = System.currentTimeMillis() + ALLOW_WAIT_MS;
        java.util.List<JSONObject> others = new java.util.ArrayList<>();
        try {
            return awaitAnswer(msg, t, ok, ui, deadline, others);
        } finally {
            held.addAll(others);   // something else that came meanwhile (a media_state): for whoever reads next
        }
    }

    private JSONObject awaitAnswer(JSONObject msg, String t, String ok, Ui ui, long deadline, java.util.List<JSONObject> others)
            throws IOException, JSONException {
        long again = 0;
        boolean asked = false, notShown = false;
        String why = null;
        while (true) {
            long now = System.currentTimeMillis();
            if (again > 0 && now >= again) {
                if (now > deadline) throw new Refused("timeout", "nobody answered on the TV", 0);
                send(msg);
                again = 0;
                continue;
            }
            JSONObject m;
            try {
                // media_ready may come only once the TV has opened the stream (up to 30 s)
                m = next(again > 0 ? again - now : Math.max(35_000, deadline - now));
            } catch (SocketTimeoutException quiet) {
                if (again > 0) continue;
                throw quiet;
            } catch (EOFException closed) {
                if (why != null) throw new Refused("not_allowed", why, 0);
                throw closed;
            }
            String mt = m.optString("t");
            if (mt.equals(ok)) {
                letIn = true;
                return m;
            }
            if (notShown && "stop".equals(mt)) {
                // nobody opened Luch on the TV in its minute: the show is over there
                throw new Failure(m.optString("reason", "screen_not_shown"), null);
            }
            if ("error".equals(mt) && "screen_not_shown".equals(m.optString("code"))
                    && m.optString("for", t).equals(t)) {
                // not a failure: the show waits on the TV for its person, the ready comes once Luch is opened there
                letIn = true;
                if (!notShown) ui.screenNotShown();
                notShown = true;
                deadline = Math.max(deadline, System.currentTimeMillis() + SCREEN_WAIT_MS);
                continue;
            }
            if ("error".equals(mt) && (m.optString("for", t).equals(t))) {
                if ("not_allowed".equals(m.optString("code")) && !secure && !letIn) {
                    why = m.optString("detail");
                    if (!asked) ui.allowOnTv();
                    asked = true;
                    again = System.currentTimeMillis() + 1000;
                    continue;
                }
                throw new Failure(m);
            }
            others.add(m);
        }
    }

    /**
     * The next message other than ping and pong (a ping is answered; pongs with {@link #passPongs}), waiting at most
     * {@code ms}:
     * {@link SocketTimeoutException} when nothing came, {@link EOFException} when the receiver closed.
     */
    @Override
    public JSONObject next(long ms) throws IOException {
        JSONObject h = held.poll();
        if (h != null) return h;
        long until = System.currentTimeMillis() + ms;
        while (true) {
            long left = until - System.currentTimeMillis();
            if (left <= 0) throw new SocketTimeoutException("no answer");
            socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, left));
            String line = in.readLine();
            if (line == null) throw new EOFException("the receiver closed the connection");
            heardAt = System.nanoTime();
            if (line.isEmpty()) continue;
            JSONObject m;
            try {
                m = new JSONObject(line);
            } catch (JSONException e) {
                continue;
            }
            String t = m.optString("t");
            if ("ping".equals(t)) {
                try {
                    send(new JSONObject().put("t", "pong").put("n", m.optInt("n")));
                } catch (JSONException ignored) {
                    // cannot happen
                }
                continue;
            }
            if (passPongs || !"pong".equals(t)) return m;
        }
    }

    private volatile long heardAt = System.nanoTime();

    @Override
    public long quietMs() {
        return (System.nanoTime() - heardAt) / 1_000_000;
    }

    @Override
    public synchronized void send(JSONObject o) throws IOException {
        out.write((o + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /** This phone's address towards the receiver: where it serves what it shares. */
    @Override
    public InetAddress localAddress() {
        return socket.getLocalAddress();
    }

    @Override
    public InetAddress peerAddress() {
        return socket.getInetAddress();
    }

    /** Says bye and closes. */
    @Override
    public void close() {
        try {
            send(new JSONObject().put("t", "bye"));
        } catch (IOException | JSONException ignored) {
            // gone already
        }
        try {
            socket.close();
        } catch (IOException ignored) {
            // closed already
        }
    }

    // ---- the Android part ----

    /** A hello from this phone, wanting {@code want}. */
    static JSONObject helloFrom(Context context, String... want) throws JSONException {
        JSONArray w = new JSONArray();
        for (String x : want) w.put(x);
        return new JSONObject().put("t", "hello").put("id", Luch.id(context)).put("name", Luch.name(context))
                .put("app", "luch-android").put("want", w);
    }

    /** The pins, kept with the app's preferences. */
    static Pins pins(Context context) {
        SharedPreferences p = context.getSharedPreferences("luch_pins", Context.MODE_PRIVATE);
        return new Pins() {
            @Override
            public String get(String receiverId) {
                return p.getString(receiverId, null);
            }

            @Override
            public void put(String receiverId, String fingerprint) {
                p.edit().putString(receiverId, fingerprint).apply();
            }
        };
    }

    /** Forgets the pairing with a receiver (it was reset, and has a new certificate). */
    static void forget(Context context, String receiverId) {
        context.getSharedPreferences("luch_pins", Context.MODE_PRIVATE).edit().remove(receiverId).apply();
    }

    /**
     * A connection to {@code to}: TLS when it has a TLS port (from its TXT record, else asked with a probe on the plain
     * port, which shows nothing on the TV), else the plain port, unless it was paired. Each step races the
     * receiver's addresses (PROTOCOL.md 2, {@link #race}); once one answered, the next steps go to that one.
     */
    static Link open(Context context, Luch.Receiver to) throws IOException {
        boolean pinned = pins(context).get(to.id) != null;
        java.util.List<String> hosts = to.addresses;
        int tls = to.tlsPort;
        if (tls <= 0) {
            Raced probed = null;
            long until = System.currentTimeMillis() + 3000;   // connecting and answering together
            try {
                probed = race(context, to, hosts, to.port, 3000);
                hosts = java.util.Collections.singletonList(probed.host);
                JSONObject w = probe(probed.socket, helloFrom(context),
                        (int) Math.max(1, until - System.currentTimeMillis()));
                tls = w != null && "welcome".equals(w.optString("t")) ? w.optInt("tls_port") : 0;
            } catch (IOException | JSONException | RuntimeException e) {
                // no answer: an older receiver, or none; the plain port's own connect says which
            } finally {
                if (probed != null) closeQuietly(probed.socket);
            }
        }
        if (tls > 0) {
            Raced r = null;
            try {
                Identity me = Identity.load(context, ALIAS);
                r = race(context, to, hosts, tls, 4000);
                // the plain port, if it comes to that, at the address that answered
                hosts = java.util.Collections.singletonList(r.host);
                return tlsOver(me, r.socket, r.host, tls, 8000);
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                if (r != null) closeQuietly(r.socket);
                if (e instanceof RuntimeException) throw (RuntimeException) e;
                // a VPN that took the TLS port takes the plain one too: no second wait
                if (pinned || e instanceof LanRoute.InTheWay) {
                    throw e instanceof IOException ? (IOException) e : new IOException(e);
                }
                Log.w(LuchService.TAG, "TLS to " + to.name + " failed, the plain port then: " + e);
            }
        }
        return new Link(race(context, to, hosts, to.port, 4000).socket, null, null);
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // closed already
        }
    }

    // ---- several addresses (PROTOCOL.md 2, RFC 8305) ----

    /** How long the race waits on one address before it starts the next as well. */
    static final int STAGGER_MS = 250;

    /** A connection the race made, and the address it went to. */
    static final class Raced {
        final Socket socket;
        final String host;

        Raced(Socket socket, String host) {
            this.socket = socket;
            this.host = host;
        }
    }

    /** What a failure to connect is told as (Android: the VPN's, LanRoute.explain); {@code at} null when unknown. */
    interface Explain {
        IOException explain(IOException failure, boolean vpn, InetAddress at);
    }

    /** Told each address that failed, in the order they failed, with why (the log; a test keeps them). */
    interface Failed {
        void failed(String host, IOException why);
    }

    /** {@link #race} for the app: routed past a VPN, a failure explained, each one logged. */
    private static Raced race(Context context, Luch.Receiver to, java.util.List<String> hosts, int port, int eachMs)
            throws IOException {
        return race(hosts, port, (s, at) -> LanRoute.bind(context, s, at),
                (e, vpn, at) -> LanRoute.explain(context, e, vpn, at), eachMs, STAGGER_MS,
                (h, why) -> Log.w(LuchService.TAG, to.name + ": " + Address.hostPort(h, port) + " failed, " + why));
    }

    /**
     * A TCP connection to one of {@code hosts} (in the order tried, Address.order) on {@code port}, as a race
     * (PROTOCOL.md 2, RFC 8305): the first at once, each next one when the one before failed or {@code staggerMs}
     * after it started, whichever is first; the first connection made is kept and the others closed. {@code eachMs}
     * is the whole race's time: one started later has what is left of it. Each address that failed is told to
     * {@code failed}. Only when every one failed it throws, a VPN's failure if one was (LanRoute.InTheWay), else the
     * first address's (explained by {@code explain}, when not null), the others' suppressed in it. Plain Java (JVM
     * tests, luch-parity).
     */
    static Raced race(java.util.List<String> hosts, int port, Route route, Explain explain, int eachMs, int staggerMs,
                      Failed failed) throws IOException {
        return race(hosts, java.util.Collections.nCopies(hosts.size(), port), route, explain, eachMs, staggerMs, failed);
    }

    /** {@link #race} with a port of each address's own ({@code ports}, as many as {@code hosts}). */
    static Raced race(java.util.List<String> hosts, java.util.List<Integer> ports, Route route, Explain explain,
                      int eachMs, int staggerMs, Failed failed) throws IOException {
        int n = hosts.size();
        if (n == 0) throw new IOException("no address to connect to");
        Object lock = new Object();
        Socket[] sockets = new Socket[n];
        boolean[] over = {false};
        java.util.concurrent.LinkedBlockingQueue<Object[]> done = new java.util.concurrent.LinkedBlockingQueue<>();
        IOException[] why = new IOException[n];
        int next = 0, pending = 0, winner = -1;
        long nextAt = 0, start = System.nanoTime() / 1_000_000;
        try {
            while (true) {
                long now = System.nanoTime() / 1_000_000;
                if (next < n && (pending == 0 || now >= nextAt)) {
                    attempt(next, hosts.get(next), ports.get(next), route, explain, (int) Math.max(1, eachMs - (now - start)),
                            lock, sockets, over, done);
                    next++;
                    pending++;
                    nextAt = now + staggerMs;
                    continue;
                }
                if (pending == 0) break;
                Object[] r = next < n ? done.poll(Math.max(1, nextAt - now), java.util.concurrent.TimeUnit.MILLISECONDS)
                        : done.take();
                if (r == null) continue;
                pending--;
                int i = (Integer) r[0];
                if (r[1] instanceof Socket) {
                    winner = i;
                    break;
                }
                why[i] = (IOException) r[1];
                if (failed != null) failed.failed(hosts.get(i), why[i]);
                nextAt = System.nanoTime() / 1_000_000;   // a failure starts the next at once
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException("connecting was interrupted");
        } finally {
            synchronized (lock) {
                over[0] = true;
                for (int i = 0; i < n; i++) if (i != winner && sockets[i] != null) closeQuietly(sockets[i]);
            }
        }
        if (winner >= 0) return new Raced(sockets[winner], hosts.get(winner));
        IOException first = null;
        for (IOException e : why) {
            if (e != null && (first == null || (e instanceof LanRoute.InTheWay && !(first instanceof LanRoute.InTheWay)))) {
                first = e;
            }
        }
        for (IOException e : why) if (e != null && e != first) first.addSuppressed(e);
        throw first;
    }

    private static void attempt(int i, String host, int port, Route route, Explain explain, int eachMs, Object lock,
                                Socket[] sockets, boolean[] over, java.util.concurrent.BlockingQueue<Object[]> done) {
        Thread t = new Thread(() -> {
            Socket s = new Socket();
            synchronized (lock) {
                if (over[0]) {
                    closeQuietly(s);
                    return;
                }
                sockets[i] = s;
            }
            InetSocketAddress at = null;
            boolean vpn = false;
            try {
                at = Address.socketAddress(host, port);
                vpn = route != null && route.bind(s, at.getAddress());
                s.connect(at, eachMs);
                done.add(new Object[]{i, s});
            } catch (IOException | RuntimeException e) {
                closeQuietly(s);
                IOException io = e instanceof IOException ? (IOException) e : new IOException(e);
                if (explain != null) io = explain.explain(io, vpn, at == null ? null : at.getAddress());
                done.add(new Object[]{i, io});
            }
        }, "luch-connect");
        t.setDaemon(true);
        t.start();
    }

    /** How a socket to a TV is routed before it connects (Android: over the LAN, past a VPN; LanRoute.bind). */
    interface Route {
        boolean bind(Socket s, InetAddress to);
    }

    /**
     * TLS to {@code host}:{@code port} as {@code me}, routed by {@code route}; the receiver's certificate is in the
     * link's peerFp, judged against the pin by the caller. Plain Java but for {@code context}, which only explains a
     * failure (null: as it is): luch-parity drives it with an identity and pins of its own.
     */
    static Link tls(Identity me, Route route, Context context, String host, int port, int connectMs, int readMs)
            throws IOException, GeneralSecurityException {
        Socket raw = new Socket();
        InetSocketAddress at = Address.socketAddress(host, port);
        boolean vpn = route.bind(raw, at.getAddress());
        try {
            raw.connect(at, connectMs);
        } catch (IOException e) {
            raw.close();
            throw context == null ? e : LanRoute.explain(context, e, vpn, at.getAddress());
        }
        try {
            return tlsOver(me, raw, host, port, readMs);
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            raw.close();
            throw e;
        }
    }

    /** TLS as {@code me} over {@code raw}, connected to {@code host}:{@code port} already (the race's). */
    @android.annotation.SuppressLint("CustomX509TrustManager")   // pinned by fingerprint by the callers
    static Link tlsOver(Identity me, Socket raw, String host, int port, int readMs)
            throws IOException, GeneralSecurityException {
        byte[][] seen = new byte[1][];
        TrustManager pin = new Identity.AnyCertificate() {
            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                super.checkServerTrusted(chain, authType);
                // judged by its fingerprint against the pin, in hello(): there is no CA on a LAN
                seen[0] = Identity.fingerprint(chain[0]);
            }
        };
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(new KeyManager[]{Identity.keyManager(me.key, me.cert)}, new TrustManager[]{pin}, null);
        SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(raw, host, port, true);
        s.setSoTimeout(readMs);
        s.startHandshake();
        if (seen[0] == null) throw new IOException("no certificate from the receiver");
        return new Link(s, me.fingerprint, seen[0]);
    }

    /**
     * The short query (PROTOCOL.md 4e) of a TV: on its TLS port with this phone's key when it is paired and its TLS
     * port is known, so that its welcome says what it shows in full (4o); else, or when that fails or the certificate
     * is not the pinned one, the plain port's probe in the time left (its volume and battery, and only busy or none,
     * whatever it said: {@link #plainShow}). Null
     * when no welcome came within {@code ms} in all.
     */
    static JSONObject query(Context context, Luch.Receiver to, int ms) {
        JSONObject hello;
        try {
            hello = helloFrom(context);
        } catch (JSONException e) {
            return null;
        }
        return query(() -> Identity.load(context, ALIAS), pins(context), (s, at) -> LanRoute.bind(context, s, at), to,
                hello, ms);
    }

    /** This phone's identity, loaded only when it is needed (a paired TV with a TLS port). */
    interface Me {
        Identity load() throws GeneralSecurityException, IOException;
    }

    /**
     * The short query as {@link #query(Context, Luch.Receiver, int)}, in plain Java: {@code me} and {@code pins} are
     * this phone's, {@code hello} its hello (sent as a probe). luch-parity drives it with an identity and pins of
     * its own, as the app's Keystore and preferences are not there.
     */
    static JSONObject query(Me me, Pins pins, Route route, Luch.Receiver to, JSONObject hello, int ms) {
        String pin = pins.get(to.id);
        long until = System.currentTimeMillis() + ms;
        java.util.List<String> hosts = to.addresses;
        if (pin != null && to.tlsPort > 0) {
            Link l = null;
            Raced r = null;
            try {
                Identity id = me.load();
                r = race(hosts, to.tlsPort, route, null, ms, STAGGER_MS, null);
                hosts = java.util.Collections.singletonList(r.host);   // the plain port at the address that answered
                l = tlsOver(id, r.socket, r.host, to.tlsPort, ms);
                if (pin.equals(Pairing.hex(l.peerFp))) {   // not the TV paired with: tell it nothing
                    long left = until - System.currentTimeMillis();
                    if (left > 0) {
                        l.send(new JSONObject(hello.toString()).put("v", Luch.VERSION_TLS).put("probe", true));
                        JSONObject w = l.next(left);
                        if ("welcome".equals(w.optString("t"))) return w;
                    }
                }
            } catch (IOException | GeneralSecurityException | JSONException | RuntimeException e) {
                // the plain port then
            } finally {
                if (l != null) l.close();
                else if (r != null) closeQuietly(r.socket);
            }
        }
        long left = until - System.currentTimeMillis();
        if (left <= 100) return null;
        Raced r = null;
        try {
            r = race(hosts, to.port, route, null, (int) left, STAGGER_MS, null);
            return plainShow(probe(r.socket, new JSONObject(hello.toString()),
                    (int) Math.max(1, until - System.currentTimeMillis())));
        } catch (IOException | JSONException | RuntimeException e) {
            return null;
        } finally {
            if (r != null) closeQuietly(r.socket);
        }
    }

    /**
     * A plain port's welcome as the query takes it (PROTOCOL.md 4o): its show says only busy or none to a phone not
     * paired with the TV, or paired but heard only there, so no title, sender or buttons are taken from it, whatever
     * the receiver said. Its levels stay. Null stays null.
     */
    static JSONObject plainShow(JSONObject w) throws JSONException {
        if (w == null || !w.has("show")) return w;
        Object s = w.opt("show");
        Object k = s instanceof JSONObject ? ((JSONObject) s).opt("kind") : null;
        String kind = k instanceof String ? (String) k : "none";   // a kind that is no string is none, as elsewhere
        return w.put("show", new JSONObject().put("kind", "none".equals(kind) ? "none" : "busy"));
    }

    /**
     * The receiver's answer to a probe hello on its plain port (PROTOCOL.md 1b): it shows nothing and keeps nothing.
     * Null when it did not answer within {@code ms} in all, connecting (a race over its addresses) and answering
     * together (PROTOCOL.md 4e).
     */
    static JSONObject probe(Context context, Luch.Receiver to, int ms) {
        long until = System.currentTimeMillis() + ms;
        Raced r = null;
        try {
            r = race(context, to, to.addresses, to.port, ms);
            return probe(r.socket, helloFrom(context), (int) Math.max(1, until - System.currentTimeMillis()));
        } catch (IOException | JSONException | RuntimeException e) {
            return null;
        } finally {
            if (r != null) closeQuietly(r.socket);
        }
    }

    /**
     * The probe on socket {@code s} (bound as the caller wants) to {@code at}: {@code hello} goes as a probe hello,
     * the answer within {@code ms} in all, connecting included, then bye. Null when none came. Plain Java (luch-parity
     * drives it).
     */
    static JSONObject probe(Socket s, InetSocketAddress at, JSONObject hello, int ms) {
        long until = System.currentTimeMillis() + ms;
        try {
            s.connect(at, ms);
        } catch (IOException | RuntimeException e) {
            return null;
        }
        long left = until - System.currentTimeMillis();
        return left <= 0 ? null : probe(s, hello, (int) left);
    }

    /** The probe as above over {@code s}, connected already: the answer within {@code ms}, then bye. */
    static JSONObject probe(Socket s, JSONObject hello, int ms) {
        try {
            Link l = new Link(s, null, null);
            l.send(hello.put("v", Luch.VERSION).put("probe", true));
            JSONObject w = l.next(ms);
            try {
                l.send(new JSONObject().put("t", "bye"));
            } catch (IOException ignored) {
            }
            return w;
        } catch (IOException | JSONException | RuntimeException e) {
            return null;
        }
    }
}
