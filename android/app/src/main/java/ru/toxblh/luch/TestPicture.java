// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.Locale;

/**
 * A developer's check of a ScreenSink without the screen capture (which comes from ScreenCapture): colour bars, a
 * moving bar and a clock drawn into the phone's H.264 encoder, silence for sound, for some seconds, fed to the sink
 * as ScreenCapture feeds it. Says how it went in one line (codes and counts, no names or addresses).
 */
final class TestPicture {
    private static final String TAG = LuchService.TAG;

    private TestPicture() {
    }

    static String run(ScreenSink sink, int seconds) {
        final MediaCodec[] enc = {null};
        final String[] ended = {null};
        sink.onKeyFrameWanted(() -> {
            MediaCodec c = enc[0];
            if (c == null) return;
            android.os.Bundle b = new android.os.Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            try {
                c.setParameters(b);
            } catch (RuntimeException ignored) {
                // stopping
            }
        });
        sink.onEnded(why -> ended[0] = why);
        ScreenSink.Format f;
        try {
            f = sink.open(1920, 1080, Collections.singleton("video/avc"), true);
        } catch (IOException e) {
            return "open failed: " + e.getMessage();
        }
        long frames = 0, keys = 0;
        Surface surface = null;
        try {
            MediaFormat mf = MediaFormat.createVideoFormat("video/avc", f.width, f.height);
            mf.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            mf.setInteger(MediaFormat.KEY_BIT_RATE, f.bitrate);
            mf.setInteger(MediaFormat.KEY_FRAME_RATE, f.fps);
            int gop = sink instanceof ScreenProfile ? ((ScreenProfile) sink).keyFrameEveryMs() : 0;
            mf.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, gop > 0 ? Math.max(1, gop / 1000) : 10);
            String profile = sink instanceof ScreenProfile ? ((ScreenProfile) sink).avcProfile() : null;
            if (Build.VERSION.SDK_INT >= 23 && profile != null) {
                mf.setInteger(MediaFormat.KEY_PROFILE, "high".equals(profile) ? MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
                        : Build.VERSION.SDK_INT >= 27 ? MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline
                        : MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
                mf.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42);
            }
            MediaCodec c = MediaCodec.createEncoderByType("video/avc");
            c.configure(mf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = c.createInputSurface();
            c.start();
            enc[0] = c;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] config = null;
            Paint p = new Paint();
            p.setTextSize(f.height / 10f);
            p.setAntiAlias(true);
            int[] bars = {Color.WHITE, Color.YELLOW, Color.CYAN, Color.GREEN, Color.MAGENTA, Color.RED, Color.BLUE};
            long start = System.nanoTime(), next = start;
            long frameNs = 1_000_000_000L / f.fps;
            byte[] silence = new byte[f.sampleRate > 0 ? f.sampleRate / f.fps * 4 : 0];
            while (ended[0] == null && System.nanoTime() - start < seconds * 1_000_000_000L) {
                long now = System.nanoTime();
                if (now >= next) {
                    Canvas cv = Build.VERSION.SDK_INT >= 23 ? surface.lockHardwareCanvas() : surface.lockCanvas(null);
                    int w = f.width, h = f.height;
                    for (int i = 0; i < bars.length; i++) {
                        p.setColor(bars[i]);
                        cv.drawRect(w * i / (float) bars.length, 0, w * (i + 1) / (float) bars.length, h, p);
                    }
                    p.setColor(Color.BLACK);
                    float x = (frames * 8) % w;
                    cv.drawRect(x, 0, x + w / 40f, h, p);
                    cv.drawRect(0, h * 0.4f, w, h * 0.6f, p);
                    p.setColor(Color.WHITE);
                    cv.drawText(String.format(Locale.ROOT, "Luch %.2f s", (now - start) / 1e9), w * 0.05f, h * 0.55f, p);
                    surface.unlockCanvasAndPost(cv);
                    if (silence.length > 0) sink.audio(silence, silence.length, now);
                    next += frameNs;
                }
                int o = c.dequeueOutputBuffer(info, 2_000);
                if (o >= 0) {
                    ByteBuffer b = c.getOutputBuffer(o);
                    byte[] data = new byte[info.size];
                    if (b != null) {
                        b.position(info.offset);
                        b.get(data);
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        config = data;
                    } else if (info.size > 0) {
                        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        sink.video(data, info.presentationTimeUs * 1000, key, config);
                        frames++;
                        if (key) keys++;
                    }
                    c.releaseOutputBuffer(o, false);
                }
            }
            enc[0] = null;
            c.stop();
            c.release();
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "test picture: " + e.getClass().getSimpleName());
            sink.close();
            return "failed after " + frames + " pictures: " + e.getClass().getSimpleName();
        } finally {
            if (surface != null) surface.release();
        }
        sink.close();
        String how = f.width + "x" + f.height + "@" + f.fps + (f.sampleRate > 0 ? " +sound" : "") + ", " + frames
                + " pictures, " + keys + " key frames";
        return ended[0] != null ? "the TV ended it (" + ended[0] + "): " + how : "ok: " + how;
    }
}
