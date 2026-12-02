// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.media.AudioDeviceInfo;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.os.Build;

import ru.toxblh.luch.sync.AudioClock;
import ru.toxblh.luch.sync.AudioPlayout;

/**
 * The session's AudioTrack, counting what was written and knowing when it will be heard: the track's own timestamps
 * where the route has them, the playback head and a guess where it has not (sync.AudioClock). It is also the output of
 * the scheduled playout (sync.AudioPlayout).
 */
final class AudioOut implements AudioPlayout.Output {
    final AudioTrack track;
    final int channels;
    final AudioClock clock;
    /** Frames written so far (the W of docs: sync, 6.4). */
    private long written;
    private boolean playing;
    private long startedNs;
    private final AudioTimestamp ts = new AudioTimestamp();
    private long headWraps, lastHead;
    private final int frameBytes;

    AudioOut(AudioTrack track, int rate, int channels) {
        this.track = track;
        this.channels = channels;
        this.clock = new AudioClock(rate);
        this.frameBytes = 2 * channels;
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

    /** Writes without blocking (what does not fit is dropped), starts the track on the first sound; returns frames. */
    int write(byte[] pcm, int off, int bytes) {
        int n;
        if (Build.VERSION.SDK_INT >= 23) {
            n = track.write(pcm, off, bytes, AudioTrack.WRITE_NON_BLOCKING);
        } else {
            // Android 5: no non-blocking byte[] write; a direct ByteBuffer is.
            java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(pcm, off, bytes);
            n = track.write(b, bytes, AudioTrack.WRITE_NON_BLOCKING);
        }
        if (n <= 0) return 0;
        int frames = n / frameBytes;
        written += frames;
        if (!playing) {
            track.play();
            playing = true;
            startedNs = System.nanoTime();
        }
        return frames;
    }

    /** Whether the sender's clock is known too: the playout needs both. */
    volatile java.util.concurrent.Callable<Boolean> senderClock = () -> false;
    private java.nio.ByteBuffer shorts;

    @Override
    public long hearNs() {
        return hearNs(System.nanoTime());
    }

    @Override
    public int write(short[] pcm, int frames) {
        int n;
        if (Build.VERSION.SDK_INT >= 23) {
            n = track.write(pcm, 0, frames * channels, AudioTrack.WRITE_NON_BLOCKING);
            n = n <= 0 ? 0 : n / channels;
        } else {
            int bytes = frames * frameBytes;
            if (shorts == null || shorts.capacity() < bytes) {
                shorts = java.nio.ByteBuffer.allocateDirect(bytes).order(java.nio.ByteOrder.nativeOrder());
            }
            shorts.clear();
            shorts.asShortBuffer().put(pcm, 0, frames * channels);
            shorts.limit(bytes);
            n = track.write(shorts, bytes, AudioTrack.WRITE_NON_BLOCKING);
            n = n <= 0 ? 0 : n / frameBytes;
        }
        if (n > 0) {
            written += n;
            if (!playing) {
                track.play();
                playing = true;
                startedNs = System.nanoTime();
            }
        }
        return n;
    }

    @Override
    public double framesPerSecond() {
        return "timestamp".equals(clock.source()) ? clock.framesPerSecond() : 0;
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
            ok = track.getTimestamp(ts);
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
        long h = track.getPlaybackHeadPosition() & 0xffffffffL;
        if (h < lastHead) headWraps += 1L << 32;
        lastHead = h;
        return headWraps + h;
    }

    /** When the next frame written will be heard (local ns); before the clock knows, a guess from the buffer. */
    long hearNs(long nowNs) {
        return clock.hearNs(written, buffered(), nowNs);
    }

    /**
     * {@link #hearNs(long)} for the stats (audio_ms): never before the frames still waiting ahead of it have played. A
     * track that ran dry goes on counting positions on some devices (the API 36 emulator), and its line then puts the
     * next frame in the past: audio_ms below zero (AudioModesTest). Not for the sync's playout, which follows the
     * line itself and is thrown off by a floor under it.
     */
    long measuredHearNs(long nowNs) {
        long earliest = nowNs + Math.round(buffered() * 1e9 / clock.rate());
        return Math.max(hearNs(nowNs), earliest);
    }

    /** Frames written and not yet taken by the mixer. */
    @Override
    public int buffered() {
        return (int) Math.max(0, playing ? written - head() : written);
    }

    /** Where the sound goes, as the protocol names it ("builtin", "hdmi", "hdmi_arc", "bluetooth", "usb", "other"). */
    String route() {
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

    void release() {
        try {
            track.stop();
        } catch (RuntimeException ignored) {
        }
        track.release();
    }
}
