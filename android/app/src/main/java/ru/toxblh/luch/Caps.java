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
            // What cast media plays here, per codec: sizes, rates, profiles, HDR (PROTOCOL.md 5, hw.play).
            JSONObject play = PlayProbe.caps(context).toJson();
            // ...and how its sound plays, per format: what is missing a sender converts (hw.play.audio).
            play.put("audio", PlaySound.read(context));
            out.put("play", play);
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
                out.put(mime, decoder(info.getName(), v.getSupportedWidths().getUpper(),
                        v.getSupportedHeights().getUpper(), v.areSizeAndRateSupported(1920, 1080, 60),
                        v.areSizeAndRateSupported(1920, 1080, 120), v.areSizeAndRateSupported(3840, 2160, 30),
                        v.areSizeAndRateSupported(3840, 2160, 60), v.areSizeAndRateSupported(3840, 2160, 120),
                        tenBit(mime, caps),
                        Build.VERSION.SDK_INT >= 30
                                && caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)));
            }
        }
        return out;
    }

    /** One hardware decoder in hw.video (PROTOCOL.md 5; protocol/schema/welcome.json, videoDecoder). */
    static JSONObject decoder(String name, int maxWidth, int maxHeight, boolean fullHd60, boolean fullHd120,
            boolean uhd30, boolean uhd60, boolean uhd120, boolean tenBit, boolean lowLatency) throws JSONException {
        return new JSONObject()
                .put("decoder", name)
                .put("max", maxWidth + "x" + maxHeight)
                .put("1080p60", fullHd60)
                .put("1080p120", fullHd120)
                .put("2160p30", uhd30)
                .put("2160p60", uhd60)
                .put("2160p120", uhd120)
                .put("10bit", tenBit)
                .put("low_latency", lowLatency);
    }

    static boolean tenBit(String mime, MediaCodecInfo.CodecCapabilities caps) {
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
        // Android 7 lets the receiver shorten the audio buffer to about 20 ms; before it, the system's minimum
        // stays, and the sound comes that much after the picture (or the picture waits, with "sync").
        int min = android.media.AudioTrack.getMinBufferSize(48000, android.media.AudioFormat.CHANNEL_OUT_STEREO,
                android.media.AudioFormat.ENCODING_PCM_16BIT);
        return limits(Build.VERSION.SDK_INT, min);
    }

    /** {@link #limits()} on Android {@code sdk} whose 48 kHz stereo track needs {@code minBuffer} bytes at least. */
    static JSONObject limits(int sdk, int minBuffer) {
        JSONObject out = new JSONObject();
        JSONArray l = new JSONArray();
        try {
            int ms = sdk >= 24 ? 20 : Math.max(20, minBuffer / 4 * 1000 / 48000);
            out.put("audio_latency_ms", ms);
            if (sdk < 24) l.put("audio_lag");
            if (sdk < 30) l.put("decoder_low_latency");     // KEY_LOW_LATENCY is Android 11
            if (sdk < 30) l.put("game_mode");               // minimal post-processing, Android 11
            if (sdk < 29) l.put("wifi_low_latency");        // WIFI_MODE_FULL_LOW_LATENCY, Android 10
            if (sdk < 24) l.put("hdr_info");
            if (sdk < 23) l.put("display_modes");
            out.put("limits", l);
        } catch (JSONException ignored) {
        }
        return out;
    }

    /** Audio formats there is any decoder for (opus, aac, ac3, eac3, ...). */
    static Set<String> decoderTypes() {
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
        int[] m = Sharpness.upright(physicalWidth, physicalHeight, currentWidth, currentHeight);
        return m[0] + "x" + m[1] + "@" + Math.round(rate);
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
        Display d = Compat.service(context, DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        if (d == null) return new JSONObject();
        java.util.List<String> modes = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= 23) {
            for (Display.Mode m : d.getSupportedModes()) {
                modes.add(m.getPhysicalWidth() + "x" + m.getPhysicalHeight() + "@" + Math.round(m.getRefreshRate()));
            }
        } else {
            // Android 5: only the current mode is known.
            android.graphics.Point size = new android.graphics.Point();
            d.getRealSize(size);
            modes.add(Math.max(size.x, size.y) + "x" + Math.min(size.x, size.y) + "@" + Math.round(d.getRefreshRate()));
        }
        // What the client would render into right now: mode with the rotation applied, the rate, and the mode the
        // screen really shows (Android 6+), as the `display` message says it too.
        JSONObject now = stands(new JSONObject(), d);
        // Pixels per Android dp at that size (2.4375 on a Pixel drawing at 1080x2404): a sender that draws a desktop
        // for a phone makes it this many times smaller in points, so it reads at the size of the phone's own apps.
        android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
        d.getRealMetrics(metrics);
        Display.HdrCapabilities h = Build.VERSION.SDK_INT >= 24 ? d.getHdrCapabilities() : null;
        int[] hdr = Build.VERSION.SDK_INT >= 24 && h != null ? h.getSupportedHdrTypes() : new int[0];
        return display(modes, now.getString("current"), now.has("output") ? now.getString("output") : null,
                now.getInt("rotation"), metrics.density, Math.round(d.getRefreshRate()), deviceType(context), hdr,
                Build.VERSION.SDK_INT >= 30 ? d.isMinimalPostProcessingSupported() : null);
    }

    /**
     * hw.display (PROTOCOL.md 5; protocol/schema/welcome.json, display) from what the system said: modes and output
     * as "WxH@Hz" (output null before Android 6), the rotation in degrees, Android's HDR type numbers, game mode null
     * before Android 11, where it cannot be known.
     */
    static JSONObject display(java.util.List<String> modes, String current, String output, int rotation, float density,
            int refresh, String type, int[] hdrTypes, Boolean gameMode) throws JSONException {
        JSONObject out = new JSONObject();
        out.put("modes", new JSONArray(modes));
        out.put("current", current);
        if (output != null) out.put("output", output);
        out.put("rotation", rotation);
        if (density > 0) out.put("density", Math.round(density * 10000) / 10000.0);
        out.put("refresh", refresh);
        out.put("type", type);
        JSONArray hdr = new JSONArray();
        for (int t : hdrTypes) {
            String name = hdrName(t);
            // A type twice in the system's list is one format.
            boolean seen = false;
            for (int i = 0; i < hdr.length(); i++) seen |= name.equals(hdr.optString(i));
            if (!seen) hdr.put(name);
        }
        out.put("hdr", hdr);
        if (gameMode != null) out.put("game_mode", gameMode);
        return out;
    }

    /** Android's HDR type (Display.HdrCapabilities) as the welcome names it; a newer one by its number. */
    static String hdrName(int type) {
        switch (type) {
            case 1: return "dolby_vision";   // HDR_TYPE_DOLBY_VISION
            case 2: return "hdr10";          // HDR_TYPE_HDR10
            case 3: return "hlg";            // HDR_TYPE_HLG
            case 4: return "hdr10plus";      // HDR_TYPE_HDR10_PLUS
            default: return String.valueOf(type);
        }
    }
}
