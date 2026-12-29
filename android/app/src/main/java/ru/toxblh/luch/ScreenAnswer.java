// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * This phone being asked for its screen (PROTOCOL.md 4n): the ask port, announced as {@code ask=} in its
 * {@code _luchsrc._tcp}. A device comes over TLS with the certificate this phone pinned for it, says
 * {@code screen_request}, and its person's question is put to the {@link Host}. Android asks for every screen capture
 * itself, so there is no "Allow always" here: a yes is always this person's, given now. Plain Java, for the JVM tests.
 */
final class ScreenAnswer {
    static final int PORT = 47804;
    private static final int HELLO_MS = 5_000, CONNS = 16, CONNS_PER_ADDRESS = 4;

    interface Host {
        /** The fingerprint this phone pinned for a receiver, as hex; null for one it never paired with. */
        String pin(String receiverId);

        /** Whether this phone's screen is on that receiver now. */
        boolean showing(String receiverId);

        /** Whether this phone is busy with another show, its own or one it receives. */
        boolean busy();

        /** Puts the question to the person; false when there is no way to (4n, 8). */
        boolean ask(Question q);

        /** The question no longer stands: the device left, or nobody answered in time. */
        void withdraw(Question q);

        /** A line for the log; the port itself knows nothing of Android's. */
        void log(String line);
    }

    /** One question; answered once, by the person or by its end. */
    static final class Question {
        final String id, name;
        final InetAddress from;
        private final SSLSocket socket;
        private final Runnable denied;
        private final AtomicBoolean over = new AtomicBoolean();

        Question(String id, String name, InetAddress from, SSLSocket socket, Runnable denied) {
            this.id = id;
            this.name = name;
            this.from = from;
            this.socket = socket;
            this.denied = denied;
        }

        /** Yes, and then {@code start}; nothing when the question was over already. */
        void yes(Runnable start) {
            if (over.compareAndSet(false, true)) say(answer("yes", null, 0), start);
        }

        void deny() {
            if (!over.compareAndSet(false, true)) return;
            denied.run();
            say(answer("no", "denied", 0), null);
        }

        void dismissed() {
            if (over.compareAndSet(false, true)) say(answer("no", "dismissed", 0), null);
        }

        /** On a thread of its own: the person's answer comes on the main one, where the network is not allowed. */
        private void say(JSONObject line, Runnable then) {
            Thread t = new Thread(() -> {
                try {
                    send(socket, line);
                } catch (IOException gone) {
                    return;   // the device left: nothing is shown to nobody
                } finally {
                    closeQuietly(socket);
                }
                if (then != null) then.run();
            }, "luch-ask-answer");
            t.setDaemon(true);
            t.start();
        }
    }

    // ---- the rule (4n, 3 and 4; luch-parity spec/screen_request.json with the setting "ask") ----

    static final int BUSY_RETRY_S = 30, PACE = 5, PACE_WINDOW_S = 600, STRIKES = 3, STRIKE_WINDOW_S = 3600;

    /**
     * What a request is answered without the person: a {@code screen_answer}, or null to ask. {@code asked} and
     * {@code denied}: how many seconds ago this device's questions and its Denies were.
     */
    static JSONObject decide(boolean paired, boolean showing, boolean busy, List<Long> asked, List<Long> denied) {
        if (!paired) return answer("no", "not_paired", 0);
        if (showing) return answer("yes", null, 0);
        long wait = over(denied, STRIKES, STRIKE_WINDOW_S);
        if (wait > 0) return answer("no", "denied", wait);
        if (busy) return answer("no", "busy", BUSY_RETRY_S);
        wait = over(asked, PACE, PACE_WINDOW_S);
        return wait > 0 ? answer("no", "busy", wait) : null;
    }

    /** Seconds until fewer than {@code limit} of {@code ages} fall within {@code window}; 0 when fewer already do. */
    private static long over(List<Long> ages, int limit, int window) {
        List<Long> within = new ArrayList<>();
        for (long a : ages) if (a < window) within.add(a);
        if (within.size() < limit) return 0;
        java.util.Collections.sort(within);
        return window - within.get(limit - 1);
    }

    static JSONObject answer(String what, String reason, long retryS) {
        try {
            JSONObject o = new JSONObject().put("t", "screen_answer").put("answer", what);
            if (reason != null) o.put("reason", reason);
            if (retryS > 0) o.put("retry_s", retryS);
            return o;
        } catch (JSONException e) {
            throw new AssertionError(e);
        }
    }

    // ---- the port ----

    private final Host host;
    private final int askMs;
    private SSLServerSocket server;
    private final Map<String, Integer> open = new HashMap<>();
    /** By certificate: when (ms) its questions and its Denies were. */
    private final Map<String, Deque<Long>> asked = new HashMap<>(), denied = new HashMap<>();
    private Question up;

    ScreenAnswer(Host host, int askMs) {
        this.host = host;
        this.askMs = askMs;
    }

    /** Listens on {@code port}, any free one when it is taken; the port it got. */
    int start(Identity me, int port) throws IOException, GeneralSecurityException {
        SSLServerSocket s = listen(me, port);
        s.setNeedClientAuth(true);
        server = s;
        Thread t = new Thread(() -> accept(s), "luch-asked");
        t.setDaemon(true);
        t.start();
        return s.getLocalPort();
    }

    private static SSLServerSocket listen(Identity me, int port) throws IOException, GeneralSecurityException {
        SSLServerSocket s = (SSLServerSocket) me.tls().getServerSocketFactory().createServerSocket();
        try {
            s.setReuseAddress(true);
            DualStack.bind(s, port);
            return s;
        } catch (IOException taken) {
            s.close();
            if (port == 0) throw taken;
            return listen(me, 0);
        }
    }

    void stop() {
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
            // closed already
        }
        Question q;
        synchronized (this) {
            q = up;
        }
        if (q != null) {
            q.dismissed();
            host.withdraw(q);
        }
    }

    private void accept(ServerSocket s) {
        while (!s.isClosed()) {
            Socket c;
            try {
                c = s.accept();
            } catch (IOException e) {
                if (s.isClosed()) return;
                try {
                    Thread.sleep(100);   // out of descriptors: not a busy loop
                } catch (InterruptedException end) {
                    return;
                }
                continue;
            }
            String from = Address.text(c.getInetAddress());
            synchronized (this) {
                int all = 0;
                for (int n : open.values()) all += n;
                Integer here = open.get(from);
                if (all >= CONNS || (here != null && here >= CONNS_PER_ADDRESS)) {
                    dropRaw(c);
                    continue;
                }
                open.put(from, here == null ? 1 : here + 1);
            }
            Thread t = new Thread(() -> {
                try {
                    one((SSLSocket) c);
                } catch (IOException | JSONException | GeneralSecurityException | RuntimeException e) {
                    host.log("asked for the screen: " + e.getMessage());
                } finally {
                    closeQuietly(c);
                    synchronized (this) {
                        int left = open.get(from) - 1;
                        if (left == 0) open.remove(from);
                        else open.put(from, left);
                    }
                }
            }, "luch-asked-one");
            t.setDaemon(true);
            t.start();
        }
    }

    /** One beyond the limit, off the accepting thread: a TLS close may wait for its peer. */
    private static void dropRaw(Socket c) {
        Thread t = new Thread(() -> closeQuietly(c), "luch-asked-drop");
        t.setDaemon(true);
        t.start();
    }

    private void one(SSLSocket s) throws IOException, JSONException, GeneralSecurityException {
        // The handshake and the request together: a peer that sends a byte now and then gets no longer.
        Deadline late = new Deadline(s, HELLO_MS);
        String first;
        String fp;
        try {
            s.setTcpNoDelay(true);
            s.setEnabledProtocols(ScreenAsk.tls12and13(s.getSupportedProtocols()));
            s.startHandshake();
            fp = Pairing.hex(Identity.fingerprint((X509Certificate) s.getSession().getPeerCertificates()[0]));
            first = ScreenAsk.line(s.getInputStream());
        } finally {
            late.cancel();
        }
        if (first == null) return;
        JSONObject req = new JSONObject(first);
        if (!"screen_request".equals(req.optString("t"))) {
            send(s, new JSONObject().put("t", "error").put("code", "unknown").put("for", req.optString("t")));
            return;
        }
        String id = req.optString("id");
        String pin = host.pin(id);
        boolean paired = pin != null && MessageDigest.isEqual(pin.toLowerCase(java.util.Locale.ROOT)
                .getBytes(StandardCharsets.US_ASCII), fp.getBytes(StandardCharsets.US_ASCII));
        Question q = new Question(id, name(req.optString("name")), s.getInetAddress(), s, () -> note(denied, fp));
        JSONObject now;
        boolean showing = paired && host.showing(id);
        synchronized (this) {
            now = decide(paired, showing, up != null || host.busy(), ages(asked, fp), ages(denied, fp));
            if (now == null) {
                up = q;
                note(asked, fp);
            }
        }
        if (now != null) {
            host.log("asked for the screen: " + now);
            send(s, now);
            return;
        }
        try {
            send(s, answer("asking", null, 0));
            if (!host.ask(q)) {
                if (q.over.compareAndSet(false, true)) send(s, answer("no", "unavailable", 0));
                return;
            }
            // Until the person answers (Question closes the socket), the device leaves, or the time is up.
            s.setSoTimeout(askMs);
            try {
                s.getInputStream().read();
                if (q.over.compareAndSet(false, true)) host.withdraw(q);
            } catch (SocketTimeoutException nobody) {
                if (q.over.compareAndSet(false, true)) {
                    host.withdraw(q);
                    send(s, answer("no", "timeout", 0));
                }
            } catch (IOException closed) {
                if (q.over.compareAndSet(false, true)) host.withdraw(q);
            }
        } finally {
            synchronized (this) {
                if (up == q) up = null;
            }
        }
    }

    private synchronized void note(Map<String, Deque<Long>> of, String fp) {
        Deque<Long> d = of.get(fp);
        if (d == null) of.put(fp, d = new ArrayDeque<>());
        d.addLast(System.currentTimeMillis());
        while (d.size() > PACE) d.removeFirst();
    }

    private static List<Long> ages(Map<String, Deque<Long>> of, String fp) {
        List<Long> out = new ArrayList<>();
        Deque<Long> d = of.get(fp);
        if (d != null) for (long at : d) out.add(Math.max(0, (System.currentTimeMillis() - at) / 1000));
        return out;
    }

    /** A name as it may be shown: one line, at most 200 characters. */
    static String name(String s) {
        return ScreenAsk.name(s == null ? "" : s.replaceAll("\\p{Cntrl}+", " "), "?");
    }

    private static void send(SSLSocket s, JSONObject line) throws IOException {
        s.getOutputStream().write((line + "\n").getBytes(StandardCharsets.UTF_8));
        s.getOutputStream().flush();
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // closed already
        }
    }

    /** Closes a connection that is not done in time, whatever it is waiting in. */
    private static final class Deadline {
        private static final java.util.concurrent.ScheduledThreadPoolExecutor CLOCK = clock();
        private final java.util.concurrent.ScheduledFuture<?> end;

        private static java.util.concurrent.ScheduledThreadPoolExecutor clock() {
            java.util.concurrent.ScheduledThreadPoolExecutor c = new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, "luch-asked-clock");
                t.setDaemon(true);
                return t;
            });
            c.setKeepAliveTime(10, java.util.concurrent.TimeUnit.SECONDS);
            c.allowCoreThreadTimeOut(true);
            c.setRemoveOnCancelPolicy(true);
            return c;
        }

        Deadline(Socket s, int ms) {
            end = CLOCK.schedule(() -> closeQuietly(s), ms, java.util.concurrent.TimeUnit.MILLISECONDS);
        }

        void cancel() {
            end.cancel(false);
        }
    }
}
