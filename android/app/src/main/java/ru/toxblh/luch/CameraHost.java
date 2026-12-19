// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Process;
import android.util.Range;
import android.util.Size;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * This phone behind {@link CameraSession}: its lenses (Camera2), its encoders, the question to its person
 * ({@link CameraAsk}) and the foreground service that runs the camera ({@link CameraService}). Also what the welcome
 * says of all that (PROTOCOL.md 4q, 1).
 */
final class CameraHost implements CameraSession.Host {
    /** The sizes a camera is sent at, on their side: what webcams make, up to 1920x1080. */
    static final int[][] SIZES = {{1920, 1080}, {1280, 720}, {960, 540}, {640, 480}, {640, 360}, {320, 240}};
    private static final int[] RATES = {15, 24, 30, 60};

    private static CameraSession session;
    private static CameraConsent consent;
    private static volatile List<CameraWire.Lens> lenses;

    private final Context context;

    private CameraHost(Context context) {
        this.context = context;
    }

    static synchronized CameraConsent consent(Context context) {
        if (consent == null) {
            SharedPreferences prefs = context.getApplicationContext().getSharedPreferences("luch_camera", Context.MODE_PRIVATE);
            consent = new CameraConsent(new CameraConsent.Store() {
                @Override
                public String load() {
                    return prefs.getString("consent", "");
                }

                @Override
                public void save(String json) {
                    prefs.edit().putString("consent", json).apply();
                }
            });
        }
        return consent;
    }

    static synchronized CameraSession session(Context context) {
        if (session == null) {
            Context app = context.getApplicationContext();
            session = new CameraSession(new CameraHost(app), consent(app));
        }
        return session;
    }

    /** A camera or a microphone to give, on a phone or tablet: a TV gives none. */
    static boolean possible(Context context) {
        if (DeviceClass.tv(context)) return false;
        PackageManager pm = context.getPackageManager();
        return pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) || pm.hasSystemFeature(PackageManager.FEATURE_MICROPHONE);
    }

    /** The welcome's {@code camera}; null when there is none to give or the person turned it off. */
    static JSONObject welcome(Context context) {
        if (!possible(context) || !consent(context).offered()) return null;
        CameraHost h = new CameraHost(context.getApplicationContext());
        List<String> video = new ArrayList<>();
        Set<String> can = h.encodable();
        // the microphone alone, as the person set it: no lenses offered
        if (!consent(context).micOnly()) {
            for (String m : new String[] {"video/hevc", "video/avc"}) if (can.contains(m)) video.add(m);
        }
        List<String> audio = new ArrayList<>();
        if (h.microphone()) {
            audio.add(CameraWire.PCM);
            if (h.opus()) audio.add(CameraWire.OPUS);
        }
        try {
            return CameraWire.welcome(h.lenses(), video, audio);
        } catch (JSONException e) {
            return null;
        }
    }

    /** How many lenses there are to switch between. */
    static int lensCount(Context context) {
        return new CameraHost(context.getApplicationContext()).lenses().size();
    }

    /** Whether any lens faces {@code facing}: the settings offer only the ways the phone has. */
    static boolean hasFacing(Context context, String facing) {
        for (CameraWire.Lens l : new CameraHost(context.getApplicationContext()).lenses()) {
            if (facing.equals(l.facing)) return true;
        }
        return false;
    }

    @Override
    public List<CameraWire.Lens> lenses() {
        List<CameraWire.Lens> l = lenses;
        if (l == null) lenses = l = read(context);
        return l;
    }

    /** The lenses Camera2 lists, the back ones first; no permission is needed to list them. */
    private static List<CameraWire.Lens> read(Context context) {
        List<CameraWire.Lens> back = new ArrayList<>(), others = new ArrayList<>();
        try {
            CameraManager m = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            for (String id : m.getCameraIdList()) {
                CameraCharacteristics c = m.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                String where = facing == null ? "external" : facing == CameraMetadata.LENS_FACING_FRONT ? "front"
                        : facing == CameraMetadata.LENS_FACING_BACK ? "back" : "external";
                StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map == null) continue;
                Size[] made = map.getOutputSizes(SurfaceTexture.class);
                List<int[]> sizes = new ArrayList<>();
                for (int[] s : SIZES) {
                    for (int i = 0; made != null && i < made.length; i++) {
                        if (made[i].getWidth() == s[0] && made[i].getHeight() == s[1]) {
                            sizes.add(s);
                            break;
                        }
                    }
                }
                if (sizes.isEmpty()) continue;
                Set<Integer> fps = new TreeSet<>();
                Range<Integer>[] ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
                for (int i = 0; ranges != null && i < ranges.length; i++) {
                    for (int r : RATES) if (ranges[i].getUpper() == r) fps.add(r);
                }
                if (fps.isEmpty()) fps.add(30);
                Boolean flash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Float zoom = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
                Integer sensor = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
                CameraWire.Lens lens = new CameraWire.Lens(id, where, sizes, new ArrayList<>(fps),
                        flash != null && flash, zoom == null ? 1f : zoom, sensor == null ? 0 : sensor);
                ("back".equals(where) ? back : others).add(lens);
            }
        } catch (android.hardware.camera2.CameraAccessException | RuntimeException e) {
            Log.w(LuchService.TAG, "cameras not listed: " + e);
        }
        back.addAll(others);
        return back;
    }

    @Override
    public Set<String> encodable() {
        Set<String> out = new HashSet<>(Sender.encodable());
        out.retainAll(Arrays.asList("video/hevc", "video/avc"));
        return out;
    }

    @Override
    public boolean microphone() {
        return context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_MICROPHONE);
    }

    @Override
    public boolean opus() {
        return PhoneCamera.opusEncoder();
    }

    @Override
    public boolean permitted(boolean video, boolean audio) {
        return permitted(context, video, audio);
    }

    static boolean permitted(Context context, boolean video, boolean audio) {
        return (!video || granted(context, android.Manifest.permission.CAMERA))
                && (!audio || granted(context, android.Manifest.permission.RECORD_AUDIO));
    }

    private static boolean granted(Context context, String permission) {
        return context.checkPermission(permission, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void ask(String computer, boolean video, boolean audio, boolean tapOnly, CameraSession.Answer answer) {
        CameraAsk.ask(context, computer, video, audio, tapOnly, answer);
    }

    @Override
    public void withdraw() {
        CameraAsk.withdraw(context);
    }

    @Override
    public void open(CameraSession.Plan plan, CameraSession.Events events) {
        CameraService.open(context, plan, events);
    }

    @Override
    public void change(CameraSession.Plan plan) {
        CameraService.change(plan);
    }

    @Override
    public void keyframe() {
        CameraService.keyframe();
    }

    @Override
    public void close() {
        CameraService.close(context);
    }
}
