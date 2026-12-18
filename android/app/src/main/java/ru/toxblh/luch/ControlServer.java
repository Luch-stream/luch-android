// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The control channel of PROTOCOL.md: one JSON object per line, on two ports. The TLS port (v1) knows each sender by
 * its certificate: a paired one gets the welcome at once, an unknown one is asked about on the TV and pairs with the
 * code shown there (section 3a). The plain port (v0) keeps older senders working: each connection is asked about on
 * the TV, and until the person allows it, only hello and pings are answered. A thread per connection: senders are a
 * handful.
 */
final class ControlServer {
    private static final int MAX_LINE = 64 * 1024;
    private static final int IDLE_MS = 30_000;
    private static final int PING_MS = 10_000;
    static final int TLS_PORT = 47802;
    /** How long the TV asks "allow?", and how long the person has to type the code on the sender. */
    static final long ASK_MS = 60_000, CODE_MS = 120_000;
    /** What anyone may send before being let in. */
    private static final java.util.List<String> FREE = java.util.Arrays.asList("hello", "ping", "pong", "bye", "error");
    /** Who is asked about a "direct" request on the TV (PROTOCOL.md 4m). */
    private static final Direct.Asks DIRECT_ASKS = new Direct.Asks(System::currentTimeMillis);

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<Socket> open = java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());
    /** Control channels of the connected senders, for results nobody asked for on that channel (auto bench). */
    static final Set<MirrorSession.Control> SENDERS =
            java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final java.util.concurrent.ExecutorService WRITER =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private ServerSocket socket, tlsSocket;
    private volatile boolean running;
    /** The TLS port, 0 while there is none (the keystore failed: then only the plain port works). */
    static volatile int tlsPort;
    private Identity identity;

    /** Who is paired; tests put in one with a clock of their own. */
    static volatile Gate gate;

    static Gate gate(Context context) {
        Gate g = gate;
        if (g != null) return g;
        synchronized (ControlServer.class) {
            if (gate == null) {
                android.content.SharedPreferences prefs =
                        context.getSharedPreferences("luch_pairs", Context.MODE_PRIVATE);
                gate = new Gate(System::currentTimeMillis, new Gate.Store() {
                    @Override
                    public String load() {
                        return prefs.getString("gate", "");
                    }

                    @Override
                    public void save(String json) {
                        prefs.edit().putString("gate", json).apply();
                    }
                });
            }
            return gate;
        }
    }

    ControlServer(Context context) {
        this.context = context.getApplicationContext();
    }

    /** Listens on the default port, or any free one if it is taken; returns the port, or -1. */
    int start() {
        try {
            // IPv4 and IPv6 on the same port (PROTOCOL.md 2)
            socket = new ServerSocket();
            socket.setReuseAddress(true);
            try {
                DualStack.bind(socket, Luch.PORT);
            } catch (IOException taken) {
                socket.close();
                socket = new ServerSocket();
                socket.setReuseAddress(true);
                DualStack.bind(socket, 0);
            }
        } catch (IOException e) {
            Log.w(LuchService.TAG, "listen failed", e);
            Reports.error(context, "listen failed", e, null);
            return -1;
        }
        running = true;
        watchVolume();
        DeviceState.listen(ControlServer::broadcastDevice);
        Thread accept = new Thread(() -> acceptLoop(socket, false), "luch-accept");
        accept.setDaemon(true);
        accept.start();
        startTls();
        return socket.getLocalPort();
    }

    /** The TLS port, with this TV's own key from the keystore; asks every sender for its certificate. */
    private void startTls() {
        try {
            identity = Identity.load(context, Identity.ALIAS);
            javax.net.ssl.SSLServerSocket ss = (javax.net.ssl.SSLServerSocket)
                    identity.tls().getServerSocketFactory().createServerSocket();
            ss.setReuseAddress(true);
            try {
                DualStack.bind(ss, TLS_PORT);
            } catch (IOException taken) {
                ss.close();
                ss = (javax.net.ssl.SSLServerSocket) identity.tls().getServerSocketFactory().createServerSocket();
                ss.setReuseAddress(true);
                DualStack.bind(ss, 0);
            }
            ss.setNeedClientAuth(true);
            javax.net.ssl.SSLServerSocket bound = ss;
            tlsSocket = bound;
            tlsPort = bound.getLocalPort();
            Thread accept = new Thread(() -> acceptLoop(bound, true), "luch-accept-tls");
            accept.setDaemon(true);
            accept.start();
        } catch (IOException | java.security.GeneralSecurityException | RuntimeException e) {
            Log.w(LuchService.TAG, "no TLS port, older senders only", e);
            tlsPort = 0;
        }
    }

    void stop() {
        running = false;
        tlsPort = 0;
        for (ServerSocket ss : new ServerSocket[]{socket, tlsSocket}) {
            try {
                if (ss != null) ss.close();
            } catch (IOException ignored) {
            }
        }
        // Not on the caller's thread: closing a TLS socket sends its close_notify, network work that Android does not
        // allow on the main thread, where the service's onDestroy calls this (NetworkOnMainThreadException).
        java.util.List<Socket> left = new java.util.ArrayList<>(open);
        if (left.isEmpty()) return;
        Thread t = new Thread(() -> {
            for (Socket s : left) closeQuietly(s);
        }, "luch-close");
        t.setDaemon(true);
        t.start();
    }

    private void acceptLoop(ServerSocket server, boolean secure) {
        while (running) {
            try {
                Socket s = server.accept();
                open.add(s);
                Thread t = new Thread(() -> serve(s, secure), "luch-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) Log.w(LuchService.TAG, "accept", e);
            }
        }
    }

    /**
     * Whether the hello wants nothing but what a problem report takes ("logs", "reports"): such a connection is not a
     * computer coming to show something, and the TV says nothing about it (PROTOCOL.md 6a).
     */
    static boolean onlyReport(JSONObject hello) {
        org.json.JSONArray want = hello.optJSONArray("want");
        if (want == null || want.length() == 0) return false;
        for (int i = 0; i < want.length(); i++) {
            String w = want.optString(i);
            // "control" (PROTOCOL.md 4o): a paired device that only watches and controls the show.
            // "calls" (4r): a paired computer that only hears of this phone's calls.
            if (!w.equals(LogShare.MODE) && !w.equals("reports") && !w.equals("control")
                    && !w.equals(CallsWire.WANT)) return false;
        }
        return true;
    }

    /** Whether the sender's hello lists {@code what} in its "want". */
    private static boolean wants(JSONObject hello, String what) {
        org.json.JSONArray want = hello.optJSONArray("want");
        for (int i = 0; want != null && i < want.length(); i++) if (what.equals(want.optString(i))) return true;
        return false;
    }

    private void serve(Socket s, boolean secure) {
        String peerId = null;
        String peerName = null;
        String peerApp = "";
        boolean peerInput = false;
        // Its hello asked for 4o (want show or control): it hears show_state and media_cmd's refusals.
        boolean peerWatches = false;
        // A connection only for a problem report (its log, crash reports): in, but not shown as connected.
        boolean onlyReport = false;
        // Over Bluetooth (BleLink's bridge on loopback): the device, not 127.0.0.1, is who this is and what counts.
        String ble = secure ? BleLink.via(s) : null;
        // An IPv4 sender on the dual-stack port is its IPv4 address; IPv6 as RFC 5952, a link-local one with its zone.
        String address = ble != null ? ble : Address.text(s.getInetAddress());
        // The way back for the links it serves (4a, 4b): through the interface it came on, from this end's address.
        SenderPath path = ble != null ? null : new SenderPath(s.getLocalAddress(), s.getInetAddress());
        // Over a Wi-Fi Direct group of ours: it stays while this connection is open.
        Direct.Lifetime overGroup = DirectGroup.arrived(s.getLocalAddress());
        // This connection paired just now: its code on the TV was the person's yes to a "direct" request too.
        boolean freshPair = false;
        java.util.concurrent.atomic.AtomicReference<DirectAsk> askingDirect = new java.util.concurrent.atomic.AtomicReference<>();
        // The TV's question whether this connection's show may take the screen from another computer's, while it is up.
        java.util.concurrent.atomic.AtomicReference<TakeoverAsk> askingTakeover = new java.util.concurrent.atomic.AtomicReference<>();
        MirrorSession.Control control = null;
        // Let in: paired (TLS), or allowed on the TV for this connection (plain). Set from the prompt's thread.
        java.util.concurrent.atomic.AtomicBoolean allowed = new java.util.concurrent.atomic.AtomicBoolean();
        // The TV's question about an older sender, while it is up; whoever takes it out ends it.
        java.util.concurrent.atomic.AtomicReference<PairPrompt> asking = new java.util.concurrent.atomic.AtomicReference<>();
        try {
            s.setTcpNoDelay(true);
            byte[] fp = null;
            if (secure) {
                // A client that never finishes the handshake does not keep a thread; Bluetooth is slower.
                s.setSoTimeout(ble != null ? 20_000 : 5_000);
                javax.net.ssl.SSLSocket tls = (javax.net.ssl.SSLSocket) s;
                tls.startHandshake();
                try {
                    fp = Identity.fingerprint((java.security.cert.X509Certificate) tls.getSession().getPeerCertificates()[0]);
                } catch (java.security.cert.CertificateEncodingException | ClassCastException e) {
                    throw new IOException("unreadable certificate", e);
                }
            }
            s.setSoTimeout(PING_MS);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            OutputStream out = s.getOutputStream();
            Conn conn = new Conn(out, path);
            control = conn;
            long lastHeard = System.currentTimeMillis();
            int pings = 0;
            while (running) {
                String line;
                try {
                    line = readLine(in);
                } catch (SocketTimeoutException quiet) {
                    if (System.currentTimeMillis() - lastHeard > IDLE_MS) break;
                    send(out, new JSONObject().put("t", "ping").put("n", ++pings));
                    continue;
                }
                if (line == null) break;
                lastHeard = System.currentTimeMillis();
                conn.heard();
                if (line.isEmpty()) continue;
                JSONObject msg;
                try {
                    msg = new JSONObject(line);
                } catch (JSONException bad) {
                    send(out, new JSONObject().put("t", "error").put("code", "bad_json"));
                    continue;
                }
                String t = msg.optString("t");
                JSONObject refusal = refused(t, allowed.get(), ble != null);
                if (refusal != null) {
                    send(out, refusal);
                    continue;
                }
                switch (t) {
                    case "hello": {
                        if (peerId != null) break;   // one hello per connection
                        // A probe is discovery asking who is here (PROTOCOL.md 1b): it gets the welcome and goes, and
                        // the TV says nothing about it. A pairing token from the QR code or the sound is checked
                        // either way, and used up by a real hello only (1e).
                        boolean probe = msg.optBoolean("probe");
                        String token = Card.Pairing.check(msg.optString("token", null), probe);
                        Arrival how = arrival(msg, secure, ble != null, token != null);
                        if (how == Arrival.PROBE) {
                            // The show in full only to a paired sender's probe (its menu's query, 4e, 4o).
                            boolean paired = secure && gate(context).isPaired(Pairing.hex(fp));
                            JSONObject w = welcome(secure, paired, paired ? Pairing.hex(fp) : null).put("probe", true);
                            if (token != null) w.put("token", token);
                            send(out, w);
                            break;
                        }
                        peerId = msg.optString("id", address);
                        if (control != null) SENDER_IDS.put(control, peerId);
                        peerName = msg.optString("name", address);
                        ShowWatch.named(control, peerName);
                        peerApp = msg.optString("app");
                        peerInput = wants(msg, "input");
                        peerWatches = wants(msg, "show") || wants(msg, "control");
                        onlyReport = onlyReport(msg);
                        // "pair": the sender has no pin for this TV (PROTOCOL.md 3a): it pairs again even if known.
                        boolean pairAgain = msg.optBoolean("pair");
                        boolean known = secure && !pairAgain && gate(context).isPaired(Pairing.hex(fp));
                        if (secure && !admit(s, in, out, fp, peerId, peerName, address, pairAgain)) return;
                        freshPair = secure && !known;
                        // Past admit a TLS sender is paired: it sees the show in full (4o).
                        JSONObject w = welcome(secure, secure, secure ? Pairing.hex(fp) : null);
                        if (token != null) w.put("token", token);
                        send(out, w);
                        MirrorSession.Control ctl = control;
                        // A paired computer that asks hears of calls from now on, or, while off, may set them up (4r).
                        CallsHub calls = secure && wants(msg, CallsWire.WANT) ? Calls.hub(context) : null;
                        String callsFp = secure ? Pairing.hex(fp) : null;
                        Luch.Peer peer = new Luch.Peer(peerId, peerName, address);
                        boolean quiet = onlyReport;
                        // A paired one that asks watches the show: show_state from now on (4o). Only on asking: an
                        // older sender takes the line after its media or start for the answer.
                        boolean watches = secure && (wants(msg, "show") || wants(msg, "control"));
                        Runnable letIn = () -> {
                            allowed.set(true);
                            if (watches) ShowWatch.joined(ctl);
                            if (calls != null) calls.joined(ctl, callsFp, true, ctl::send);
                            if (quiet) return;   // no toast, no bench, not in the list: nothing on the TV
                            SENDERS.add(ctl);
                            Bench.autoRun(context, ControlServer::broadcastBench);
                            Luch.connected(peer);
                            say(context.getString(R.string.toast_connected, peer.name));
                        };
                        if (how == Arrival.BLE) {
                            // Only here to ask for "direct": not listed as connected, no bench, no reports.
                            allowed.set(true);
                        } else if (how == Arrival.LET_IN && secure) {
                            letIn.run();
                            // Crash reports only to a paired sender: they say what this TV is and runs.
                            if (wants(msg, "reports")) {
                                org.json.JSONArray reports = Reports.pending(context);
                                if (reports.length() > 0) {
                                    send(out, new JSONObject().put("t", "reports").put("items", reports));
                                }
                            }
                        } else if (how == Arrival.LET_IN) {
                            // The code from this TV's screen or speaker: someone in the room, as good as an Allow.
                            letIn.run();
                        } else {
                            // An older sender: the welcome as before, then the person decides on the TV.
                            askOld(s, out, peerName, address, letIn, asking);
                        }
                        Log.i(LuchService.TAG, "hello from " + peerName + " " + address + " app=" + msg.optString("app")
                                + (secure ? " (TLS)" : " (plain)") + (token == null ? "" : " with a pairing token"));
                        break;
                    }
                    case "ping":
                        send(out, new JSONObject().put("t", "pong").put("n", msg.optInt("n")));
                        break;
                    case "pong":
                    case "stats":
                        break;
                    case "reports_taken":
                        Reports.taken(context, msg.optJSONArray("ids"));
                        break;
                    case LogShare.MODE: {
                        // This device's log, to a sender let in (above) that asks; nothing shows on the TV (6a).
                        byte[] text = Log.tail(LogShare.maxBytes(msg));
                        java.util.List<JSONObject> parts = LogShare.parts(text);
                        for (JSONObject part : parts) send(out, part);
                        Log.i(LuchService.TAG, "log handed to " + peerName + ": " + text.length / 1024 + " KB in "
                                + parts.size() + " parts");
                        break;
                    }
                    case "error":
                        // The sender's answer to something of ours; answering it would only bounce errors back.
                        if (!unheardPush(msg)) Log.i(LuchService.TAG, "sender says: " + msg);
                        if ("nav_failed".equals(msg.optString("code")) && "media_go".equals(msg.optString("for"))) {
                            MediaCast.navFailed(control, msg.optString("detail"));
                        }
                        break;
                    case "input": {
                        // The grant for this sender's session (4i); another sender's has no say over it.
                        MirrorSession m = MirrorSession.current;
                        if (m != null && m.control == control) m.input.onGrant(msg);
                        break;
                    }
                    case "probe": {
                        // The acoustic calibration (PROTOCOL.md 4k): only into a group of this sender playing here.
                        MirrorSession m = MirrorSession.current;
                        if (m != null && m.control == control) m.onProbe(msg);
                        else send(out, Calibration.error(msg, Calibration.NOT_PLAYING, null));
                        break;
                    }
                    case "offset": {
                        MirrorSession m = MirrorSession.current;
                        if (m != null && m.control == control) m.onOffset(msg);
                        break;
                    }
                    case "sender_stats": {
                        MirrorSession m = MirrorSession.current;
                        if (m != null && m.control == control) m.onSenderStats(msg);
                        break;
                    }
                    case "start": {
                        if (Sender.active()) {
                            // This device is showing its own screen: one direction at a time.
                            send(out, new JSONObject().put("t", "error").put("code", "busy").put("for", "start"));
                            break;
                        }
                        final Socket sock = s;
                        final MirrorSession.Control c = control;
                        final boolean sec = secure;
                        final String app = peerApp, name = peerName;
                        final boolean input = peerInput;
                        takeScreen(out, control, askingTakeover, name, "start", msg,
                                m -> startSession(sock, out, c, sec, app, input, name, m));
                        break;
                    }
                    case "photo": {
                        if (Sender.active()) {
                            send(out, new JSONObject().put("t", "error").put("code", "busy").put("for", "photo"));
                            break;
                        }
                        final MirrorSession.Control c = control;
                        final String name = peerName;
                        takeScreen(out, control, askingTakeover, peerName, "photo", msg, m -> showPhotos(out, c, address, name, m));
                        break;
                    }
                    case "media": {
                        if (Sender.active()) {
                            send(out, new JSONObject().put("t", "error").put("code", "busy").put("for", "media"));
                            break;
                        }
                        final MirrorSession.Control c = control;
                        final String name = peerName;
                        takeScreen(out, control, askingTakeover, peerName, "media", msg, m -> playMedia(out, c, address, name, m));
                        break;
                    }
                    case "media_cmd": {
                        // The show's own sender as in 4b; any other paired device by the show's can (4o).
                        JSONObject no;
                        try {
                            no = ShowWatch.command(control, secure && allowed.get(), peerWatches, peerName, msg);
                        } catch (RuntimeException e) {
                            // A show that went in the middle: the sender asks again; the TV goes on.
                            Log.w(LuchService.TAG, "media_cmd", e);
                            no = null;
                        }
                        if (no != null) send(out, no);
                        break;
                    }
                    case "media_nav":
                        MediaCast.nav(control, msg);
                        break;
                    case "now_playing": {
                        MirrorSession m = MirrorSession.current;
                        if (m == null || m.control != control) break; // only the sender of the running session
                        String art = msg.optString("art");
                        if (!art.isEmpty()) {
                            try {
                                MediaLink.check(art, address, false, MediaLink.SYSTEM_DNS);
                            } catch (MediaLink.BadLink bad) {
                                msg.remove("art");
                            }
                        }
                        Remote.nowPlaying(msg);
                        ShowWatch.heardNowPlaying(control, msg);
                        break;
                    }
                    case "volume": {
                        JSONObject v = Remote.setVolume(context, msg);
                        if (v == null) {
                            send(out, new JSONObject().put("t", "error").put("code", "no_volume").put("for", "volume"));
                        } else {
                            broadcastVolume(v);
                        }
                        break;
                    }
                    case "open_app": {
                        String err = Remote.checkApp(context, msg);
                        if (err == null) {
                            // app_opened once Luch's screen was up and started it, else screen_not_shown
                            // (ScreenOpener); wanted while this connection lasts. A show being opened goes on.
                            final MirrorSession.Control c = control;
                            ScreenOpener.openApp(context, c, peerName, msg.optString("app"), Remote.appIntent(context, msg),
                                    () -> SENDERS.contains(c));
                        } else {
                            send(out, new JSONObject().put("t", "error").put("code", err).put("for", "open_app"));
                        }
                        break;
                    }
                    case "doc": {
                        if (Sender.active()) {
                            send(out, new JSONObject().put("t", "error").put("code", "busy").put("for", "doc"));
                            break;
                        }
                        final MirrorSession.Control c = control;
                        final String name = peerName;
                        takeScreen(out, control, askingTakeover, peerName, "doc", msg, m -> showDoc(out, c, address, name, m));
                        break;
                    }
                    case "doc_page":
                        DocActivity.turnTo(control, msg.optInt("page"));
                        break;
                    case "photo_index":
                        PhotoActivity.turnTo(control, msg.optInt("index"));
                        break;
                    case "photo_view":
                        PhotoActivity.viewFrom(control, msg);
                        break;
                    case "pointer":
                    case "ink":
                    case "blank":
                        // Frequent and never answered (PROTOCOL.md 4h): only the sender of what is shown is obeyed.
                        InkView.deliver(control, msg);
                        break;
                    case "latency":
                        // The latency lab (PROTOCOL.md 4j): our own pattern over the mirrored picture.
                        MirrorActivity.setLatencyLab(control, msg.optBoolean("on"));
                        break;
                    case "stop":
                        MirrorSession.stopFromSender(control);
                        PhotoSession.closeFrom(control);
                        MediaCast.closeFrom(control);
                        DocActivity.closeFrom(control);
                        break;
                    case "bench": {
                        // Takes the hardware decoders for a few seconds: not while mirroring or already measuring.
                        if (MirrorSession.current != null || Bench.running()) {
                            send(out, new JSONObject().put("t", "error").put("code", "busy").put("for", "bench"));
                            break;
                        }
                        MirrorSession.Control reply = control;
                        new Thread(() -> {
                            JSONObject r = Bench.run(context);
                            try {
                                reply.send(r.put("t", "bench_result"));
                            } catch (JSONException ignored) {
                            }
                        }, "luch-bench").start();
                        break;
                    }
                    case "sleep":
                        // Standby, as the remote's power key (SleepService). Answered first: the network may go
                        // with the screen.
                        if (SleepService.state(context).equals("on")) {
                            send(out, new JSONObject().put("t", "sleeping"));
                            main.post(() -> {
                                if (!SleepService.sleep()) Log.w(LuchService.TAG, "sleep: the service is not running");
                            });
                        } else {
                            send(out, new JSONObject().put("t", "error").put("code", "sleep_unavailable")
                                    .put("for", "sleep").put("sleep", SleepService.state(context)));
                        }
                        break;
                    case BleWake.MODE: {
                        // Another TV's remote, for a sender that cannot advertise itself (PROTOCOL.md 4l).
                        String why = BleWake.code(Nearby.unavailable(context));
                        if (why != null) {
                            send(out, BleWake.error(why, BleWake.detail(why)));
                            break;
                        }
                        BleWake w;
                        try {
                            w = BleWake.parse(msg);
                        } catch (BleWake.Refused r) {
                            send(out, r.answer());
                            break;
                        }
                        if (!BleWake.take()) {
                            send(out, BleWake.error("busy", "already sending one"));
                            break;
                        }
                        Log.i(LuchService.TAG, "waking a TV by Bluetooth for " + peerName + ", " + w.ms + " ms");
                        MirrorSession.Control reply = control;
                        Nearby.wake(context, w.data, w.ms, (code, detail) -> {
                            BleWake.release();
                            reply.send(code == null ? BleWake.ok() : BleWake.error(code, detail));
                        });
                        break;
                    }
                    case Direct.MODE: {
                        if (!secure) {
                            send(out, Direct.error("not_allowed", "only a paired sender, over TLS"));
                            break;
                        }
                        String why = DirectGroup.unavailable(context);
                        if (why != null) {
                            send(out, Direct.error("no_p2p", why));
                            break;
                        }
                        Log.i(LuchService.TAG, "direct asked by " + peerName + (ble != null ? " over Bluetooth" : ""));
                        if (freshPair) {
                            freshPair = false;
                            handOutGroup(control);
                            break;
                        }
                        String fpHex = Pairing.hex(fp);
                        String no = DIRECT_ASKS.take(fpHex, address);
                        if (no == null && !gate(context).takeCard()) {
                            DIRECT_ASKS.answered(fpHex, address, false);   // the card is another question's
                            no = "busy";
                        }
                        if (no != null) {
                            send(out, Direct.error(no, "busy".equals(no) ? "the TV is asking about another one"
                                    : "refused on the TV a moment ago"));
                            break;
                        }
                        DirectAsk ask = new DirectAsk(control, fpHex, address, askingDirect);
                        askingDirect.set(ask);
                        ask.show(peerName);
                        break;
                    }
                    case CameraWire.START: {
                        // This phone's camera and microphone for a paired computer (PROTOCOL.md 4q): never on the
                        // plain port, never over Bluetooth (its media is UDP between the two addresses).
                        if (!secure || ble != null || !CameraHost.possible(context)) {
                            send(out, secure && ble == null
                                    ? new JSONObject().put("t", "error").put("code", "unknown").put("for", t)
                                    : new JSONObject().put("t", "error").put("code", "not_allowed").put("for", t)
                                            .put("detail", "only a paired computer, over TLS"));
                            break;
                        }
                        CameraHost.session(context).start(control, Pairing.hex(fp), peerName, msg,
                                s.getLocalAddress(), s.getInetAddress());
                        break;
                    }
                    case CameraWire.SET:
                        if (secure) CameraHost.session(context).set(control, msg);
                        break;
                    case CameraWire.STOP:
                        if (secure) CameraHost.session(context).stop(control);
                        break;
                    case "keyframe":
                        // The other way round from a mirror's: the computer needs an IDR of the camera (4q).
                        if (secure) CameraHost.session(context).keyframe(control);
                        break;
                    case "call_cmd": {
                        // Phone calls on a computer (4r): only a paired computer switched on for them is obeyed.
                        CallsHub calls = Calls.hub(context);
                        JSONObject no = calls == null
                                ? CallsWire.error("not_allowed", t, "This device makes no phone calls.")
                                : calls.command(secure ? Pairing.hex(fp) : null, secure, msg);
                        if (no != null) send(out, no);
                        break;
                    }
                    case "calls_setup": {
                        // The three settings (4r): more than the computer has is asked about on the phone.
                        CallsHub calls = Calls.hub(context);
                        JSONObject no = calls == null
                                ? CallsWire.error("not_allowed", t, "This device makes no phone calls.")
                                : calls.setup(control, secure ? Pairing.hex(fp) : null, secure, peerName, msg);
                        if (no != null) send(out, no);
                        break;
                    }
                    case "calls_bt": {
                        // Bluetooth paired over Luch (4r): only for a computer whose setting is voice.
                        CallsHub calls = Calls.hub(context);
                        JSONObject no = calls == null
                                ? CallsWire.error("not_allowed", t, "This device makes no phone calls.")
                                : calls.bt(control, secure ? Pairing.hex(fp) : null, secure, msg);
                        if (no != null) send(out, no);
                        else Calls.ticking(calls);
                        break;
                    }
                    case "contacts": {
                        // The contacts and recent calls for the computer's copy (4r): only in voice.
                        CallsHub calls = Calls.hub(context);
                        JSONObject no = calls == null
                                ? CallsWire.error("not_allowed", t, "This device makes no phone calls.")
                                : calls.contacts(control, secure ? Pairing.hex(fp) : null, secure, msg);
                        if (no != null) send(out, no);
                        break;
                    }
                    case "call_voice": {
                        CallsHub calls = Calls.hub(context);
                        send(out, calls == null
                                ? CallsWire.error("not_allowed", t, "This device makes no phone calls.")
                                : calls.voice(control, secure ? Pairing.hex(fp) : null, secure, s.getInetAddress(), msg));
                        break;
                    }
                    case "bye":
                        return;
                    default:
                        send(out, new JSONObject().put("t", "error").put("code", "unknown").put("for", t));
                        break;
                }
            }
        } catch (IOException | JSONException e) {
            Log.i(LuchService.TAG, "connection " + address + " ended: " + e);
        } finally {
            PairPrompt left = asking.getAndSet(null);
            if (left != null) {   // the sender left while the TV was asking about it
                gate(context).promptEnded();
                left.dismiss();
            }
            DirectAsk unanswered = askingDirect.getAndSet(null);
            if (unanswered != null) unanswered.end(false, null);   // the sender left while the TV was asking
            TakeoverAsk takeover = askingTakeover.getAndSet(null);
            if (takeover != null) takeover.end();   // the same: its card goes, nobody is told
            if (overGroup != null) overGroup.left();
            open.remove(s);
            closeQuietly(s);
            if (path != null) path.close();
            if (control != null) {
                SENDERS.remove(control);
                ShowWatch.left(control);
                CallsHub calls = Calls.hub(context);
                if (calls != null) calls.left(control);
                MirrorSession.stopFromSender(control);
                PhotoSession.closeFrom(control);
                MediaCast.closeFrom(control);
                DocActivity.closeFrom(control);
                MirrorActivity.setLatencyLab(control, false);
                if (secure) CameraHost.session(context).closeFrom(control);
            }
            if (peerId != null && allowed.get() && ble == null && !onlyReport) Luch.disconnected(peerId);
        }
    }

    /** What a hello does on this connection. */
    enum Arrival {
        /** Discovery or a sender's menu asking who is here (PROTOCOL.md 1b, 4e): the welcome, and nothing else. */
        PROBE,
        /** Over Bluetooth, only to ask for "direct" (4m): not listed, no bench, no reports. */
        BLE,
        /** Paired over TLS, or with the code from this TV's screen or speaker: listed, the toast, the bench. */
        LET_IN,
        /** An older sender on the plain port: the person decides on the TV. */
        ASK,
    }

    /**
     * How a hello comes in. A probe is answered whoever else is connected or showing: it shows no toast, joins no
     * list, runs no bench and leaves another sender's session as it is (PROTOCOL.md 1b).
     */
    static Arrival arrival(JSONObject hello, boolean secure, boolean overBle, boolean token) {
        if (hello.optBoolean("probe")) return Arrival.PROBE;
        if (overBle) return Arrival.BLE;
        return secure || token ? Arrival.LET_IN : Arrival.ASK;
    }

    /**
     * A sender's {"t":"error"} about a line it does not know that this TV pushes by itself: an older sender answers
     * every {@code device} (PROTOCOL.md 4e, on each percent of the battery) with "unknown", and a log line for each
     * would fill the log. Nothing is lost: the line was only news.
     */
    static boolean unheardPush(JSONObject error) {
        return "device".equals(error.optString("for")) || "show_state".equals(error.optString("for"));
    }

    // ---- who may come in (PROTOCOL.md, section 3a) ----

    /**
     * The answer to a message of type {@code t} that is not let through, or null: before the connection is let in
     * (paired over TLS, or allowed on the TV) only FREE goes; over Bluetooth only the way to the network.
     */
    static JSONObject refused(String t, boolean allowed, boolean overBle) throws JSONException {
        if (FREE.contains(t)) return null;
        if (!allowed) {
            return new JSONObject().put("t", "error").put("code", "not_allowed").put("for", t)
                    .put("detail", "allow it on the TV first");
        }
        if (overBle && !Direct.MODE.equals(t)) {
            // Nothing to show, no addresses to send media to, no log.
            return new JSONObject().put("t", "error").put("code", "not_allowed").put("for", t)
                    .put("detail", "over Bluetooth only direct; join the network first");
        }
        return null;
    }

    /** Whether something is on the screen for a sender now: then an unknown one is asked about before any code. */
    private static boolean playing() {
        return MirrorSession.current != null || MediaCast.current != null || PhotoSession.current != null
                || DocActivity.current != null;
    }

    /**
     * A TLS sender's way in: paired, or asked about on the TV and paired with the code shown there. False: refused
     * (and told why); the connection is then closed by the caller.
     */
    private boolean admit(Socket s, BufferedReader in, OutputStream out, byte[] fpBytes, String id, String name,
            String address, boolean pairAgain) throws IOException, JSONException {
        Gate g = gate(context);
        String fp = Pairing.hex(fpBytes);
        Gate.Verdict v = g.check(fp, address, pairAgain);
        if (v == Gate.Verdict.PAIRED) return true;
        if (v != Gate.Verdict.PROMPT) {
            Log.i(LuchService.TAG, "pairing from " + address + " not asked: " + v);
            refuse(out, v == Gate.Verdict.BANNED ? "banned" : "busy", g.retryMs(fp, address));
            return false;
        }
        java.util.concurrent.LinkedBlockingQueue<String> answers = new java.util.concurrent.LinkedBlockingQueue<>();
        java.util.concurrent.atomic.AtomicBoolean codeShown = new java.util.concurrent.atomic.AtomicBoolean();
        // The next sender may be asked about as soon as the person has answered, not once this thread notices.
        java.util.concurrent.atomic.AtomicBoolean ended = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable endPrompt = () -> {
            if (ended.compareAndSet(false, true)) g.promptEnded();
        };
        PairPrompt prompt = null;
        try {
            String code = Pairing.newCode();
            boolean askFirst = playing();
            prompt = PairPrompt.show(context, name, false, askFirst ? null : code, new PairPrompt.Answer() {
                @Override
                public void allow() {
                    answers.add("allow");
                }

                @Override
                public void deny() {
                    g.strike(fp, address, name);
                    Luch.notifyListeners();   // the status screen lists a ban to lift
                    stopAsking("denied");
                }

                @Override
                public void close() {
                    stopAsking("dismissed");
                }

                /** While the code is up the connection's thread waits on the sender: end it from here. */
                private void stopAsking(String reason) {
                    endPrompt.run();
                    answers.add(reason);
                    if (codeShown.get()) {
                        WRITER.execute(() -> {
                            refuseQuietly(out, reason);
                            closeQuietly(s);
                        });
                    }
                }
            });
            if (askFirst) {
                send(out, new JSONObject().put("t", "pair").put("step", "allow"));
                String a = awaitAnswer(s, in, answers);
                if (!"allow".equals(a)) {
                    refuse(out, a == null ? "timeout" : a, 0);
                    return false;
                }
                prompt.showCode(code);
            }
            // From here a "deny" on the TV closes the connection; one that came just before is seen here.
            codeShown.set(true);
            if (!answers.isEmpty()) {
                refuse(out, answers.peek(), 0);
                return false;
            }
            send(out, new JSONObject().put("t", "pair").put("step", "code").put("digits", Pairing.DIGITS));
            boolean right;
            try {
                right = rounds(s, in, out, new Pairing(Pairing.RECEIVER, code, fpBytes, identity.fingerprint));
            } catch (SocketTimeoutException slow) {
                refuse(out, "timeout", 0);
                return false;
            }
            if (!answers.isEmpty()) return false;   // denied on the TV meanwhile
            if (!right) {
                g.strike(fp, address, name);
                Luch.notifyListeners();
                // The question is over before the sender hears it: one that tries again at once is asked, not "busy".
                endPrompt.run();
                // retry_s only when this refusal banned it.
                refuse(out, "wrong_code", g.banMs(fp, address));
                return false;
            }
            g.pair(fp, id, name);
            send(out, new JSONObject().put("t", "paired"));
            say(context.getString(R.string.toast_paired, name));
            Log.i(LuchService.TAG, "paired with " + name + " " + address);
            return true;
        } catch (IOException e) {
            if (!answers.isEmpty()) return false;   // denied or closed on the TV: already told
            throw e;
        } finally {
            endPrompt.run();   // first: whoever sees the card gone may ask at once
            if (prompt != null) prompt.dismiss();
            if (!s.isClosed()) s.setSoTimeout(PING_MS);
        }
    }

    /** The first answer on the TV, or null after ASK_MS or when the sender goes away meanwhile. */
    private static String awaitAnswer(Socket s, BufferedReader in, java.util.concurrent.BlockingQueue<String> answers)
            throws IOException {
        s.setSoTimeout(300);
        long until = System.currentTimeMillis() + ASK_MS;
        while (answers.isEmpty() && System.currentTimeMillis() < until) {
            try {
                String line = readLine(in);
                if (line == null || line.contains("\"bye\"")) return null;   // the sender gave up
            } catch (SocketTimeoutException quiet) {
                // the person is still deciding
            }
        }
        return answers.poll();
    }

    /** The code check, one round per digit, the sender opening first (Pairing). */
    private static boolean rounds(Socket s, BufferedReader in, OutputStream out, Pairing p)
            throws IOException, JSONException {
        for (int r = 0; r < Pairing.DIGITS; r++) {
            // The first commitment comes when the person has typed the code; the rest follow at once.
            s.setSoTimeout(r == 0 ? (int) CODE_MS : 5_000);
            JSONObject c = expect(in, out, "pair_commit", r);
            send(out, new JSONObject().put("t", "pair_commit").put("round", r).put("c", p.commit(r)));
            JSONObject o = expect(in, out, "pair_open", r);
            if (!p.check(r, c.optString("c"), o.optString("n"))) return false;
            send(out, new JSONObject().put("t", "pair_open").put("round", r).put("n", p.open(r)));
        }
        return true;
    }

    /** The next pairing message, which must be {@code type} for {@code round}; pings are answered on the way. */
    private static JSONObject expect(BufferedReader in, OutputStream out, String type, int round)
            throws IOException, JSONException {
        while (true) {
            String line = readLine(in);
            if (line == null) throw new IOException("the sender left while pairing");
            if (line.isEmpty()) continue;
            JSONObject m = new JSONObject(line);
            String t = m.optString("t");
            if (t.equals("ping")) {
                send(out, new JSONObject().put("t", "pong").put("n", m.optInt("n")));
                continue;
            }
            if (t.equals(type) && m.optInt("round", -1) == round) return m;
            throw new IOException("pairing: expected " + type + " " + round + ", got " + t);
        }
    }

    /** {"t":"pair_refused"}: why the sender is not let in, and when it may ask again. */
    private static void refuse(OutputStream out, String reason, long retryMs) throws IOException, JSONException {
        Log.i(LuchService.TAG, "pairing refused: " + reason
                + (retryMs > 0 ? ", retry in " + retryMs / 1000 + " s" : ""));
        JSONObject m = new JSONObject().put("t", "pair_refused").put("reason", reason);
        if (retryMs > 0) m.put("retry_s", (retryMs + 999) / 1000);
        // Banned (now, or by this very refusal): the person at the TV can lift it sooner (PROTOCOL.md 3a).
        if (retryMs > 0 && !reason.equals("busy")) m.put("detail", bannedDetail(retryMs));
        send(out, m);
    }

    /** What a banned sender is told: how long, and that the TV can lift it. */
    static String bannedDetail(long retryMs) {
        return "refused too often: not asked about for " + (retryMs + 59_999) / 60_000
                + " min, unless it is unblocked on the TV (Luch's settings, Unblock)";
    }

    private static void refuseQuietly(OutputStream out, String reason) {
        try {
            refuse(out, reason, 0);
        } catch (IOException | JSONException ignored) {
            // gone already
        }
    }

    /**
     * An older sender on the plain port: it cannot pair, so the TV asks about every connection of it, and "allow"
     * lets that connection in. Refusals count against its address; a refused connection is closed.
     */
    private void askOld(Socket s, OutputStream out, String name, String address, Runnable letIn,
            java.util.concurrent.atomic.AtomicReference<PairPrompt> asking) {
        Gate g = gate(context);
        Gate.Verdict v = g.check(null, address);
        if (v != Gate.Verdict.PROMPT) {
            long wait = g.retryMs(null, address);
            boolean other = g.prompting();
            Log.i(LuchService.TAG, "older sender " + name + " " + address + " not asked: " + v);
            WRITER.execute(() -> {
                try {
                    send(out, new JSONObject().put("t", "error").put("code", "not_allowed")
                            .put("detail", v == Gate.Verdict.BANNED ? bannedDetail(wait)
                                    : (other ? "the TV is asking about someone else" : "too many requests lately")
                                            + "; try again in " + (wait + 999) / 1000 + " s"));
                } catch (IOException | JSONException ignored) {
                }
                closeQuietly(s);
            });
            return;
        }
        Runnable timeout = () -> {
            PairPrompt p = asking.get();
            if (p != null) p.pressBack();
        };
        asking.set(PairPrompt.show(context, name, true, null, new PairPrompt.Answer() {
            @Override
            public void allow() {
                end();
                Log.i(LuchService.TAG, "older sender " + name + " " + address + " allowed on the TV");
                letIn.run();
            }

            @Override
            public void deny() {
                g.strike(null, address, name);
                Luch.notifyListeners();
                end();
                refuseOld("refused on the TV");
            }

            @Override
            public void close() {
                end();
                refuseOld("not allowed on the TV");
            }

            private void end() {
                main.removeCallbacks(timeout);
                PairPrompt p = asking.getAndSet(null);
                if (p == null) return;
                g.promptEnded();   // first: whoever sees the card gone may ask at once
                p.dismiss();
            }

            private void refuseOld(String why) {
                Log.i(LuchService.TAG, "older sender " + name + " " + address + ": " + why);
                WRITER.execute(() -> {
                    try {
                        send(out, new JSONObject().put("t", "error").put("code", "not_allowed").put("detail", why));
                    } catch (IOException | JSONException ignored) {
                    }
                    closeQuietly(s);
                });
            }
        }));
        main.postDelayed(timeout, ASK_MS);
    }

    // ---- "direct": a Wi-Fi Direct group for a sender with no network to this TV (PROTOCOL.md 4m) ----

    /** The group, or why not, to {@code reply}; the answer comes once the group is up. */
    private void handOutGroup(MirrorSession.Control reply) {
        DirectGroup.get(context, (g, code, detail) -> reply.send(g != null
                ? Direct.answer(g, LuchService.listening, tlsPort) : Direct.error(code, detail)));
    }

    /** One "direct" request asked about on the TV: Allow, Deny, Back or no answer in ASK_MS, answered once. */
    private final class DirectAsk implements PairPrompt.Answer, Runnable {
        private final MirrorSession.Control reply;
        private final String fp, address;
        private final java.util.concurrent.atomic.AtomicReference<DirectAsk> holder;
        private final java.util.concurrent.atomic.AtomicBoolean ended = new java.util.concurrent.atomic.AtomicBoolean();
        private volatile PairPrompt prompt;

        DirectAsk(MirrorSession.Control reply, String fp, String address,
                java.util.concurrent.atomic.AtomicReference<DirectAsk> holder) {
            this.reply = reply;
            this.fp = fp;
            this.address = address;
            this.holder = holder;
        }

        void show(String name) {
            prompt = PairPrompt.ask(context, name, context.getString(R.string.direct_ask, name), this);
            main.postDelayed(this, ASK_MS);
        }

        @Override
        public void allow() {
            if (end(false, null)) handOutGroup(reply);
        }

        @Override
        public void deny() {
            end(true, "refused on the TV");
        }

        @Override
        public void close() {
            end(false, "closed on the TV");
        }

        /** Nobody answered. */
        @Override
        public void run() {
            if (end(false, null)) reply.send(Direct.error("timeout", "nobody answered on the TV"));
        }

        /** Takes the card down; {@code denied} non-null is told to the sender. False when it had ended already. */
        boolean end(boolean deny, String denied) {
            if (!ended.compareAndSet(false, true)) return false;
            main.removeCallbacks(this);
            holder.compareAndSet(this, null);
            gate(context).promptEnded();   // first: whoever sees the card gone may ask at once
            DIRECT_ASKS.answered(fp, address, deny);
            PairPrompt p = prompt;
            if (p != null) p.dismiss();
            if (denied != null) reply.send(Direct.error("denied", denied));
            return true;
        }
    }

    /** The volume, after a change from a sender or from the remote, to every connected sender. */
    static void broadcastVolume(JSONObject v) {
        try {
            JSONObject msg = new JSONObject(v.toString()).put("t", "volume");
            for (MirrorSession.Control c : listening()) c.send(msg);
        } catch (JSONException ignored) {
        }
    }

    /** Volume changes made with the remote, passed on (at most every 200 ms, the bar sends many). */
    private void watchVolume() {
        volumeTell = () -> {
            JSONObject v = Remote.volume(context);
            if (v != null && !(SENDERS.isEmpty() && ShowWatch.PAIRED.isEmpty())) broadcastVolume(v);
        };
        android.content.BroadcastReceiver r = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context c, android.content.Intent i) {
                if (i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) != android.media.AudioManager.STREAM_MUSIC) return;
                main.removeCallbacks(volumeTell);
                main.postDelayed(volumeTell, 200);
            }
        };
        android.content.IntentFilter f = new android.content.IntentFilter("android.media.VOLUME_CHANGED_ACTION");
        f.addAction("android.media.STREAM_MUTE_CHANGED_ACTION");
        if (android.os.Build.VERSION.SDK_INT >= 33) context.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED);
        else context.registerReceiver(r, f);
    }

    private Runnable volumeTell;

    /** The battery's percent or cable changed: every connected sender shows it next to the TV (4e). */
    static void broadcastDevice(JSONObject device) {
        for (MirrorSession.Control c : listening()) c.send(device);
    }

    /** Who hears the TV's levels (4e): the connected senders, and quiet paired ones that watch the show (4o). */
    private static Set<MirrorSession.Control> listening() {
        Set<MirrorSession.Control> all = new java.util.LinkedHashSet<>(SENDERS);
        all.addAll(ShowWatch.PAIRED);
        return all;
    }

    /** A finished bench goes to every connected sender. */
    static void broadcastBench(JSONObject result) {
        try {
            JSONObject msg = new JSONObject(result.toString()).put("t", "bench_result");
            for (MirrorSession.Control c : SENDERS) c.send(msg);
        } catch (JSONException ignored) {
        }
    }

    /** The welcome; {@code paired}: the sender's certificate is pinned here, it sees the show in full (4o). */
    private JSONObject welcome(boolean secure, boolean paired, String fp) throws JSONException {
        Welcome w = new Welcome();
        w.secure = secure;
        w.tlsPort = tlsPort;
        w.id = Luch.id(context);
        w.name = Luch.name(context);
        w.model = Luch.model();
        w.decoders = BrokenDecoders.offered(Luch.decoders(), BrokenDecoders.get(context));
        w.max = Luch.maxSize();
        w.modes = Direct.withMode(BleWake.withMode(new JSONArray().put("mirror").put("photo").put("media")
                        .put("audio").put("doc").put("ink").put("latency").put(LogShare.MODE),
                        Nearby.unavailable(context)),
                DirectGroup.unavailable(context));
        w.apps = Remote.apps(context);
        w.mediaTypes = java.util.Arrays.asList(MediaLink.TYPES);
        w.imageTypes = ImageProbe.types(context);
        w.sleep = SleepService.state(context);
        w.volume = Remote.volume(context);
        w.show = ShowWatch.show(paired);
        w.sdk = android.os.Build.VERSION.SDK_INT;
        w.limits = Caps.limits();
        w.sync = SyncSession.capabilities();
        w.hw = Caps.collect(context);
        w.input = Caps.input(context);
        w.touchPoints = Caps.touchPoints(context);
        w.bench = Bench.cached(context);
        // Its camera and microphone for a computer (4q): said over TLS only, where they can be asked for.
        w.camera = secure ? CameraHost.welcome(context) : null;
        // Phone calls (4r): a paired computer hears its setting (off too, to offer the setup); anyone else, nothing.
        CallsHub calls = fp == null ? null : Calls.hub(context);
        if (calls != null) w.calls = calls.welcome(fp, secure);
        return w.json();
    }

    /** A line of at most MAX_LINE characters; longer ones end the connection. */
    private static String readLine(BufferedReader in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') return sb.toString();
            if (c != '\r') sb.append((char) c);
            if (sb.length() > MAX_LINE) throw new IOException("line too long");
        }
        return sb.length() == 0 ? null : sb.toString();
    }


    /** A mirroring or sound-only session from this connection (PROTOCOL.md 4, 4d). */
    private void startSession(Socket s, OutputStream out, MirrorSession.Control control, boolean secure, String peerApp,
            boolean peerInput, String peerName, JSONObject msg) throws IOException, JSONException {
        if ("audio".equals(msg.optString("mode")) && msg.optJSONObject("audio") == null) {
            send(out, new JSONObject().put("t", "error").put("code", "start_failed")
                    .put("detail", "mode audio needs an audio block"));
            return;
        }
        if (!"mirror".equals(msg.optString("mode")) && !"audio".equals(msg.optString("mode"))) {
            send(out, new JSONObject().put("t", "error").put("code", "start_failed")
                    .put("detail", "mode " + msg.optString("mode") + " not supported"));
            return;
        }
        // Sound in a format this receiver does not play: refused, so that the sender can start again without it
        // rather than show a picture that should have sound (PROTOCOL.md 4, audio).
        JSONObject audio = msg.optJSONObject("audio");
        String sound = audio == null ? null : audio.optString("codec", MirrorSession.OPUS);
        if (sound != null && !sound.equals(MirrorSession.OPUS) && !sound.equals(MirrorSession.PCM)) {
            send(out, new JSONObject().put("t", "error").put("code", "codec").put("detail", sound).put("for", "start"));
            return;
        }
        try {
            msg.put("_app", peerApp).put("_input", peerInput).put("_name", peerName);
            // Over TLS the media is sealed with a key of this session, given only in the ready.
            byte[] key = secure ? MediaCrypt.newKey() : null;
            int[] ports = MirrorSession.start(context, control, msg, s.getInetAddress(), key);
            JSONObject ready = new JSONObject().put("t", "ready")
                    .put("video_port", ports[0]).put("audio_port", ports[1]);
            if (key != null) {
                ready.put("crypt", "aes-128-gcm")
                        .put("key", android.util.Base64.encodeToString(key, android.util.Base64.NO_WRAP));
            }
            send(out, ready);
            Log.i(LuchService.TAG, "mirror from " + peerName + ": " + msg);
        } catch (IOException | RuntimeException e) {
            send(out, new JSONObject().put("t", "error").put("code", "start_failed")
                    .put("detail", String.valueOf(e)));
        }
    }

    private void showPhotos(OutputStream out, MirrorSession.Control control, String address, String peerName,
            JSONObject msg) throws IOException, JSONException {
        try {
            PhotoSession s = PhotoSession.open(context, control, address, msg);
            // photo_ready once the screen is up, else screen_not_shown.
            ScreenOpener.cast(context, "photo", PhotoActivity.class, control, peerName,
                    () -> PhotoSession.current == s, () -> PhotoSession.closeFrom(control));
        } catch (IOException | RuntimeException e) {
            send(out, new JSONObject().put("t", "error").put("code", "photo_failed")
                    .put("detail", String.valueOf(e.getMessage())));
        }
    }

    /**
     * The refusal of a media cast nothing of which plays here; when it is the TV's decoders, said so (PROTOCOL.md 4b,
     * "why" and "format"), which is not a failure to report.
     */
    static JSONObject mediaFailed(MediaCast.NoSource e) throws JSONException {
        JSONObject err = new JSONObject().put("t", "error").put("code", "media_failed").put("for", "media")
                .put("detail", String.valueOf(e.getMessage()));
        if (e.cannotDecode != null) {
            JSONObject format = new JSONObject(e.cannotDecode.toString());
            format.remove("detail");
            err.put("why", "cannot_decode").put("format", format);
        }
        return err;
    }

    private void playMedia(OutputStream out, MirrorSession.Control control, String address, String peerName,
            JSONObject msg) throws IOException, JSONException {
        try {
            MediaCast m = MediaCast.open(context, control, address, msg);
            // media_ready once the player is up, else screen_not_shown.
            ScreenOpener.cast(context, "media", MediaActivity.class, control, peerName,
                    () -> MediaCast.current == m, () -> MediaCast.closeFrom(control), m::ready);
            Log.i(LuchService.TAG, "media from " + peerName);
        } catch (MediaLink.BadLink e) {
            send(out, new JSONObject().put("t", "error").put("code", "bad_link").put("for", "media")
                    .put("detail", e.getMessage()));
        } catch (MediaCast.NoSource e) {
            send(out, mediaFailed(e));
        } catch (RuntimeException e) {
            send(out, new JSONObject().put("t", "error").put("code", "media_failed").put("for", "media")
                    .put("detail", String.valueOf(e.getMessage())));
        }
    }

    private void showDoc(OutputStream out, MirrorSession.Control control, String address, String peerName,
            JSONObject msg) throws IOException, JSONException {
        try {
            DocActivity.Doc d = DocActivity.open(context, control, address, msg);
            // doc_ready once the file is in and the screen up (held till then); not up: screen_not_shown.
            ScreenOpener.cast(context, "doc", DocActivity.class, control, peerName,
                    () -> DocActivity.current == d, () -> DocActivity.closeFrom(control), d::shown);
        } catch (MediaLink.BadLink e) {
            send(out, new JSONObject().put("t", "error").put("code", "bad_link").put("for", "doc")
                    .put("detail", e.getMessage()));
        }
    }

    // ---- who may take the screen ----------------------------------------------------------------------------

    /** The computer (its hello's id) behind each connection: one computer's mirror and cast connections are one. */
    private static final java.util.Map<MirrorSession.Control, String> SENDER_IDS =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    interface Show {
        void run(JSONObject msg) throws IOException, JSONException;
    }

    /** The connection whose show is on the screen (mirroring, photos, a video, a document), or null. */
    static MirrorSession.Control onScreen() {
        MirrorSession m = MirrorSession.current;
        if (m != null && !m.ended()) return m.control;
        PhotoSession p = PhotoSession.current;
        if (p != null) return p.control;
        MediaCast c = MediaCast.current;
        if (c != null) return c.control;
        DocActivity.Doc d = DocActivity.current;
        return d == null ? null : d.control;
    }

    /** What is on the screen, by the message that started it: "start", "photo", "media", "doc" or null. */
    static String onScreenKind() {
        MirrorSession m = MirrorSession.current;
        if (m != null && !m.ended()) return "start";
        if (PhotoSession.current != null) return "photo";
        if (MediaCast.current != null) return "media";
        return DocActivity.current != null ? "doc" : null;
    }

    /** The hello id behind a connection, or null. */
    static String senderId(MirrorSession.Control c) {
        return SENDER_IDS.get(c);
    }

    /** Whether two connections are the same computer's. */
    static boolean sameSender(MirrorSession.Control a, MirrorSession.Control b) {
        if (a == b) return true;
        String x = SENDER_IDS.get(a);
        return x != null && x.equals(SENDER_IDS.get(b));
    }

    /**
     * A show from {@code control}: with nothing on the screen, or with this computer's own show on it, it simply goes
     * on (the old one ends: the same person wants something else shown). Another computer's show is on: the TV asks
     * whether to let this one take over; Deny, Back or no answer is "busy", as before.
     */
    private void takeScreen(OutputStream out, MirrorSession.Control control,
            java.util.concurrent.atomic.AtomicReference<TakeoverAsk> asking, String name, String what, JSONObject msg,
            Show show) throws IOException, JSONException {
        MirrorSession.Control shown = onScreen();
        // A show that never came up and waits for the person is on nobody's screen: nobody is asked about it.
        if (shown == null || sameSender(shown, control) || ScreenOpener.waiting(shown)) {
            // The same connection's same kind of show replaces itself (another quality, a new screen mode, the next
            // photos): that goes through as before. Anything else of this computer's ends what is shown first.
            if (shown != null && !(shown == control && what.equals(onScreenKind()))) clearScreen();
            ShowWatch.appGone();   // a show of Luch's own comes in front of an app a sender opened (4o)
            show.run(msg);
            return;
        }
        if (asking.get() != null || !gate(context).takeCard()) {
            // One question on the TV at a time (PROTOCOL.md 3a, 4): a pairing or another question has the card.
            send(out, new JSONObject().put("t", "error").put("code", "busy").put("for", what)
                    .put("detail", "the TV is asking something else; try again in a moment"));
            return;
        }
        TakeoverAsk ask = new TakeoverAsk(out, what, msg, show, asking);
        asking.set(ask);
        ask.show(name);
    }

    /**
     * One "may this computer's show take the screen?" question: Allow, Deny, Back, no answer in ASK_MS or its sender
     * leaving, answered once; it holds the TV's one card (Gate) until then.
     */
    private final class TakeoverAsk implements PairPrompt.Answer, Runnable {
        private final OutputStream out;
        private final String what;
        private final JSONObject msg;
        private final Show show;
        private final java.util.concurrent.atomic.AtomicReference<TakeoverAsk> holder;
        private final java.util.concurrent.atomic.AtomicBoolean ended = new java.util.concurrent.atomic.AtomicBoolean();
        private volatile PairPrompt prompt;

        TakeoverAsk(OutputStream out, String what, JSONObject msg, Show show,
                java.util.concurrent.atomic.AtomicReference<TakeoverAsk> holder) {
            this.out = out;
            this.what = what;
            this.msg = msg;
            this.show = show;
            this.holder = holder;
        }

        void show(String name) {
            prompt = PairPrompt.ask(context, name, context.getString(R.string.takeover_ask, name), this);
            main.postDelayed(this, ASK_MS);
        }

        @Override
        public void allow() {
            if (!end()) return;
            new Thread(() -> {
                try {
                    clearScreen();
                    ShowWatch.appGone();
                    show.run(msg);
                } catch (IOException | JSONException ignored) {
                    // the connection went while the TV was asking
                }
            }, "luch-takeover").start();
        }

        @Override
        public void deny() {
            if (end()) busy("refused on the TV");
        }

        @Override
        public void close() {
            if (end()) busy("refused on the TV");
        }

        /** Nobody answered. */
        @Override
        public void run() {
            if (end()) busy("nobody answered on the TV");
        }

        /** Takes the card down and gives it back; false when it had ended already. */
        boolean end() {
            if (!ended.compareAndSet(false, true)) return false;
            main.removeCallbacks(this);
            holder.compareAndSet(this, null);
            gate(context).promptEnded();   // first: whoever sees the card gone may ask at once
            PairPrompt p = prompt;
            if (p != null) p.dismiss();
            return true;
        }

        /** The sender is told no; on the writer's thread, as Deny, Back and the timeout come on the main one. */
        private void busy(String why) {
            WRITER.execute(() -> {
                try {
                    send(out, new JSONObject().put("t", "error").put("code", "busy").put("for", what).put("detail", why));
                } catch (IOException | JSONException ignored) {
                    // the sender is gone
                }
            });
        }
    }

    /** Ends what is on the screen to make room; a show of another connection is told it was replaced. */
    private static void clearScreen() {
        MirrorSession m = MirrorSession.current;
        if (m != null && !m.ended()) m.stopByReceiver("replaced");
        PhotoSession p = PhotoSession.current;
        if (p != null) {
            tellReplaced(p.control);
            PhotoSession.closeFrom(p.control);
        }
        MediaCast c = MediaCast.current;
        if (c != null) {
            tellReplaced(c.control);
            MediaCast.closeFrom(c.control);
        }
        DocActivity.Doc d = DocActivity.current;
        if (d != null) {
            tellReplaced(d.control);
            DocActivity.closeFrom(d.control);
        }
    }

    private static void tellReplaced(MirrorSession.Control c) {
        try {
            c.send(new JSONObject().put("t", "stop").put("by", "receiver").put("reason", "replaced"));
        } catch (JSONException ignored) {
        }
    }

    /** One connection's way back to its sender, and when that sender last said anything on it. */
    private static final class Conn implements MirrorSession.Control {
        private final OutputStream out;
        private final SenderPath path;
        private volatile long heardAt = android.os.SystemClock.uptimeMillis();

        Conn(OutputStream out, SenderPath path) {
            this.out = out;
            this.path = path;
        }

        @Override
        public SenderPath path() {
            return path;
        }

        /** Callers may be on the main thread (the screen closing): the write goes to a thread of its own. */
        @Override
        public void send(JSONObject msg) {
            WRITER.execute(() -> {
                try {
                    ControlServer.send(out, msg);
                } catch (IOException ignored) {
                    // the connection is going; its reader ends the session
                }
            });
        }

        @Override
        public long heardAt() {
            return heardAt;
        }

        void heard() {
            heardAt = android.os.SystemClock.uptimeMillis();
        }
    }

    private static void send(OutputStream out, JSONObject msg) throws IOException {
        synchronized (out) {
            out.write((msg.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    private void say(String text) {
        main.post(() -> Toast.makeText(context, text, Toast.LENGTH_SHORT).show());
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }
}
