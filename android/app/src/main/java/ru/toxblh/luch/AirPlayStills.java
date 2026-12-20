// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.util.Collections;

/**
 * Photos on an AirPlay TV that shows none by its bytes (no {@code PUT /photo}, feature 1; a TV of the old way), as
 * luch-linux's airplay/still.rs and the Mac's AirPlayStills.swift: each photo becomes one H.264 IDR picture
 * ({@link #coder}, MediaCodec in the app), made two IDRs with different {@code idr_pic_id}s that take turns
 * ({@link AirPlayStill#pair}: two IDRs in a row must not share an id), shown over a mirroring session
 * ({@link AirPlayScreen}, no sound) three times at once (XGIMI's decoder shows the first late), again when the TV asks
 * for a key frame and every 10 s. Plain Java: the coder is the app's, a fake one in the tests.
 */
final class AirPlayStills {
    /** A photo as one Annex-B access unit: SPS, PPS and an IDR picture of {@code w}x{@code h}, the photo fitted in. */
    interface Coder {
        byte[] encode(byte[] jpeg, int w, int h) throws IOException;
    }

    /** Set by the app (StillEncoder); null where none: no stills then. */
    static volatile Coder coder;
    /** How often the picture goes again while nothing else does (still.rs AGAIN); the tests make it short. */
    static volatile long againMs = 10_000;
    /** How many times a new photo goes at once. */
    static final int BURST = 3;
    /** The largest still sent (still.rs: at most 1920x1080). */
    static final int MAX_W = 1920, MAX_H = 1080;

    private final OtherTv tv;
    private final Link.Ui ui;
    /** The session, and the one being opened (its pairing may wait for a code): a Stop closes either without the lock. */
    private volatile AirPlayScreen screen, opening;
    /** The pictures kept up on it (ScreenStills). */
    private volatile ScreenStills stills;
    private volatile boolean closed, ended;
    private volatile String endedWhy;

    AirPlayStills(OtherTv tv, Link.Ui ui) {
        this.tv = tv;
        this.ui = ui;
    }

    /** Whether photos can go as stills to {@code tv}: it takes screen mirroring, and the phone has a coder. */
    static boolean possible(OtherTv tv, long features) {
        return coder != null && OtherTv.bit(features, OtherTv.F_SCREEN)
                && (tv.homekit() || OtherTv.bit(features, OtherTv.F_FAIRPLAY));
    }

    /** Shows {@code jpeg}: the session made at the first photo, the picture sent in a burst, then kept up. */
    synchronized void show(byte[] jpeg) throws IOException {
        if (closed) throw new IOException("closed");
        if (ended) throw new IOException(endedWhy != null ? endedWhy : "the TV ended the photos");
        if (coder == null) throw new Link.Failure("unsupported", AirPlayPlay.NO_PHOTO);
        if (screen == null) {
            AirPlayScreen s = new AirPlayScreen(tv, ui);
            s.onKeyFrameWanted(() -> {
                ScreenStills st = stills;
                if (st != null) st.keyWanted();
            });
            s.onEnded(why -> {
                endedWhy = why;
                ended = true;
                ScreenStills st = stills;
                if (st != null) st.close();
            });
            opening = s;
            ScreenSink.Format format;
            try {
                if (closed) throw new IOException("closed");
                format = s.open(MAX_W, MAX_H, Collections.singleton(AirPlayMirror.AVC), false);
                screen = s;
            } finally {
                opening = null;
            }
            if (closed) {
                s.close();
                throw new IOException("closed");
            }
            stills = new ScreenStills(s, format, BURST, againMs);
        }
        stills.show(jpeg);
    }

    void close() {
        closed = true;
        ScreenStills st = stills;
        if (st != null) st.close();
        // not under the lock: show() holds it through the open, the pairing and its code included
        AirPlayScreen o = opening, s = screen;
        screen = null;
        if (o != null) o.close();
        if (s != null) s.close();
    }
}
