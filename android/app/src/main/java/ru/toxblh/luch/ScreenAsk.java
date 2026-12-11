// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;

/**
 * This TV asking a computer for its screen (PROTOCOL.md 4n): TLS to the sender's ask port with this receiver's own
 * certificate, the sender's checked against the pin of its pairing, then {@code screen_request} and the sender's
 * answers. The sender decides; on yes it starts its usual mirror, which comes in through ControlServer as any other.
 * The wire and the reading are plain Java (the JVM tests drive them against a sender made of keystores).
 */
final class ScreenAsk {
    /** The question waits 60 s on the sender; a little more here before giving up on it. */
    static final int ANSWER_MS = 70_000;
    /** After a yes, the sender's mirror should come within this. */
    static final long START_MS = 20_000;

    enum Kind {
        /** Connecting and sending the request. */
        CONNECTING,
        /** The sender's person is being asked. */
        ASKING,
        /** Yes: the sender now starts its mirror. */
        YES,
        /** No, for {@link State#reason}. */
        NO,
        /** No answer: the connection failed or broke ({@link State#detail} says how). */
        FAILED
    }

    /** Where a request stands. */
    static final class State {
        final Kind kind;
        final String reason, detail;
        /** With NO: the seconds after which the TV may ask again, -1 when the sender said none. */
        final int retryS;
        /** With YES: the sender's "Allow always" answered, nobody was asked. */
        final boolean remembered;

        State(Kind kind, String reason, String detail, int retryS, boolean remembered) {
            this.kind = kind;
            this.reason = reason;
            this.detail = detail;
            this.retryS = retryS;
            this.remembered = remembered;
        }

        static State of(Kind kind) {
            return new State(kind, "", "", -1, false);
        }

        static State failed(String detail) {
            return new State(Kind.FAILED, "", detail, -1, false);
        }

        /** Whether nothing more comes after it. */
        boolean last() {
            return kind == Kind.YES || kind == Kind.NO || kind == Kind.FAILED;
        }
    }

    interface Listener {
        void state(State s);
    }

    private ScreenAsk() {
    }

    /** The request: this receiver's id and name (screen_request.json). */
    static JSONObject request(String id, String name, String app) throws JSONException {
        JSONObject r = new JSONObject().put("t", "screen_request").put("id", id).put("name", name(name, "TV"));
        if (app != null && !app.isEmpty()) r.put("app", app);
        return r;
    }

    /**
     * A sender's line as a state: {@code screen_answer} (asking, yes or no; an unknown answer is a refusal of its
     * own), an {@code error} (an older sender, or one that does not take requests) as a refusal, anything else null.
     */
    static State read(JSONObject line) {
        String t = line.optString("t");
        if ("error".equals(t)) {
            return new State(Kind.NO, "unavailable", line.optString("detail", ""), -1, false);
        }
        if (!"screen_answer".equals(t)) return null;
        String answer = line.optString("answer");
        int retry = line.has("retry_s") ? Math.max(0, line.optInt("retry_s", -1)) : -1;
        switch (answer) {
            case "asking":
                return State.of(Kind.ASKING);
            case "yes":
                return new State(Kind.YES, "", "", -1, line.optBoolean("remembered", false));
            default:
                return new State(Kind.NO, line.optString("reason", "unavailable"), line.optString("detail", ""), retry,
                        false);
        }
    }

    /**
     * The words for a state, as a string taking the sender's name (and, for the *_retry ones, the wait as words). An
     * unknown reason is the sender's own detail when it gave one ({@code R.string.ask_unavailable} otherwise).
     */
    static int words(State s) {
        switch (s.kind) {
            case CONNECTING:
                return R.string.ask_connecting;
            case ASKING:
                return R.string.ask_waiting;
            case YES:
                return R.string.ask_starting;
            case FAILED:
                return R.string.ask_failed;
            default:
                break;
        }
        boolean later = s.retryS > 0;
        switch (s.reason) {
            case "denied":
                return later ? R.string.ask_denied_retry : R.string.ask_denied;
            case "never":
                return R.string.ask_never;
            case "not_paired":
                return R.string.ask_not_paired;
            case "busy":
                return later ? R.string.ask_busy_retry : R.string.ask_busy;
            case "timeout":
                return R.string.ask_timeout;
            case "dismissed":
                return R.string.ask_dismissed;
            default:
                return R.string.ask_unavailable;
        }
    }

    /** A wait in words' numbers: whole seconds under a minute, else minutes rounded up. */
    static int[] wait(int seconds) {
        return seconds < 60 ? new int[]{R.string.ask_seconds, Math.max(1, seconds)}
                : new int[]{R.string.ask_minutes, (seconds + 59) / 60};
    }

    /** A sender nearby: whether this TV can ask it, has to pair first, or the sender takes no requests. */
    enum Can {
        ASK,
        PAIR_FIRST,
        NO
    }

    /** {@code paired}: the ids of the senders this TV paired with (Gate). */
    static Can can(Luch.Peer p, List<String> paired) {
        if (p.askPort <= 0 || !p.screen) return Can.NO;
        return paired.contains(p.id) ? Can.ASK : Can.PAIR_FIRST;
    }

    /**
     * The paired fingerprints of sender {@code id}: Gate keeps its pairings by key, so one that paired again under a
     * new key may have two. Empty when this TV never paired with it.
     */
    static List<byte[]> pinsOf(List<Gate.Sender> paired, String id) {
        List<byte[]> out = new ArrayList<>();
        for (Gate.Sender s : paired) {
            byte[] fp = s.id.equals(id) ? Pairing.unhex(s.fp) : null;
            if (fp != null) out.add(fp);
        }
        return out;
    }

    static boolean pinned(List<byte[]> pins, byte[] seen) {
        for (byte[] p : pins) if (MessageDigest.isEqual(p, seen)) return true;
        return false;
    }

    /** An ask port as the TXT says it: a port number, else 0 (none). */
    static int port(String txt) {
        try {
            int p = Integer.parseInt(txt.trim());
            return p > 0 && p <= 65535 ? p : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** This TV's name as the schema takes it: 1 to 200 characters. */
    static String name(String name, String fallback) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) n = fallback;
        return n.length() > 200 ? n.substring(0, 200) : n;
    }

    static List<String> ids(List<Gate.Sender> paired) {
        List<String> out = new ArrayList<>();
        for (Gate.Sender s : paired) out.add(s.id);
        return out;
    }

    /** A request under way: {@link #cancel} withdraws it (the sender takes its question away). */
    static final class Run {
        private volatile Socket socket;
        private volatile boolean cancelled;

        /**
         * Withdraws the request. Called on the main thread (the dialog's Cancel): closing a TLS socket writes its
         * close_notify, network that StrictMode refuses there (NetworkOnMainThreadException, LUCH-6H), so the socket
         * is closed on a thread of its own.
         */
        void cancel() {
            cancelled = true;
            Socket s = socket;
            if (s == null) return;
            Thread t = new Thread(() -> {
                try {
                    s.close();
                } catch (IOException ignored) {
                    // closed already
                }
            }, "luch-ask-close");
            t.setDaemon(true);
            t.start();
        }

        boolean cancelled() {
            return cancelled;
        }

        /**
         * The whole request on {@code raw} (unconnected, bound as the caller wants) to {@code at}: TLS with
         * {@code keys}, the sender's certificate checked against {@code pin}, the request, and every answer to
         * {@code l} until the last one. Never throws: a failure is a FAILED state. Nothing after a cancel.
         */
        void ask(Socket raw, InetSocketAddress at, KeyManager keys, List<byte[]> pins, JSONObject request, Listener l) {
            socket = raw;
            try {
                if (cancelled) return;
                l.state(State.of(Kind.CONNECTING));
                raw.connect(at, 4000);
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(new KeyManager[]{keys}, new TrustManager[]{new Identity.AnyCertificate()}, null);
                SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(raw, at.getHostString(), at.getPort(), true);
                socket = s;
                s.setSoTimeout(8000);
                s.setEnabledProtocols(tls12and13(s.getSupportedProtocols()));
                s.startHandshake();
                Certificate[] chain = s.getSession().getPeerCertificates();
                byte[] seen = chain.length > 0 && chain[0] instanceof X509Certificate
                        ? Identity.fingerprint((X509Certificate) chain[0]) : null;
                // Only the computer this TV paired with: another one at its address or under its name gets nothing.
                if (seen == null || !pinned(pins, seen)) {
                    s.close();
                    if (!cancelled) l.state(new State(Kind.NO, "not_paired", "", -1, false));
                    return;
                }
                OutputStream out = s.getOutputStream();
                out.write((request.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                s.setSoTimeout(ANSWER_MS);
                java.io.InputStream in = s.getInputStream();
                while (true) {
                    String line = line(in);
                    if (line == null) {
                        if (!cancelled) l.state(State.failed("closed"));
                        return;
                    }
                    State st;
                    try {
                        st = read(new JSONObject(line));
                    } catch (JSONException e) {
                        continue;
                    }
                    if (st == null || cancelled) continue;
                    l.state(st);
                    if (st.last()) {
                        s.close();
                        return;
                    }
                }
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                if (!cancelled) l.state(State.failed(e.getMessage() == null ? e.toString() : e.getMessage()));
            } finally {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // closed already
                }
            }
        }
    }

    /** TLS 1.2 and 1.3 of what the platform has (PROTOCOL.md 4n): nothing older. */
    static String[] tls12and13(String[] supported) {
        List<String> out = new ArrayList<>();
        for (String p : supported) if (p.equals("TLSv1.2") || p.equals("TLSv1.3")) out.add(p);
        return out.toArray(new String[0]);
    }

    /** One line of at most 64 KiB (PROTOCOL.md 3), null at the end; a longer one is read past and skipped. */
    static String line(java.io.InputStream in) throws IOException {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        boolean tooLong = false;
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                if (!tooLong) return new String(b.toByteArray(), StandardCharsets.UTF_8);
                tooLong = false;
                b.reset();
                continue;
            }
            if (b.size() >= 65536) {
                tooLong = true;
                b.reset();
            }
            if (!tooLong) b.write(c);
        }
        return null;
    }

    /** Asks sender {@code p} on a thread of its own; the listener hears every state there. */
    static Run start(Context context, Luch.Peer p, Listener l) {
        Run run = new Run();
        Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                Identity me = Identity.load(app, Identity.ALIAS);
                List<byte[]> pins = pinsOf(ControlServer.gate(app).paired(), p.id);
                JSONObject req = request(Luch.id(app), name(Luch.name(app), Luch.model()),
                        "luch-android/" + BuildConfig.VERSION_NAME);
                Socket raw = new Socket();
                InetSocketAddress at = Address.socketAddress(p.address, p.askPort);
                LanRoute.bind(app, raw, at.getAddress());
                run.ask(raw, at, Identity.keyManager(me.key, me.cert), pins, req, l);
            } catch (IOException | GeneralSecurityException | JSONException | RuntimeException e) {
                if (!run.cancelled()) l.state(State.failed(String.valueOf(e.getMessage())));
            }
        }, "luch-screen-ask").start();
        return run;
    }
}
