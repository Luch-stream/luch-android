// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;

/**
 * Pictures as stills over any {@link ScreenSink} that is open (AirPlay mirroring, Miracast on the network or over
 * Wi-Fi Direct, Cast Streaming): each picture one H.264 IDR picture ({@link AirPlayStills#coder}) made two IDRs with
 * different {@code idr_pic_id}s that take turns ({@link AirPlayStill#pair}: two IDRs in a row must not share an id),
 * sent {@code burst} times at once (a TV's decoder may show the first late), again when the TV asks for a key frame
 * ({@link #keyWanted}) and every {@code againMs} while nothing else goes. The sink is the owner's: {@link #close} stops
 * the stills, never the sink. Plain Java, as luch-linux's airplay/still.rs; the coder is the app's, a fake in the tests.
 */
final class ScreenStills {
    private final ScreenSink sink;
    private final ScreenSink.Format format;
    private final int burst;
    private final long againMs;
    private final AirPlayStill.Turns turns = new AirPlayStill.Turns(null);
    private final Object wake = new Object();
    private volatile boolean closed, keyAsked, up;
    private Thread again;
    /** How many pictures went to the sink (bursts and repeats), for the tests and the log. */
    private volatile int sent;

    ScreenStills(ScreenSink sink, ScreenSink.Format format, int burst, long againMs) {
        this.sink = sink;
        this.format = format;
        this.burst = Math.max(1, burst);
        this.againMs = Math.max(10, againMs);
    }

    /** Whether the phone can make stills at all (it has an H.264 encoder for them). */
    static boolean possible() {
        return AirPlayStills.coder != null;
    }

    /** {@code jpeg} fitted into the sink's picture, sent in a burst, then kept up. */
    void show(byte[] jpeg) throws IOException {
        AirPlayStills.Coder c = AirPlayStills.coder;
        if (c == null) throw new Link.Failure("unsupported", AirPlayPlay.NO_PHOTO);
        showEncoded(c.encode(jpeg, format.width, format.height));
    }

    /** A picture already one Annex-B access unit (SPS, PPS and an IDR): sent in a burst, then kept up. */
    synchronized void showEncoded(byte[] au) throws IOException {
        if (closed) throw new IOException("closed");
        byte[][] pair = AirPlayStill.pair(au);
        if (pair == null) throw new IOException("the still's encoder made no IDR picture the TV can be given twice");
        turns.show(pair);
        up = true;
        if (again == null) {
            again = new Thread(this::keepUp, "luch-screen-stills");
            again.setDaemon(true);
            again.start();
        }
        for (int i = 0; i < burst; i++) send();
    }

    /** The TV asked for a key frame: the picture goes again at once. */
    void keyWanted() {
        keyAsked = true;
        synchronized (wake) {
            wake.notifyAll();
        }
    }

    int sent() {
        return sent;
    }

    private void send() throws IOException {
        if (!up || closed) return;
        byte[] p = turns.next();
        if (p != null) {
            sink.video(p, System.nanoTime(), true, null);
            sent++;
        }
    }

    private void keepUp() {
        while (!closed) {
            synchronized (wake) {
                try {
                    if (!keyAsked && !closed) wake.wait(againMs);
                } catch (InterruptedException e) {
                    return;
                }
            }
            keyAsked = false;
            if (closed) return;
            try {
                synchronized (this) {
                    send();
                }
            } catch (IOException gone) {
                return;
            }
        }
    }

    /** No more pictures from here (the sink goes on: a video may take it next). */
    void close() {
        closed = true;
        synchronized (wake) {
            wake.notifyAll();
        }
    }
}
