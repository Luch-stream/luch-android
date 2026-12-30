// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.annotation.TargetApi;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * An HDR photo on the TV's video layer (PROTOCOL.md 4a, {@code hdr}): one HDR10 key frame, decoded as a video's. The
 * menus' layer is 8 bits of SDR on a TV whatever its panel shows; the video layer turns the panel to HDR by itself.
 * Between HDR photos it stays, a speck in the corner with its last picture under a black one, so the panel does not go
 * out of HDR and back (a blank screen each time on many TVs); it ends with the photos.
 */
@TargetApi(24)
final class HdrLayer extends SurfaceView implements SurfaceHolder.Callback {
    private static final String TAG = "LuchPhoto";
    private static final String HEVC = "video/hevc";
    private static final int MAX_W = 3840, MAX_H = 2160;
    /** The speck: even, as a decoder's picture. */
    private static final int SPECK = 2;

    /** The decoder of 10-bit HEVC at 4K, null without one. */
    private static String decoder() {
        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (i.isEncoder() || i.getName().startsWith("OMX.google.") || i.getName().startsWith("c2.android.")
                    || i.getName().endsWith(".secure")) continue;
            for (String t : i.getSupportedTypes()) {
                if (!t.equalsIgnoreCase(HEVC)) continue;
                MediaCodecInfo.CodecCapabilities c = i.getCapabilitiesForType(t);
                if (c.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback)
                        || c.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_TunneledPlayback)) continue;
                boolean ten = false;
                for (MediaCodecInfo.CodecProfileLevel p : c.profileLevels) {
                    ten |= p.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                            || p.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10;
                }
                MediaCodecInfo.VideoCapabilities v = c.getVideoCapabilities();
                if (ten && v != null && v.isSizeSupported(MAX_W, MAX_H)) return i.getName();
            }
        }
        return null;
    }

    /** What the welcome says in {@code photo_hdr}: the largest picture, "WxH"; null where HDR photos do not show. */
    static String says(org.json.JSONArray displayHdr) {
        if (Build.VERSION.SDK_INT < 24 || displayHdr == null) return null;
        boolean hdr10 = false;
        for (int i = 0; i < displayHdr.length(); i++) hdr10 |= "hdr10".equals(displayHdr.optString(i));
        return hdr10 && decoder() != null ? MAX_W + "x" + MAX_H : null;
    }

    /** The black over the speck, to be added over this and everything else. */
    final View cover;
    private final HandlerThread thread = new HandlerThread("hdr-photo");
    private final Handler work;
    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaCodec codec;
    private boolean ready, released;
    private byte[] picture;
    private Runnable then;
    /** Each picture asked for has its own number: an answer to an older one is nobody's. */
    private int asked;
    private long pts;
    private int w, h;
    private boolean large;

    HdrLayer(Context c) {
        super(c);
        thread.start();
        work = new Handler(thread.getLooper());
        cover = new View(c);
        cover.setBackgroundColor(android.graphics.Color.BLACK);
        cover.setLayoutParams(new FrameLayout.LayoutParams(SPECK, SPECK));
        setZOrderMediaOverlay(true);   // over the still screen's surface (SharpStill), under the window
        setLayoutParams(new FrameLayout.LayoutParams(SPECK, SPECK));
        getHolder().addCallback(this);
    }

    /** Decodes {@code au}; {@code shown} runs on the main thread once it is on the surface: {@link #open} then. */
    void show(byte[] au, Runnable shown) {
        picture = au;
        then = shown;
        asked++;
        if (ready) start();
    }

    /** Over the whole screen, the photo fitted. */
    void open() {
        large = true;
        place();
        cover.setVisibility(GONE);
    }

    /** Back to the speck: the menus' layer shows the photo. */
    void close() {
        asked++;
        then = null;
        if (!large) return;
        large = false;
        place();
        cover.setVisibility(VISIBLE);
    }

    boolean isOpen() {
        return large;
    }

    private void place() {
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) getLayoutParams();
        View host = (View) getParent();
        if (large && host != null && w > 0 && h > 0) {
            double k = Math.min(host.getWidth() / (double) w, host.getHeight() / (double) h);
            p.width = Math.max(SPECK, (int) Math.round(w * k));
            p.height = Math.max(SPECK, (int) Math.round(h * k));
            p.gravity = android.view.Gravity.CENTER;
        } else {
            p.width = p.height = SPECK;
            p.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
        }
        setLayoutParams(p);
    }

    void release() {
        released = true;
        asked++;
        work.post(() -> {
            drop();
            thread.quit();
        });
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        ready = true;
        if (picture != null) start();   // asked before the surface came, or back from another app
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        ready = false;
        if (released) return;
        java.util.concurrent.CountDownLatch gone = new java.util.concurrent.CountDownLatch(1);
        work.post(() -> {
            drop();
            gone.countDown();
        });
        try {
            gone.await(2, java.util.concurrent.TimeUnit.SECONDS);   // the decoder must not draw into a surface gone
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void start() {
        byte[] au = picture;
        int n = asked;
        Surface s = getHolder().getSurface();
        work.post(() -> {
            long t0 = SystemClock.elapsedRealtime();
            int[] size;
            try {
                size = decode(au, s);
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "HDR photo not shown: " + e);
                drop();
                return;
            }
            Log.i(TAG, "HDR photo " + size[0] + "x" + size[1] + " decoded in " + (SystemClock.elapsedRealtime() - t0) + " ms");
            main.post(() -> {
                if (n != asked || released) return;
                w = size[0];
                h = size[1];
                if (large) place();
                if (then != null) then.run();
            });
        });
    }

    private void drop() {
        MediaCodec c = codec;
        codec = null;
        if (c != null) c.release();
    }

    /**
     * The decoder stays open from one photo to the next (closing it would let the panel out of HDR): a new key frame
     * with its own parameter sets follows the last. Sent again until a picture comes out: a decoder may hold the last
     * frame back until another follows.
     */
    private int[] decode(byte[] au, Surface s) throws IOException {
        if (codec == null) {
            String name = decoder();
            if (name == null) throw new IOException("no decoder");
            MediaFormat f = MediaFormat.createVideoFormat(HEVC, MAX_W, MAX_H);
            f.setInteger(MediaFormat.KEY_MAX_WIDTH, MAX_W);
            f.setInteger(MediaFormat.KEY_MAX_HEIGHT, MAX_H);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(8 << 20, au.length));
            f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
            f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084);
            f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
            codec = MediaCodec.createByCodecName(name);
            codec.configure(f, s, null, 0);
            codec.start();
        }
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long first = pts + 1, until = SystemClock.elapsedRealtime() + 4000, again = 0;
        int sent = 0;
        while (SystemClock.elapsedRealtime() < until) {
            if (sent < 4 && SystemClock.elapsedRealtime() >= again) {
                int i = codec.dequeueInputBuffer(20_000);
                if (i >= 0) {
                    ByteBuffer b = codec.getInputBuffer(i);
                    if (b == null || b.capacity() < au.length) throw new IOException("too big for the decoder");
                    b.clear();
                    b.put(au);
                    pts += 33_333;
                    codec.queueInputBuffer(i, 0, au.length, pts, MediaCodec.BUFFER_FLAG_KEY_FRAME);
                    sent++;
                    again = SystemClock.elapsedRealtime() + 150;
                }
            }
            int o = codec.dequeueOutputBuffer(info, 20_000);
            if (o < 0) continue;
            boolean ours = info.presentationTimeUs >= first && info.size > 0
                    || info.presentationTimeUs >= first && (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0;
            codec.releaseOutputBuffer(o, ours);
            if (!ours) continue;
            MediaFormat f = codec.getOutputFormat();
            int w = f.getInteger(MediaFormat.KEY_WIDTH), h = f.getInteger(MediaFormat.KEY_HEIGHT);
            if (f.containsKey("crop-right") && f.containsKey("crop-left")) w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1;
            if (f.containsKey("crop-bottom") && f.containsKey("crop-top")) h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1;
            SystemClock.sleep(60);   // on the screen a few frames after its release: then the menus' picture goes
            return new int[]{w, h};
        }
        throw new IOException("the decoder gave no picture");
    }
}
