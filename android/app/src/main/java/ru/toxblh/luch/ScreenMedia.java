// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.annotation.TargetApi;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Build;
import android.os.Bundle;
import android.os.HandlerThread;
import android.view.Surface;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * A video or a sound file played on the phone into a TV's screen stream ({@link ScreenPlay.Media}; Miracast): the
 * file read where it is served (ShareServer.Source, no network), its video decoded by MediaCodec onto a SurfaceTexture
 * and drawn by OpenGL ES into the input surface of the same kind of encoder the screen uses (Sender.makeEncoder at
 * the sink's size and rate, its profile; turned upright, fitted with black bars), its sound decoded to PCM, made
 * stereo at the sink's rate ({@link PcmFit}) and handed to {@link ScreenSink#audio}. Both are released by one
 * {@link MediaClock}, so they stay together; pause holds the clock (the encoder repeats the last picture), seek jumps
 * the extractor to the key frame before. A sound file shows a black picture. Android 6+ (MediaDataSource).
 */
@TargetApi(23)
final class ScreenMedia implements ScreenPlay.Media {
    private static final String TAG = LuchService.TAG;

    static void install() {
        if (Build.VERSION.SDK_INT >= 23) ScreenPlay.media = new ScreenMedia();
    }

    @Override
    public ScreenPlay.Run start(ShareServer.Source src, String mime, ScreenSink sink, ScreenSink.Format format,
                                double startS, boolean paused) throws IOException {
        Run r = new Run(src, sink, format);
        try {
            r.open(startS, paused);
        } catch (IOException | RuntimeException e) {
            r.stop();
            throw e instanceof IOException ? (IOException) e : new IOException("the file does not play here: " + e, e);
        }
        return r;
    }

    /** The file through MediaDataSource: one stream kept open while reads follow on, opened again on a jump. */
    private static final class Data extends MediaDataSource {
        private final ShareServer.Source src;
        private InputStream in;
        private long at = -1;

        Data(ShareServer.Source src) {
            this.src = src;
        }

        @Override
        public synchronized int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
            long len = src.length();
            if (len >= 0 && position >= len) return -1;
            if (in == null || position != at) {
                if (in != null) in.close();
                in = src.open(position);
                at = position;
            }
            int n = in.read(buffer, offset, size);
            if (n > 0) at += n;
            return n;
        }

        @Override
        public long getSize() {
            return src.length();
        }

        @Override
        public synchronized void close() throws IOException {
            if (in != null) in.close();
            in = null;
        }
    }

    private static final class Run implements ScreenPlay.Run {
        private final ShareServer.Source src;
        private final ScreenSink sink;
        private final ScreenSink.Format format;
        private final MediaClock clock = new MediaClock(System::nanoTime);
        private final ScreenFeed feed;
        private MediaExtractor extractor;
        private Data data;
        private MediaCodec video, audio, encoder;
        private int videoTrack = -1, audioTrack = -1, rotation;
        private int videoW, videoH;
        private PcmFit fit;
        private Surface encoderInput, decoderOutput;
        private SurfaceTexture texture;
        private HandlerThread frames;
        private final Object frameLock = new Object();
        private boolean frameReady;
        private EGLDisplay egl = EGL14.EGL_NO_DISPLAY;
        private EGLContext ctx = EGL14.EGL_NO_CONTEXT;
        private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
        private int program, tex;
        private volatile boolean stopped, videoEos, audioEos;
        private volatile String state = "loading", detail;
        private volatile long durUs;
        private volatile double seekTo = -1;
        private Thread pump, out;
        private final float[] texMatrix = new float[16];

        Run(ShareServer.Source src, ScreenSink sink, ScreenSink.Format format) {
            this.src = src;
            this.sink = sink;
            this.format = format;
            feed = new ScreenFeed(sink, format.mime);
        }

        void open(double startS, boolean paused) throws IOException {
            extractor = new MediaExtractor();
            data = new Data(src);
            extractor.setDataSource(data);
            MediaFormat vf = null, af = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m == null) continue;
                if (vf == null && m.startsWith("video/")) {
                    vf = f;
                    videoTrack = i;
                } else if (af == null && m.startsWith("audio/") && format.sampleRate > 0) {
                    af = f;
                    audioTrack = i;
                }
            }
            if (vf == null && af == null) throw new IOException("nothing in the file plays here");
            for (MediaFormat f : new MediaFormat[] {vf, af}) {
                if (f != null && f.containsKey(MediaFormat.KEY_DURATION)) durUs = Math.max(durUs, f.getLong(MediaFormat.KEY_DURATION));
            }
            openEncoder();
            setUpGl();
            if (vf != null) {
                extractor.selectTrack(videoTrack);
                videoW = vf.getInteger(MediaFormat.KEY_WIDTH);
                videoH = vf.getInteger(MediaFormat.KEY_HEIGHT);
                rotation = vf.containsKey(MediaFormat.KEY_ROTATION) ? vf.getInteger(MediaFormat.KEY_ROTATION) : 0;
                video = MediaCodec.createDecoderByType(vf.getString(MediaFormat.KEY_MIME));
                video.configure(vf, decoderOutput, null, 0);
                video.start();
            } else {
                videoEos = true;
                drawBlack();
            }
            if (af != null) {
                extractor.selectTrack(audioTrack);
                audio = MediaCodec.createDecoderByType(af.getString(MediaFormat.KEY_MIME));
                audio.configure(af, null, null, 0);
                audio.start();
            } else {
                audioEos = true;
            }
            long at = (long) (Math.max(0, startS) * 1_000_000);
            extractor.seekTo(at, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            clock.seek(Math.max(0, extractor.getSampleTime()));
            if (!paused) clock.play();
            state = paused ? "paused" : "playing";
            out = new Thread(this::drain, "luch-screen-media-out");
            out.start();
            // the GL context moves to the pump: released here first
            EGL14.eglMakeCurrent(egl, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            pump = new Thread(this::pumpLoop, "luch-screen-media");
            pump.start();
        }

        private void openEncoder() throws IOException {
            String name = Sender.encoderFor(format.mime);
            if (name == null) throw new IOException("this phone has no " + format.mime + " encoder");
            ScreenProfile sp = sink instanceof ScreenProfile ? (ScreenProfile) sink : null;
            String profile = sp != null ? sp.avcProfile() : null;
            int keyEvery = sp != null ? sp.keyFrameEveryMs() : 0;
            try {
                encoder = Sender.makeEncoder(name, format.mime, format.width, format.height, format.fps, true, true,
                        profile, keyEvery);
            } catch (IOException | RuntimeException refused) {
                if (profile == null) throw refused;
                encoder = Sender.makeEncoder(name, format.mime, format.width, format.height, format.fps, true, true,
                        null, keyEvery);
            }
            encoderInput = encoder.createInputSurface();
            encoder.start();
            if (format.bitrate > 0) {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, format.bitrate);
                encoder.setParameters(b);
            }
        }

        // ---- OpenGL: the decoder's frames into the encoder's surface ----

        private static final String VERTEX = "attribute vec4 aPos;\nattribute vec4 aTex;\nuniform mat4 uTex;\n"
                + "varying vec2 vTex;\nvoid main() {\n  gl_Position = aPos;\n  vTex = (uTex * aTex).xy;\n}\n";
        private static final String FRAGMENT = "#extension GL_OES_EGL_image_external : require\n"
                + "precision mediump float;\nvarying vec2 vTex;\nuniform samplerExternalOES s;\n"
                + "void main() {\n  gl_FragColor = texture2D(s, vTex);\n}\n";

        private void setUpGl() throws IOException {
            egl = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] v = new int[2];
            if (!EGL14.eglInitialize(egl, v, 0, v, 1)) throw new IOException("no EGL");
            int[] attrs = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE};
            EGLConfig[] cfg = new EGLConfig[1];
            int[] n = new int[1];
            if (!EGL14.eglChooseConfig(egl, attrs, 0, cfg, 0, 1, n, 0) || n[0] == 0) throw new IOException("no EGL config");
            ctx = EGL14.eglCreateContext(egl, cfg[0], EGL14.EGL_NO_CONTEXT,
                    new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            eglSurface = EGL14.eglCreateWindowSurface(egl, cfg[0], encoderInput, new int[] {EGL14.EGL_NONE}, 0);
            if (ctx == EGL14.EGL_NO_CONTEXT || eglSurface == EGL14.EGL_NO_SURFACE) throw new IOException("no EGL surface");
            EGL14.eglMakeCurrent(egl, eglSurface, eglSurface, ctx);
            program = program();
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            tex = t[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            frames = new HandlerThread("luch-screen-media-frames");
            frames.start();
            texture = new SurfaceTexture(tex);
            texture.setOnFrameAvailableListener(st -> {
                synchronized (frameLock) {
                    frameReady = true;
                    frameLock.notifyAll();
                }
            }, new android.os.Handler(frames.getLooper()));
            decoderOutput = new Surface(texture);
        }

        private static int shader(int type, String code) throws IOException {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, code);
            GLES20.glCompileShader(s);
            int[] ok = new int[1];
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) throw new IOException("a shader does not compile: " + GLES20.glGetShaderInfoLog(s));
            return s;
        }

        private static int program() throws IOException {
            int p = GLES20.glCreateProgram();
            GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, VERTEX));
            GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT));
            GLES20.glLinkProgram(p);
            int[] ok = new int[1];
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
            if (ok[0] == 0) throw new IOException("the shaders do not link");
            return p;
        }

        private void drawBlack() {
            GLES20.glClearColor(0, 0, 0, 1);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            EGLExt.eglPresentationTimeANDROID(egl, eglSurface, System.nanoTime());
            EGL14.eglSwapBuffers(egl, eglSurface);
        }

        /** The frame just released to the SurfaceTexture, upright and fitted, into the encoder at {@code wallNanos}. */
        private void drawFrame(long wallNanos) {
            synchronized (frameLock) {
                long until = System.currentTimeMillis() + 200;
                while (!frameReady && !stopped && System.currentTimeMillis() < until) {
                    try {
                        frameLock.wait(20);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                if (!frameReady) return;
                frameReady = false;
            }
            texture.updateTexImage();
            texture.getTransformMatrix(texMatrix);
            boolean turned = rotation == 90 || rotation == 270;
            int[] r = Slides.fit(turned ? videoH : videoW, turned ? videoW : videoH, format.width, format.height);
            GLES20.glViewport(0, 0, format.width, format.height);
            GLES20.glClearColor(0, 0, 0, 1);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            // GL's y goes up: the rectangle from the bottom
            GLES20.glViewport(r[0], format.height - r[1] - r[3], r[2], r[3]);
            GLES20.glUseProgram(program);
            float[] pos = {-1, -1, 1, -1, -1, 1, 1, 1};
            float[] tc = new float[16];
            for (int i = 0; i < 4; i++) {
                float x = (pos[2 * i] + 1) / 2, y = (pos[2 * i + 1] + 1) / 2;
                float u, v;
                switch (rotation) {
                    case 90: u = 1 - y; v = x; break;
                    case 180: u = 1 - x; v = 1 - y; break;
                    case 270: u = y; v = 1 - x; break;
                    default: u = x; v = y; break;
                }
                tc[4 * i] = u;
                tc[4 * i + 1] = v;
                tc[4 * i + 2] = 0;
                tc[4 * i + 3] = 1;
            }
            int aPos = GLES20.glGetAttribLocation(program, "aPos"), aTex = GLES20.glGetAttribLocation(program, "aTex");
            GLES20.glEnableVertexAttribArray(aPos);
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, floats(pos));
            GLES20.glEnableVertexAttribArray(aTex);
            GLES20.glVertexAttribPointer(aTex, 4, GLES20.GL_FLOAT, false, 0, floats(tc));
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTex"), 1, false, texMatrix, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "s"), 0);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            EGLExt.eglPresentationTimeANDROID(egl, eglSurface, wallNanos);
            EGL14.eglSwapBuffers(egl, eglSurface);
        }

        private static FloatBuffer floats(float[] a) {
            FloatBuffer b = ByteBuffer.allocateDirect(a.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
            b.put(a).position(0);
            return b;
        }

        // ---- the pump: samples in, frames and sound out when due ----

        private int heldVideo = -1, heldAudio = -1;
        private long heldVideoUs, heldAudioUs;
        private final MediaCodec.BufferInfo vInfo = new MediaCodec.BufferInfo(), aInfo = new MediaCodec.BufferInfo();
        private boolean inputEos;

        private void pumpLoop() {
            EGL14.eglMakeCurrent(egl, eglSurface, eglSurface, ctx);
            try {
                while (!stopped) {
                    if (feed.takeKeyRequest()) {
                        Bundle b = new Bundle();
                        b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                        encoder.setParameters(b);
                    }
                    double to = seekTo;
                    if (to >= 0) {
                        seekTo = -1;
                        seekNow(to);
                        continue;
                    }
                    if (clock.paused()) {
                        Thread.sleep(20);
                        continue;
                    }
                    feedInput();
                    takeOutput();
                    long vWait = heldVideo >= 0 ? clock.untilNanos(heldVideoUs) : Long.MAX_VALUE;
                    long aWait = heldAudio >= 0 ? clock.untilNanos(heldAudioUs) - 20_000_000L : Long.MAX_VALUE;
                    if (heldVideo >= 0 && vWait <= 2_000_000L) {
                        int i = heldVideo;
                        heldVideo = -1;
                        video.releaseOutputBuffer(i, true);
                        drawFrame(clock.wallNanos(heldVideoUs));
                    } else if (heldAudio >= 0 && aWait <= 0) {
                        sendSound();
                    } else if (videoEos && audioEos && heldVideo < 0 && heldAudio < 0) {
                        state = "ended";
                        return;
                    } else {
                        long w = Math.min(Math.min(vWait, aWait), 5_000_000L);
                        if (w > 0) Thread.sleep(w / 1_000_000L, (int) (w % 1_000_000L));
                    }
                }
            } catch (InterruptedException ended) {
                // stopped
            } catch (IOException | RuntimeException broke) {
                if (!stopped) {
                    Log.w(TAG, "screen media: " + broke);
                    detail = String.valueOf(broke.getMessage());
                    state = "error";
                }
            } finally {
                EGL14.eglMakeCurrent(egl, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            }
        }

        private void feedInput() {
            while (!inputEos) {
                int track = extractor.getSampleTrackIndex();
                if (track < 0) {
                    for (MediaCodec c : new MediaCodec[] {video, audio}) {
                        if (c == null) continue;
                        int i = c.dequeueInputBuffer(0);
                        if (i >= 0) c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    }
                    inputEos = true;
                    return;
                }
                MediaCodec c = track == videoTrack ? video : track == audioTrack ? audio : null;
                if (c == null) {
                    extractor.advance();
                    continue;
                }
                int i = c.dequeueInputBuffer(0);
                if (i < 0) return;
                ByteBuffer b = c.getInputBuffer(i);
                int n = b == null ? -1 : extractor.readSampleData(b, 0);
                if (n < 0) {
                    c.queueInputBuffer(i, 0, 0, 0, 0);
                } else {
                    c.queueInputBuffer(i, 0, n, extractor.getSampleTime(), 0);
                }
                extractor.advance();
            }
        }

        private void takeOutput() {
            if (video != null && heldVideo < 0 && !videoEos) {
                int i = video.dequeueOutputBuffer(vInfo, 0);
                if (i >= 0) {
                    if ((vInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        videoEos = true;
                        video.releaseOutputBuffer(i, false);
                    } else {
                        heldVideo = i;
                        heldVideoUs = vInfo.presentationTimeUs;
                    }
                }
            }
            if (audio != null && heldAudio < 0 && !audioEos) {
                int i = audio.dequeueOutputBuffer(aInfo, 0);
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat f = audio.getOutputFormat();
                    fit = new PcmFit(f.getInteger(MediaFormat.KEY_CHANNEL_COUNT), f.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                            format.sampleRate);
                } else if (i >= 0) {
                    if ((aInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        audioEos = true;
                        audio.releaseOutputBuffer(i, false);
                    } else {
                        heldAudio = i;
                        heldAudioUs = aInfo.presentationTimeUs;
                    }
                }
            }
        }

        private void sendSound() throws IOException {
            int i = heldAudio;
            heldAudio = -1;
            try {
                if (fit == null) {
                    MediaFormat f = audio.getOutputFormat();
                    fit = new PcmFit(f.getInteger(MediaFormat.KEY_CHANNEL_COUNT), f.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                            format.sampleRate);
                }
                ByteBuffer b = audio.getOutputBuffer(i);
                if (b == null || aInfo.size <= 0) return;
                byte[] pcm = new byte[aInfo.size];
                b.position(aInfo.offset);
                b.get(pcm);
                byte[] stereo = fit.fit(pcm, 0, pcm.length);
                if (stereo.length > 0) sink.audio(stereo, stereo.length, clock.wallNanos(heldAudioUs));
            } finally {
                audio.releaseOutputBuffer(i, false);
            }
        }

        private void seekNow(double s) {
            if (heldVideo >= 0) video.releaseOutputBuffer(heldVideo, false);
            if (heldAudio >= 0) audio.releaseOutputBuffer(heldAudio, false);
            heldVideo = heldAudio = -1;
            extractor.seekTo((long) (s * 1_000_000), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            if (video != null) video.flush();
            if (audio != null) audio.flush();
            inputEos = false;
            videoEos = video == null;
            audioEos = audio == null;
            clock.seek(Math.max(0, extractor.getSampleTime()));
            if (state.equals("ended")) state = "playing";
            feed.wantKey();
        }

        /** The encoder's output to the sink (as ScreenCapture's pump). */
        private void drain() {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            try {
                while (!stopped) {
                    int i = encoder.dequeueOutputBuffer(info, 100_000);
                    if (i < 0) continue;
                    ByteBuffer buf = encoder.getOutputBuffer(i);
                    byte[] d = new byte[info.size];
                    if (buf != null) {
                        buf.position(info.offset);
                        buf.get(d, 0, info.size);
                    }
                    int flags = info.flags;
                    long pts = info.presentationTimeUs;
                    encoder.releaseOutputBuffer(i, false);
                    feed.encoded(d, (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0,
                            (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0, pts);
                }
            } catch (IOException | RuntimeException broke) {
                if (!stopped) {
                    detail = String.valueOf(broke.getMessage());
                    state = "error";
                }
            }
        }

        // ---- ScreenPlay.Run ----

        @Override
        public void play() {
            clock.play();
            if (!"ended".equals(state)) state = "playing";
        }

        @Override
        public void pause() {
            clock.pause();
            if (!"ended".equals(state)) state = "paused";
        }

        @Override
        public void seek(double s) {
            seekTo = Math.max(0, s);
        }

        @Override
        public String state() {
            return state;
        }

        @Override
        public String detail() {
            return detail;
        }

        @Override
        public double pos() {
            return clock.nowUs() / 1e6;
        }

        @Override
        public double dur() {
            return durUs / 1e6;
        }

        @Override
        public void keyWanted() {
            feed.wantKey();
        }

        @Override
        public void stop() {
            if (stopped) return;
            stopped = true;
            for (Thread t : new Thread[] {pump, out}) {
                if (t == null) continue;
                t.interrupt();
                try {
                    t.join(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            for (MediaCodec c : new MediaCodec[] {video, audio, encoder}) {
                if (c == null) continue;
                try {
                    c.stop();
                } catch (RuntimeException ignored) {
                    // not started
                }
                c.release();
            }
            if (egl != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(egl, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(egl, eglSurface);
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(egl, ctx);
                EGL14.eglReleaseThread();
                EGL14.eglTerminate(egl);
            }
            if (decoderOutput != null) decoderOutput.release();
            if (texture != null) texture.release();
            if (encoderInput != null) encoderInput.release();
            if (frames != null) frames.quitSafely();
            if (extractor != null) extractor.release();
            try {
                if (data != null) data.close();
            } catch (IOException ignored) {
                // closed
            }
        }
    }
}
