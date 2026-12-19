// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.util.Range;
import android.view.OrientationEventListener;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The camera and the microphone of one camera_start (PROTOCOL.md 4q): a lens's frames go straight into a MediaCodec
 * encoder's surface (Camera2, no copy, no preview) and out as section 4's packets; the microphone's sound as raw PCM
 * in 5 ms frames or Opus. Everything of the camera happens on one thread of its own; the encoder's output and the
 * microphone have a thread each. Run by {@link CameraService}, which keeps both in a foreground service.
 */
final class PhoneCamera {
    private static final String TAG = LuchService.TAG;

    private final Context context;
    private final CameraOut out;
    private final CameraSession.Events events;
    private final HandlerThread thread = new HandlerThread("luch-camera");
    private final Handler handler;
    private CameraSession.Plan plan;
    private volatile boolean running = true;

    private CameraDevice device;
    private CameraCaptureSession capture;
    private CaptureRequest.Builder request;
    private MediaCodec encoder;
    private String encoderName;
    private Surface surface;
    /** The phone's own preview (CameraPreview): a second target of the same capture, while that screen is up. */
    private SurfaceTexture previewTexture;
    private Surface previewSurface;
    private Thread drain;
    /** Tells one opening of the camera from the next: what an older one's callbacks and drain thread find is not theirs. */
    private volatile int generation;
    private boolean realtimeSource;
    private Rect sensorArea;
    private OrientationEventListener turning;
    private int turned;
    private boolean sending;

    private AudioRecord record;
    private MediaCodec opus;
    private Thread mic;

    PhoneCamera(Context context, CameraSession.Plan plan, CameraOut out, CameraSession.Events events) {
        this.context = context.getApplicationContext();
        this.plan = plan;
        this.out = out;
        this.events = events;
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    void start() {
        handler.post(() -> {
            if (plan.audioCodec != null && !startMic()) return;
            if (plan.lens != null) openVideo();
            else events.on(null, plan.audioCodec);
        });
    }

    /** Another lens, size or rate opens the camera again (the stream goes on); the torch and the zoom only ask it. */
    void change(CameraSession.Plan next) {
        handler.post(() -> {
            if (!running || plan.lens == null || next.lens == null) return;
            CameraSession.Plan old = plan;
            plan = next;
            boolean again = !old.lens.id.equals(next.lens.id) || old.width != next.width || old.height != next.height
                    || old.fps != next.fps;
            if (again) {
                closeVideo();
                openVideo();
            } else if (capture != null && request != null) {
                try {
                    apply(request);
                    capture.setRepeatingRequest(request.build(), null, handler);
                } catch (CameraAccessException | RuntimeException e) {
                    Log.w(TAG, "camera: the change was not taken: " + e);
                }
                tell();
            }
        });
    }

    /** The preview's texture, or null when its screen goes: the capture is set up again with it or without it. */
    void preview(SurfaceTexture texture) {
        handler.post(() -> {
            if (texture == previewTexture) return;
            previewTexture = texture;
            if (running && device != null && plan.lens != null) configure(generation);
        });
    }

    void keyframe() {
        handler.post(() -> {
            if (encoder == null) return;
            try {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                encoder.setParameters(b);
            } catch (RuntimeException ignored) {
                // the encoder is going; the next one opens with a key frame
            }
        });
    }

    void stop() {
        running = false;
        handler.post(() -> {
            closeVideo();
            stopMic();
            out.close();
            thread.quitSafely();
        });
    }

    private void fail(String reason, String detail) {
        if (!running) return;
        Log.w(TAG, "camera for " + plan.computer + ": " + reason + (detail == null ? "" : ", " + detail));
        events.failed(reason, detail);
    }

    private void openVideo() {
        final int gen = ++generation;
        sending = false;
        if (context.checkPermission(android.Manifest.permission.CAMERA, Process.myPid(), Process.myUid())
                != PackageManager.PERMISSION_GRANTED) {
            fail("no_permission", "Luch may not use the camera on the phone");
            return;
        }
        CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        try {
            CameraCharacteristics c = manager.getCameraCharacteristics(plan.lens.id);
            Integer source = c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
            realtimeSource = source != null && source == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;
            sensorArea = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            encoderName = Sender.encoderFor(plan.videoMime);
            if (encoderName == null) {
                fail("failed", "no encoder for " + plan.videoMime);
                return;
            }
            try {
                encoder = Sender.makeEncoder(encoderName, plan.videoMime, plan.width, plan.height, plan.fps);
            } catch (RuntimeException refused) {
                // only what every encoder takes (Sender's own second try)
                encoder = Sender.makeEncoder(encoderName, plan.videoMime, plan.width, plan.height, plan.fps, false, false);
            }
            surface = encoder.createInputSurface();
            encoder.start();
            try {
                Bundle rate = new Bundle();
                rate.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE,
                        CameraWire.bitrate(plan.width, plan.height, plan.fps));
                encoder.setParameters(rate);
            } catch (RuntimeException ignored) {
                // the encoder keeps the rate it was made with
            }
            final MediaCodec enc = encoder;
            final String mime = plan.videoMime;
            drain = new Thread(() -> drain(enc, mime, gen), "luch-camera-out");
            drain.start();
            manager.openCamera(plan.lens.id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice d) {
                    if (gen != generation || !running) {
                        d.close();
                        return;
                    }
                    device = d;
                    configure(gen);
                }

                @Override
                public void onDisconnected(CameraDevice d) {
                    d.close();
                    if (gen == generation) fail("failed", "the camera was taken away");
                }

                @Override
                public void onError(CameraDevice d, int error) {
                    d.close();
                    if (gen != generation) return;
                    // disabled by policy: what Android says of an app that may not use the camera from where it is
                    if (error == ERROR_CAMERA_DISABLED) fail("background", null);
                    else fail("failed", "camera error " + error);
                }
            }, handler);
        } catch (CameraAccessException e) {
            closeVideo();
            fail(e.getReason() == CameraAccessException.CAMERA_DISABLED ? "background" : "failed", "camera: " + e.getMessage());
        } catch (SecurityException e) {
            closeVideo();
            fail("no_permission", "Luch may not use the camera on the phone");
        } catch (java.io.IOException | RuntimeException e) {
            closeVideo();
            fail("failed", "camera: " + e);
        }
    }

    @SuppressWarnings("deprecation")   // createCaptureSession(List, …): the one that works from Android 5
    private void configure(int gen) {
        try {
            if (previewSurface != null) previewSurface.release();
            previewSurface = null;
            List<Surface> targets = new ArrayList<>(Collections.singletonList(surface));
            if (previewTexture != null) {
                previewTexture.setDefaultBufferSize(plan.width, plan.height);
                previewSurface = new Surface(previewTexture);
                targets.add(previewSurface);
            }
            final Surface shown = previewSurface;
            device.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (gen != generation || !running) return;
                    capture = s;
                    try {
                        request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                        request.addTarget(surface);
                        if (shown != null) request.addTarget(shown);
                        apply(request);
                        s.setRepeatingRequest(request.build(), null, handler);
                    } catch (CameraAccessException | RuntimeException e) {
                        closeVideo();
                        fail("failed", "camera: " + e);
                        return;
                    }
                    sending = true;
                    watchTurning();
                    tell();
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    if (gen != generation) return;
                    if (shown != null) {
                        // a camera that cannot feed a second target: the computer's picture first, no preview
                        Log.w(TAG, "camera: no preview beside the stream at " + plan.width + "x" + plan.height);
                        previewTexture = null;
                        configure(gen);
                        return;
                    }
                    closeVideo();
                    fail("failed", "the camera does not make " + plan.width + "x" + plan.height);
                }
            }, handler);
        } catch (CameraAccessException | RuntimeException e) {
            closeVideo();
            fail("failed", "camera: " + e);
        }
    }

    /** The rate, the torch and the zoom of the plan, into a request. */
    private void apply(CaptureRequest.Builder b) {
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange());
        b.set(CaptureRequest.FLASH_MODE, plan.torch ? CameraMetadata.FLASH_MODE_TORCH : CameraMetadata.FLASH_MODE_OFF);
        if (sensorArea != null) {
            float z = Math.max(1f, plan.zoom);
            int w = Math.round(sensorArea.width() / z), h = Math.round(sensorArea.height() / z);
            int x = (sensorArea.width() - w) / 2, y = (sensorArea.height() - h) / 2;
            b.set(CaptureRequest.SCALER_CROP_REGION, new Rect(x, y, x + w, y + h));
        }
    }

    /** The lens's range that ends at the plan's rate and starts highest: a steady rate, not one that drops in the dark. */
    private Range<Integer> fpsRange() {
        Range<Integer> best = null;
        try {
            CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            Range<Integer>[] ranges = manager.getCameraCharacteristics(plan.lens.id)
                    .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            for (int i = 0; ranges != null && i < ranges.length; i++) {
                Range<Integer> r = ranges[i];
                if (r.getUpper() != plan.fps) continue;
                if (best == null || r.getLower() > best.getLower()) best = r;
            }
        } catch (CameraAccessException | RuntimeException ignored) {
            // the plan's own rate then
        }
        return best != null ? best : new Range<>(plan.fps, plan.fps);
    }

    private void watchTurning() {
        if (turning != null) return;
        turning = new OrientationEventListener(context) {
            @Override
            public void onOrientationChanged(int degrees) {
                int q = CameraWire.quarter(degrees, turned);
                if (q == turned) return;
                turned = q;
                handler.post(() -> {
                    if (sending) tell();
                });
            }
        };
        if (turning.canDetectOrientation()) turning.enable();
    }

    /** camera_state on, with the picture as it is sent now. */
    private void tell() {
        if (!running) return;
        CameraWire.Video v = new CameraWire.Video();
        v.codec = plan.videoMime;
        v.width = plan.width;
        v.height = plan.height;
        v.fps = plan.fps;
        v.lens = plan.lens.id;
        v.facing = plan.lens.facing;
        v.torch = plan.torch;
        v.zoom = plan.zoom;
        v.rotation = CameraWire.rotation(plan.lens.sensor, turned, "front".equals(plan.lens.facing));
        v.encoder = encoderName;
        events.on(v, plan.audioCodec);
    }

    private void drain(MediaCodec enc, String mime, int gen) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] config = null;
        try {
            while (running && gen == generation) {
                int i = enc.dequeueOutputBuffer(info, 20_000);
                if (i < 0) continue;
                ByteBuffer b = enc.getOutputBuffer(i);
                if (b != null && info.size > 0) {
                    byte[] data = new byte[info.size];
                    b.position(info.offset);
                    b.get(data, 0, info.size);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        config = data;
                    } else {
                        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        long now = System.nanoTime() / 1000;
                        long pts = CameraWire.capturePts(info.presentationTimeUs, now,
                                SystemClock.elapsedRealtimeNanos() / 1000, realtimeSource);
                        out.video(Sender.accessUnit(mime, data, key, config), key, pts, CameraWire.host(pts, now));
                    }
                }
                enc.releaseOutputBuffer(i, false);
            }
        } catch (java.io.IOException | RuntimeException e) {
            if (running && gen == generation) {
                // the computer's port answers nothing (PortUnreachable), or the encoder broke
                handler.post(() -> {
                    if (gen == generation) fail("failed", "the picture stopped: " + e);
                });
            }
        }
    }

    private void closeVideo() {
        generation++;
        sending = false;
        if (turning != null) turning.disable();
        turning = null;
        try {
            if (capture != null) capture.close();
        } catch (RuntimeException ignored) {
        }
        capture = null;
        request = null;
        try {
            if (device != null) device.close();
        } catch (RuntimeException ignored) {
        }
        device = null;
        Thread d = drain;
        drain = null;
        if (d != null) {
            try {
                d.join(300);
            } catch (InterruptedException ignored) {
            }
        }
        try {
            if (encoder != null) {
                encoder.stop();
                encoder.release();
            }
        } catch (RuntimeException ignored) {
        }
        encoder = null;
        if (surface != null) surface.release();
        surface = null;
        if (previewSurface != null) previewSurface.release();
        previewSurface = null;
    }

    private boolean startMic() {
        if (context.checkPermission(android.Manifest.permission.RECORD_AUDIO, Process.myPid(), Process.myUid())
                != PackageManager.PERMISSION_GRANTED) {
            fail("no_permission", "Luch may not use the microphone on the phone");
            return false;
        }
        boolean pcm = CameraWire.PCM.equals(plan.audioCodec);
        try {
            int min = AudioRecord.getMinBufferSize(CameraWire.RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            // as it is picked up, without the call processing that would mute the room
            record = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, CameraWire.RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, bytes(CameraWire.OPUS_MS) * 2));
            if (record.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("no microphone");
            if (!pcm) {
                MediaFormat f = MediaFormat.createAudioFormat(CameraWire.OPUS, CameraWire.RATE, CameraWire.CHANNELS);
                f.setInteger(MediaFormat.KEY_BIT_RATE, 64_000);
                opus = MediaCodec.createEncoderByType(CameraWire.OPUS);
                opus.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                opus.start();
            }
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                // Android gives a silent or no microphone to an app it holds to be in the background
                stopMic();
                fail("background", null);
                return false;
            }
        } catch (java.io.IOException | RuntimeException e) {
            stopMic();
            fail("failed", "microphone: " + e);
            return false;
        }
        mic = new Thread(pcm ? this::pcmLoop : this::opusLoop, "luch-camera-mic");
        mic.start();
        return true;
    }

    private static int bytes(int ms) {
        return CameraWire.RATE * CameraWire.CHANNELS * 2 * ms / 1000;
    }

    private void pcmLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        AudioRecord rec = record;
        byte[] frame = new byte[bytes(CameraWire.PCM_MS)];
        try {
            while (running && rec != null) {
                int got = 0;
                while (got < frame.length && running) {
                    int n = rec.read(frame, got, frame.length - got);
                    if (n <= 0) throw new java.io.IOException("microphone read: " + n);
                    got += n;
                }
                if (got < frame.length) break;
                // when the frame's first sample was picked up
                out.sound(frame, false, System.nanoTime() / 1000 - CameraWire.PCM_MS * 1000L);
            }
        } catch (java.io.IOException | RuntimeException e) {
            micFailed(e);
        }
    }

    private void opusLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        AudioRecord rec = record;
        MediaCodec enc = opus;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int chunk = bytes(CameraWire.OPUS_MS);
        long lastHead = 0;
        try {
            while (running && rec != null && enc != null) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastHead >= 500) {
                    lastHead = now;
                    out.sound(CameraWire.opusHead(), true, System.nanoTime() / 1000);
                }
                int in = enc.dequeueInputBuffer(10_000);
                if (in >= 0) {
                    ByteBuffer ib = enc.getInputBuffer(in);
                    ib.clear();
                    int n = rec.read(ib, chunk);
                    long pts = System.nanoTime() / 1000 - CameraWire.OPUS_MS * 1000L;
                    enc.queueInputBuffer(in, 0, Math.max(n, 0), pts, 0);
                    if (n < 0) throw new java.io.IOException("microphone read: " + n);
                }
                int o;
                while ((o = enc.dequeueOutputBuffer(info, 0)) >= 0) {
                    ByteBuffer ob = enc.getOutputBuffer(o);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0 && ob != null) {
                        byte[] data = new byte[info.size];
                        ob.position(info.offset);
                        ob.get(data, 0, info.size);
                        out.sound(data, false, info.presentationTimeUs);
                    }
                    enc.releaseOutputBuffer(o, false);
                }
            }
        } catch (java.io.IOException | RuntimeException e) {
            micFailed(e);
        }
    }

    private void micFailed(Exception e) {
        if (!running) return;
        handler.post(() -> fail("failed", "the microphone stopped: " + e));
    }

    private void stopMic() {
        Thread m = mic;
        mic = null;
        if (m != null && m != Thread.currentThread()) {
            try {
                m.join(300);
            } catch (InterruptedException ignored) {
            }
        }
        try {
            if (record != null) record.release();
        } catch (RuntimeException ignored) {
        }
        record = null;
        try {
            if (opus != null) {
                opus.stop();
                opus.release();
            }
        } catch (RuntimeException ignored) {
        }
        opus = null;
    }

    /** Whether the build has what Opus from a microphone needs: the system's encoder, Android 10+. */
    static boolean opusEncoder() {
        return Build.VERSION.SDK_INT >= 29;
    }
}
