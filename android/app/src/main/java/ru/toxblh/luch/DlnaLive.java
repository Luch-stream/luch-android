// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The phone's screen as one live MPEG-TS for a DLNA renderer, as luchd's tv/live_ts.rs makes it: H.264 High at level
 * 4.2 and AAC in ADTS on the AOSP layout (MpegTs), a PCR before every piece, PAT and PMT before every key frame and
 * at least every 100 ms, each PTS 200 ms ahead of the PCR, the clock starting at 1 s. Every connection (a TV probes,
 * then plays) gets everything from the next key frame on, which is asked for when it joins; one more than
 * {@link #QUEUE} pieces behind waits for the next key frame again. Plain Java.
 */
final class DlnaLive {
    static final String MIME = "video/mp2t";
    static final String FILE = "screen.ts";
    /** contentFeatures.dlna.org of a live stream: no seeking, not converted, streaming, DLNA 1.5, no profile name. */
    static final String DLNA_LIVE = "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000";
    static final int FPS = 30;
    static final int BITRATE = 8_000_000;
    static final int GOP_MS = 1000;
    /** About how late the screen shows on the TV: its player buffers before it plays (2 to 5 s). */
    static final int SCREEN_MS = 3000;
    static final long FETCH_WITHIN_MS = 30_000;
    /**
     * How far each PTS is ahead of the PCR: all the time a TV that keeps to the PCR has for the network and its
     * decoders. 200 ms was less than a Wi-Fi's stall once the AAC encoder took its 45, and the sound ran dry (an LG
     * crackled, silence included); 0.7 s is what FFmpeg's muxer gives.
     */
    static final long LEAD_US = 700_000, START_US = 1_000_000, PSI_EVERY_US = 100_000;
    static final int QUEUE = 128;
    static final String LIVE_REFUSED = "will not play this phone's screen as a live video";
    static final String LIVE_UNFETCHED = "did not fetch this phone's screen";
    static final String LIVE_FAILED = "could not play this phone's screen";

    static final class Client {
        final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE);
        volatile boolean gone;
        boolean joined;
    }

    private final Runnable keyFrame;
    private final boolean aac;
    private final MpegTs.Mux mux;
    private final MpegTs.Out out = new MpegTs.Out();
    private final List<Client> clients = new ArrayList<>();
    private long base = -1, pcr, psi = -1;
    private volatile boolean over;
    final AtomicLong frames = new AtomicLong(), idr = new AtomicLong(), audio = new AtomicLong(), bytes = new AtomicLong(),
            fetches = new AtomicLong(), behind = new AtomicLong();

    DlnaLive(boolean aac, Runnable keyFrame) {
        this.aac = aac;
        this.keyFrame = keyFrame;
        mux = new MpegTs.Mux(false, MpegTs.CHP, 42, false, aac);
    }

    /** A new connection, from the next key frame on (asked for now); null once the stream is over. */
    Client join() {
        if (over) return null;
        Client c = new Client();
        synchronized (this) {
            clients.add(c);
        }
        fetches.incrementAndGet();
        keyFrame.run();
        return c;
    }

    void end() {
        over = true;
        synchronized (this) {
            for (Client c : clients) c.gone = true;
            clients.clear();
        }
    }

    boolean over() {
        return over;
    }

    synchronized int clients() {
        return clients.size();
    }

    boolean fetched() {
        return fetches.get() > 0;
    }

    private long time(long ptsUs) {
        if (base < 0) base = ptsUs;
        return Math.max(0, ptsUs - base + START_US);
    }

    private void timing(long t, boolean psiNow) {
        if (psiNow || psi < 0 || t - psi >= PSI_EVERY_US) {
            mux.tables(out);
            psi = t;
        }
        pcr = Math.max(pcr, t);
        mux.pcr(pcr * 27, out);
    }

    /** One encoded picture (Annex B), a key frame with its parameter sets when {@code key}, captured at {@code ptsUs}. */
    synchronized void picture(byte[] au, int off, int len, boolean key, long ptsUs) {
        long t = time(ptsUs);
        timing(t, key);
        mux.video(au, off, len, (t + LEAD_US) * 9 / 100, out);
        frames.incrementAndGet();
        if (key) idr.incrementAndGet();
        send(key);
    }

    /** One AAC-LC frame with its ADTS header, its first sample captured at {@code ptsUs}. */
    synchronized void adts(byte[] frame, int off, int len, long ptsUs) {
        if (!aac) return;
        long t = time(ptsUs);
        timing(t, false);
        mux.aac(frame, off, len, (t + LEAD_US) * 9 / 100, out);
        audio.incrementAndGet();
        send(false);
    }

    private void send(boolean key) {
        byte[] b = out.bytes();
        out.clear();
        boolean late = false;
        for (Iterator<Client> it = clients.iterator(); it.hasNext(); ) {
            Client c = it.next();
            if (!c.joined && !key) {
                if (c.gone) it.remove();
                continue;
            }
            if (c.gone) {
                it.remove();
            } else if (c.queue.offer(b)) {
                c.joined = true;
                bytes.addAndGet(b.length);
            } else {
                c.joined = false;
                late = true;
            }
        }
        if (late) {
            behind.incrementAndGet();
            keyFrame.run();
        }
    }

    /** The answer's head: no length, no ranges, nothing cached; DLNA's transfer mode, its features when asked. */
    static String head(boolean features) {
        return "HTTP/1.1 200 OK\r\nContent-Type: " + MIME + "\r\nCache-Control: no-cache, no-store\r\nPragma: no-cache\r\n"
                + "Accept-Ranges: none\r\ntransferMode.dlna.org: Streaming\r\n"
                + (features ? "contentFeatures.dlna.org: " + DLNA_LIVE + "\r\n" : "") + "Connection: close\r\n\r\n";
    }

    /** What a TV that ended the show did, in words: never fetched the link, or fetched it and gave up. */
    static String failure(boolean fetched) {
        return fetched ? LIVE_FAILED : LIVE_UNFETCHED;
    }

    /** The DIDL-Lite of the screen (luchd's dlna::didl_screen). */
    static String didl(String url, String title) {
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" "
                + "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" xmlns:dlna=\"urn:schemas-dlna-org:metadata-1-0/\">"
                + "<item id=\"luch-screen\" parentID=\"0\" restricted=\"1\"><dc:title>"
                + TvXml.escape(title == null || title.isEmpty() ? "Luch" : title)
                + "</dc:title><upnp:class>object.item.videoItem</upnp:class><res protocolInfo=\"http-get:*:" + MIME + ":"
                + DLNA_LIVE + "\">" + TvXml.escape(url) + "</res></item></DIDL-Lite>";
    }

    /** An ADTS header for an AAC-LC frame of {@code payload} bytes, 48 kHz stereo (index 3, channels 2), no CRC. */
    static byte[] adtsHeader(int payload) {
        int len = payload + 7;
        return new byte[] {(byte) 0xff, (byte) 0xf1, 0x4c, (byte) (0x80 | (len >> 11)), (byte) (len >> 3),
                (byte) (((len & 7) << 5) | 0x1f), (byte) 0xfc};
    }
}
