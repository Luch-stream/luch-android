// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Surface;
import android.view.WindowManager;

import java.nio.ByteBuffer;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Debug builds only: this phone's screen on a Google Cast TV through CastScreen, before ScreenCapture and the "Show
 * screen" hook route it there. A minimal driver of its own: the capture question, a foreground service of type
 * mediaProjection, an H.264 encoder on a virtual display, and the phone's sound (Android 10+, with the microphone
 * permission) as PCM.
 *
 * <pre>
 * adb shell am start -n ru.toxblh.luch.dev/ru.toxblh.luch.CastScreenDev --es host 192.168.1.x [--ei port 8009] [--ez sound false]
 * adb shell am start -n ru.toxblh.luch.dev/ru.toxblh.luch.CastScreenDev --ez stop true
 * </pre>
 * Its lines go to logcat and Luch's log under "LuchCastDev" (no addresses).
 */
public class CastScreenDev extends Activity {
    static final String TAG = "LuchCastDev";
    private static final int REQUEST = 1;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (getIntent().getBooleanExtra("stop", false)) {
            stopService(new Intent(this, Run.class));
            finish();
            return;
        }
        if (getIntent().getStringExtra("host") == null) {
            Log.w(TAG, "no --es host given");
            finish();
            return;
        }
        boolean sound = getIntent().getBooleanExtra("sound", true);
        if (sound && Build.VERSION.SDK_INT >= 29 && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, 2);
            return;
        }
        ask();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        ask();   // without it the picture goes alone
    }

    private void ask() {
        MediaProjectionManager m = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        startActivityForResult(m.createScreenCaptureIntent(), REQUEST);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request == REQUEST && result == RESULT_OK) {
            Intent i = new Intent(this, Run.class).putExtras(getIntent()).putExtra("code", result).putExtra("data", data);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        }
        finish();
    }

    /** The show itself, in the foreground. */
    public static class Run extends Service {
        private volatile CastScreen sink;
        private volatile MediaCodec encoder;
        private volatile boolean running;
        private MediaProjection projection;
        private VirtualDisplay display;
        private AudioRecord record;

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            foreground(intent == null ? "TV" : String.valueOf(intent.getStringExtra("name")));
            if (intent == null || running) return START_NOT_STICKY;
            MediaProjectionManager m = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            projection = m.getMediaProjection(intent.getIntExtra("code", 0), intent.getParcelableExtra("data"));
            if (projection == null) {
                stopSelf();
                return START_NOT_STICKY;
            }
            running = true;
            String host = intent.getStringExtra("host");
            int port = intent.getIntExtra("port", 8009);
            boolean sound = intent.getBooleanExtra("sound", true);
            new Thread(() -> show(host, port, sound), "luch-cast-dev").start();
            return START_NOT_STICKY;
        }

        private void show(String host, int port, boolean wantSound) {
            try {
                OtherDiscovery.lan(this);
                DisplayMetrics dm = new DisplayMetrics();
                ((WindowManager) getSystemService(WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
                Set<String> mimes = new LinkedHashSet<>();
                mimes.add("video/avc");
                if (Sender.encoderFor("video/hevc") != null) mimes.add("video/hevc");
                boolean sound = wantSound && Build.VERSION.SDK_INT >= 29
                        && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
                CastScreen s = new CastScreen(host, port, "Cast TV", CastSoundCodec.FACTORY);
                s.say = line -> Log.i(TAG, Reports.scrub(line));
                s.onKeyFrameWanted(() -> {
                    MediaCodec e = encoder;
                    if (e == null) return;
                    Bundle b = new Bundle();
                    b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    try {
                        e.setParameters(b);
                    } catch (RuntimeException ignored) {
                        // stopping
                    }
                });
                s.onEnded(why -> {
                    Log.i(TAG, "the TV ended the show: " + why);
                    stopSelf();
                });
                sink = s;
                ScreenSink.Format f = s.open(dm.widthPixels, dm.heightPixels, mimes, sound);
                Log.i(TAG, "showing " + f.mime + " " + f.width + "x" + f.height + " at " + f.bitrate
                        + " bit/s, sound at " + f.sampleRate);
                if (f.mime != null) picture(f, dm.densityDpi);
                if (f.sampleRate > 0) sound(f.sampleRate);
            } catch (Exception e) {
                Log.w(TAG, "the show did not start: " + e.getClass().getSimpleName() + ": " + Reports.scrub(String.valueOf(e.getMessage())));
                new Handler(Looper.getMainLooper()).post(this::stopSelf);
            }
        }

        private void picture(ScreenSink.Format f, int dpi) throws Exception {
            MediaFormat mf = MediaFormat.createVideoFormat(f.mime, f.width, f.height);
            mf.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            mf.setInteger(MediaFormat.KEY_BIT_RATE, f.bitrate);
            mf.setInteger(MediaFormat.KEY_FRAME_RATE, f.fps);
            mf.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 60);
            mf.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);
            MediaCodec e = MediaCodec.createEncoderByType(f.mime);
            e.configure(mf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface input = e.createInputSurface();
            e.start();
            encoder = e;
            if (Build.VERSION.SDK_INT >= 34) {
                projection.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        stopSelf();
                    }
                }, new Handler(Looper.getMainLooper()));
            }
            display = projection.createVirtualDisplay("luch-cast", f.width, f.height, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, input, null, null);
            new Thread(() -> drain(e), "luch-cast-dev-video").start();
        }

        private void drain(MediaCodec e) {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] config = null;
            try {
                while (running) {
                    int o = e.dequeueOutputBuffer(info, 100_000);
                    if (o < 0) continue;
                    ByteBuffer b = e.getOutputBuffer(o);
                    byte[] data = new byte[info.size];
                    b.position(info.offset);
                    b.get(data);
                    e.releaseOutputBuffer(o, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        config = data;
                        continue;
                    }
                    boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    // presentationTimeUs from a virtual display is on System.nanoTime's clock
                    sink.video(data, info.presentationTimeUs * 1000, key, key ? config : null);
                }
            } catch (Exception ex) {
                if (running) Log.w(TAG, "picture stopped", ex);
            }
        }

        @android.annotation.TargetApi(29)
        private void sound(int rate) {
            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build();
            AudioFormat fmt = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
            int chunk = rate * 2 * 2 * 5 / 1000;   // 5 ms
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;
            try {
                record = new AudioRecord.Builder().setAudioPlaybackCaptureConfig(cfg).setAudioFormat(fmt)
                        .setBufferSizeInBytes(chunk * 16).build();
            } catch (RuntimeException refused) {
                Log.w(TAG, "no sound capture", refused);
                return;
            }
            new Thread(() -> {
                byte[] pcm = new byte[chunk];
                try {
                    record.startRecording();
                    while (running) {
                        int n = record.read(pcm, 0, pcm.length, AudioRecord.READ_BLOCKING);
                        if (n <= 0) continue;
                        // when its first sample was played
                        sink.audio(pcm, n, System.nanoTime() - n * 1_000_000_000L / (rate * 4));
                    }
                } catch (Exception ex) {
                    if (running) Log.w(TAG, "sound stopped", ex);
                }
            }, "luch-cast-dev-sound").start();
        }

        private void foreground(String name) {
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                getSystemService(NotificationManager.class).createNotificationChannel(
                        new NotificationChannel("sender", getString(R.string.sender_channel), NotificationManager.IMPORTANCE_LOW));
                b = new Notification.Builder(this, "sender");
            } else {
                b = new Notification.Builder(this);
            }
            Notification n = b.setSmallIcon(R.drawable.ic_tray_showing).setContentTitle(getString(R.string.sender_notification, name))
                    .setOngoing(true).build();
            if (Build.VERSION.SDK_INT >= 29) startForeground(5, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            else startForeground(5, n);
        }

        @Override
        public void onDestroy() {
            running = false;
            CastScreen s = sink;
            if (s != null) new Thread(s::close, "luch-cast-dev-close").start();
            try {
                if (display != null) display.release();
                if (record != null) record.release();
                MediaCodec e = encoder;
                if (e != null) {
                    e.stop();
                    e.release();
                }
                if (projection != null) projection.stop();
            } catch (RuntimeException ignored) {
                // going anyway
            }
            super.onDestroy();
        }

        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }
    }
}
