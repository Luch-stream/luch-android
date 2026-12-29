// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.SurfaceTexture;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.view.Surface;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import ru.toxblh.luch.sync.ArrivalPlayout;
import ru.toxblh.luch.sync.ArrivalSchedule;
import ru.toxblh.luch.sync.Copies;
import ru.toxblh.luch.sync.AudioPlayout;
import ru.toxblh.luch.sync.InOrder;
import ru.toxblh.luch.sync.ProbePlay;
import ru.toxblh.luch.sync.TrackBuffer;
import ru.toxblh.luch.sync.VideoScheduler;
import ru.toxblh.luch.sync.Window;
import ru.toxblh.luch.sync.Wire;

/**
 * One mirroring session, PROTOCOL.md v1, built the way moonlight-common-c and moonlight-android receive video:
 * <ul>
 * <li>video and audio on their own UDP sockets; a frame is a run of fixed-size data shards, cut to frame_len;</li>
 * <li>a frame goes to the decoder from the receive thread the moment its last shard arrives: no queue, no jitter
 *     buffer, no timers (a frame is lost when a packet of a later frame shows up);</li>
 * <li>after a loss everything is dropped until the next IDR, asked for once the network is back;</li>
 * <li>of the decoded frames only the newest is drawn, at once.</li>
 * </ul>
 */
final class MirrorSession {
    interface Control {
        void send(JSONObject msg);

        /**
         * When the sender last said anything on this connection (SystemClock.uptimeMillis(), a pong counts), 0 when
         * that is not known: a still screen sends no picture, but its sender is still there.
         */
        default long heardAt() {
            return 0;
        }

        /** The way back to the sender for the links it serves (PROTOCOL.md 2); null when not over IP. */
        default SenderPath path() {
            return null;
        }
    }

    /** The sender's app name from its hello; a phone running Luch is shown without its own black bars by default. */
    volatile String senderApp = "";

    static final int HEADER = 24;
    static final int SHARD = 1376;
    private static final int KIND_VIDEO = 1, KIND_AUDIO = 2;
    private static final int FLAG_IDR = 1, FLAG_CONFIG = 2, FLAG_PARITY = 4;
    private static final int MAX_SHARDS = 4096;
    /** No packet for this long, and nothing on the session's control connection either, ends the session (senderGone). */
    static final long SILENCE_MS = 15_000;
    /** A quiet video this long: a key frame is asked for now and then (a still screen may give one), the last picture stays. */
    private static final long STILL_MS = 3_000;
    private long stillAskedAt;
    /** An IDR asked for and not seen after this long is asked for again (about RTT + 100 ms). */
    private static final long KEYFRAME_RETRY_MS = 150;
    /** Frames dropped in a row after which an IDR is asked for even with no frame complete yet. */
    private static final int FORCE_KEYFRAME_AFTER = 120;

    static volatile MirrorSession current;

    /** Announced on every change: extras "active" (a picture is being received) and "away" (the screen is not shown). */
    static final String ACTION_STATE = "ru.toxblh.luch.MIRROR_STATE";
    /** How long the screen may stay away (Home) before the session ends. */
    private static final long AWAY_LIMIT_MS = 15 * 60_000L;
    static final String AWAY_TIMEOUT = "away_timeout";

    private final Context context;
    final Control control;
    private final String videoMime;
    /** AV1's temporal units on their way to the decoder; null for the other codecs, whose frames go as they come. */
    private final Av1.Feed av1;
    private final int width, height, fps;
    /** start.video.color (PROTOCOL.md 4): told to the decoder; null from a sender that does not say it. */
    private final StreamColor color;
    /** Experiment: ask every decoder to run flat out (KEY_OPERATING_RATE), not only Qualcomm's. */
    private final boolean operatingRate;
    private final int audioRate, audioChannels;
    /** A sound packet's length (µs): start's frame_ms, 2.5 to 60 (a whole number of ms read 2.5 as 2). */
    private final long audioFrameUs;
    /** The sound comes as raw PCM ("audio/pcm", PROTOCOL.md 4): straight into the track, no decoder, no OpusHead. */
    private final boolean audioPcm;
    /** The sound formats a sender may send in start's "audio" block: Opus (the default), or raw 16-bit PCM. */
    static final String OPUS = "audio/opus", PCM = "audio/pcm";
    /**
     * {"audio":{...,"sync":true}}: hold each picture back by the audio's delay so both come out together. Only worth it
     * where audio cannot be made short (Android 5 and 6, see Caps.limits); costs that much picture latency.
     */
    private final boolean audioSync;
    /**
     * {"watch_device":true}: the sender asked for the heat badge over the picture (PROTOCOL.md 5). Missing means no:
     * the device fields are reported either way, only the badge waits to be asked for.
     */
    final boolean watchDevice;
    /** Set once the audio track exists: how far behind the picture its sound comes out, and the picture's hold. */
    private volatile int audioLatencyMs;
    private volatile long videoHoldNs;
    /**
     * What each path really takes, for "sync" and the stats (docs: sync, phase 0): packet arrival to the ear from the
     * track's timestamps, and decoder input to the display from the render callbacks, both without the picture's hold.
     */
    private final Window audioMs = new Window(2000), videoMs = new Window(600);
    /**
     * The render callback has been heard from. Some Android 6 and 7 systems (their emulators among them) never call
     * it: past {@link #NO_RENDER_CALLBACK_FRAMES} frames without one, the path is estimated as before Android 6.
     */
    private volatile boolean renderCallbacks;
    private static final int NO_RENDER_CALLBACK_FRAMES = 60;
    private volatile AudioOut audioOut;
    /** The scheduled playout's hard resyncs (-1 without one), and lost chunks stood in for so far, for stats. */
    private volatile int audioResyncs = -1, audioConcealed, audioStretches, audioAccelerated, audioOverflow, audioDry;
    /** Chunks of sound handed to the track or the playout so far: for the tests. */
    private volatile long audioChunks;
    private DatagramSocket videoSocket, audioSocket;
    /** The radio kept out of power save for the whole session, sound only too (WifiHold); null without Wi-Fi. */
    private volatile WifiHold wifi;
    private volatile boolean ended;
    /** Ended because the same sender started again (it turned, or changed the size): the screen is not closed. */
    private volatile boolean replaced;
    private volatile Surface surface;
    /** Stand-in output while the screen is not shown, so the session outlives a visit to the launcher (Android 8+). */
    private SurfaceTexture standInTexture;
    private Surface standIn;
    /** Uptime when the screen was left, 0 while it is shown. */
    private volatile long awaySince;
    /** The audio output while it exists: silent while the screen is away, so a minimised stream does not play on. */
    private volatile AudioOut activeOut;
    private final Object surfaceLock = new Object();
    /** The screen came back with a new surface: the decoder is made again for it, from the next IDR. */
    private volatile boolean surfaceSwapped;
    /** The render loop's decoder failed by itself (why), for the receive thread to make a new one; null otherwise. */
    private volatile String renderFailed;
    private volatile MediaCodec renderFailedCodec;
    /** The decoder's own failures (receive thread): a new surface is not one. */
    private final DecoderFailures decoderFailures = new DecoderFailures();
    /** Decoders made again for a new surface so far: for the tests. */
    private volatile int newSurfaces;

    // ---- video state (receive thread only, except where noted) ----
    /** Set by the receive thread; taken away under {@link #decoderLock} by whoever releases it (see takeDecoder). */
    private volatile MediaCodec decoder;
    private final Object decoderLock = new Object();
    private String decoderName = "";
    private long curSeq = -1;
    private int curShards, curGot, curFlags, curLen;
    /** The frame being assembled: shards are copied straight to their place, one buffer for the whole session. */
    private final byte[] frameBuf = new byte[MAX_SHARDS * SHARD];
    private final boolean[] curSeen = new boolean[MAX_SHARDS];
    private boolean curActive;
    private long lastDelivered = -1;
    /** Waiting for an IDR after a loss (or at the start). */
    private boolean waitIdr = true;
    private boolean idrRequested;
    private long idrRequestedAt;
    private int droppedInRow;
    /** Decoder input pts (uptime µs at enqueue) → frame seq, for the stats line; written here, read by the renderer. */
    private final long[] ptsRing = new long[64], seqRing = new long[64], holdRing = new long[64],
            senderPtsRing = new long[64], dueRing = new long[64], relRing = new long[64], decodedRing = new long[64];
    private int ringPos;

    // ---- counters (logged at the end and sent in stats) ----
    private volatile int framesIn, framesRendered, framesLost, framesDropped;
    private volatile long decodeUsSum, decodeCount, hostLatencySum, hostLatencyCount;
    private volatile long shownSeq = -1;
    private volatile long bytesIn;
    /** Datagrams that reached the video socket (any kind, any address) and sound packets taken, for the end's line. */
    private volatile long videoDatagrams, soundPackets;
    /** Sound and no picture (PROTOCOL.md 4, "When sound comes and no picture"): whether to say so, and why. */
    private final long upAt = SystemClock.uptimeMillis();
    private final NoPicture noPicture = new NoPicture(upAt);
    /** What the last session's screen said of a missing picture, for a report's about.txt; null for nothing. */
    static volatile String lastNoPicture;
    /** The sender's own figures, once a second ({"t":"sender_stats",...}); null until the first. */
    private volatile JSONObject senderStats;
    /** The last session's start message and its latest stats line, for a report's about.txt (ProblemReport). */
    static volatile String lastStart, lastStats;

    /** What the status screen shows while a picture is being received. */
    static final class Live {
        final String codec, res, decoder;
        final int shownFps, lost, dropped;
        final double recvMbps, latencyMs, rttMs;
        final long sinceMs;

        Live(String codec, String res, String decoder, int shownFps, int lost, int dropped, double recvMbps, double latencyMs,
                double rttMs, long sinceMs) {
            this.codec = codec;
            this.res = res;
            this.decoder = decoder;
            this.shownFps = shownFps;
            this.lost = lost;
            this.dropped = dropped;
            this.recvMbps = recvMbps;
            this.latencyMs = latencyMs;
            this.rttMs = rttMs;
            this.sinceMs = sinceMs;
        }
    }

    private volatile Live live;
    private final long startedAt = SystemClock.elapsedRealtime();

    /** A video MIME type as people know it: "AV1", "HEVC", "H.264". */
    static String codecName(String mime) {
        switch (mime) {
            case "video/avc": return "H.264";
            case "video/hevc": return "HEVC";
            case Av1.MIME: return "AV1";
            case "video/x-vnd.on2.vp9": return "VP9";
            default: return mime;
        }
    }

    /** The figures of the last second, null before the first one and once the session has ended. */
    Live live() {
        return ended ? null : live;
    }

    /** Chunks of sound played so far (into the track, or into the scheduled playout): for the tests. */
    long audioChunks() {
        return audioChunks;
    }

    /** The sound's counters so far: for AudioQualityTest. */
    JSONObject audioStats() {
        JSONObject o = new JSONObject();
        try {
            o.put("chunks", audioChunks).put("latency_ms", audioLatencyMs);
            JSONObject p = paths();
            if (p != null) o.put("out", p);
            JSONObject a = soundStats();
            if (a != null) o.put("audio", a);
        } catch (JSONException ignored) {
        }
        return o;
    }

    /** Whether the sound is raw PCM: for the tests. */
    boolean audioPcm() {
        return audioPcm;
    }

    /** How often the sound's clock has jumped against its own line so far, -1 without sound: for the tests. */
    int audioClockJumps() {
        AudioOut o = audioOut;
        return o == null ? -1 : o.clock.jumps();
    }

    private void publishLive(double decodeMs, double hostMs, long shownFps, double recvMbps) {
        JSONObject sd = senderStats;
        double rtt = sd == null ? 0 : sd.optDouble("rtt_ms", 0);
        double host = sd != null && sd.has("host_ms") ? sd.optDouble("host_ms", hostMs) : hostMs;
        String res = sd != null ? sd.optString("res", width + "x" + height) : width + "x" + height;
        live = new Live(codecName(videoMime), res.replace('x', '\u00d7'), decoderName,
                (int) shownFps, framesLost, framesDropped, recvMbps, host + rtt / 2 + decodeMs, rtt,
                SystemClock.elapsedRealtime() - startedAt);
        Luch.notifyListeners();
    }

    /** Where the control connection comes from: media from anywhere else is not looked at. */
    private final InetAddress from;
    /** Opens each frame of a paired session (one per thread: a Cipher is not shared); null for an older sender. */
    private final MediaCrypt videoCrypt, audioCrypt;
    /** The authenticated header of the frame being assembled (MediaCrypt.aad). */
    private byte[] curAad;
    private static final byte[][] NO_SPARE = new byte[0][];
    /** The parity shards of the frame being assembled that came. */
    private byte[][] curSpare = NO_SPARE;
    /** Datagrams put back from the parity shards, for the end's line. */
    private volatile long repaired;
    /** Decoded to on the screen, in whole ms, of the frames drawn at once: how much a picture waits for the refresh. */
    private final int[] shownAfterMs = new int[64];

    /** The value a share {@code p} of the counted ones is not above; -1 with none. */
    static int percentile(int[] counts, double p) {
        long all = 0;
        for (int c : counts) all += c;
        long left = (long) Math.ceil(all * p);
        for (int i = 0; i < counts.length && all > 0; i++) if ((left -= counts[i]) <= 0) return i;
        return -1;
    }

    private MirrorSession(Context context, Control control, JSONObject start, InetAddress from, byte[] key)
            throws java.security.GeneralSecurityException {
        this.context = context.getApplicationContext();
        this.control = control;
        this.from = from;
        this.videoCrypt = key == null ? null : new MediaCrypt(key);
        this.audioCrypt = key == null ? null : new MediaCrypt(key);
        JSONObject v = start.optJSONObject("video");
        JSONObject a = start.optJSONObject("audio");
        videoMime = v == null ? "video/avc" : v.optString("codec", "video/avc");
        av1 = Av1.MIME.equals(videoMime) ? new Av1.Feed() : null;
        width = v == null ? 1920 : v.optInt("width", 1920);
        height = v == null ? 1080 : v.optInt("height", 1080);
        fps = v == null ? 60 : v.optInt("fps", 60);
        operatingRate = v != null && v.optBoolean("operating_rate", false);
        color = StreamColor.parse(v);
        audioRate = a == null ? 0 : a.optInt("rate", 48000);
        audioChannels = a == null ? 0 : a.optInt("channels", 2);
        audioFrameUs = Math.round((a == null ? 5 : a.optDouble("frame_ms", 5)) * 1000);
        audioPcm = a != null && PCM.equals(a.optString("codec"));
        audioSync = a != null && a.optBoolean("sync", false);
        watchDevice = start.optBoolean("watch_device", false);
        senderApp = start.optString("_app"); // put there by the control server from the sender's hello
        input = new InputLink(control, start.optBoolean("_input"), start.optString("_name"), key);
        audioOnly = "audio".equals(start.optString("mode"));
        senderName = start.optString("_name");
        sync = SyncSession.from(start);
        android.hardware.display.DisplayManager dm = Compat.service(context,
                android.hardware.display.DisplayManager.class);
        android.view.Display d = dm == null ? null : dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
        if (d != null && d.getRefreshRate() > 1) periodNs = Math.round(1e9 / d.getRefreshRate());
    }

    /** {"t":"offset","ms":N}: the slider moved or a calibration finished; it applies at once. */
    void onOffset(JSONObject msg) {
        if (sync == null) return;
        sync.offsetMs = msg.optDouble("ms", sync.offsetMs);
        if (msg.has("panel_ms")) sync.panelMs = msg.optDouble("panel_ms");
        Log.i(LuchService.TAG, "sync offset " + sync.offsetMs + " ms");
    }

    /** A calibration's sweeps asked for (PROTOCOL.md 4k), waiting for the audio thread to take them. */
    private static final class Probing {
        final JSONObject msg;
        final ProbePlay play;
        /** Local ns after which it is given up (the sound stopped coming): set by the audio thread. */
        long deadlineNs;

        Probing(JSONObject msg, ProbePlay play) {
            this.msg = msg;
            this.play = play;
        }
    }

    private final java.util.concurrent.atomic.AtomicReference<Probing> probeAsked =
            new java.util.concurrent.atomic.AtomicReference<>();
    /** The scheduled sound is running: aligned, the track's clock and the sender's known. */
    private volatile boolean soundScheduled;

    /**
     * {"t":"probe"} from this session's sender: its sweeps go into the scheduled sound at their pts (sync.ProbePlay),
     * probe_done follows once the last one has been heard; or an error at once (Calibration.refusal).
     */
    void onProbe(JSONObject msg) {
        boolean sound = sync != null && sync.wantsAudio() && audioRate > 0;
        boolean synced = sync != null && sync.synced();
        String why = Calibration.refusal(sync != null, sound, synced, soundScheduled && awaySince == 0);
        if (why != null) {
            control.send(Calibration.error(msg, why, null));
            return;
        }
        try {
            ProbePlay p = Calibration.sweeps(msg, audioRate, sync.toSender(System.nanoTime() / 1000));
            probeAsked.set(new Probing(msg, p));
            Log.i(LuchService.TAG, "calibration: " + p.sweeps() + " sweeps from pts " + p.firstPtsUs());
        } catch (IllegalArgumentException e) {
            control.send(Calibration.error(msg, Calibration.BAD, e.getMessage()));
        }
    }

    /** The receiver's touch screen, keyboards, mice and gamepads for the sender (PROTOCOL.md 4i). */
    final InputLink input;

    /** Sound only (PROTOCOL.md 4d): no picture, the "now playing" screen instead of the mirror's. */
    final boolean audioOnly;
    /** The sender's name from its hello, for the plate and the toasts while the screen is not up. */
    private final String senderName;

    /** The sender's name as it said it in start ("" when it did not). */
    String senderName() {
        return senderName;
    }
    /** Whether the screen came up, and what to do while it has not (made at the start). */
    private volatile ScreenPlan screenPlan;
    /** The sync part of a group session (PROTOCOL.md 4k), null for a sender without it. */
    final SyncSession sync;
    /** The display's refresh period, for releasing pictures at their time. */
    private long periodNs = 16_666_667L;

    /**
     * Opens both sockets and the screen; returns {video port, audio port}. Media is taken only from {@code from}, and
     * with a {@code key} only sealed with it (MediaCrypt).
     */
    static synchronized int[] start(Context context, Control control, JSONObject msg, InetAddress from, byte[] key)
            throws IOException {
        MirrorSession s;
        try {
            s = new MirrorSession(context, control, msg, from, key);
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException("no AES-GCM here", e);
        }
        MirrorSession old = current;
        // A later start on the same connection is the sender's own (another codec or size), not a new show: a TV the
        // person put to sleep meanwhile stays asleep.
        boolean again = old != null && old.control == control;
        if (old != null) {
            // A later start on the same connection: the sender changed its codec or size (PROTOCOL.md 4, a later
            // start). The new session has its own decoder; the screen stays up for it.
            if (again) Log.i(LuchService.TAG, againLine(started(lastStart), msg));
            old.replaced = true;
            old.end(null);
        }
        s.videoSocket = openSocket();
        s.audioSocket = openSocket();
        try {
            // Input goes back from this socket (4i): DSCP EF puts it in the Wi-Fi voice queue. Received video is not touched.
            s.videoSocket.setTrafficClass(0xB8);
        } catch (SocketException ignored) {
        }
        s.wifi = WifiHold.take(context, "luch-session");
        current = s;
        lastStart = msg.toString();
        lastStats = null;
        lastNoPicture = null;
        MirrorActivity.notice(null);   // what an earlier session said is not this one's
        broadcast(context, true, false);
        if (!again) Wake.screen(context);
        if (!s.audioOnly) thread(s::videoLoop, "luch-video");
        if (s.audioRate > 0) {
            thread(s::audioReceive, "luch-audio-rx");
            thread(s::audioLoop, "luch-audio");
        }
        thread(s::statsLoop, "luch-stats");
        s.screenPlan = new ScreenPlan(ScreenPlan.SESSION, SystemClock.uptimeMillis());
        s.showScreen(true);
        return new int[]{s.videoSocket.getLocalPort(), s.audioSocket.getLocalPort()};
    }

    /** The line a later start of the same session leaves in the log: the old and new codec and size. */
    static String againLine(JSONObject was, JSONObject now) {
        return "start again in this session: " + picture(was) + " -> " + picture(now) + "; decoder reopened";
    }

    private static String picture(JSONObject start) {
        JSONObject v = start == null ? null : start.optJSONObject("video");
        if (v == null) return "no picture";
        return v.optString("codec", "video/avc") + " " + v.optInt("width", 1920) + "x" + v.optInt("height", 1080);
    }

    private static JSONObject started(String start) {
        try {
            return start == null ? null : new JSONObject(start);
        } catch (org.json.JSONException e) {
            return null;
        }
    }

    /** A UDP socket with as large a receive buffer as the system gives (Moonlight asks for 2048 × 1400 bytes). */
    private static DatagramSocket openSocket() throws SocketException {
        DatagramSocket s = DualStack.udp(0);   // IPv4 and IPv6 (PROTOCOL.md 2)
        for (int size = 2048 * 1400; size >= 64 * 1024; size /= 2) {
            try {
                s.setReceiveBufferSize(size);
                if (s.getReceiveBufferSize() >= size / 2) break;
            } catch (SocketException ignored) {
            }
        }
        s.setSoTimeout(100);
        return s;
    }

    private static void thread(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    static synchronized void stopFromSender(Control control) {
        MirrorSession s = current;
        if (s != null && s.control == control) s.end(null);
    }

    /** Ways the receiver ends a session itself, sent as the {@code reason} of its stop. */
    static final String BY_BACK = "back", SCREEN_CLOSED = "screen_closed";

    /**
     * Whether the session's sender is gone: no packet for SILENCE_MS and nothing on its own control connection either.
     * A still screen sends no picture for a long time; another sender's talk says nothing about this one.
     */
    static boolean senderGone(long now, long lastPacket, Control control) {
        return now - lastPacket > SILENCE_MS && now - control.heardAt() > SILENCE_MS;
    }

    /** The person (Back) or the system (Home, another app, the screen going off) closed the picture. */
    void stopByReceiver(String reason) {
        end(reason);
    }

    boolean isAway() {
        return awaySince != 0;
    }

    boolean ended() {
        return ended;
    }

    int fps() {
        return fps;
    }

    /** Whether the session can go on without the screen (a stand-in surface needs Android 8). */
    static boolean canStayAway() {
        return Build.VERSION.SDK_INT >= 26;
    }

    private synchronized Surface standIn() {
        if (Build.VERSION.SDK_INT < 26) return null;
        if (standIn == null) {
            standInTexture = new SurfaceTexture(false);
            standIn = new Surface(standInTexture);
        }
        return standIn;
    }

    /** The screen was left (Home, another app) or came back: the sound is muted meanwhile and the state announced. */
    void setAway(boolean away) {
        if (ended) return;
        awaySince = away ? SystemClock.uptimeMillis() : 0;
        AudioOut o = activeOut;
        if (o != null) o.setMuted(away);
        broadcast(context, true, away);
    }

    static void broadcast(Context context, boolean active, boolean away) {
        context.sendBroadcast(new Intent(ACTION_STATE).putExtra("active", active).putExtra("away", away));
    }

    void setSurface(Surface s) {
        if (s == null && canStayAway() && !ended) s = standIn();
        Surface old;
        synchronized (surfaceLock) {
            old = surface;
            surface = s;
            surfaceLock.notifyAll();
        }
        if (s == null) return;
        // The screen was stopped for a moment (waking up, the lock screen passing by) and came back with a new
        // surface. The receive thread makes the decoder again for it (setOutputSurface is not reliable on every TV).
        if (decoder != null && s != old) surfaceSwapped = true;
    }

    /**
     * The decoder, no longer the session's: whoever takes it releases it. The receive thread resetting a failed decoder
     * and the thread ending the session (a stop, the sender gone) took the same one at once: two releases of one codec
     * at a time crashed the app in native code on Android 7 (decStrong in MediaCodec.native_release) and hung the end
     * of the session on 5.0 and 6.0, after which no sender got an answer.
     */
    private MediaCodec takeDecoder() {
        synchronized (decoderLock) {
            MediaCodec d = decoder;
            decoder = null;
            return d;
        }
    }

    /**
     * The decoder failed (receive thread). While its surface is going away (or was just replaced) that is the surface's
     * doing, not the decoder's: it is made again without counting. Otherwise it counts, and one failure too many ends
     * the session (DecoderFailures).
     */
    private void decoderFailed(String why) throws IOException {
        Surface s = surface;
        boolean surfaceGone = surfaceSwapped || s == null || !s.isValid();
        if (!surfaceGone && decoderFailures.failed(framesRendered)) {
            throw new IOException("decoder keeps failing: " + why);
        }
        resetDecoder(surfaceGone ? why + " (the surface went away)" : why);
    }

    /** Decoders made again for a new surface so far (the tests). */
    int newSurfaces() {
        return newSurfaces;
    }

    /** Drops the decoder; the next IDR makes a new one on the current surface (receive thread). */
    private void resetDecoder(String why) {
        Log.i(LuchService.TAG, "decoder reset: " + why);
        MediaCodec d = takeDecoder();
        waiting.clear();
        if (d != null) release(d);
        lost(why);
    }

    /**
     * Releases the decoder on a thread of its own and waits for it, at most {@code ms}. A codec that hangs (a media server
     * that spins, as the 6.0 emulator's does at times) would hold the end of the session, which would then stay current
     * and no later start be answered. Waiting otherwise keeps a TV with one hardware decoder from being asked for two.
     */
    private static void releaseWithin(MediaCodec d, long ms) {
        Thread t = new Thread(() -> release(d), "luch-decoder-release");
        t.setDaemon(true);
        t.start();
        try {
            t.join(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (t.isAlive()) Log.w(LuchService.TAG, "decoder release hangs for " + ms + " ms: the session ends without it");
    }

    private static void release(MediaCodec d) {
        try {
            d.stop();
        } catch (RuntimeException ignored) {
        }
        d.release();
    }

    // ---- video: receive and reassemble ---------------------------------------------------------------------

    private void videoLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
        byte[] buf = new byte[HEADER + SHARD + 64];
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        ByteBuffer h = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN);
        long lastPacket = SystemClock.uptimeMillis();
        boolean first = true;
        try {
            // With a group the loop also wakes often: to send clock requests (when there is no audio socket for
            // them) and to give waiting frames to the decoder on time.
            if (sync != null) videoSocket.setSoTimeout(4);
            while (!ended) {
                if (sync != null) {
                    long us = System.nanoTime() / 1000;
                    sync.poll(us);
                    feedDue(System.nanoTime());
                }
                try {
                    videoSocket.receive(p);
                } catch (SocketTimeoutException quiet) {
                    long now = SystemClock.uptimeMillis();
                    if (senderGone(now, lastPacket, control)) throw new IOException("no video");
                    if (now - lastPacket > STILL_MS && now - stillAskedAt > STILL_MS) {
                        stillAskedAt = now;
                        askKeyframe();
                    }
                    retryKeyframe();
                    continue;
                }
                if (sync != null && sync.onPacket(buf, p.getLength(), System.nanoTime() / 1000)) continue;
                lastPacket = SystemClock.uptimeMillis();
                bytesIn += p.getLength();
                videoDatagrams++;
                // the first datagram from the control connection's address: the input goes back to it, never to another's
                if (first && Address.sameSource(from, p.getAddress())) {
                    first = false;
                    long late = noPicture.video(lastPacket);
                    Log.i(LuchService.TAG, "video from " + p.getAddress().getHostAddress() + ":" + p.getPort() + ", "
                            + (lastPacket - upAt) + " ms after the start"
                            + (late >= 0 ? ": the picture came late, after the TV said it had none" : ""));
                    input.setPeer(videoSocket, p.getAddress(), p.getPort());
                }
                int n = p.getLength();
                if (n < HEADER || (buf[0] & 0xff) != KIND_VIDEO || !Address.sameSource(from, p.getAddress())) continue;
                int flags = buf[1] & 0xff;
                int idx = h.getShort(2) & 0xffff;
                int dataShards = h.getShort(4) & 0xffff;
                long seq = h.getInt(8) & 0xffffffffL;
                int frameLen = h.getInt(16);
                int hostLatency = h.getShort(20) & 0xffff;   // 0.1 ms units
                int parity = h.getShort(6) & 0xffff;
                if (dataShards == 0 || dataShards > MAX_SHARDS || parity > dataShards) continue;
                if (idx >= ((flags & FLAG_PARITY) != 0 ? parity : dataShards)) continue;
                if (frameLen <= 0 || frameLen > dataShards * SHARD) continue;
                // The clock runs on the audio socket when there is one: it is the stream that needs it most.
                if (sync != null && audioRate == 0) sync.mediaFrom(videoSocket, p.getAddress(), p.getPort());
                curPts32 = h.getInt(12);
                curDelayUs = Wire.delayUs(buf);
                onShard(seq, idx, dataShards, parity, flags, frameLen, hostLatency, buf, n);
                retryKeyframe();
            }
        } catch (IOException e) {
            if (!ended) Log.i(LuchService.TAG, "video ended: " + e);
            if (!ended && String.valueOf(e.getMessage()).startsWith("decoder keeps failing")) {
                if (BrokenDecoders.breaks(videoMime, framesRendered)) BrokenDecoders.mark(context, videoMime);
                report("video", e);
            }
        } finally {
            end(null);
        }
    }

    private void onShard(long seq, int idx, int shards, int parity, int flags, int frameLen, int hostLatency, byte[] buf,
            int n) throws IOException {
        if (surfaceSwapped) {
            surfaceSwapped = false;
            newSurfaces++;
            resetDecoder("new surface");
        }
        String failed = renderFailed;
        if (failed != null) {
            renderFailed = null;
            // Not when feeding it failed first and it is already made again.
            if (decoder == renderFailedCodec) decoderFailed("decoder failed: " + failed);
            renderFailedCodec = null;
        }
        if (seq <= lastDelivered || (curSeq >= 0 && seq < curSeq)) return;   // late or duplicate
        if (seq != curSeq) {
            // A packet of a later frame: the one in flight, if any, will never complete.
            if (curActive && curGot < curShards) lost("frame " + curSeq + " incomplete");
            if (curSeq >= 0 && seq > curSeq + 1 && !curActive && lastDelivered < seq - 1) {
                lost("frames " + (lastDelivered + 1) + ".." + (seq - 1) + " missing");
            }
            curSeq = seq;
            curShards = shards;
            curGot = 0;
            curFlags = 0;
            curLen = frameLen;
            if (videoCrypt != null) curAad = MediaCrypt.aad(buf, 0);
            java.util.Arrays.fill(curSeen, 0, shards, false);
            curSpare = parity == 0 ? NO_SPARE : new byte[parity][];
            curActive = true;
        }
        if (!curActive || shards != curShards || parity != curSpare.length) return;
        if ((flags & FLAG_PARITY) != 0) {
            if (n != HEADER + SHARD || curSpare[idx] != null) return;
            curSpare[idx] = java.util.Arrays.copyOfRange(buf, HEADER, n);
        } else {
            if (curSeen[idx]) return;
            System.arraycopy(buf, HEADER, frameBuf, idx * SHARD, Math.min(SHARD, n - HEADER));
            curSeen[idx] = true;
            curGot++;
        }
        curFlags |= flags;
        if (curGot < curShards) {
            if (curShards - curGot > curSpare.length) return;
            int back = Fec.repair(frameBuf, curLen, curSeen, curShards, curSpare, curSpare.length);
            if (back == 0) return;
            repaired += back;
        }

        curActive = false;
        if (videoCrypt != null) {
            // Opened before anything in it counts: a forged frame must not move the sequence on or pass for an IDR.
            int plain = videoCrypt.open(KIND_VIDEO, seq, curAad, frameBuf, 0, curLen);
            if (plain < 0) {
                lost("frame " + seq + " does not authenticate");
                return;
            }
            curLen = plain;
        }
        if (lastDelivered >= 0 && seq != lastDelivered + 1) lost("gap before frame " + seq);
        lastDelivered = seq;
        framesIn++;
        hostLatencySum += hostLatency;
        hostLatencyCount++;
        boolean idr = (curFlags & FLAG_IDR) != 0;
        if (waitIdr && !idr) {
            framesDropped++;
            droppedInRow++;
            // A whole frame arrived: the network is back, so now an IDR is worth asking for.
            if (!idrRequested || droppedInRow >= FORCE_KEYFRAME_AFTER) askKeyframe();
            return;
        }
        if (decoder == null && !startDecoder()) return;
        if (idr) {
            waitIdr = false;
            idrRequested = false;
            droppedInRow = 0;
        }
        if (sync != null && sync.synced()) {
            long now = System.nanoTime();
            long full = sync.unwrap(curPts32, now / 1000);
            sync.arrived(false, full, now / 1000);
            if (curDelayUs > 0) {
                // Its picture is due at pts + D: it waits here, compressed, until the decoder must have it.
                long due = sync.toLocal(full + curDelayUs) * 1000 + Math.round((sync.offsetMs - sync.panelMs) * 1e6);
                waiting.add(new Waiting(java.util.Arrays.copyOf(frameBuf, curLen), idr, seq, full, due));
                if (waiting.size() > 120) {   // two seconds: the clock or D is badly off; better start over
                    waiting.clear();
                    lost("too many frames waiting");
                    return;
                }
                feedDue(now);
                return;
            }
            decode(frameBuf, curLen, idr, seq, full, 0);
            return;
        }
        decode(frameBuf, curLen, idr, seq, Long.MIN_VALUE, 0);
    }

    /** A compressed frame waiting for its time (D > 0). */
    private static final class Waiting {
        final byte[] data;
        final boolean idr;
        final long seq, pts, dueNs;

        Waiting(byte[] data, boolean idr, long seq, long pts, long dueNs) {
            this.data = data;
            this.idr = idr;
            this.seq = seq;
            this.pts = pts;
            this.dueNs = dueNs;
        }
    }

    private final java.util.ArrayDeque<Waiting> waiting = new java.util.ArrayDeque<>();
    private int curPts32;
    private long curDelayUs;
    /** About how long a frame takes to decode (EWMA), for when to feed one. */
    private volatile long decodeNs = 10_000_000L;

    /** Gives the decoder every waiting frame whose picture is due within its decode time and three periods. */
    private void feedDue(long nowNs) throws IOException {
        while (!waiting.isEmpty() && decoder != null
                && VideoScheduler.feedNs(waiting.peek().dueNs, decodeNs, periodNs) <= nowNs) {
            Waiting w = waiting.poll();
            decode(w.data, w.data.length, w.idr, w.seq, w.pts, w.dueNs);
        }
    }

    private void lost(String why) {
        framesLost++;
        if (!waitIdr) Log.i(LuchService.TAG, "lost: " + why);
        waitIdr = true;
        idrRequested = false;   // ask again once a frame completes
    }

    private void askKeyframe() {
        idrRequested = true;
        idrRequestedAt = SystemClock.uptimeMillis();
        droppedInRow = 0;
        send("keyframe");
    }

    private void retryKeyframe() {
        if (waitIdr && idrRequested && SystemClock.uptimeMillis() - idrRequestedAt > KEYFRAME_RETRY_MS) askKeyframe();
    }

    // ---- video: decode and render --------------------------------------------------------------------------

    /**
     * {@code pts}: the frame's full pts on the sender's clock, Long.MIN_VALUE without a clock; {@code dueNs}: when its
     * picture is due (local ns), 0 for as soon as possible.
     */
    private void decode(byte[] frame, int len, boolean idr, long seq, long pts, long dueNs) throws IOException {
        MediaCodec decoder = this.decoder;   // the session may end meanwhile and take it
        if (decoder == null) return;
        int index;
        try {
            // Short normally; longer for an IDR and the first frames, while the decoder sets up its output buffers.
            index = decoder.dequeueInputBuffer(idr || framesIn < 30 ? 200_000 : 20_000);
        } catch (IllegalStateException e) {   // also MediaCodec.CodecException: e.g. its surface went away under it
            decoderFailed("decoder failed: " + e);
            return;
        }
        if (index < 0) {
            // Decoder full: this frame is gone, and the pictures after it would be smeared.
            framesDropped++;
            lost("decoder busy at frame " + seq);
            return;
        }
        long ptsUs = System.nanoTime() / 1000;
        try {
            ByteBuffer in = decoder.getInputBuffer(index);
            in.clear();
            if (av1 != null) {
                len = av1.put(frame, len, idr, in);
            } else {
                in.put(frame, 0, len);
            }
            synchronized (ptsRing) {
                ptsRing[ringPos] = ptsUs;
                seqRing[ringPos] = seq;
                holdRing[ringPos] = 0;
                senderPtsRing[ringPos] = pts;
                dueRing[ringPos] = dueNs;
                relRing[ringPos] = 0;
                ringPos = (ringPos + 1) % ptsRing.length;
            }
            decoder.queueInputBuffer(index, 0, len, ptsUs, idr ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        } catch (IllegalStateException e) {
            decoderFailed("decoder failed: " + e);
        }
    }

    /** Waits a little for the screen's surface, then configures the decoder with Moonlight's low-latency keys. */
    private boolean startDecoder() throws IOException {
        Surface s;
        synchronized (surfaceLock) {
            long until = SystemClock.uptimeMillis() + 3000;
            while ((s = surface) == null && !ended && SystemClock.uptimeMillis() < until) {
                try {
                    surfaceLock.wait(50);
                } catch (InterruptedException e) {
                    return false;
                }
            }
        }
        if (s == null) {
            framesDropped++;
            return false;
        }
        MediaCodec d = LowLatencyDecoder.create(videoMime, width, height, fps, s, operatingRate, color);
        if (d == null && (ended || !s.isValid())) {
            // The screen went away while the decoder was being set up: not the decoder's fault (issue #1). Wait for
            // it to come back; if it does not, MirrorActivity ends the session as closed.
            framesDropped++;
            return false;
        }
        if (d == null) {
            if (BrokenDecoders.breaks(videoMime, framesRendered)) BrokenDecoders.mark(context, videoMime);
            send("error", "start_failed", "no decoder for " + videoMime);
            report("no decoder for " + videoMime, null);
            throw new IOException("no decoder for " + videoMime);
        }
        boolean late;
        synchronized (decoderLock) {
            late = ended;
            if (!late) decoder = d;
        }
        if (late) {   // the session ended while it was being made: nobody else has it
            release(d);
            return false;
        }
        try {
            decoderName = d.getName();
            if (Build.VERSION.SDK_INT >= 23) {
                // When each frame really reached the display: decode, queue and the compositor, which the decode time
                // alone does not show. Its pts is the local time the frame went into the decoder.
                d.setOnFrameRenderedListener((codec, ptsUs, nanoTime) -> onRendered(ptsUs, nanoTime), null);
            }
        } catch (IllegalStateException e) {   // released meanwhile by end(), or failed: released here if still ours
            if (takeDecoder() == d) release(d);
            return false;
        }
        thread(() -> renderLoop(d), "luch-render");
        return true;
    }

    /**
     * Takes every decoded frame that is ready. As soon as possible (D = 0): draws only the newest one, at once. With a
     * due time (D > 0): each in turn, released at its time minus half a period so its VSYNC lands on it.
     */
    private void renderLoop(MediaCodec codec) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean watching = sync != null && "watch".equals(sync.mode);
        try {
            while (!ended) {
                int index = codec.dequeueOutputBuffer(info, 50_000);
                if (index < 0) continue;
                long pts = info.presentationTimeUs;
                long now = System.nanoTime();
                long due;
                synchronized (ptsRing) {
                    int i = ring(pts);
                    due = i < 0 ? 0 : dueRing[i];
                    if (i >= 0) decodedRing[i] = now;
                }
                decodeNs += (now - pts * 1000 - decodeNs) / 16;
                if (due != 0) {
                    if (surface == null) {
                        codec.releaseOutputBuffer(index, false);
                        framesDropped++;
                        continue;
                    }
                    long rel = VideoScheduler.releaseNs(due, now, periodNs, watching, false);
                    long wait = VideoScheduler.holdUntilNs(rel, periodNs) - System.nanoTime();
                    if (wait > 0) SystemClock.sleep(Math.max(1, wait / 1_000_000));
                    synchronized (ptsRing) {
                        int i = ring(pts);
                        if (i >= 0) relRing[i] = rel;
                    }
                    codec.releaseOutputBuffer(index, rel);
                    framesRendered++;
                    decodeUsSum += now / 1000 - pts;
                    decodeCount++;
                    if (estimatePath()) {
                        synchronized (videoMs) {
                            videoMs.add((now / 1000 - pts) / 1000.0 + periodNs / 1e6);
                        }
                    }
                    markShown(pts, 0);
                    continue;
                }
                int next;
                while ((next = codec.dequeueOutputBuffer(info, 0)) >= 0) {
                    codec.releaseOutputBuffer(index, false);   // an older frame: skip it
                    framesDropped++;
                    index = next;
                    pts = info.presentationTimeUs;
                }
                if (surface == null) {
                    codec.releaseOutputBuffer(index, false);   // the screen is away for a moment: nowhere to draw
                    framesDropped++;
                    continue;
                }
                long hold = videoHoldNs;
                codec.releaseOutputBuffer(index, System.nanoTime() + hold);
                framesRendered++;
                now = System.nanoTime() / 1000;
                if (estimatePath()) {
                    // No render callback: decode time and one refresh period stand for the path to the display.
                    synchronized (videoMs) {
                        videoMs.add((now - pts) / 1000.0 + periodNs / 1e6);
                    }
                }
                decodeUsSum += now - pts;
                decodeCount++;
                markShown(pts, hold);
            }
        } catch (IllegalStateException e) {
            // A reset decoder ends quietly. One that failed by itself (its error state: "Pending dequeue output buffer
            // request cancelled", a media server that restarted) is made again by the receive thread, as when feeding
            // it fails; only a decoder that keeps failing ends the session and is reported (decoderFailed).
            if (!ended && codec == decoder) {
                Log.i(LuchService.TAG, "render: decoder failed: " + e);
                renderFailedCodec = codec;
                renderFailed = String.valueOf(e);
            }
        }
    }

    /** No render callback to measure the picture's path by: none before Android 6, or none has come. */
    private boolean estimatePath() {
        return Build.VERSION.SDK_INT < 23 || !renderCallbacks && framesRendered > NO_RENDER_CALLBACK_FRAMES;
    }

    /** The frame of decoder pts {@code pts} is on its way to the screen: for shown_seq and the render callback. */
    private void markShown(long pts, long hold) {
        synchronized (ptsRing) {
            int i = ring(pts);
            if (i >= 0) {
                shownSeq = seqRing[i];
                holdRing[i] = hold;
            }
        }
    }

    /**
     * A frame reached the display (API 23+). Its decoder pts is the local µs it went into the decoder. Without a
     * schedule: input to display, without the hold (phase 0). With one: decode plus what the display added after the
     * release time, how far from its due time it was shown, and its pts → display for an interactive sender.
     */
    private void onRendered(long ptsUs, long nanoTime) {
        long hold, sender, due, rel, decoded;
        synchronized (ptsRing) {
            int i = ring(ptsUs);
            if (i < 0) return;
            hold = holdRing[i];
            sender = senderPtsRing[i];
            due = dueRing[i];
            rel = relRing[i];
            decoded = decodedRing[i];
        }
        double path = due == 0 ? (nanoTime / 1000 - ptsUs) / 1000.0 - hold / 1e6
                : (decoded - ptsUs * 1000 + Math.max(0, nanoTime - rel)) / 1e6;
        synchronized (videoMs) {
            if (!renderCallbacks) {
                renderCallbacks = true;
                videoMs.clear();   // estimates made while it was late: the measurements take over
            }
            videoMs.add(path);
        }
        if (due == 0 && decoded != 0) {
            long after = (nanoTime - decoded - hold) / 1_000_000;
            synchronized (shownAfterMs) {
                shownAfterMs[(int) Math.max(0, Math.min(shownAfterMs.length - 1, after))]++;
            }
        }
        if (sync != null && sender != Long.MIN_VALUE) {
            sync.videoShown((nanoTime / 1000 - sync.toLocal(sender)) / 1000.0);
            if (due != 0) sync.presented(false, (nanoTime - due) / 1e6);
        }
    }

    /** The ring slot of a decoder pts, or -1; under ptsRing's lock. */
    private int ring(long ptsUs) {
        for (int i = 0; i < ptsRing.length; i++) if (ptsRing[i] == ptsUs) return i;
        return -1;
    }

    // ---- audio ---------------------------------------------------------------------------------------------

    /** What a decoder is handed must come out this long before the playout needs it (InOrder's deadlines). */
    private static final long DECODE_MARGIN_NS = 2_000_000;

    // The sound's counters (the audio thread writes them, stats and the tests read them).
    private volatile int audioUnderruns = -1, audioLate, audioRecovered, audioDecoderBusy, audioDropped, audioRepeated, audioRises;
    /** Whether the track got the fast path (null: cannot be told before Android 8), and the rate it runs at. */
    private volatile Boolean audioFast;
    /** The playout's drop (+) or repeat (−) rate now, ppm, and the group's last D, ms. */
    private volatile double audioRatePpm, lastDelayMs = Double.NaN;
    private volatile int audioTrackRate;
    private volatile double audioPathMs = Double.NaN;
    private volatile double audioJitterMs = Double.NaN, audioDelayMs = Double.NaN, audioDriftPpm = Double.NaN;
    /** The audio thread's own: which redundant copies go in their frame's place, and what D waits for them. */
    private Copies copies;
    /** The Opus decoder's lag, input to output, over its last outputs (µs; the audio thread's), and its p99. */
    /** Beyond the lateness D covers, how long a missing packet is still waited for: the 5 ms of a frame. */
    private static final long WAIT_SLACK_US = 5_000;
    private final ru.toxblh.luch.sync.Window decodeLag = new ru.toxblh.luch.sync.Window(400);
    private volatile long decodeLagUs;

    /** Sound packets the receiving thread can hold for the audio thread: over a second of 5 ms frames. */
    private static final int RX_SLOTS = 256;

    /** A packet as the receiving thread took it off the audio socket, with when it came. */
    private static final class RxPacket {
        final byte[] buf = new byte[HEADER + SHARD + 64];
        final DatagramPacket p = new DatagramPacket(buf, buf.length);
        final ByteBuffer h = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN);
        long arrivedNs;
    }

    /** Packets come in, for the audio thread; empty ones go back, for the receiving thread. */
    private final java.util.concurrent.ArrayBlockingQueue<RxPacket> audioIn =
            new java.util.concurrent.ArrayBlockingQueue<>(RX_SLOTS), audioFree =
            new java.util.concurrent.ArrayBlockingQueue<>(RX_SLOTS);
    /** Packets the receiving thread had no room for: the audio thread was that far behind. */
    private volatile int audioRxDropped;
    /** Times the sound's output failed (a route change disconnects an AAudio stream) and was opened again. */
    private volatile int audioReopens;

    /**
     * The receiving thread: takes the sound's packets off the socket as they come and notes when, for the audio thread.
     * On the audio thread itself, a packet that came while it decoded or wrote was read only after, and its arrival
     * looked that much later: the jitter D covers grew with the thread's own work (to 130 to 300 ms on a slow TV), and
     * the arrivals' floor rose with a backlog it could not clear (the sender's clock at the 1000 ppm limit).
     */
    private void audioReceive() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        for (int i = 0; i < RX_SLOTS; i++) audioFree.offer(new RxPacket());
        RxPacket spare = new RxPacket();
        try {
            while (!ended) {
                RxPacket r = audioFree.poll();
                if (r == null) r = spare;   // no room: read anyway, so the socket does not fill up behind
                r.p.setData(r.buf);
                try {
                    audioSocket.receive(r.p);
                } catch (SocketTimeoutException quiet) {
                    if (r != spare) audioFree.offer(r);
                    continue;
                }
                r.arrivedNs = System.nanoTime();
                if (r == spare) audioRxDropped++;
                else audioIn.offer(r);
            }
        } catch (IOException | RuntimeException e) {
            if (!ended) Log.w(LuchService.TAG, "audio receive", e);
        }
    }

    private void audioLoop() {
        new SoundLoop().run();
    }

    /**
     * The audio thread. All sound is played at pts + D by a playout, which keeps the track filled on time (the loop
     * wakes every 2 ms for it), stands in for what is lost and follows the clocks with single frames. With a group
     * (PROTOCOL.md 4k: packets with D > 0) on the group's clock, whose exchanges run on this socket (AudioPlayout);
     * else on the sender's clock as the packets' arrivals show it, with a D of this receiver's own (ArrivalSchedule),
     * by ArrivalPlayout, which stretches the sound over a stall and catches up after.
     *
     * <p>Its work is in small methods: as one method (17 074 instructions) it was over ART's compiler limit and ran
     * interpreted, too slow on a TV's CPU to keep a 20 ms track filled.
     */
    private final class SoundLoop {
        /** Opus: the decoder, libopus here or MediaCodec on a thread of its own. */
        SoundDecoder dec;
        AudioOut out;
        TrackBuffer buffer;
        long checkedAt = SystemClock.uptimeMillis(), countedAt;
        AudioPlayout playout;
        ArrivalPlayout own;
        boolean groupClock;
        final ArrivalSchedule arrivals =
                new ArrivalSchedule(audioOnly ? ArrivalSchedule.ALONE_WAIT_US : ArrivalSchedule.SLOW_WAIT_US);
        int target, resyncsSeen;
        long lastDelayUs;
        Probing probing;
        /** When the output fails (a route change): when to open it again, and whether AAudio still may be. */
        final OutputRecovery recovery = new OutputRecovery();
        /**
         * Opus: packets go to the decoder in sequence (InOrder: {meta, data}), a missing one waited for until its time.
         */
        final InOrder<Object[]> order = new InOrder<>();
        /** Raw PCM: the frames seen lately, so that a redundant copy of one already here is not played again. */
        final long[] seen = new long[64];
        /** Now, as this turn of the loop began (local ns). */
        long nowNs;
        final InOrder.Deadline<Object[]> deadline = (m, at, held) -> deadlineNs(m, at, (long[]) held[0], out,
                groupClock, arrivals, nowNs);

        void run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            if (BuildConfig.DEBUG) readQuantile();
            java.util.Arrays.fill(seen, -1);
            copies = new Copies(audioFrameUs);
            try {
                while (!ended) turn();
            } catch (IOException | RuntimeException | InterruptedException e) {
                if (!ended) {
                    Log.w(LuchService.TAG, "audio", e);
                    report("audio", e);
                }
            } finally {
                finish();
            }
        }

        /** For measuring only: "<quantile>" of the last 2 s's lateness for D (docs/audio.md), a debug build's. */
        private void readQuantile() {
            java.io.File qf = new java.io.File(context.getFilesDir(), "audio_quantile");
            try {
                if (!qf.exists()) return;
                byte[] b = new byte[32];
                int n;
                try (java.io.FileInputStream in = new java.io.FileInputStream(qf)) {
                    n = Math.max(0, in.read(b));
                }
                String[] w = new String(b, 0, n, "US-ASCII").trim().split("\\s+");
                if (Double.parseDouble(w[0]) > 0) arrivals.setQuantile(Double.parseDouble(w[0]));
                Log.i(LuchService.TAG, "audio: lateness quantile " + arrivals.quantile());
            } catch (Exception e) {
                Log.w(LuchService.TAG, "audio_quantile", e);
            }
        }

        /** One turn: a packet that came (or 2 ms of none), the playout, the decoder, then the packet. */
        private void turn() throws IOException, InterruptedException {
            RxPacket r = audioIn.poll(2, java.util.concurrent.TimeUnit.MILLISECONDS);
            nowNs = System.nanoTime();
            long cpu0 = android.os.Debug.threadCpuTimeNanos();
            long us = nowNs / 1000;
            boolean got = r != null;
            if (sync != null) {
                sync.poll(us);
                if (got && sync.onPacket(r.buf, r.p.getLength(), r.arrivedNs / 1000)) got = false;
            }
            if (out != null && recovery.check(out.error(nowNs), out.aaudio != null, nowNs) == OutputRecovery.REOPEN) {
                reopen();
            }
            if ((playout != null || own != null) && out != null) {
                out.poll(nowNs);
                if (groupClock) fillGroup(us);
                else fillOwn(us);
                noteResync();
                if (nowNs - countedAt >= 100_000_000L) count();
            }
            long filledNs = System.nanoTime();
            if (dec != null && out != null && (playout != null || own != null)) {
                toDecoder();
                fromDecoder();
            }
            long decodedNs = System.nanoTime();
            try {
                if (got) onPacket(r);
            } finally {
                if (r != null) audioFree.offer(r);
            }
            long endNs = System.nanoTime();
            long cpuNs = android.os.Debug.threadCpuTimeNanos() - cpu0;
            timed(filledNs - nowNs, decodedNs - filledNs, endNs - decodedNs, cpuNs, endNs);
        }

        /**
         * Turns longer than SLOW_TURN_NS in the last 5 s, the longest with its parts and its time on the CPU (the rest
         * it waited, or was not run), and the longest wait between turns: for the log, when there are any.
         */
        private int slowTurns;
        private long longestNs, longestFill, longestDecoder, longestPacket, longestCpu, longestGapNs, timedAt, endedNs;
        private static final long SLOW_TURN_NS = 10_000_000;

        private void timed(long fillNs, long decoderNs, long packetNs, long cpuNs, long endNs) {
            if (endedNs != 0) longestGapNs = Math.max(longestGapNs, nowNs - endedNs);
            endedNs = endNs;
            long all = fillNs + decoderNs + packetNs;
            if (all > SLOW_TURN_NS) slowTurns++;
            if (all > longestNs) {
                longestNs = all;
                longestFill = fillNs;
                longestDecoder = decoderNs;
                longestPacket = packetNs;
                longestCpu = cpuNs;
            }
            if (nowNs - timedAt < 5_000_000_000L) return;
            timedAt = nowNs;
            if (slowTurns > 0 || longestGapNs > SLOW_TURN_NS) {
                Log.i(LuchService.TAG, "audio thread: " + slowTurns + " turns over 10 ms in 5 s, the longest "
                        + longestNs / 1_000_000 + " ms (playout " + longestFill / 1_000_000 + ", decoder "
                        + longestDecoder / 1_000_000 + ", packet " + longestPacket / 1_000_000 + "; on the CPU "
                        + longestCpu / 1_000_000 + "), the longest wait " + longestGapNs / 1_000_000 + " ms");
            }
            slowTurns = 0;
            longestNs = longestGapNs = 0;
        }

        private void fillGroup(long us) {
            sync.tick(us);
            long offsetNs = Math.round(sync.offsetMs * 1e6);
            SyncSession ss = sync;
            Probing asked = probeAsked.getAndSet(null);
            if (asked != null) probing = startProbe(playout, asked, lastDelayUs, offsetNs, probing);
            playout.fill(out, nowNs, target, x -> ss.toLocal(x) * 1000 + offsetNs, sync.skew());
            if (probing != null) probing = probeProgress(playout, out, probing, nowNs);
            soundScheduled = playout.aligned() && out.ready();
            sync.setPlaying(playout.aligned());
            if (playout.aligned()) sync.presented(true, playout.lastErrorNs() / 1e6);
        }

        private void fillOwn(long us) {
            // While losses come, D also covers the wait for a lost frame's copy in a later packet.
            long pathUs = Math.max(0, out.hearNs(nowNs) - nowNs) / 1000;
            int moved = arrivals.rises() + arrivals.rebases();
            boolean was = arrivals.ready();
            // Also the decoder's own lag: a software Opus decoder on a busy TV is not always quick.
            arrivals.tick(us, pathUs, copies.waitUs(us) + decodeLagUs);
            if (arrivals.rises() + arrivals.rebases() != moved || arrivals.ready() != was) {
                Log.i(LuchService.TAG, "audio " + arrivals.explain());
            }
            own.fill(out, nowNs, target, x -> arrivals.localUs(x) * 1000, arrivals.delayUs(), arrivals.skew());
        }

        private void noteResync() {
            int resyncs = groupClock ? playout.hardResyncs() : own.hardResyncs();
            if (resyncs == resyncsSeen) return;
            resyncsSeen = resyncs;
            long hardSeq = groupClock ? playout.lastHardSeq() : own.lastHardSeq();
            long hardNs = groupClock ? playout.lastHardErrorNs() : own.lastHardErrorNs();
            Log.i(LuchService.TAG, "audio resync at chunk " + hardSeq + ": error " + Math.round(hardNs / 1e5) / 10.0
                    + " ms, clock jumps " + out.clock.jumps() + (out.underruns() >= 0
                    ? ", underruns " + out.underruns() : "")
                    + (groupClock ? "" : ", D " + Math.round(arrivals.delayMs() * 10) / 10.0 + " ms"));
        }

        /** The counters, ten times a second. */
        private void count() {
            countedAt = nowNs;
            if (decodeLag.size() > 0) decodeLagUs = Math.round(decodeLag.quantile(0.99));
            lastDelayMs = lastDelayUs / 1000.0;
            if (groupClock) {
                audioResyncs = playout.hardResyncs();
                audioStretches = playout.stretches();
                audioConcealed = playout.concealed();
                audioDropped = playout.dropped();
                audioRepeated = playout.repeated();
                audioRatePpm = playout.rate() * 1e6;
                audioLate = playout.late() + order.late();
                return;
            }
            audioResyncs = own.hardResyncs();
            audioStretches = own.stretches();
            audioAccelerated = own.accelerated();
            audioConcealed = own.concealed();
            audioDropped = own.dropped();
            audioRepeated = own.repeated();
            audioRatePpm = own.rate() * 1e6;
            audioLate = own.late() + order.late();
            audioOverflow = own.overflowDropped();
            audioDry = own.underruns();
            audioJitterMs = arrivals.jitterMs();
            audioPathMs = arrivals.pathMs();
            audioDelayMs = arrivals.delayMs();
            audioDriftPpm = arrivals.driftPpm();
            audioRises = arrivals.rises();
        }

        /** Opus: what is in order (or whose missing packet's time is up) goes to the decoder. */
        private void toDecoder() {
            Object[] next;
            while ((next = order.poll(nowNs, deadline)) != null) {
                // No room: this packet is lost (the playout stands in for it).
                if (!dec.offer(next)) audioDecoderBusy++;
            }
        }

        /** Opus: what the decoder has made ({meta, pcm}), to the playout. */
        private void fromDecoder() {
            Object[] done;
            while ((done = dec.poll()) != null) {
                long[] m = (long[]) done[0];
                long now = System.nanoTime();
                decodeLag.add((now - m[4]) / 1000.0);
                play(playout, own, out, arrivals, groupClock, m, (short[]) done[1], now);
            }
        }

        /** A packet from the socket: sound (or the OpusHead) into the playout or the decoder's order. */
        private void onPacket(RxPacket r) throws IOException {
            byte[] buf = r.buf;
            int n = r.p.getLength();
            if (n < HEADER || (buf[0] & 0xff) != KIND_AUDIO || !Address.sameSource(from, r.p.getAddress())) return;
            if (soundPackets++ == 0) noPicture.audio(SystemClock.uptimeMillis());
            if (sync != null) sync.mediaFrom(audioSocket, r.p.getAddress(), r.p.getPort());
            ByteBuffer h = r.h;
            int flags = buf[1] & 0xff;
            long seq = h.getInt(8) & 0xffffffffL;
            int wire = Math.min(h.getInt(16), n - HEADER);
            long delay = Wire.delayUs(buf);
            if (delay > 0) lastDelayUs = delay;
            int pts32 = h.getInt(12);
            if (wire <= 0) return;
            byte[] data = openSound(buf, 0, HEADER, wire, seq);
            if (data == null) return;   // forged or damaged: a moment of silence, nothing else
            boolean config = (flags & FLAG_CONFIG) != 0;
            if (config && !audioPcm && dec == null) {
                // Android's decoder decodes at 48 kHz whatever the rate asked for, and the track is opened for the
                // session's channels: any other stream stays MediaCodec's, as it was.
                OpusNative here = audioRate == 48000 ? OpusNative.open(data, audioRate) : null;
                if (here != null && here.channels() != audioChannels) {
                    here.close();
                    here = null;
                }
                if (here != null) {
                    dec = new NativeDecoding(here);
                } else {
                    OpusDecoding codec = new OpusDecoding(opusDecoder(data));
                    thread(codec, "luch-audio-decoder");
                    dec = codec;
                }
            }
            // The track: once Opus has its OpusHead, at the first packet for PCM (which has none).
            if (out == null && (audioPcm || dec != null) && recovery.mayOpen(nowNs)) openOutput();
            if (config) return;   // PCM has none: one that comes anyway is not sound
            if (out != null && out.underruns() >= 0 && SystemClock.uptimeMillis() - checkedAt >= 1000) {
                checkTrack();
            }
            if (out == null) return;
            boolean scheduled = sync != null && delay > 0;
            if ((scheduled ? playout == null : own == null) || scheduled != groupClock) switchPlayout(scheduled, delay);
            long arrivedUs = r.arrivedNs / 1000;
            long full;
            if (scheduled) {
                if (!sync.synced()) return;   // its time cannot be known yet
                full = sync.unwrap(pts32, arrivedUs);
                sync.arrived(true, full, arrivedUs);
            } else {
                full = arrivals.onPacket(pts32, arrivedUs);
                // The first half second is only measured: the path settles, and D is learnt from it.
                if (!arrivals.ready()) return;
            }
            long d = scheduled ? delay : arrivals.delayUs();
            // False when its copy came first: it was not lost after all, and nothing is played twice.
            boolean fresh = copies.frame(seq, arrivedUs);
            if ((flags & AudioRed.FLAG) != 0) redundant(r, HEADER + wire, n, seq, full, d, scheduled);
            audioRecovered = copies.repaired();
            if (!fresh || audioPcm && seen(seen, seq)) return;
            deliver(playout, own, out, arrivals, scheduled, order, seen, new long[]{seq, full, d, r.arrivedNs}, data);
        }

        /** Copies of earlier frames in packet {@code r}: any not here yet (lost, or on its way) goes in its place. */
        private void redundant(RxPacket r, int frameEnd, int n, long primary, long primaryPts, long primaryD,
                               boolean g) {
            byte[] buf = r.buf;
            ByteBuffer h = r.h;
            AudioRed.copies(buf, frameEnd, n, (at, payload, len) -> {
                long cseq = h.getInt(at + 8) & 0xffffffffL;
                boolean here = audioPcm ? seen[(int) (cseq % seen.length)] == cseq : order.has(cseq);
                if (!copies.wanted(cseq, primary, here)) return;
                byte[] c = openSound(buf, at, payload, len, cseq);
                if (c == null) return;
                long cpts = primaryPts + (h.getInt(at + 12) - (int) primaryPts);
                long cd = g ? Wire.delayUs(java.util.Arrays.copyOfRange(buf, at, at + HEADER)) : primaryD;
                if (audioPcm) seen(seen, cseq);
                copies.played(cseq);
                deliver(playout, own, out, arrivals, g, order, seen, new long[]{cseq, cpts, cd, r.arrivedNs}, c);
            });
        }

        /**
         * The output failed: an AAudio stream disconnected by a route change (headphones, Bluetooth, HDMI-ARC plugged
         * in or out) plays nothing more and, unlike an AudioTrack, does not follow the route by itself. It is closed
         * and another opened as at the start (AAudio again where the new route is MMAP, unless it has failed
         * OutputRecovery.AAUDIO_FAILURES times; else the AudioTrack), with its own clock and buffer. The playout
         * starts over on it, and without a group D is learnt again from the arrivals: the new output's path is
         * another.
         */
        private void reopen() {
            int err = out.error(nowNs);
            boolean was = out.aaudio != null;
            AudioOut old = out;
            out = null;
            activeOut = null;
            audioOut = null;
            old.release();
            recovery.reopened(nowNs);
            audioReopens = recovery.reopens();
            Log.i(LuchService.TAG, "audio output failed (" + (was ? "AAudio " : "AudioTrack ") + err
                    + ", the route changed?): opening it again, " + recovery.failures() + " failures so far"
                    + (was && !recovery.aaudio() ? "; the AudioTrack for the rest of the session" : ""));
            if (probing != null) {
                control.send(Calibration.error(probing.msg, Calibration.NOT_PLAYING, "the sound's output changed"));
                probing = null;
            }
            playout = null;
            own = null;
            resyncsSeen = 0;
            audioUnderruns = -1;
            arrivals.reset();
            openOutput();
        }

        /**
         * The output, at the first sound or after a failure. One that does not open after a failure (a route still
         * changing) is tried again after OutputRecovery's wait; one that does not open at the start ends the sound,
         * as before.
         */
        private void openOutput() {
            try {
                openTrack();
            } catch (RuntimeException e) {
                if (recovery.failures() == 0) throw e;
                if (out != null) out.release();
                out = null;
                activeOut = null;
                audioOut = null;
                recovery.reopened(nowNs);
                Log.w(LuchService.TAG, "audio output did not open again: " + e);
            }
        }

        /** The track, at the first sound. */
        private void openTrack() {
            // At the output's own rate when it runs at another (44.1 kHz): the fast mixer takes no track it would
            // have to resample, so AudioOut resamples instead.
            int trackRate = AudioOut.trackRate(context, audioRate);
            out = aaudioOut();
            if (out == null) out = new AudioOut(audioTrack(trackRate), audioRate, trackRate, audioChannels);
            else trackRate = audioRate;
            out.tap = AudioTap.open(context, trackRate, audioChannels);
            activeOut = out;
            audioOut = out;
            if (awaySince != 0) out.setMuted(true);
            int frames;
            if (out.aaudio != null || Build.VERSION.SDK_INT >= 24) {
                // The system may hand out a far larger buffer than asked for (6924 frames, 144 ms, on the XGIMI): use
                // only about 20 ms of it, so audio cannot fall behind the picture. Scheduled, it keeps two frames and
                // 10 ms in the track.
                int want = (int) (audioRate * Math.max(4 * audioFrameUs, 20_000) / 1_000_000);
                if (sync != null) want = Math.max(want, (int) (audioRate * (2 * audioFrameUs + 10_000) / 1_000_000));
                // And never less than two of the mixer's bursts: a track off the fast path is emptied a burst at a
                // time (1088 frames, 23 ms, on the TV emulator), and less than two run dry.
                int burst = AudioOut.outputProperty(context, AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER);
                if (burst > 0 && !Boolean.TRUE.equals(out.fast())) want = Math.max(want, out.toStream(2 * burst));
                frames = out.setBuffer(want);
            } else {
                // Android 5 and 6 cannot shorten the buffer: the sound runs this far behind. It may be more than
                // asked for, and a track only starts once full: what it really has.
                frames = out.toStream(AudioOut.frames(out.track, trackBytes / (2 * audioChannels)));
            }
            Log.i(LuchService.TAG, "audio track: " + out.describe(context, frames));
            audioFast = out.fast();
            audioTrackRate = trackRate;
            useBuffer(frames);
            buffer = new TrackBuffer(frames * 1000 / audioRate);
            // Not played yet: a fast track that runs dry before the first sound arrives (the first half second is
            // dropped below) is switched off by the mixer and stays silent for the session. It starts with the first
            // sound written.
        }

        /**
         * The AAudio stream for the sound, at the stream's rate, or null for the AudioTrack. By default a shared
         * low-latency stream, kept only where the system says it is MMAP: it skips the mixer, which on an XGIMI MoGo 4
         * held ~80 ms (D 154 -> 67 ms). A test may ask (AAudioSink.wanted) for "aaudio" (exclusive), "aaudio-shared"
         * (kept without MMAP too) or "audiotrack". An exclusive stream the system shares is closed again.
         */
        private AudioOut aaudioOut() {
            String w = AAudioSink.wanted();
            if (w.equals("audiotrack") || !AAudioSink.available() || !recovery.aaudio()) return null;
            boolean asked = w.startsWith("aaudio");
            StringBuilder why = new StringBuilder();
            AAudioSink s = AAudioSink.open(audioRate, audioChannels, w.equals("aaudio"), why);
            if (s != null && !asked && s.mmap != 1) {
                why.append(s.describe()).append(", not MMAP");
                s.release();
                s = null;
            }
            if (s == null) {
                Log.i(LuchService.TAG, "audio: " + why + "; the AudioTrack instead");
                return null;
            }
            return new AudioOut(s, audioRate, audioChannels);
        }

        /** The track uses {@code frames} (stream frames) of its buffer: the playout keeps it that full. */
        private void useBuffer(int frames) {
            audioLatencyMs = frames * 1000 / audioRate;
            if (audioSync) videoHoldNs = audioLatencyMs * 1_000_000L;
            // The track is kept full: a track starts playing only once its buffer is full (the start threshold), so a
            // fill short of it would never start.
            target = frames;
        }

        /**
         * Once a second: a track that ran dry (a late wake-up of this loop, a pause of the garbage collector) crackles;
         * TrackBuffer says how much room to give it, and when to take it back. The playout keeps time across both
         * (its D covers the path).
         */
        private void checkTrack() {
            checkedAt = SystemClock.uptimeMillis();
            int u = out.underruns();
            boolean ran = u > Math.max(0, audioUnderruns);
            audioUnderruns = u;
            if (ran && (playout != null || own != null)) out.clock.rewarm();
            int was = buffer.ms(), ms = buffer.check(checkedAt, u);
            if (ms < 0) return;
            boolean grew = ms > was;
            int frames = out.setBuffer(audioRate * ms / 1000);
            buffer.took(frames * 1000 / audioRate);
            useBuffer(frames);
            Log.i(LuchService.TAG, grew ? "audio underruns " + u + ": buffer now " + audioLatencyMs + " ms"
                    : "audio steady: buffer back to " + audioLatencyMs + " ms");
        }

        /** The packets' D says whether the sound is a group's or this receiver's own: the playout for it. */
        private void switchPlayout(boolean scheduled, long delay) {
            if (scheduled) {
                playout = new AudioPlayout(audioRate, audioChannels);
                own = null;
            } else {
                own = new ArrivalPlayout(audioRate, audioChannels).frameUs(audioFrameUs);
                // Arrival to the ear, as each chunk starts to play: stretches and catch-ups included.
                own.onHeard(ms -> {
                    synchronized (audioMs) {
                        audioMs.add(ms);
                    }
                });
                playout = null;
            }
            groupClock = scheduled;
            order.reset();
            copies.restart();
            if (scheduled) {
                audioDelayMs = audioJitterMs = audioPathMs = Double.NaN;   // the group's D, not one of its own
                out.senderClock = sync::synced;
                Log.i(LuchService.TAG, "audio at pts + " + delay / 1000 + " ms (" + sync.role + ", " + sync.mode + ")");
            } else {
                out.senderClock = arrivals::ready;
                Log.i(LuchService.TAG, "audio at pts + D of its own, from the arrivals");
            }
        }

        private void finish() {
            activeOut = null;
            audioOut = null;
            soundScheduled = false;
            Probing left = probing != null ? probing : probeAsked.getAndSet(null);
            if (left != null) control.send(Calibration.error(left.msg, Calibration.NOT_PLAYING, "the session ended"));
            if (playout != null) {
                Log.i(LuchService.TAG, "audio playout: " + playout.hardResyncs() + " resyncs, " + playout.concealed()
                        + " concealed, " + playout.dropped() + " dropped, " + playout.repeated() + " repeated, "
                        + (playout.late() + order.late()) + " late, " + audioRecovered + " repaired from copies");
            }
            if (own != null) {
                Log.i(LuchService.TAG, "audio playout: " + own.hardResyncs() + " resyncs, " + own.concealed()
                        + " concealed (" + own.stretches() + " stretched), " + own.accelerated() + " accelerated, "
                        + own.underruns() + " faded out, " + own.dropped() + " dropped, " + own.repeated()
                        + " repeated, " + (own.late() + order.late()) + " late, " + audioRecovered
                        + " repaired from copies, D " + arrivals.delayMs() + " ms, jitter " + arrivals.jitterMs()
                        + " ms, sender clock " + Math.round(arrivals.driftPpm()) + " ppm, D rose "
                        + arrivals.rises() + " times");
            }
            if (out != null && out.underruns() >= 0) {
                Log.i(LuchService.TAG, "audio track: " + out.underruns() + " underruns, buffer "
                        + buffer.ms() + " ms (from " + buffer.startMs() + ", at most " + buffer.maxMs() + "), output"
                        + " clock " + Math.round(out.clock.ppm()) + " ppm (" + out.clock.source() + "), "
                        + audioRxDropped + " packets the receiving thread had no room for");
            }
            if (out != null) out.release();
            if (dec != null) dec.stop();
        }
    }

    /** Opus packets in order in ({meta, data}), their sound out ({meta, pcm}), one output per input. */
    private interface SoundDecoder {
        /** False when there is no room: the packet is lost (the playout stands in for it). */
        boolean offer(Object[] job);

        /** The next sound made, or null. */
        Object[] poll();

        void stop();
    }

    /**
     * libopus on the audio thread (OpusNative): a packet is decoded as it is offered, in tens of microseconds, and
     * its sound is there at once. Each chunk takes the oldest packet's meta not yet taken, as OpusDecoding's do: a
     * packet whose sound is all pre-skip gives MediaCodec no output, so the chunks after carry the meta of the packet
     * before theirs, here as there. A packet libopus cannot decode gives no sound (the playout stands in for it); the
     * first is reported, where MediaCodec's error ended its decoder.
     */
    private final class NativeDecoding implements SoundDecoder {
        private final OpusNative opus;
        private final java.util.ArrayDeque<Object[]> out = new java.util.ArrayDeque<>();
        private final java.util.ArrayDeque<long[]> pending = new java.util.ArrayDeque<>();
        private boolean reported;

        NativeDecoding(OpusNative opus) {
            this.opus = opus;
        }

        @Override
        public boolean offer(Object[] job) {
            long[] meta = (long[]) job[0];
            byte[] data = (byte[]) job[1];
            long queued = System.nanoTime();
            short[] chunk = opus.decode(data, data.length);
            if (chunk == null) {
                if (!reported) {
                    reported = true;
                    Log.w(LuchService.TAG, "audio decoder: a packet libopus cannot decode");
                    report("audio", new IllegalStateException("libopus cannot decode a packet"));
                }
                return true;
            }
            pending.add(new long[]{meta[0], meta[1], meta[2], meta[3], queued});
            if (pending.size() > 200) pending.poll();   // as OpusDecoding's
            if (chunk.length == 0) return true;
            long[] m = pending.poll();
            if (out.size() >= RX_SLOTS) return false;
            out.add(new Object[]{m, chunk});
            return true;
        }

        @Override
        public Object[] poll() {
            return out.poll();
        }

        @Override
        public void stop() {
            opus.close();
        }
    }

    /**
     * The Opus decoder on a thread of its own. Every MediaCodec call waits for the codec's looper, and on a slow TV
     * (the XGIMI MoGo 4) those waits took well over half the audio thread's time: the track it should have kept filled
     * ran dry while it waited. Packets in order come in ({meta, data}: meta {seq, pts, D, arrival}), their sound goes
     * out ({meta, pcm}, meta with when it went into the decoder): an Opus decoder gives one output per input, in order
     * (its own output pts are shifted by the pre-skip). Where libopus is not in the APK, or for a stream it does not
     * decode as this would (NativeDecoding).
     */
    private final class OpusDecoding implements Runnable, SoundDecoder {
        final java.util.concurrent.ArrayBlockingQueue<Object[]> in =
                new java.util.concurrent.ArrayBlockingQueue<>(RX_SLOTS), out =
                new java.util.concurrent.ArrayBlockingQueue<>(RX_SLOTS);
        private final MediaCodec dec;
        /** What is known of each packet in the decoder, {seq, pts, D, arrival, queued}, in order. */
        private final java.util.ArrayDeque<long[]> pending = new java.util.ArrayDeque<>();
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private volatile boolean stopped;
        private final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);

        OpusDecoding(MediaCodec dec) {
            this.dec = dec;
        }

        @Override
        public boolean offer(Object[] job) {
            return in.offer(job);
        }

        @Override
        public Object[] poll() {
            return out.poll();
        }

        @Override
        public void run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            try {
                while (!stopped && !ended) {
                    // Waiting for nothing in the decoder, a moment for the next packet; else its outputs first.
                    Object[] job = pending.isEmpty() ? in.poll(5, java.util.concurrent.TimeUnit.MILLISECONDS)
                            : in.poll();
                    if (job != null) queue(job);
                    drain(job == null && !pending.isEmpty() ? 1_000 : 0);
                }
            } catch (InterruptedException | RuntimeException e) {
                if (!stopped && !ended) {
                    Log.w(LuchService.TAG, "audio decoder", e);
                    report("audio", e);
                }
            } finally {
                try {
                    dec.stop();
                } catch (RuntimeException ignored) {
                }
                dec.release();
                done.countDown();
            }
        }

        private void queue(Object[] job) {
            long[] meta = (long[]) job[0];
            byte[] data = (byte[]) job[1];
            int index = dec.dequeueInputBuffer(2_000);
            if (index < 0) {
                // No room in the decoder: this packet is lost (the playout stands in for it), and its meta stays
                // out of pending so that the next outputs keep theirs.
                audioDecoderBusy++;
                return;
            }
            ByteBuffer b = dec.getInputBuffer(index);
            b.clear();
            b.put(data);
            dec.queueInputBuffer(index, 0, data.length, meta[0] * audioFrameUs, 0);
            pending.add(new long[]{meta[0], meta[1], meta[2], meta[3], System.nanoTime()});
            if (pending.size() > 200) pending.poll();   // a decoder that keeps nothing: do not grow
        }

        /** What the decoder has made, waiting up to {@code waitUs} for the first. */
        private void drain(long waitUs) {
            int index;
            while ((index = dec.dequeueOutputBuffer(info, waitUs)) >= 0) {
                waitUs = 0;
                ByteBuffer ob = dec.getOutputBuffer(index);
                long[] m = pending.poll();
                if (m != null && info.size > 0 && ob != null) {
                    short[] chunk = new short[info.size / 2];
                    ob.position(info.offset);
                    ob.order(ByteOrder.nativeOrder()).asShortBuffer().get(chunk);
                    if (!out.offer(new Object[]{m, chunk})) audioDecoderBusy++;
                }
                dec.releaseOutputBuffer(index, false);
            }
        }

        /** Ends the thread, which releases the decoder; waits a moment for it. */
        @Override
        public void stop() {
            stopped = true;
            try {
                done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Whether raw PCM frame {@code seq} has come already; marks it as come. */
    private static boolean seen(long[] ring, long seq) {
        int i = (int) (seq % ring.length);
        if (ring[i] == seq) return true;
        ring[i] = seq;
        return false;
    }

    /**
     * Opens a sound frame: its payload at {@code at} ({@code len} bytes on the wire), its header at {@code headerAt}
     * (the associated data when sealed). A copy, or null when it does not open.
     */
    private byte[] openSound(byte[] buf, int headerAt, int at, int len, long seq) {
        if (audioCrypt != null) {
            len = audioCrypt.open(KIND_AUDIO, seq, MediaCrypt.aad(buf, headerAt), buf, at, len);
            if (len <= 0) return null;
        }
        return java.util.Arrays.copyOfRange(buf, at, at + len);
    }

    /**
     * A frame of sound that came (or its copy, {seq, pts, D, arrival}): raw PCM into the playout, Opus to the decoder
     * in its turn.
     */
    private void deliver(AudioPlayout playout, ArrivalPlayout own, AudioOut out, ArrivalSchedule arrivals,
                         boolean group, InOrder<Object[]> order, long[] seen, long[] meta, byte[] data) {
        if (audioPcm) {
            short[] chunk = pcmChunk(data, data.length, audioChannels);
            if (chunk.length > 0) play(playout, own, out, arrivals, group, meta, chunk, System.nanoTime());
            return;
        }
        order.offer(meta[0], new Object[]{meta, data});
    }

    /**
     * Local ns by which a missing Opus packet must be in the decoder: where its sound is due, less the output's path and
     * the decoder's own time. Its pts is the next held packet's, less the frames between them. Long.MIN_VALUE (no
     * wait) while there is no time to go by.
     */
    private long deadlineNs(long missing, long heldSeq, long[] held, AudioOut out, boolean group,
                            ArrivalSchedule arrivals, long nowNs) {
        long pts = held[1] - (heldSeq - missing) * audioFrameUs;
        long wantNs;
        if (group) {
            if (!sync.synced()) return Long.MIN_VALUE;
            wantNs = sync.toLocal(pts + held[2]) * 1000 + Math.round(sync.offsetMs * 1e6);
        } else {
            if (!arrivals.ready()) return Long.MIN_VALUE;
            wantNs = arrivals.localUs(pts + held[2]) * 1000;
            // A packet comes no later than the lateness D covers (or, lost, as a copy that much later): past
            // that it is not coming, and waiting on to its play time only holds every packet behind it, which
            // then floods the decoder at once (its lag grew, D with it, and the waits longer still).
            long comesBy = (arrivals.floorUs(pts) + arrivals.coverUs() + copies.backUs() + WAIT_SLACK_US) * 1000;
            return Math.min(comesBy, wantNs - Math.max(0, out.hearNs(nowNs) - nowNs) - DECODE_MARGIN_NS
                    - decodeLagUs * 1000);
        }
        return wantNs - Math.max(0, out.hearNs(nowNs) - nowNs) - DECODE_MARGIN_NS - decodeLagUs * 1000;
    }

    /** Hands a probe to the playout (one before it is dropped); null when it is too late to place. */
    private Probing startProbe(AudioPlayout playout, Probing p, long delayUs, long offsetNs, Probing before) {
        if (before != null) {
            control.send(Calibration.error(before.msg, Calibration.NOT_PLAYING, "replaced by another probe"));
        }
        if (!playout.probe(p.play)) {
            playout.probe(null);
            control.send(Calibration.error(p.msg, Calibration.LATE, "its pts was already played"));
            return null;
        }
        long lastEndUs = p.play.lastPtsUs() + delayUs + (long) p.play.length() * 1_000_000L / audioRate;
        p.deadlineNs = sync.toLocal(lastEndUs) * 1000 + offsetNs + 3_000_000_000L;
        return p;
    }

    /** Answers a probe once its last sweep has been heard, or gives it up past its time; the probe still on, or null. */
    private Probing probeProgress(AudioPlayout playout, AudioOut out, Probing p, long nowNs) {
        if (p.play.done(nowNs)) {
            long[] heard = p.play.heardNs();
            long[] played = new long[heard.length];
            for (int i = 0; i < heard.length; i++) played[i] = sync.toSender(Math.round(heard[i] / 1000.0));
            control.send(Calibration.done(p.msg.optString("id"), played, out.clock.source()));
            Log.i(LuchService.TAG, "calibration played, src " + out.clock.source());
            return null;
        }
        if (nowNs > p.deadlineNs) {
            playout.probe(null);
            control.send(Calibration.error(p.msg, Calibration.NOT_PLAYING, "the sound stopped before the sweeps"));
            return null;
        }
        return p;
    }

    /**
     * A chunk of sound, decoded or raw, with what is known of its packet ({seq, pts, D, arrival}): into the playout, to
     * be heard at pts + D.
     */
    private void play(AudioPlayout playout, ArrivalPlayout own, AudioOut out, ArrivalSchedule arrivals,
                      boolean group, long[] meta, short[] chunk, long now) {
        audioChunks++;
        if (!group) {
            // Arrival to the ear is told by the playout as the chunk starts to play.
            own.push(meta[0], meta[1], chunk, meta[3]);
            return;
        }
        playout.push(meta[0], meta[1], meta[2], chunk);
        out.poll(now);
        // Arrival to the ear: a group's as its sync has always measured it.
        double ms = (out.hearNs(now) - meta[3]) / 1e6;
        synchronized (audioMs) {
            audioMs.add(ms);
        }
    }

    /** A raw PCM packet's sound (PROTOCOL.md 4, audio): 16-bit little-endian, interleaved, whole frames only. */
    static short[] pcmChunk(byte[] data, int len, int channels) {
        int frames = channels <= 0 ? 0 : len / (2 * channels);
        short[] out = new short[frames * channels];
        ByteBuffer.wrap(data, 0, frames * 2 * channels).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out);
        return out;
    }

    private MediaCodec opusDecoder(byte[] opusHead) throws IOException {
        MediaFormat f = MediaFormat.createAudioFormat("audio/opus", audioRate, audioChannels);
        f.setByteBuffer("csd-0", ByteBuffer.wrap(opusHead));
        // The codec delay is the OpusHead's pre-skip (libopus in RESTRICTED_LOWDELAY: 120 samples, 2.5 ms; Android's
        // encoder: 312), so that the decoder drops what the encoder put in front and no more.
        f.setByteBuffer("csd-1", leLong(preSkipNs(opusHead)));
        f.setByteBuffer("csd-2", leLong(80_000_000L));
        MediaCodec dec = MediaCodec.createDecoderByType("audio/opus");
        dec.configure(f, null, null, 0);
        dec.start();
        return dec;
    }

    /** Size of the track's buffer, in bytes. */
    private int trackBytes;

    /** A track for the session's sound at {@code rate} (the stream's, or the output's own). */
    private AudioTrack audioTrack(int rate) {
        int mask = audioChannels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        int frameBytes = (int) (rate * audioChannels * 2 * audioFrameUs / 1_000_000);
        int min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT);
        trackBytes = Math.max(min, frameBytes * 2);
        if (Build.VERSION.SDK_INT < 23) {
            // Android 5: no Builder; the stream type stands for the usage.
            return new AudioOut.OldTrack(android.media.AudioManager.STREAM_MUSIC, rate, mask,
                    AudioFormat.ENCODING_PCM_16BIT, trackBytes, AudioTrack.MODE_STREAM);
        }
        AudioTrack.Builder b = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setChannelMask(mask)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(trackBytes)
                .setTransferMode(AudioTrack.MODE_STREAM);
        if (Build.VERSION.SDK_INT >= 26) b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
        return b.build();
    }

    /** The OpusHead's pre-skip (bytes 10-11, samples at 48 kHz) in ns; 6.5 ms when it has none. */
    static long preSkipNs(byte[] opusHead) {
        if (opusHead == null || opusHead.length < 12) return 6_500_000L;
        int samples = (opusHead[10] & 0xff) | (opusHead[11] & 0xff) << 8;
        return samples * 1_000_000_000L / 48000;
    }

    private static ByteBuffer leLong(long v) {
        ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        b.putLong(v).flip();
        return b;
    }

    // ---- stats and end -------------------------------------------------------------------------------------

    void onSenderStats(JSONObject msg) {
        senderStats = msg;
        double fps = msg.optDouble("fps", -1);
        noPicture.senderStats(Double.isNaN(fps) ? -1 : fps, msg.optString("capture", null));
    }

    /**
     * Sound (or the sender's stats) and not one video datagram for a few seconds: said on the screen in plain words,
     * in the log and in a report (NoPicture), each time the reason changes; taken down when the picture comes.
     */
    private void sayNoPicture() {
        long now = SystemClock.uptimeMillis();
        NoPicture.Why why;
        synchronized (MirrorSession.class) {
            if (ended || current != this) return;   // an ended session's words would stay over the next one's picture
            if (noPicture.cleared()) MirrorActivity.notice(null);
            why = noPicture.changed(now);
            if (why == null) return;
        }
        JSONObject st = senderStats;
        String line = "no picture " + (now - upAt) / 1000 + " s after the start: " + why.wire + "; sound packets "
                + soundPackets + ", video datagrams " + videoDatagrams + (st == null ? ", no sender_stats"
                : ", sender says fps " + st.opt("fps") + (st.has("capture") ? ", capture " + st.opt("capture") : ""));
        Log.w(LuchService.TAG, line);
        lastNoPicture = line;
        String who = senderName.isEmpty() ? context.getString(R.string.offer_someone) : senderName;
        int text;
        switch (why) {
            case APP_HIDDEN: text = R.string.no_picture_app_hidden; break;
            case SCREEN_OFF: text = R.string.no_picture_screen_off; break;
            case NOT_MADE: text = R.string.no_picture_not_made; break;
            case NOT_ARRIVING: text = R.string.no_picture_not_arriving; break;
            default: text = R.string.no_picture_unknown; break;
        }
        String words = context.getString(text, who);
        synchronized (MirrorSession.class) {
            if (!ended && current == this) MirrorActivity.notice(words);
        }
    }

    /** The on-screen overlay, after Moonlight's: the estimate first, then where it comes from. */
    private String overlay(double decodeMs, double hostMs, long shownFps, double recvMbps) {
        JSONObject s = senderStats;
        double rtt = s == null ? 0 : s.optDouble("rtt_ms", 0);
        double host = s != null && s.has("host_ms") ? s.optDouble("host_ms", hostMs) : hostMs;
        String res = s != null ? s.optString("res", width + "x" + height) : width + "x" + height;
        String enc = s != null ? s.optString("encoder", "?") : "?";
        String codec = codecName(videoMime);
        StringBuilder b = new StringBuilder();
        b.append(String.format(java.util.Locale.US, "≈ %.0f ms  host + RTT/2 + decode, display not counted\n",
                host + rtt / 2 + decodeMs));
        b.append(String.format(java.util.Locale.US, "RTT %.1f · host %.1f · decode %.1f ms\n", rtt, host, decodeMs));
        b.append(String.format(java.util.Locale.US, "stream %d fps %s %s\n", fps, codec, res));
        if (s != null) {
            b.append(String.format(java.util.Locale.US, "send %d fps %.1f Mbit/s · recv %.1f Mbit/s · shown %d fps\n",
                    s.optInt("fps"), s.optDouble("mbps", 0), recvMbps, shownFps));
        } else {
            b.append(String.format(java.util.Locale.US, "recv %.1f Mbit/s · shown %d fps\n", recvMbps, shownFps));
        }
        b.append(String.format(java.util.Locale.US, "surface %s · lost %d · dropped %d\n",
                MirrorActivity.surfaceInfo(), framesLost, framesDropped));
        b.append(enc).append(" → ").append(decoderName).append('\n');

        // Device state is reported by the receiver only when it changes; this is the cached view.
        JSONObject d = DeviceState.snapshot(context);
        int battery = d.optInt("battery", -1);
        if (battery >= 0) {
            b.append("battery ").append(battery).append('%');
            b.append(d.optBoolean("charging", false) ? " charging" : " on battery");
        } else {
            b.append("no battery");
        }
        if (d.optInt("charge_mah", -1) > 0) b.append(" (").append(d.optInt("charge_mah")).append(" mAh)");
        b.append(" · thermal ").append(d.optString("thermal", "?"));
        double headroom = d.optDouble("headroom", -1);
        if (headroom >= 0) b.append(headroom >= 0.7 ? " 🔥" : " 🌡").append(String.format(java.util.Locale.US, "%.2f", headroom));
        b.append(d.optBoolean("interactive", true) ? " · screen on" : " · screen off");
        return b.toString();
    }

    /** The session's screen: the mirror's, or the "now playing" one for sound only. */
    Intent screenIntent() {
        return new Intent(context, audioOnly ? NowPlayingActivity.class : MirrorActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    private void showScreen(boolean plate) {
        String what = audioOnly ? "audio" : "start";
        String who = senderName.isEmpty() ? context.getString(R.string.offer_someone) : senderName;
        ScreenOpener.launch(context, screenIntent(), ScreenOpener.plateText(context, what, who), plate);
    }

    /** Whether the screen is up: a surface to draw on, or the screen in front (also after a session it outlived). */
    private boolean screenUp() {
        if (audioOnly) return ScreenOpener.inFront(NowPlayingActivity.class);
        return surface != null || ScreenOpener.inFront(MirrorActivity.class);
    }

    /** Not up yet (the person may open it from the status screen). */
    boolean screenUnseen() {
        ScreenPlan p = screenPlan;
        return p != null && p.unseen();
    }

    /** Not up, kept only by the notification to tap: nobody is watching it. */
    boolean screenWaiting() {
        ScreenPlan p = screenPlan;
        return p != null && p.waiting();
    }
    private static final int OFFER_ID = 2;
    private static final String OFFER_CHANNEL = "mirror_offer";
    private volatile boolean offered;

    /** A sender's offer is up as a notification, waiting for the person's tap. */
    boolean asking() {
        return offered && !ended;
    }

    int videoWidth() { return width; }
    int videoHeight() { return height; }

    /**
     * Android will not let an app in the background open its screen by itself. A notification can: a tap on it is the
     * person's own action. Returns false when notifications are not allowed (Android 13+ asks once, in StatusActivity).
     */
    private boolean postOffer() {
        if (!Luch.offerNotification(context)) return false;
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != PackageManager.PERMISSION_GRANTED) return false;
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return false;
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(OFFER_CHANNEL,
                    context.getString(R.string.offer_channel), NotificationManager.IMPORTANCE_HIGH));
            b = new Notification.Builder(context, OFFER_CHANNEL);
        } else {
            b = new Notification.Builder(context).setPriority(Notification.PRIORITY_HIGH);
        }
        java.util.List<Luch.Peer> peers = Luch.connected();
        String who = peers.isEmpty() ? context.getString(R.string.offer_someone) : peers.get(0).name;
        PendingIntent open = PendingIntent.getActivity(context, 0,
                screenIntent(),
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
        nm.notify(OFFER_ID, b.setSmallIcon(R.drawable.ic_tray_attention)   // a sender asks: the person answers
                .setContentTitle(context.getString(audioOnly ? R.string.offer_title_audio : R.string.offer_title, who))
                .setContentText(context.getString(R.string.offer_text))
                .setCategory(Notification.CATEGORY_CALL)
                .setContentIntent(open).setFullScreenIntent(open, true).setAutoCancel(true).build());
        return true;
    }

    private void cancelOffer() {
        if (!offered) return;
        offered = false;
        Luch.notifyListeners();
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(OFFER_ID);
    }
    static final String SCREEN_NOT_SHOWN = "screen_not_shown";

    private void statsLoop() {
        int sent = 0;
        while (!ended) {
            SystemClock.sleep(1000);
            // The system may refuse to open the screen for a while: for 5 s after Home on older Android, or without
            // the "display over other apps" permission. Ask again each second, then give up saying why (ScreenPlan).
            ScreenPlan plan = screenPlan;
            boolean up = screenUp();
            if (plan != null && !ended) {
                boolean gaveUp = false, plated = plan.plateWanted();
                for (ScreenPlan.Act a : plan.step(SystemClock.uptimeMillis(), up)) {
                    switch (a) {
                        case LAUNCH:
                            Log.i(LuchService.TAG, (audioOnly ? "sound" : "mirror") + " screen not shown yet: asking again"
                                    + (offered ? ", notification up" : ""));
                            showScreen(false);   // the plate went up with the first start only
                            break;
                        case OFFER:
                            if (!offered) {
                                offered = postOffer();
                                if (offered) Luch.notifyListeners();   // the receiver's mark asks too
                            }
                            plan.offered(offered);
                            break;
                        case TOAST:
                            ScreenOpener.toast(context, audioOnly ? "audio" : "start",
                                    senderName.isEmpty() ? context.getString(R.string.offer_someone) : senderName);
                            break;
                        case END:
                            // Sound only plays without its screen, as it did before there was one: only the
                            // asking stops. Mirroring without a screen shows nothing: it ends.
                            if (audioOnly) Log.w(LuchService.TAG, "sound screen never shown: the sound goes on");
                            else gaveUp = true;
                            break;
                        default:
                            break;
                    }
                }
                // Waiting for the notification's tap, or given up: the plate goes, the home screen is the person's.
                if (plated && !plan.plateWanted() && !up) ScreenOpener.plateDown();
                if (gaveUp) {
                    end(SCREEN_NOT_SHOWN);
                    break;
                }
            }
            if (up && offered) cancelOffer();
            long away = awaySince;
            if (away != 0 && SystemClock.uptimeMillis() - away > AWAY_LIMIT_MS && !ended) {
                end(AWAY_TIMEOUT);
                break;
            }
            long count = decodeCount, sum = decodeUsSum;
            decodeCount = 0;
            decodeUsSum = 0;
            long hc = hostLatencyCount, hs = hostLatencySum;
            hostLatencyCount = 0;
            hostLatencySum = 0;
            if (!audioOnly) sayNoPicture();
            long bytes = bytesIn;
            bytesIn = 0;
            if (ended) continue;
            double decodeMs = count == 0 ? 0 : sum / (double) count / 1000.0;
            double hostMs = hc == 0 ? 0 : hs / (double) hc / 10.0;
            MirrorActivity.showStats(overlay(decodeMs, hostMs, count, bytes * 8 / 1e6));
            publishLive(decodeMs, hostMs, count, bytes * 8 / 1e6);
            if (count == 0 && sync == null) continue;   // a group's speaker reports without pictures too
            JSONObject outPaths = paths();
            try {
                JSONObject s = new JSONObject().put("t", "stats")
                        .put("decode_ms", Math.round(sum / (double) count / 100.0) / 10.0)
                        .put("host_ms", hc == 0 ? 0 : Math.round(hs / (double) hc) / 10.0)
                        .put("fps", count)
                        .put("lost", framesLost)
                        .put("dropped", framesDropped)
                        .put("shown_seq", shownSeq)
                        .put("decoder", decoderName)
                        // The same on every receiver: arrival to ear, p50 (0 before the first numbers). How far
                        // the sound trails the picture is a key of its own.
                        .put("audio_latency_ms", Math.round(arrivalToEarP50()))
                        .put("audio_after_video_ms", audioLatencyMs)
                        .put("video_hold_ms", videoHoldNs / 1_000_000);
                if (sync != null) {
                    if (outPaths == null) outPaths = new JSONObject();
                    sync.stats(s, outPaths, outPaths.optDouble("audio_ms", Double.NaN),
                            outPaths.optDouble("video_ms", Double.NaN));
                }
                if (outPaths != null && outPaths.length() > 0) s.put("out", outPaths);
                JSONObject sound = soundStats();
                if (sound != null) s.put("audio", sound);
                // Thermal headroom rises toward 1.0 before severe throttling, so a sender can warn early.
                double headroom = DeviceState.headroom(context);
                if (headroom >= 0) s.put("thermal_headroom", Math.round(headroom * 100) / 100.0);
                MirrorActivity.setHot(watchDevice && DeviceState.isHot(headroom));
                // Battery, charging and thermal ride along only when they change, never on a timer.
                JSONObject device = DeviceState.changed();
                java.util.Iterator<String> keys = device.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    s.put(key, device.get(key));
                }
                control.send(s);
                lastStats = s.toString();
                // In the log every 5 s: enough to see a session drift, little enough to keep hours of them.
                if (sent++ % 5 == 0) Log.i(LuchService.TAG, "stats " + lastStats);
            } catch (JSONException ignored) {
            }
        }
        // Ended (by the sender, or given up) while its screen was still opening: no plate left over it.
        ScreenPlan plan = screenPlan;
        if (plan != null && plan.plateWanted()) {
            plan.cancel();
            ScreenOpener.plateDown();
        }
    }

    /**
     * The true output paths of the last seconds (docs: sync, phase 0): {"audio_ms","audio_src","video_ms","route"}, or
     * null before the first numbers. With "sync" the picture is held by what the sound takes beyond the picture: the
     * track's mixer, HAL and DAC included, which the buffer size alone left out.
     */
    private double arrivalToEarP50() {
        synchronized (audioMs) {
            double m = audioMs.median();
            return Double.isNaN(m) ? 0 : m;
        }
    }

    private JSONObject paths() {
        double a, v;
        synchronized (audioMs) {
            a = audioMs.median();
        }
        synchronized (videoMs) {
            v = videoMs.median();
        }
        AudioOut o = audioOut;
        if (o != null && !Double.isNaN(a)) {
            audioLatencyMs = (int) Math.round(Math.max(0, a - (Double.isNaN(v) ? 0 : v)));
            if (audioSync && !Double.isNaN(v)) videoHoldNs = Math.round(Math.max(0, a - v) * 1e6);
        }
        if (Double.isNaN(a) && Double.isNaN(v)) return null;
        try {
            JSONObject out = new JSONObject();
            if (!Double.isNaN(a)) out.put("audio_ms", round1(a));
            if (o != null && o.clock.source() != null) out.put("audio_src", o.clock.source());
            if (o != null) out.put("route", o.route());
            if (!Double.isNaN(v)) out.put("video_ms", round1(v));
            if (audioResyncs >= 0) out.put("audio_resyncs", audioResyncs);
            if (o != null) out.put("audio_concealed", audioConcealed);
            return out;
        } catch (JSONException e) {
            return null;
        }
    }

    /**
     * How the sound fares (stats' "audio", PROTOCOL.md 4: the same names on every receiver), counters since the
     * session's start; null without sound.
     */
    private JSONObject soundStats() throws JSONException {
        if (audioOut == null) return null;
        double p50, p99;
        synchronized (audioMs) {
            p50 = audioMs.median();
            p99 = audioMs.quantile(0.99);
        }
        JSONObject a = new JSONObject()
                .put("underruns", Math.max(0, audioUnderruns))
                // Without a group, chunks the playout threw away (too late to start with, skipped to catch up); a
                // group's playout never writes more than the track has room for.
                .put("overflow_dropped", audioOverflow)
                .put("plc", audioConcealed)
                .put("late", audioLate)
                .put("dropped", audioDropped)
                .put("repeated", audioRepeated)
                .put("resyncs", Math.max(0, audioResyncs))
                .put("rate_ppm", Math.round(audioRatePpm));
        if (!Double.isNaN(audioDelayMs)) a.put("target_ms", round1(audioDelayMs));
        else if (sync != null) a.put("target_ms", round1(lastDelayMs));
        if (!Double.isNaN(p50)) a.put("audio_ms_p50", round1(p50)).put("audio_ms_p99", round1(p99));
        // Android's own, beyond the common set.
        a.put("stretches", audioStretches);
        if (!Double.isNaN(audioJitterMs)) a.put("accelerated", audioAccelerated).put("faded_out", audioDry);
        a.put("repaired", audioRecovered).put("decoder_full", audioDecoderBusy).put("track_rate", audioTrackRate);
        if (audioReopens > 0) a.put("output_reopens", audioReopens);
        if (!audioPcm) a.put("decode_ms", round1(decodeLagUs / 1000.0));
        if (audioFast != null) a.put("fast", audioFast.booleanValue());
        if (!Double.isNaN(audioJitterMs)) {
            if (!Double.isNaN(audioPathMs)) a.put("output_ms", round1(audioPathMs));
            a.put("jitter_ms", round1(audioJitterMs)).put("sender_ppm", Math.round(audioDriftPpm))
                    .put("target_rises", audioRises);
        }
        return a;
    }

    private static double round1(double x) {
        return Math.round(x * 10) / 10.0;
    }

    /** Ends the session; {@code byReceiver} is the reason when the receiver ends it, null otherwise. */
    private String shownAfter() {
        synchronized (shownAfterMs) {
            return percentile(shownAfterMs, .05) + "/" + percentile(shownAfterMs, .5) + "/" + percentile(shownAfterMs, .95);
        }
    }

    private void end(String byReceiver) {
        cancelOffer();
        synchronized (this) {
            if (ended) return;
            ended = true;
        }
        if (byReceiver != null) {
            try {
                control.send(new JSONObject().put("t", "stop").put("by", "receiver").put("reason", byReceiver));
            } catch (JSONException ignored) {
            }
        }
        Luch.notifyListeners();
        input.close();
        if (videoSocket != null) videoSocket.close();
        if (audioSocket != null) audioSocket.close();
        WifiHold w = wifi;
        if (w != null) w.release();
        MediaCodec d = takeDecoder();
        if (d != null) releaseWithin(d, 2_000);
        synchronized (MirrorSession.class) {
            if (current == this) current = null;
        }
        Log.i(LuchService.TAG, "mirror ended" + (byReceiver != null ? " here (" + byReceiver + ")" : "") + ": in=" + framesIn + " rendered="
                + framesRendered + " dropped=" + framesDropped + " lost=" + framesLost + " decoder=" + decoderName
                + " datagrams=" + videoDatagrams + " sound=" + soundPackets + " repaired=" + repaired
                + " decoded-to-screen ms p5/p50/p95=" + shownAfter());
        synchronized (MirrorSession.class) {
            // a later start judges its own picture again; under the lock, so a late sayNoPicture cannot put it back
            if (current == null) MirrorActivity.notice(null);
        }
        broadcast(context, false, false);
        // Only close the screen when nothing newer took over: on a codec switch the picture stays up.
        if (!replaced) {
            Remote.nowPlaying = null;   // the next session's sender says its own
            MirrorActivity.sessionEnded();
            NowPlayingActivity.sessionEnded();
        }
    }

    /** Keeps a report of a failure the person will have noticed, with what the session was doing (Reports). */
    private void report(String what, Throwable e) {
        try {
            Reports.error(context, what, e, new JSONObject()
                    .put("codec", videoMime).put("width", width).put("height", height).put("fps", fps)
                    .put("decoder", decoderName).put("audio", audioRate > 0)
                    .put("frames_in", framesIn).put("rendered", framesRendered).put("lost", framesLost));
        } catch (JSONException ignored) {
        }
    }

    private void send(String type) {
        try {
            control.send(new JSONObject().put("t", type));
        } catch (JSONException ignored) {
        }
    }

    private void send(String type, String code, String detail) {
        try {
            control.send(new JSONObject().put("t", type).put("code", code).put("detail", detail));
        } catch (JSONException ignored) {
        }
    }
}
