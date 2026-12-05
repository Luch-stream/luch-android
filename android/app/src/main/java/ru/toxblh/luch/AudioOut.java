// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.os.Build;

import ru.toxblh.luch.sync.AudioClock;
import ru.toxblh.luch.sync.AudioPlayout;
import ru.toxblh.luch.sync.Resampler;

/**
 * The session's AudioTrack, counting what was written and knowing when it will be heard: the track's own timestamps
 * where the route has them, the playback head and a guess where it has not (sync.AudioClock). It is also the output of
 * the playout (sync.AudioPlayout), in the stream's frames: where the output runs at another rate (44.1 kHz), the track is
 * opened at that rate and the sound resampled here (sync.Resampler), so that the system's fast mixer can take it.
 */
final class AudioOut implements AudioPlayout.Output {
    /** The AudioTrack, or null where the sound goes to an AAudio stream instead ({@link #aaudio}). */
    final AudioTrack track;
    final AAudioSink aaudio;
    /** AAudio has no volume of its own: muted, silence is written in the sound's place. */
    private volatile boolean muted;
    private short[] silence = new short[0];
    final int channels;
    /** The stream's rate (the playout's frames) and the track's (the output's own, or the same). */
    final int rate, trackRate;
    /** The track's clock, in the track's frames. */
    final AudioClock clock;
    /** Null when the track runs at the stream's rate. */
    private final Resampler resampler;
    /** Resampled sound the track has not taken yet: written first next time. */
    private short[] conv = new short[0];
    private int convFrames, convPos;
    /** Track frames written so far (the W of docs: sync, 6.4). */
    private long written;
    private boolean playing;
    private long startedNs;
    private final AudioTimestamp ts = new AudioTimestamp();
    private long headWraps, lastHead;
    private final int frameBytes;
    /** The first error the output gave (a write's, or AAudio's disconnected state), 0 while there is none. */
    private int error;
    private long stateCheckedNs;
    /** A copy of what the track takes, in a debug build that asks for it (AudioTap); null otherwise. */
    AudioTap tap;

    AudioOut(AudioTrack track, int rate, int trackRate, int channels) {
        this(track, null, rate, trackRate, channels);
    }

    AudioOut(AAudioSink aaudio, int rate, int channels) {
        this(null, aaudio, rate, rate, channels);
    }

    private AudioOut(AudioTrack track, AAudioSink aaudio, int rate, int trackRate, int channels) {
        this.track = track;
        this.aaudio = aaudio;
        this.channels = channels;
        this.rate = rate;
        this.trackRate = trackRate;
        this.clock = new AudioClock(trackRate);
        this.resampler = rate == trackRate ? null : new Resampler(rate, trackRate, channels);
        this.frameBytes = 2 * channels;
    }

    /**
     * The rate a track should be opened at for sound of {@code rate}: the output's own (PROPERTY_OUTPUT_SAMPLE_RATE)
     * when it is another and plausible, else {@code rate}.
     */
    static int trackRate(Context context, int rate) {
        int r = outputProperty(context, AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE);
        return r >= 8000 && r <= 192000 ? r : rate;
    }

    /** An AudioManager output property as a number, 0 when not known. */
    static int outputProperty(Context context, String name) {
        try {
            String v = ((AudioManager) context.getSystemService(Context.AUDIO_SERVICE)).getProperty(name);
            return v == null ? 0 : Integer.parseInt(v.trim());
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** Stream frames as track frames, and back. */
    int toTrack(int frames) {
        return (int) ((long) frames * trackRate / rate);
    }

    int toStream(int frames) {
        return (int) ((long) frames * rate / trackRate);
    }

    /** Asks the track to use {@code frames} (stream frames) of its buffer, Android 7+; what it uses, in stream frames. */
    int setBuffer(int frames) {
        if (aaudio != null) return toStream(aaudio.setBuffer(toTrack(frames)));
        if (Build.VERSION.SDK_INT < 24) return frames;   // callers ask only on 7+
        return toStream(track.setBufferSizeInFrames(toTrack(frames)));
    }

    /**
     * Whether the system gave the track its fast path (PERFORMANCE_MODE_LOW_LATENCY, Android 8+): null where it cannot
     * be told.
     */
    Boolean fast() {
        if (aaudio != null) return aaudio.performance == AAudioSink.LOW_LATENCY;
        if (Build.VERSION.SDK_INT < 26) return null;
        return track.getPerformanceMode() == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY;
    }

    /** What the system made of the track, for the log: its mode, buffer, rate against the output's, the route. */
    String describe(Context context, int usedFrames) {
        StringBuilder b = new StringBuilder();
        if (aaudio != null) {
            return b.append(aaudio.describe()).append(", using ").append(usedFrames).append(" frames at ").append(rate)
                    .append(" Hz; output ").append(outputProperty(context, AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE))
                    .append(" Hz, ").append(outputProperty(context, AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER))
                    .append(" frames a burst").toString();
        }
        Boolean f = fast();
        b.append(f == null ? "mode unknown" : f ? "low latency" : "not low latency (" + (Build.VERSION.SDK_INT >= 26 ? track.getPerformanceMode() : -1) + ")");
        if (Build.VERSION.SDK_INT >= 24) b.append(", capacity ").append(track.getBufferCapacityInFrames()).append(" frames");
        b.append(", using ").append(toTrack(usedFrames)).append(" frames at ").append(trackRate).append(" Hz");
        if (resampler != null) b.append(" (resampled from ").append(rate).append(")");
        b.append("; output ").append(outputProperty(context, AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)).append(" Hz, ")
                .append(outputProperty(context, AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)).append(" frames a burst")
                .append(", route ").append(route());
        return b.toString();
    }

    /** An Android 5 track: the frames it really has are only told to a subclass (getNativeFrameCount). */
    static final class OldTrack extends AudioTrack {
        OldTrack(int stream, int rate, int channelMask, int encoding, int bytes, int mode) {
            super(stream, rate, channelMask, encoding, bytes, mode);
        }

        @SuppressWarnings("deprecation")
        int frames() {
            return getNativeFrameCount();
        }
    }

    /**
     * The frames {@code track} really has before Android 7 (which cannot be told to shorten it), {@code asked} where
     * that is not known. The system may give more than asked for.
     */
    static int frames(AudioTrack track, int asked) {
        int n = 0;
        if (Build.VERSION.SDK_INT >= 23) n = track.getBufferSizeInFrames();
        else if (track instanceof OldTrack) n = ((OldTrack) track).frames();
        return n > 0 ? n : asked;
    }

    long written() {
        return written;
    }

    boolean playing() {
        return playing;
    }

    /** Whether the sender's clock is known too: the playout needs both. */
    volatile java.util.concurrent.Callable<Boolean> senderClock = () -> false;
    private java.nio.ByteBuffer shorts;

    @Override
    public long hearNs() {
        return hearNs(System.nanoTime());
    }

    /**
     * Writes without blocking, starts the track on the first sound; returns the stream frames taken. Resampled, all
     * are taken while the track keeps up: what it did not take goes first next time, and nothing more until it has.
     */
    @Override
    public int write(short[] pcm, int frames) {
        if (resampler == null) return writeTrack(pcm, 0, frames);
        if (convPos < convFrames) {
            convPos += writeTrack(conv, convPos, convFrames - convPos);
            if (convPos < convFrames) return 0;
        }
        int max = resampler.maxOut(frames) * channels;
        if (conv.length < max) conv = new short[max];
        convFrames = resampler.process(pcm, frames, conv);
        convPos = writeTrack(conv, 0, convFrames);
        return frames;
    }

    /** Track frames {@code from} .. {@code from + frames} of {@code pcm} into the track, without blocking. */
    private int writeTrack(short[] pcm, int from, int frames) {
        if (frames <= 0) return 0;
        int n;
        if (aaudio != null) {
            if (muted) {
                if (silence.length < frames * channels) silence = new short[frames * channels];
                n = aaudio.write(silence, 0, frames);
            } else {
                n = aaudio.write(pcm, from, frames);
            }
            if (n < 0) {
                // Not a full buffer: the stream is gone (DISCONNECTED after a route change) and takes nothing more.
                if (error == 0) error = n;
                n = 0;
            }
        } else if (Build.VERSION.SDK_INT >= 23) {
            n = track.write(pcm, from * channels, frames * channels, AudioTrack.WRITE_NON_BLOCKING);
            if (n == AudioTrack.ERROR_DEAD_OBJECT && error == 0) error = n;
            n = n <= 0 ? 0 : n / channels;
        } else {
            int bytes = frames * frameBytes;
            if (shorts == null || shorts.capacity() < bytes) {
                shorts = java.nio.ByteBuffer.allocateDirect(bytes).order(java.nio.ByteOrder.nativeOrder());
            }
            shorts.clear();
            shorts.asShortBuffer().put(pcm, from * channels, frames * channels);
            shorts.limit(bytes);
            n = track.write(shorts, bytes, AudioTrack.WRITE_NON_BLOCKING);
            if (n == AudioTrack.ERROR_DEAD_OBJECT && error == 0) error = n;
            n = n <= 0 ? 0 : n / frameBytes;
        }
        if (n > 0) {
            if (tap != null) tap.write(pcm, from, n);
            written += n;
            if (!playing) {
                if (aaudio != null) aaudio.start();
                else track.play();
                playing = true;
                startedNs = System.nanoTime();
            }
        }
        return n;
    }

    /**
     * The first error the output gave, 0 while it plays: a write's (AAudio's, or a dead track's), or, asked of an
     * AAudio stream every 50 ms, its disconnected state (a full stream is not written to, and its write would not
     * tell). An output with an error plays nothing more: the sound loop opens another (OutputRecovery).
     */
    int error(long nowNs) {
        if (error == 0 && aaudio != null && nowNs - stateCheckedNs >= 50_000_000L) {
            stateCheckedNs = nowNs;
            if (aaudio.disconnected()) error = AAudioSink.ERROR_DISCONNECTED;
        }
        return error;
    }

    /** Stream frames per local second the output really plays, from the track's timestamps (0 while not known). */
    @Override
    public double framesPerSecond() {
        return "timestamp".equals(clock.source()) ? clock.framesPerSecond() * rate / trackRate : 0;
    }

    @Override
    public boolean ready() {
        try {
            return clock.valid() && senderClock.call();
        } catch (Exception e) {
            return false;
        }
    }

    /** Asks the track where it is, when the clock's schedule says so. */
    void poll(long nowNs) {
        if (!playing || nowNs < clock.nextPollNs()) return;
        boolean ok;
        try {
            ok = aaudio != null ? aaudio.timestamp(ts) : track.getTimestamp(ts);
        } catch (RuntimeException e) {
            ok = false;
        }
        String before = clock.source();
        clock.onTimestamp(ok, ts.framePosition, ts.nanoTime, nowNs);
        if (!"timestamp".equals(clock.source())) clock.onHead(head(), nowNs);
        if (before == null && clock.source() != null) {
            Log.i(LuchService.TAG, "audio clock: " + clock.source() + " after "
                    + (nowNs - startedNs) / 1_000_000 + " ms, written " + written + ", head " + head()
                    + (ok ? ", timestamp " + ts.framePosition : ", no timestamp"));
        }
    }

    /** The playback head in frames, unwrapped (getPlaybackHeadPosition is an int that wraps after a day at 48 kHz). */
    private long head() {
        if (aaudio != null) return aaudio.framesRead();
        long h = track.getPlaybackHeadPosition() & 0xffffffffL;
        if (h < lastHead) headWraps += 1L << 32;
        lastHead = h;
        return headWraps + h;
    }

    /**
     * When the next frame written will be heard (local ns); before the clock knows, a guess from the buffer.
     * Resampled, behind what is still here and in the filter.
     */
    long hearNs(long nowNs) {
        long t = clock.hearNs(written, trackBuffered(), nowNs);
        if (resampler == null) return t;
        return t + Math.round((convFrames - convPos) * 1e9 / trackRate + resampler.pendingFrames() * 1e9 / rate);
    }

    /**
     * {@link #hearNs(long)} for the stats (audio_ms): never before the frames still waiting ahead of it have played. A
     * track that ran dry goes on counting positions on some devices (the API 36 emulator), and its line then puts the
     * next frame in the past: audio_ms below zero (AudioModesTest). Not for the sync's playout, which follows the
     * line itself and is thrown off by a floor under it.
     */
    long measuredHearNs(long nowNs) {
        long earliest = nowNs + Math.round(trackBuffered() * 1e9 / clock.rate());
        return Math.max(hearNs(nowNs), earliest);
    }

    /** Stream frames written and not yet taken by the mixer (resampled: also those waiting here and in the filter). */
    @Override
    public int buffered() {
        if (resampler == null) return trackBuffered();
        return toStream(trackBuffered() + convFrames - convPos) + (int) resampler.pendingFrames();
    }

    /** Track frames written and not yet taken by the mixer. */
    private int trackBuffered() {
        return (int) Math.max(0, playing ? written - head() : written);
    }

    /** Where the sound goes, as the protocol names it ("builtin", "hdmi", "hdmi_arc", "bluetooth", "usb", "other"). */
    String route() {
        if (aaudio != null) return "unknown";
        if (Build.VERSION.SDK_INT < 24) return "unknown";
        AudioDeviceInfo d = track.getRoutedDevice();
        return d == null ? "unknown" : route(d.getType());
    }

    static String route(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE:
                return "builtin";
            case AudioDeviceInfo.TYPE_HDMI:
                return "hdmi";
            case AudioDeviceInfo.TYPE_HDMI_ARC:
            case 29:   // TYPE_HDMI_EARC, Android 12
                return "hdmi_arc";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
            case 26:   // TYPE_BLE_HEADSET, Android 12
            case 27:   // TYPE_BLE_SPEAKER
            case 30:   // TYPE_BLE_BROADCAST, Android 13
                return "bluetooth";
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
                return "usb";
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_LINE_ANALOG:
            case AudioDeviceInfo.TYPE_LINE_DIGITAL:
                return "line";
            default:
                return "other";
        }
    }

    /** Underruns so far, -1 where they cannot be told (before Android 7). */
    int underruns() {
        if (aaudio != null) return aaudio.xruns();
        return Build.VERSION.SDK_INT >= 24 ? track.getUnderrunCount() : -1;
    }

    /** Silent (the screen is away) or not. */
    void setMuted(boolean m) {
        muted = m;
        if (track != null) {
            try {
                track.setVolume(m ? 0f : 1f);
            } catch (RuntimeException ignored) {
            }
        }
    }

    void release() {
        if (tap != null) tap.close();
        if (aaudio != null) {
            aaudio.release();
            return;
        }
        try {
            track.stop();
        } catch (RuntimeException ignored) {
        }
        track.release();
    }
}
