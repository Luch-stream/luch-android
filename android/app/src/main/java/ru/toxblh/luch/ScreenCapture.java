// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Surface;
import android.view.WindowManager;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * This phone's screen (and sound) shown on a TV without Luch, through any {@link ScreenSink}: the sink is opened
 * (connects, agrees on a codec, size and sound), then MediaProjection draws the screen into a MediaCodec encoder made as
 * {@link Sender} makes its own ({@link Sender#ladder}, {@link EncoderLadder}: the next rung when one refuses or breaks
 * mid-show, the same codec only, since the TV agreed on it), every access unit goes to the sink in Annex B with the
 * parameter sets on key frames ({@link ScreenFeed}), and from Android 10 the phone's sound (AudioPlaybackCapture,
 * 16-bit stereo at the sink's rate). The TV's key-frame requests reach the encoder; the TV ending the show, the
 * projection stopped, a broken encoder or {@link #stop} end it, the TV's reason kept in {@link #lastEnd}. Runs inside
 * {@link SenderService} (a foreground service of type mediaProjection), as the Luch mirror does. One at a time.
 */
final class ScreenCapture {
    private static final String TAG = LuchService.TAG;

    /** The show going on, null when none. */
    static volatile ScreenCapture current;
    /** Why the last show ended, in words (null while one goes on or none ended yet), for the screens. */
    static volatile String lastEnd;

    /** Told once when the show ends: {@code failed} when it was an error, not the person or the TV choosing to. */
    interface Listener {
        void ended(String why, boolean failed);
    }

    final String tvName;
    private final Context context;
    private final ScreenSink sink;
    private final MediaProjection projection;
    private final boolean sound;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean ended;
    private MediaProjection.Callback projectionEnd;
    private VirtualDisplay display;
    private MediaCodec encoder;
    private Surface input;
    private AudioRecord record;
    private WifiHold wifi;
    private ScreenFeed feed;
    private volatile ScreenSink.Format format;
    /** The thread that opens the sink and pumps the encoder. */
    private volatile Thread runner;
    /** How long a stopped show waits for its sink's close once the capture has stopped. */
    static final long SINK_CLOSE_MS = 3000;

    private ScreenCapture(Context context, ScreenSink sink, String tvName, MediaProjection projection, boolean sound,
                          Listener listener) {
        this.context = context.getApplicationContext();
        this.sink = sink;
        this.tvName = tvName;
        this.projection = projection;
        this.sound = sound;
        this.listener = listener;
    }

    /** Starts showing the screen on {@code sink}; a show going on ends first. */
    static synchronized ScreenCapture begin(Context context, ScreenSink sink, String tvName, MediaProjection projection,
                                            boolean sound, Listener listener) {
        stopCurrent();
        if (Sender.active()) Sender.stop();   // one capture of the screen at a time
        ScreenCapture c = new ScreenCapture(context, sink, tvName, projection, sound, listener);
        current = c;
        lastEnd = null;
        Thread t = new Thread(c::run, "luch-screen-capture");
        c.runner = t;
        t.start();
        Luch.notifyListeners();
        return c;
    }

    static boolean active() {
        ScreenCapture c = current;
        return c != null && !c.ended;
    }

    static void stopCurrent() {
        ScreenCapture c = current;
        if (c != null) c.end(null, false);
    }

    /** The agreed format, null until the TV said it. */
    ScreenSink.Format format() {
        return format;
    }

    private void run() {
        try {
            sink.onKeyFrameWanted(() -> {
                ScreenFeed f = feed;
                if (f != null) f.wantKey();
            });
            sink.onEnded(why -> end(why, false));
            projectionEnd = new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    end(null, false);
                }
            };
            projection.registerCallback(projectionEnd, main);
            int[] screen = screenSize();
            Set<String> mimes = Sender.encodable();
            boolean withSound = sound && AudioFeed.possible(context);
            ScreenSink.Format f = sink.open(screen[0], screen[1], mimes, withSound);
            if (ended) return;
            format = f;
            Log.i(TAG, "screen on " + sink.getClass().getSimpleName() + ": " + f.mime + " " + f.width + "x" + f.height
                    + " " + f.fps + " fps" + (f.sampleRate > 0 ? ", sound at " + f.sampleRate + " Hz" : ", no sound"));
            wifi = WifiHold.take(context, "luch-screen");
            feed = new ScreenFeed(sink, f.mime);
            List<Sender.Plan> plans = Sender.ladder(f.mime, Collections.singletonList(f.mime), f.width, f.height);
            EncoderLadder<MediaCodec> ladder = new EncoderLadder<>(
                    p -> p.software ? Sender.softwareEncoderFor(p.mime) : Sender.encoderFor(p.mime),
                    (p, name) -> open(p, name, f));
            EncoderLadder.Rung<MediaCodec> rung;
            try {
                rung = ladder.start(plans);
            } finally {
                for (String line : ladder.drain()) Log.w(TAG, "screen: " + line);
            }
            DisplayMetrics dm = context.getResources().getDisplayMetrics();
            synchronized (this) {
                if (ended) return;
                display = projection.createVirtualDisplay("luch-screen", rung.plan.w, rung.plan.h, dm.densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, input, null, null);
            }
            if (f.sampleRate > 0) startSound(f.sampleRate);
            Luch.notifyListeners();
            pump(ladder, plans);
        } catch (Exception e) {
            if (!ended) {
                Log.w(TAG, "screen on " + tvName + ": " + e);
                end(words(e), true);
            }
        }
    }

    /**
     * Opens encoder {@code name} for {@code p}, its input surface kept; the bit rate the TV agreed on set, and what a
     * {@link ScreenProfile} sink was promised: its H.264 profile (an encoder that refuses it is made without, and the
     * TV may still take that), its key frames in time.
     */
    private MediaCodec open(Sender.Plan p, String name, ScreenSink.Format f) throws IOException {
        ScreenProfile sp = sink instanceof ScreenProfile ? (ScreenProfile) sink : null;
        String profile = sp != null ? sp.avcProfile() : null;
        int keyEvery = sp != null ? sp.keyFrameEveryMs() : 0;
        MediaCodec e;
        try {
            e = Sender.makeEncoder(name, p.mime, p.w, p.h, f.fps, p.extras, p.color, profile, keyEvery);
        } catch (IOException | RuntimeException refused) {
            if (profile == null) throw refused;
            Log.w(TAG, "screen: " + name + " refused the profile " + profile + " (" + refused + "): without it");
            e = Sender.makeEncoder(name, p.mime, p.w, p.h, f.fps, p.extras, p.color, null, keyEvery);
        }
        try {
            Surface s = e.createInputSurface();
            e.start();
            if (f.bitrate > 0) {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, f.bitrate);
                e.setParameters(b);
            }
            synchronized (this) {
                if (!ended) {
                    encoder = e;
                    input = s;
                    return e;
                }
            }
            // finish() ran meanwhile and released what it found: these would be nobody's
            try {
                e.stop();
            } catch (RuntimeException ignored) {
                // not started
            }
            e.release();
            s.release();
            throw new IOException("the show ended");
        } catch (RuntimeException failed) {
            e.release();
            throw failed;
        }
    }

    private void pump(EncoderLadder<MediaCodec> ladder, List<Sender.Plan> plans) throws Exception {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (!ended) {
            MediaCodec e = encoder;
            try {
                if (feed.takeKeyRequest()) {
                    Bundle b = new Bundle();
                    b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    e.setParameters(b);
                }
                int i = e.dequeueOutputBuffer(info, 100_000);
                if (i < 0) continue;
                ByteBuffer buf = e.getOutputBuffer(i);
                byte[] data = new byte[info.size];
                if (buf != null) {
                    buf.position(info.offset);
                    buf.get(data, 0, info.size);
                }
                int flags = info.flags;
                long pts = info.presentationTimeUs;
                e.releaseOutputBuffer(i, false);
                feed.encoded(data, (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0,
                        (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0, pts);
            } catch (IllegalStateException broke) {   // MediaCodec.CodecException is one
                if (ended) return;
                releaseEncoder();
                EncoderLadder.Step<MediaCodec> step = ladder.broke(String.valueOf(broke.getMessage()), plans);
                for (String line : ladder.drain()) Log.w(TAG, "screen: " + line);
                if (step.next == null || !step.next.plan.mime.equals(format.mime)) {
                    throw new IOException(step.words != null ? step.words : "the encoder broke");
                }
                feed.newEncoder();
                synchronized (this) {
                    if (ended) return;
                    display.resize(step.next.plan.w, step.next.plan.h, context.getResources().getDisplayMetrics().densityDpi);
                    display.setSurface(input);
                }
            }
        }
    }

    private void startSound(int rate) {
        // AudioFeed.possible, spelled out so that lint sees the checks next to the calls they guard
        if (Build.VERSION.SDK_INT < 29 || context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        int chunk = rate / 100 * 4;   // 10 ms
        try {
            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build();
            AudioFormat fmt = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
            int min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            AudioRecord r = new AudioRecord.Builder().setAudioPlaybackCaptureConfig(cfg).setAudioFormat(fmt)
                    .setBufferSizeInBytes(Math.max(min, chunk * 4)).build();
            r.startRecording();
            synchronized (this) {
                if (ended) {
                    r.release();
                    return;
                }
                record = r;
                // the TV plays it; the phone goes quiet meanwhile, as with a Luch receiver. Under the lock with the
                // record: finish() then finds it and gives the volume back, never before this
                AudioFeed.muteLocal(context);
            }
        } catch (Exception e) {
            Log.w(TAG, "screen sound not available", e);
            if (AudioFeed.refusedByPhone(e)) {
                main.post(() -> android.widget.Toast.makeText(context, R.string.cast_no_sound,
                        android.widget.Toast.LENGTH_LONG).show());
            }
            return;
        }
        Thread t = new Thread(() -> soundLoop(rate, chunk), "luch-screen-sound");
        t.start();
    }

    private void soundLoop(int rate, int chunk) {
        byte[] b = new byte[chunk];
        while (!ended) {
            AudioRecord r = record;
            if (r == null) return;
            int got = 0;
            while (got < chunk && !ended) {
                int n = r.read(b, got, chunk - got);   // blocking
                if (n <= 0) {
                    if (!ended) Log.w(TAG, "screen sound: the capture ended (" + n + ")");
                    return;
                }
                got += n;
            }
            try {
                feed.sound(b, got, rate, System.nanoTime());
            } catch (IOException gone) {
                if (!ended) end(words(gone), true);
                return;
            }
        }
    }

    /** The phone's screen in pixels, upright as it is now. */
    private int[] screenSize() {
        DisplayMetrics m = new DisplayMetrics();
        WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        wm.getDefaultDisplay().getRealMetrics(m);
        return new int[] {m.widthPixels, m.heightPixels};
    }

    static String words(Exception e) {
        if (e instanceof Link.Failure && ((Link.Failure) e).detail != null) return ((Link.Failure) e).detail;
        return e.getMessage() != null ? e.getMessage() : e.toString();
    }

    /** Ends the show once: {@code why} null when this phone stopped it. */
    void end(String why, boolean failed) {
        synchronized (this) {
            if (ended) return;
            ended = true;
        }
        lastEnd = why;
        Thread t = new Thread(() -> finish(why, failed), "luch-screen-end");
        t.start();
    }

    private void finish(String why, boolean failed) {
        // The sink closes aside: its close may wait for the TV (a DLNA renderer that never answers its Stop), and the
        // capture stops now whatever the TV does. It is waited for after, a while only.
        ScreenSinks.Closing closing = ScreenSinks.closeAside(sink);
        // the pump may be in dequeueOutputBuffer: it sees ended within its 100 ms wait; the encoder is released after
        Thread p = runner;
        if (p != null && p != Thread.currentThread()) {
            try {
                p.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        AudioRecord r;
        VirtualDisplay d;
        synchronized (this) {
            r = record;
            record = null;
            d = display;
            display = null;
        }
        if (r != null) {
            try {
                r.stop();
            } catch (RuntimeException ignored) {
                // not recording
            }
            r.release();
            AudioFeed.restoreVolume(context);
        }
        if (d != null) d.release();
        releaseEncoder();
        if (projectionEnd != null) projection.unregisterCallback(projectionEnd);
        projection.stop();
        WifiHold w = wifi;
        if (w != null) w.release();
        if (!closing.await(SINK_CLOSE_MS)) Log.w(TAG, "screen on " + tvName + ": the TV's side did not close within "
                + SINK_CLOSE_MS + " ms; left to finish by itself");
        if (current == this) current = null;
        Log.i(TAG, "screen on " + tvName + " ended" + (why != null ? ": " + why : ""));
        if (listener != null) listener.ended(why, failed);
        Luch.notifyListeners();
    }

    private void releaseEncoder() {
        MediaCodec e;
        Surface s;
        synchronized (this) {
            e = encoder;
            s = input;
            encoder = null;
        }
        if (e != null) {
            try {
                e.stop();
            } catch (RuntimeException ignored) {
                // broken already
            }
            e.release();
        }
        if (s != null) s.release();
    }
}
