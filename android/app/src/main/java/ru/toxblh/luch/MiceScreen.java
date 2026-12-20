// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * The screen on a Miracast sink on the network, as luchd's Mirror reaches one: a plain invitation first
 * (MiracastMice); a sink that turns it down (set to ask for a PIN, or its person pressed Deny: both close the
 * connection) is asked the secure way, the sink shows its PIN, the person types it here ({@link Link.Ui#micePin}),
 * and once it is proved both ways the session goes on as without one. A wrong PIN ends that connection: the next
 * secure one makes the sink show a new PIN, asked for again, {@link #TRIES} in all. A TV that asked for a PIN once
 * is asked the secure way at once next time (while the app runs); if that is turned down at once (its PIN switched
 * off since), it is invited plainly again, as the first time. Plain Java, driven in the JVM tests against the
 * fake MICE sink (MiceScreenTest).
 */
final class MiceScreen implements ScreenSink, ScreenProfile {
    static final int TRIES = 3;
    /** Why it ended without a session: the person typed no PIN. */
    static final String NO_PIN = "no PIN was typed";
    static final String WRONG_PINS = "wrong PIN " + TRIES + " times";

    /** The TVs (by id) that asked for a PIN since the app started. */
    private static final Set<String> ASK_PIN = Collections.synchronizedSet(new HashSet<String>());

    private final InetSocketAddress at;
    private final String id, tvName, ourName;
    private final Link.Ui ui;
    private final WfdSession.Wish wish;
    private volatile Runnable keyFrame;
    private volatile Ended ended;
    private volatile MiracastMice now;
    private volatile boolean closing;

    MiceScreen(OtherTv tv, String ourName, Link.Ui ui, WfdSession.Wish wish) {
        this(new InetSocketAddress(tv.address, tv.port), tv.id, tv.name, ourName, ui, wish);
    }

    MiceScreen(InetSocketAddress at, String id, String tvName, String ourName, Link.Ui ui, WfdSession.Wish wish) {
        this.at = at;
        this.id = id;
        this.tvName = tvName;
        this.ourName = ourName == null || ourName.isEmpty() ? "Luch" : ourName;
        this.ui = ui;
        this.wish = wish;
    }

    /** Whether {@code id} asked for a PIN before (tests). */
    static boolean asksPin(String id) {
        return ASK_PIN.contains(id);
    }

    static void forget(String id) {
        ASK_PIN.remove(id);
    }

    private MiracastMice make() throws IOException {
        if (closing) throw new IOException(WfdSession.STOPPED);
        MiracastMice m = new MiracastMice(at, tvName, ourName, wish);
        m.onKeyFrameWanted(keyFrame);
        m.onEnded(ended);
        now = m;
        if (closing) {
            m.close();
            throw new IOException(WfdSession.STOPPED);
        }
        return m;
    }

    @Override
    public Format open(int screenW, int screenH, Set<String> mimes, boolean sound) throws IOException {
        boolean asking = !ASK_PIN.contains(id);
        if (asking) {
            try {
                return make().open(screenW, screenH, mimes, sound);
            } catch (IOException e) {
                if (closing || e.getMessage() == null || !e.getMessage().contains(MiracastMice.REFUSED)) throw e;
                WfdSession.log("the sink refused a plain invitation, asking for its PIN");
                ASK_PIN.add(id);
            }
        }
        boolean remembered = !asking, wrong = false;
        for (int i = 0; i < TRIES; i++) {
            MiracastMice m = make();
            try {
                m.secure();   // the sink shows its PIN now
            } catch (IOException e) {
                m.close();
                if (closing || !remembered || i > 0 || MiracastMice.worthAnotherWay(e.getMessage())) throw e;
                // asked the secure way only because it asked for a PIN before, and it answered (not unreachable):
                // its PIN may be off now (or another sink has that name since), so a plain invitation as the first
                // time, a PIN again if that is refused
                WfdSession.log("the sink turned down the secure way it asked for before, inviting it plainly");
                ASK_PIN.remove(id);
                return open(screenW, screenH, mimes, sound);
            }
            String pin;
            try {
                pin = ui == null ? null : ui.micePin(tvName, wrong);
            } catch (InterruptedException e) {
                m.close();
                Thread.currentThread().interrupt();
                throw new IOException(WfdSession.STOPPED);
            }
            if (closing) {
                m.close();
                throw new IOException(WfdSession.STOPPED);
            }
            if (pin == null) {
                m.close();
                throw new IOException(NO_PIN);
            }
            try {
                m.pin(pin);
            } catch (IOException e) {
                m.close();
                if (e.getMessage() != null && e.getMessage().contains("wrong PIN")) {
                    wrong = true;
                    continue;
                }
                throw e;
            }
            return m.open(screenW, screenH, mimes, sound);
        }
        throw new IOException(WRONG_PINS);
    }

    @Override
    public void video(byte[] annexB, long captureNanos, boolean key, byte[] config) throws IOException {
        MiracastMice m = now;
        if (m != null) m.video(annexB, captureNanos, key, config);
    }

    @Override
    public void audio(byte[] pcm, int length, long captureNanos) throws IOException {
        MiracastMice m = now;
        if (m != null) m.audio(pcm, length, captureNanos);
    }

    @Override
    public void onKeyFrameWanted(Runnable ask) {
        keyFrame = ask;
    }

    @Override
    public void onEnded(Ended why) {
        ended = why;
    }

    @Override
    public String avcProfile() {
        MiracastMice m = now;
        return m != null ? m.avcProfile() : null;
    }

    @Override
    public int keyFrameEveryMs() {
        MiracastMice m = now;
        return m != null ? m.keyFrameEveryMs() : 0;
    }

    @Override
    public void close() {
        closing = true;
        MiracastMice m = now;
        if (m != null) m.close();
    }
}
