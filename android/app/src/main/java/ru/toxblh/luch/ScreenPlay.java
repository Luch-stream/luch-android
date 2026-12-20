// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.util.Collections;

/**
 * Files on a TV that only takes a screen stream (Miracast on the network or over Wi-Fi Direct), as OtherLink's player:
 * the phone makes the stream itself. A photo (or a presentation's page) goes as a still ({@link ScreenStills}); a
 * video or a sound is decoded on the phone and encoded again into the same stream ({@link #media}, ScreenMedia in the
 * app), paused, sought and stopped from the show's notification as on the other ways, its position told by
 * {@link #poll}. One sink for the whole show, opened at {@link #connect}. Plain Java: the sink is a fake in the tests,
 * the media player a fake too.
 */
final class ScreenPlay implements OtherLink.Player {
    /** Plays a file into an open sink. */
    interface Media {
        /**
         * Starts {@code src} (one of this phone's own links, read without the network: ShareServer.sourceOf) at
         * {@code startS} s, paused when asked; returns once it is decoding.
         */
        Run start(ShareServer.Source src, String mime, ScreenSink sink, ScreenSink.Format format, double startS,
                  boolean paused) throws IOException;
    }

    /** One file playing into the sink. */
    interface Run {
        void play();

        void pause();

        void seek(double s);

        /** "loading", "playing", "paused", "ended" or "error". */
        String state();

        /** Why it is "error", else null. */
        String detail();

        /** Where it is and how long it is, s (-1 and 0 when unknown). */
        double pos();

        double dur();

        /** The TV asked for a key frame. */
        void keyWanted();

        /** Stops decoding and frees the codecs; the sink stays. Safe twice. */
        void stop();
    }

    /** The app's (ScreenMedia, Android 6+); null in plain Java and on older phones: no videos on these TVs. */
    static volatile Media media;
    /** How often pictures go again while nothing else does: Miracast sinks want a stream that keeps coming. */
    static volatile long againMs = 1000;
    /** The picture size asked of the sink (it agrees on its own mode). */
    static final int W = 1920, H = 1080;
    /** The most of a photo's bytes read whole. */
    static final int PHOTO_MAX = 32 << 20;

    private final OtherTv tv;
    private final Sinks sinks;
    private volatile ScreenSink sink;
    private volatile ScreenSink.Format format;
    private volatile ScreenStills stills;
    private volatile Run run;
    private volatile String endedWhy;
    private volatile boolean ended, closed;

    /** Makes the sink for a TV (ScreenSinks.make in the app). */
    interface Sinks {
        ScreenSink make(OtherTv tv, Link.Ui ui);
    }

    ScreenPlay(OtherTv tv) {
        this(tv, ScreenSinks::make);
    }

    ScreenPlay(OtherTv tv, Sinks sinks) {
        this.tv = tv;
        this.sinks = sinks;
    }

    @Override
    public org.json.JSONObject connect() throws IOException {
        return connect(null);
    }

    @Override
    public org.json.JSONObject connect(Link.Ui ui) throws IOException {
        ScreenSink s = sinks.make(tv, ui);
        if (s == null) throw new Link.Failure("unsupported", tv.way + " takes no screen from this phone");
        s.onKeyFrameWanted(this::keyWanted);
        s.onEnded(why -> {
            endedWhy = why;
            ended = true;
        });
        sink = s;
        if (closed) {
            s.close();
            throw new IOException("closed");
        }
        // sound too: a video's goes with it (a photo sends none)
        format = s.open(W, H, Collections.singleton(AirPlayMirror.AVC), true);
        if (closed) throw new IOException("closed");
        return null;
    }

    private void keyWanted() {
        ScreenStills st = stills;
        if (st != null) st.keyWanted();
        Run r = run;
        if (r != null) r.keyWanted();
    }

    @Override
    public void show(OtherLink.Item item) throws IOException {
        ScreenSink s = sink;
        if (s == null || closed) throw new IOException("not connected");
        if (ended) throw new IOException(endedWhy != null ? endedWhy : "the TV ended the show");
        if (item.photo) {
            byte[] jpeg;
            try {
                jpeg = ShareServer.readOwn(item.url, PHOTO_MAX);
            } catch (ShareServer.TooBig big) {
                throw new Link.Failure("unsupported", "the photo is too big to make a picture of here");
            }
            stopRun();
            ScreenStills st;
            synchronized (this) {
                st = stills;
                if (st == null) stills = st = new ScreenStills(s, format, 2, againMs);
            }
            st.show(jpeg);
            return;
        }
        Media m = media;
        if (m == null) throw new Link.Failure("unsupported", "this phone plays no files into a screen stream");
        ShareServer.Source src = ShareServer.sourceOf(item.url);
        ScreenStills st;
        synchronized (this) {
            st = stills;
            stills = null;
        }
        if (st != null) st.close();
        stopRun();
        run = m.start(src, item.mime, s, format, 0, item.paused);
    }

    private void stopRun() {
        Run r = run;
        run = null;
        if (r != null) r.stop();
    }

    @Override
    public void command(String what, double pos) throws IOException {
        Run r = run;
        if (r == null) throw new IOException("nothing plays");
        switch (what) {
            case "play":
                r.play();
                break;
            case "pause":
                r.pause();
                break;
            case "seek":
                r.seek(pos);
                break;
            default:
                throw new IOException("no " + what + " here");
        }
    }

    @Override
    public OtherLink.Seen poll(long ms) throws IOException {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
        OtherLink.Seen seen = new OtherLink.Seen();
        if (ended) {
            seen.state = "idle";
            return seen;
        }
        Run r = run;
        if (r == null) return seen;   // a picture: nothing to tell
        seen.state = r.state();
        seen.detail = r.detail();
        seen.pos = r.pos();
        seen.dur = r.dur();
        return seen;
    }

    @Override
    public boolean sendsPhotoBytes() {
        return true;   // the phone makes the picture: no TV fetches its link
    }

    @Override
    public void stop() {
        stopRun();
        ScreenStills st = stills;
        stills = null;
        if (st != null) st.close();
    }

    @Override
    public void close() {
        closed = true;
        stop();
        ScreenSink s = sink;
        if (s != null) ScreenSinks.closeAside(s);
    }
}
