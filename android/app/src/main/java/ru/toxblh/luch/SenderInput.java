// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The phone as a sender obeying the receiver's input (PROTOCOL.md 4i), one mirroring session's part: "input" in the
 * hello (Android 7+), the answer to {@code input_request} (no, and why, when Luch's control service is off; else the
 * person's once/always/no), the datagrams read off the session's video socket, tracked (InputTracker) and carried
 * out by ControlService. A new {@code ready} (a new size) is a new flow: a new token, tracker and key, granted again.
 */
final class SenderInput {
    /** What the phone injects: touches and the stylus as one finger, the pointer, Back and Home from a keyboard. */
    static final String[] ACCEPT = {"touch", "pointer", "keyboard"};
    private static final String PREFS = "luch_input";
    private static final int CANNOT_NOTIFICATION = 12;

    /** The hello's {@code want}: "input" only where gestures can be made (Android 7+). */
    static String[] want(int sdk) {
        return sdk >= InputWords.MIN_SDK ? new String[] {"mirror", "show", "input"} : new String[] {"mirror", "show"};
    }

    /** One session's permission, as the Mac's and luchd's: asked once, the answer holds for the session. */
    static final class Gate {
        /** "once", "always", "no", or null before an answer. */
        String answered;
        boolean asking;

        /** The answer to send at once ("no", or the one given before), or null: ask the person (or wait). */
        String request(InputWords.Reason cannot) {
            if (cannot != null) return "no";   // not stored: turned on meanwhile, the next request asks
            if (answered != null) return answered;
            return null;
        }

        /** Whether the person is to be asked now (no question on the screen already). */
        boolean ask() {
            if (asking || answered != null) return false;
            asking = true;
            return true;
        }

        void answer(String a) {
            asking = false;
            answered = a;
        }

        boolean granted() {
            return answered != null && !"no".equals(answered);
        }

        /** Control taken back (the service went off): the next request asks again. */
        void revoke() {
            answered = null;
        }
    }

    /** The {@code input} message for a grant: token, what is accepted, the area in dp, sealed when asked. */
    static JSONObject message(String grant, long token, int[] area, boolean sealed) throws JSONException {
        JSONObject m = new JSONObject().put("t", "input").put("grant", grant);
        if ("no".equals(grant)) return m;
        JSONArray accept = new JSONArray();
        for (String a : ACCEPT) accept.put(a);
        m.put("token", String.format("%016x", token)).put("accept", accept)
                .put("area", new JSONArray().put(area[0]).put(area[1]));
        if (sealed) m.put("sealed", true);
        return m;
    }

    /** One picture's flow: its token, tracker and key. */
    /** Where a flow's events go: ControlService in the app, a list in the tests. */
    interface Sink {
        void put(List<InputTracker.Event> events);

        /** Control's end: these last events (what was held, let go), then nothing of it stays on the screen. */
        void end(List<InputTracker.Event> release);
    }

    /**
     * One picture's flow: its token, tracker and key. Its events are handed on under its lock, so none taken before
     * its release can land after the release's own.
     */
    static final class Flow {
        final long token;
        final InputTracker tracker;
        final MediaCrypt seal;
        final InetAddress peer;
        final int port;
        private final Sink sink;
        /** Released (a new picture's flow took over, or the end): what comes after brings nothing. */
        private boolean dead;

        Flow(long token, MediaCrypt seal, InetAddress peer, int port, Sink sink) {
            this.token = token;
            this.tracker = new InputTracker(token);
            this.seal = seal;
            this.peer = peer;
            this.port = port;
            this.sink = sink;
        }

        private List<InputTracker.Event> out(List<InputTracker.Event> events) {
            if (!events.isEmpty()) sink.put(events);
            return events;
        }

        synchronized List<InputTracker.Event> take(byte[] buf, int len, long now) {
            return dead ? java.util.Collections.<InputTracker.Event>emptyList() : out(tracker.take(buf, len, seal, now));
        }

        synchronized List<InputTracker.Event> watchdog(long now) {
            return dead ? java.util.Collections.<InputTracker.Event>emptyList() : out(tracker.watchdog(now));
        }

        /** Control taken back: everything held let go and control's end; the flow goes on (maybe granted again). */
        synchronized List<InputTracker.Event> letGo() {
            List<InputTracker.Event> up = dead ? java.util.Collections.<InputTracker.Event>emptyList()
                    : tracker.releaseAll();
            sink.end(up);
            return up;
        }

        /**
         * Everything held let go, once; nothing more from this flow. {@code ending}: the session's end, control's end
         * follows in the same step (else a new picture's flow takes over).
         */
        synchronized List<InputTracker.Event> release(boolean ending) {
            List<InputTracker.Event> up = dead ? java.util.Collections.<InputTracker.Event>emptyList()
                    : tracker.releaseAll();
            dead = true;
            if (ending) sink.end(up);
            else out(up);
            return up;
        }
    }

    interface Out {
        void send(JSONObject o) throws IOException;
    }

    private final Context context;
    private final Luch.Receiver to;
    private final Out out;
    /** Sends off the threads that ask (the main thread among them). */
    private final ExecutorService sending = Executors.newSingleThreadExecutor();
    private final Gate gate = new Gate();
    /** The person's answer to this session's question (one object, so the question can be withdrawn). */
    private final InputAsk.Reply reply = this::answered;
    /** This session's input as ControlService takes it: only while this session owns control (ControlService.claim). */
    private final Sink control = new Sink() {
        @Override
        public void put(List<InputTracker.Event> events) {
            ControlService.inject(SenderInput.this, events);
        }

        @Override
        public void end(List<InputTracker.Event> release) {
            ControlService.end(SenderInput.this, release);
        }
    };
    private boolean receiverCan, receiverSeals;
    private volatile Flow flow;
    private volatile boolean granted, stopped;
    private Thread reader;

    SenderInput(Context context, Luch.Receiver to, Out out) {
        this.context = context.getApplicationContext();
        this.to = to;
        this.out = out;
    }

    /** The receiver's welcome: whether it captures any input, whether it seals it. */
    synchronized void welcome(JSONObject w) {
        JSONArray input = w.optJSONArray("input");
        receiverCan = input != null && input.length() > 0;
        receiverSeals = w.optBoolean("input_sealed");
    }

    /**
     * A picture started ({@code ready}): input comes back on its video socket from {@code peer}:{@code port}. With an
     * answer of this session, or an "always" from before, the grant goes out at once under a new token.
     */
    synchronized void started(DatagramSocket udp, InetAddress peer, int port, String key) {
        if (!receiverCan || stopped) return;
        MediaCrypt seal = null;
        if (receiverSeals && key != null && !key.isEmpty()) {
            try {
                seal = new MediaCrypt(android.util.Base64.decode(key, android.util.Base64.NO_WRAP));
            } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
                Log.w(LuchService.TAG, "input: no key for sealed input: " + e);
            }
        }
        granted = false;   // the new flow is granted again below (or not at all)
        Flow old = flow;
        flow = new Flow(token(), seal, peer, port, control);
        if (old != null) old.release(false);
        if (reader == null) {
            reader = new Thread(() -> read(udp), "luch-sender-input");
            reader.start();
        }
        if (gate.answered == null && !gate.asking && ControlService.on() && always()) gate.answer("always");
        if (gate.granted() && !ControlService.on()) {
            // granted before, the service off since: this new picture is not controlled, and the person is told
            gate.revoke();
            ControlService.end(this, java.util.Collections.<InputTracker.Event>emptyList());
            sendRaw(offMessage());
            tellCannot(InputWords.Reason.SERVICE_OFF);
        } else if (gate.granted()) {
            grant(gate.answered);
        }
    }

    /**
     * The control service went off while control was granted (the reader's check): {@code "grant":"off"} (4i),
     * everything let go, and the person told why; the next request asks again. Once: the check runs outside the lock.
     */
    private synchronized void takeBack() {
        if (stopped || !granted) return;
        granted = false;
        gate.revoke();
        Flow f = flow;
        if (f != null) f.letGo();   // the held input let go, then control's end: nothing gathered is swiped
        else ControlService.end(this, java.util.Collections.<InputTracker.Event>emptyList());
        sendRaw(offMessage());
        tellCannot(InputWords.Reason.SERVICE_OFF);
    }

    static JSONObject offMessage() {
        try {
            return new JSONObject().put("t", "input").put("grant", "off");
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long token() {
        long t = 0;
        while (t == 0) t = new SecureRandom().nextLong();
        return t;
    }

    /** {@code {"t":"input_request"}}: answered at once, or the person is asked. True when the message was input's. */
    synchronized boolean handle(JSONObject m) {
        if (!"input_request".equals(m.optString("t"))) return false;
        if (stopped) return true;   // the session ended: no question, no answer
        InputWords.Reason cannot = InputWords.reason(Build.VERSION.SDK_INT, ControlService.on());
        // the service back on after it was taken back: an "always" from before holds again
        if (cannot == null && gate.answered == null && !gate.asking && always()) gate.answer("always");
        String now = flow == null ? "no" : gate.request(cannot);
        if (cannot != null) tellCannot(cannot);
        if (now != null) {
            if ("no".equals(now)) send("no", 0, false);
            else grant(now);
            return true;
        }
        if (gate.ask()) InputAsk.ask(context, to.name, reply);
        return true;
    }

    private synchronized void answered(String a) {
        if (stopped) return;   // the session ended meanwhile: nothing kept, nothing sent
        gate.answer(a);
        if ("always".equals(a)) prefs().edit().putBoolean(to.id, true).apply();
        if (gate.granted() && ControlService.on() && flow != null) {
            grant(a);
        } else {
            granted = false;
            send("no", 0, false);
        }
    }

    private void grant(String a) {
        Flow f = flow;
        ControlService.claim(this);   // posted before any of this grant's events
        granted = true;
        cancelCannot();
        send(a, f.token, f.seal != null);
        Log.i(LuchService.TAG, "input: " + a + " to " + to.name + (f.seal != null ? ", sealed" : ""));
    }

    private void send(String grant, long token, boolean sealed) {
        try {
            sendRaw(message(grant, token, area(), sealed));
        } catch (JSONException e) {
            Log.w(LuchService.TAG, "input: " + e);
        }
    }

    /** Off the asking thread (the main thread among them); nothing once the session ended. */
    private synchronized void sendRaw(JSONObject m) {
        if (stopped) return;
        try {
            sending.execute(() -> {
                try {
                    out.send(m);
                } catch (IOException e) {
                    Log.i(LuchService.TAG, "input: the answer did not go: " + e);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ended) {
            // shut down at the session's end meanwhile
        }
    }

    private SharedPreferences prefs() {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private boolean always() {
        return prefs().getBoolean(to.id, false);
    }

    /** The screen in dp: relative motion counts in these (ControlService). */
    private int[] area() {
        DisplayMetrics dm = new DisplayMetrics();
        ((WindowManager) context.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
        return new int[] {Math.round(dm.widthPixels / dm.density), Math.round(dm.heightPixels / dm.density)};
    }

    /** The person is told why the TV cannot control the phone, and where to change that. */
    private void tellCannot(InputWords.Reason r) {
        String[] w = InputWords.local(context, r, to.name);
        android.app.Notification.Builder b = InputAsk.builder(context).setSmallIcon(R.drawable.ic_luch)
                .setContentTitle(w[0]).setContentText(w[1])
                .setStyle(new android.app.Notification.BigTextStyle().bigText(w[1])).setAutoCancel(true);
        if (r == InputWords.Reason.SERVICE_OFF) {
            b.setContentIntent(PendingIntent.getActivity(context, CANNOT_NOTIFICATION,
                    // what the service does first, then the settings (Play's prominent disclosure)
                    new android.content.Intent(context, ControlDisclosure.class)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        }
        ((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE)).notify(CANNOT_NOTIFICATION, b.build());
        cannotShown = true;
        Log.i(LuchService.TAG, "input: " + to.name + " cannot control this phone: " + r);
    }

    private boolean cannotShown;

    /** The "cannot control" notification goes once it is no longer so (granted, or the session's end). */
    private void cancelCannot() {
        if (!cannotShown) return;
        cannotShown = false;
        ((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(CANNOT_NOTIFICATION);
    }

    /** The session ended: the question withdrawn, everything held let go, the pointer hidden, the thread ends. */
    synchronized void stop() {
        if (stopped) return;
        stopped = true;
        sending.shutdown();
        InputAsk.withdraw(context, reply);
        cancelCannot();
        granted = false;   // the reader takes nothing more
        Flow f = flow;
        if (f != null) f.release(true);   // the held input let go, then control's end: nothing gathered is swiped
        else ControlService.end(this, java.util.Collections.<InputTracker.Event>emptyList());
    }

    /** The video socket's incoming datagrams: input from the receiver, others dropped; the watchdog every 100 ms. */
    private void read(DatagramSocket udp) {
        byte[] buf = new byte[2048];
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        long tick = 0;
        try {
            udp.setSoTimeout(100);
            while (!stopped && !udp.isClosed()) {
                try {
                    p.setLength(buf.length);
                    udp.receive(p);
                    Flow f = flow;
                    // before the grant, from elsewhere or to another picture's port: dropped
                    if (f != null && granted && Address.sameSource(f.peer, p.getAddress()) && f.port == p.getPort()) {
                        f.take(buf, p.getLength(), SystemClock.elapsedRealtime());
                    }
                } catch (SocketTimeoutException quiet) {
                    // the watchdog below
                }
                long now = SystemClock.elapsedRealtime();
                if (now - tick >= 100) {
                    tick = now;
                    Flow f = flow;
                    if (f != null) f.watchdog(now);
                    if (granted && !ControlService.on()) takeBack();
                }
            }
        } catch (IOException closed) {
            // the session's socket closed: the end
        } finally {
            Flow f = flow;
            if (f != null) f.release(stopped);
        }
    }
}
