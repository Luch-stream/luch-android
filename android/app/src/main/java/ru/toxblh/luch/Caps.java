// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.UiModeManager;
import android.content.Context;
import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.view.Display;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Set;
import java.util.TreeSet;

/**
 * What the TV's hardware says it can do, read from MediaCodecList and the display: no decoding, so it is instant
 * and safe to send in every "welcome". {@link Bench} adds what it really does, measured.
 */
final class Caps {
    private Caps() {
    }

    /**
     * What could drive a sender from here (PROTOCOL.md 4i): the touch screen and a stylus when there are any; keyboards,
     * mice and gamepads always, as one can be plugged in at any time.
     */
    static JSONArray input(Context context) {
        JSONArray a = new JSONArray();
        android.content.pm.PackageManager pm = context.getPackageManager();
        if (pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)) a.put("touch");
        boolean stylus = false;
        for (int id : android.view.InputDevice.getDeviceIds()) {
            android.view.InputDevice d = android.view.InputDevice.getDevice(id);
            if (d != null && (d.getSources() & android.view.InputDevice.SOURCE_STYLUS) == android.view.InputDevice.SOURCE_STYLUS) {
                stylus = true;
            }
        }
        if (stylus) a.put("stylus");
        return a.put("keyboard").put("mouse").put("gamepad");
    }

    /** How many fingers the touch screen tells apart: 0 without one. */
    static int touchPoints(Context context) {
        android.content.pm.PackageManager pm = context.getPackageManager();
        if (pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND)) return 10;
        if (pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_DISTINCT)) return 2;
        if (pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)) return 1;
        return 0;
    }

    static JSONObject collect(Context context) {
        JSONObject out = new JSONObject();
        try {
            out.put("video", video());
            out.put("audio", soundFormats(decoderTypes(), pcmFirst(context)));
            out.put("audio_red", true);   // redundant copies of sound frames are read (PROTOCOL.md 4, AudioRed)
            out.put("display", display(context));
            out.put("device", DeviceState.snapshot(context));
        } catch (JSONException ignored) {
        }
        return out;
    }

    /** Hardware video decoders: largest frame, what rates the big sizes run at, 10-bit and HDR profiles. */
    private static JSONObject video() throws JSONException {
        return new JSONObject(VIDEO.get());   // a copy: the welcome's owner may change its own
    }

    /** The codec list read once (as text, so nobody changes the kept one): it does not change while the app runs. */
    private static final Once<String> VIDEO = new Once<>(() -> {
        try {
            return readVideo().toString();
        } catch (JSONException e) {
            return "{}";
        }
    });

    private static JSONObject readVideo() throws JSONException {
        JSONObject out = new JSONObject();
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder()) continue;
            if (Build.VERSION.SDK_INT >= 29 && (!info.isHardwareAccelerated() || info.isSoftwareOnly())) continue;
            if (Build.VERSION.SDK_INT < 29 && LowLatencyDecoder.softwareName(info.getName())) continue;
            for (String type : info.getSupportedTypes()) {
                String mime = type.toLowerCase(java.util.Locale.ROOT);
                if (!mime.startsWith("video/") || out.has(mime)) continue;
                MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(type);
                MediaCodecInfo.VideoCapabilities v = caps.getVideoCapabilities();
                if (v == null) continue;
                JSONObject c = new JSONObject();
                c.put("decoder", info.getName());
                c.put("max", v.getSupportedWidths().getUpper() + "x" + v.getSupportedHeights().getUpper());
                c.put("1080p60", v.areSizeAndRateSupported(1920, 1080, 60));
                c.put("1080p120", v.areSizeAndRateSupported(1920, 1080, 120));
                c.put("2160p30", v.areSizeAndRateSupported(3840, 2160, 30));
                c.put("2160p60", v.areSizeAndRateSupported(3840, 2160, 60));
                c.put("10bit", tenBit(mime, caps));
                c.put("low_latency", Build.VERSION.SDK_INT >= 30
                        && caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency));
                out.put(mime, c);
            }
        }
        return out;
    }

    private static boolean tenBit(String mime, MediaCodecInfo.CodecCapabilities caps) {
        for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
            switch (mime) {
                case "video/hevc":
                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                            || pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10) return true;
                    break;
                case "video/x-vnd.on2.vp9":
                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2
                            || pl.profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR) return true;
                    break;
                case "video/av01":
                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10
                            || pl.profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10) return true;
                    break;
                case "video/avc":
                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10) return true;
                    break;
                default:
                    break;
            }
        }
        return false;
    }

    /**
     * What works worse on this Android version than on 8.0+, for the sender to tell its user and pick a mode:
     * {"audio_latency_ms":N, "limits":[...]}. docs/older-android.md says what each limit means.
     */
    static JSONObject limits() {
        JSONObject out = new JSONObject();
        JSONArray l = new JSONArray();
        try {
            // Android 7 lets the receiver shorten the audio buffer to about 20 ms; before it, the system's minimum
            // stays, and the sound comes that much after the picture (or the picture waits, with "sync").
            int min = android.media.AudioTrack.getMinBufferSize(48000, android.media.AudioFormat.CHANNEL_OUT_STEREO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT);
            int ms = Build.VERSION.SDK_INT >= 24 ? 20 : Math.max(20, min / 4 * 1000 / 48000);
            out.put("audio_latency_ms", ms);
            if (Build.VERSION.SDK_INT < 24) l.put("audio_lag");
            if (Build.VERSION.SDK_INT < 30) l.put("decoder_low_latency");     // KEY_LOW_LATENCY is Android 11
            if (Build.VERSION.SDK_INT < 30) l.put("game_mode");               // minimal post-processing, Android 11
            if (Build.VERSION.SDK_INT < 29) l.put("wifi_low_latency");        // WIFI_MODE_FULL_LOW_LATENCY, Android 10
            if (Build.VERSION.SDK_INT < 24) l.put("hdr_info");
            if (Build.VERSION.SDK_INT < 23) l.put("display_modes");
            out.put("limits", l);
        } catch (JSONException ignored) {
        }
        return out;
    }

    /** Audio formats there is any decoder for (opus, aac, ac3, eac3, ...). */
    private static Set<String> decoderTypes() {
        return AUDIO_TYPES.get();
    }

    private static final Once<Set<String>> AUDIO_TYPES = new Once<>(() -> {
        Set<String> types = new TreeSet<>();
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder()) continue;
            for (String t : info.getSupportedTypes()) if (t.startsWith("audio/")) types.add(t);
        }
        return java.util.Collections.unmodifiableSet(types);
    });

    /**
     * hw.audio (PROTOCOL.md 5): the formats this receiver plays, best first. A session's sound first: Opus when there
     * is a decoder for it (a twelfth of PCM's bits over Wi-Fi), then raw PCM, which needs none, or PCM first when the
     * person chose it; then the other formats there is a decoder for, which only cast media uses (4b).
     */
    static JSONArray soundFormats(Set<String> decoders, boolean pcmFirst) {
        JSONArray out = new JSONArray();
        boolean opus = decoders.contains(MirrorSession.OPUS);
        if (pcmFirst) out.put(MirrorSession.PCM);
        if (opus) out.put(MirrorSession.OPUS);
        if (!pcmFirst) out.put(MirrorSession.PCM);
        for (String t : new TreeSet<>(decoders)) {
            if (!t.equals(MirrorSession.OPUS) && !t.equals(MirrorSession.PCM)) out.put(t);
        }
        return out;
    }

    /** The receiver's "Sound format": "auto" (Opus first where there is a decoder) or "pcm" (raw PCM first). */
    static final String SOUND_FORMAT = "sound_format";

    static boolean pcmFirst(Context context) {
        return "pcm".equals(context.getSharedPreferences("luch", Context.MODE_PRIVATE).getString(SOUND_FORMAT, "auto"));
    }

    static void setPcmFirst(Context context, boolean pcm) {
        context.getSharedPreferences("luch", Context.MODE_PRIVATE).edit().putString(SOUND_FORMAT, pcm ? "pcm" : "auto")
                .apply();
    }

    /** Tell a TV from a phone or a tablet: the sender adapts its stream to handhelds, not to TVs. */
    private static String deviceType(Context context) {
        UiModeManager ui = (UiModeManager) context.getSystemService(Context.UI_MODE_SERVICE);
        if (ui != null && ui.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION) return "tv";
        int smallestWidthDp = context.getResources().getConfiguration().smallestScreenWidthDp;
        return smallestWidthDp >= 600 ? "tablet" : "phone";
    }

    /**
     * The physical mode as "WxH@Hz", turned the way `current` stands: a mode is in the screen's natural orientation,
     * `current` in the one it is held in now.
     */
    static String output(int physicalWidth, int physicalHeight, float rate, int currentWidth, int currentHeight) {
        boolean turned = (physicalWidth > physicalHeight) != (currentWidth > currentHeight)
                && physicalWidth != physicalHeight && currentWidth != currentHeight;
        int w = turned ? physicalHeight : physicalWidth;
        int h = turned ? physicalWidth : physicalHeight;
        return w + "x" + h + "@" + Math.round(rate);
    }

    /**
     * How the screen stands now into `out`, for the welcome's hw.display and the `display` message alike (PROTOCOL.md
     * 4a, 5): `current` (the size it draws at, rotation applied, and the rate), `output` (the mode it really shows,
     * turned like current; Android 6+) and `rotation` in degrees.
     */
    static JSONObject stands(JSONObject out, Display d) throws JSONException {
        android.graphics.Point size = new android.graphics.Point();
        d.getRealSize(size); // Already includes rotation, including on Android 5.
        // What the screen really shows: a TV may draw its menus at 1920x1080 and scale them up to a 3840x2160 panel,
        // where a video plane (our SurfaceView) still gets every pixel.
        float[] mode = Build.VERSION.SDK_INT >= 23 ? mode(d) : new float[3];
        return stands(out, size.x, size.y, d.getRefreshRate(), d.getRotation(), (int) mode[0], (int) mode[1], mode[2]);
    }

    /** The mode the screen really runs at: width, height, rate (Android 6+; Display.Mode is not there before). */
    @android.annotation.TargetApi(23)
    private static float[] mode(Display d) {
        Display.Mode m = d.getMode();
        return m == null ? new float[3] : new float[] {m.getPhysicalWidth(), m.getPhysicalHeight(), m.getRefreshRate()};
    }

    /** `stands` from plain numbers: `turns` quarter turns; a mode of 0x0 (Android 5, none known) gives no `output`. */
    static JSONObject stands(JSONObject out, int width, int height, float rate, int turns,
                             int modeWidth, int modeHeight, float modeRate) throws JSONException {
        out.put("current", width + "x" + height + "@" + Math.round(rate));
        if (modeWidth > 0 && modeHeight > 0) {
            out.put("output", output(modeWidth, modeHeight, modeRate, width, height));
        }
        out.put("rotation", turns * 90);
        return out;
    }

    private static JSONObject display(Context context) throws JSONException {
        JSONObject out = new JSONObject();
        Display d = Compat.service(context, DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        if (d == null) return out;
        JSONArray modes = new JSONArray();
        if (Build.VERSION.SDK_INT >= 23) {
            for (Display.Mode m : d.getSupportedModes()) {
                modes.put(m.getPhysicalWidth() + "x" + m.getPhysicalHeight() + "@" + Math.round(m.getRefreshRate()));
            }
        } else {
            // Android 5: only the current mode is known.
            android.graphics.Point size = new android.graphics.Point();
            d.getRealSize(size);
            modes.put(Math.max(size.x, size.y) + "x" + Math.min(size.x, size.y) + "@" + Math.round(d.getRefreshRate()));
        }
        out.put("modes", modes);
        // What the client would render into right now: mode with the rotation applied, the rate, and the mode the
        // screen really shows.
        stands(out, d);
        // Pixels per Android dp at that size (2.4375 on a Pixel drawing at 1080x2404): a sender that draws a desktop
        // for a phone makes it this many times smaller in points, so it reads at the size of the phone's own apps.
        android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
        d.getRealMetrics(metrics);
        if (metrics.density > 0) out.put("density", Math.round(metrics.density * 10000) / 10000.0);
        out.put("refresh", Math.round(d.getRefreshRate()));
        out.put("type", deviceType(context));
        JSONArray hdr = new JSONArray();
        Display.HdrCapabilities h = Build.VERSION.SDK_INT >= 24 ? d.getHdrCapabilities() : null;
        if (h != null && Build.VERSION.SDK_INT >= 24) {
            for (int t : h.getSupportedHdrTypes()) {
                switch (t) {
                    case Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION: hdr.put("dolby_vision"); break;
                    case Display.HdrCapabilities.HDR_TYPE_HDR10: hdr.put("hdr10"); break;
                    case Display.HdrCapabilities.HDR_TYPE_HLG: hdr.put("hlg"); break;
                    case 4: hdr.put("hdr10plus"); break;
                    default: hdr.put(String.valueOf(t)); break;
                }
            }
        }
        out.put("hdr", hdr);
        if (Build.VERSION.SDK_INT >= 30) out.put("game_mode", d.isMinimalPostProcessingSupported());
        return out;
    }
}
