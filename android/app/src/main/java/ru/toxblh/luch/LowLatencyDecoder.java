// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.view.Surface;

import java.util.ArrayList;
import java.util.List;

/**
 * A hardware video decoder set up for the lowest latency it accepts, after moonlight-android's MediaCodecHelper and
 * MediaCodecDecoderRenderer: every known low-latency key first, and on a failed configure() the riskiest key goes and
 * the next attempt starts, down to a plain configuration.
 */
final class LowLatencyDecoder {
    private LowLatencyDecoder() {
    }

    /** Keys tried, least risky first; attempts drop them from the end. Value 1 unless noted. */
    private static final String[] VENDOR_KEYS = {
            "vendor.low-latency.enable",                      // Amlogic
            "vendor.qti-ext-dec-low-latency.enable",          // Qualcomm
            "vendor.qti-ext-dec-picture-order.enable",        // Qualcomm
            "vendor.rtc-ext-dec-low-latency.enable",          // Realtek
            "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req",  // HiSilicon
    };

    /**
     * The decoder for this stream: each candidate in turn ({@link #candidates}), the first that configures. One that
     * cannot take the size (a portrait 1200×1920 on a decoder that goes to 1088 high) or is secure-only fails in
     * configure(), and the next is tried; Android's own software decoder last, a picture rather than none.
     * {@code color}: the picture's colour from the start (null: the stream's VUI alone); a 10-bit one is tried on the
     * decoders with a 10-bit profile first.
     */
    static MediaCodec create(String mime, int width, int height, int fps, Surface surface, boolean operatingRate,
            StreamColor color) {
        List<String> names = candidates(mime, width, height);
        if (color != null && color.tenBit()) names = StreamColor.tenBitFirst(names, n -> tenBit(n, mime));
        for (String name : names) {
            MediaCodec c = create(name, mime, width, height, fps, surface, operatingRate, color);
            if (c != null) return c;
        }
        return null;
    }

    /**
     * Decoders for {@code mime}, best first: hardware ones that say they take {@code width}×{@code height}, then the
     * other hardware ones, then software; never one that needs a secure (DRM) surface.
     */
    static List<String> candidates(String mime, int width, int height) {
        List<String> sized = new ArrayList<>(), unsized = new ArrayList<>(), software = new ArrayList<>();
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder()) continue;
            String type = null;
            for (String t : info.getSupportedTypes()) if (t.equalsIgnoreCase(mime)) type = t;
            if (type == null) continue;
            MediaCodecInfo.CodecCapabilities caps;
            try {
                caps = info.getCapabilitiesForType(type);
            } catch (RuntimeException e) {
                continue;
            }
            if (caps.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback)) continue;
            boolean sw = Build.VERSION.SDK_INT >= 29 ? !info.isHardwareAccelerated() || info.isSoftwareOnly()
                    : softwareName(info.getName());
            MediaCodecInfo.VideoCapabilities v = caps.getVideoCapabilities();
            boolean fits = v == null || v.isSizeSupported(width, height);
            (sw ? software : fits ? sized : unsized).add(info.getName());
        }
        List<String> out = new ArrayList<>(sized);
        out.addAll(unsized);
        out.addAll(software);
        return out;
    }

    private static MediaCodec create(String name, String mime, int width, int height, int fps, Surface surface,
            boolean operatingRate, StreamColor color) {
        if (surface != null && !surface.isValid()) return null;   // the screen went away meanwhile
        MediaCodec codec;
        try {
            codec = MediaCodec.createByCodecName(name);
        } catch (Exception e) {
            Log.w(LuchService.TAG, "create " + name, e);
            return null;
        }
        // Locale.ROOT: in Turkish "QTI" would lower to "qtı" and a Qualcomm decoder would go unrecognised.
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        boolean qualcomm = lower.contains("qcom") || lower.contains("qti");

        // The full list, in the order they are given up: vendor keys first, then the generic ones.
        List<String> keys = new ArrayList<>();
        keys.add("priority");
        if (Build.VERSION.SDK_INT >= 30) keys.add(MediaFormat.KEY_LOW_LATENCY);
        keys.add("vdec-lowlatency");   // MediaTek and Amlogic, outside the vendor namespace
        keys.add("max-num-reorder-frames"); // 0 = no reordering depth on top of "no B-frames"
        List<String> supportedVendor = null;
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                supportedVendor = codec.getSupportedVendorParameters();
            } catch (RuntimeException ignored) {
            }
        }
        for (String k : VENDOR_KEYS) {
            if (supportedVendor == null || supportedVendor.contains(k)) keys.add(k);
        }
        Log.i(LuchService.TAG, "decoder " + name + " vendor params: " + supportedVendor);
        // Android 5 knows none of these keys (priority and operating rate are Android 6), and its decoders accept them in
        // configure() only to fail on the first buffer, too late for the loop below to notice: plain format there.
        if (Build.VERSION.SDK_INT < 23) keys.clear();

        boolean colorKeys = color != null && Build.VERSION.SDK_INT >= 24;
        for (Attempt attempt : attempts(keys.size(), colorKeys)) {
            int keep = attempt.keep;
            MediaFormat f = MediaFormat.createVideoFormat(mime, width, height);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(width * height, 1 << 20));
            // The picture's colour (Android 7+): standard keys, in every attempt but the last; the decoder takes them
            // where the stream's VUI says nothing, and the screen's dataspace (HDR or not) follows.
            if (attempt.color) {
                for (java.util.Map.Entry<String, Integer> k : color.formatKeys().entrySet()) {
                    f.setInteger(k.getKey(), k.getValue());
                }
                byte[] info = color.hdrStaticInfo();
                if (info != null) f.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, java.nio.ByteBuffer.wrap(info));
            }
            List<String> used = keys.subList(0, keep);
            for (String k : used) {
                if (k.equals("priority")) {
                    if (qualcomm || operatingRate) f.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE);
                    if (!qualcomm) f.setInteger(MediaFormat.KEY_PRIORITY, 0);
                } else if (k.equals("max-num-reorder-frames")) {
                    f.setInteger(k, 0);
                } else {
                    f.setInteger(k, 1);
                }
            }
            try {
                codec.configure(f, surface, null, 0);
                codec.start();
                Log.i(LuchService.TAG, "decoder " + name + " " + width + "x" + height + "@" + fps + " colour "
                        + (attempt.color ? color : "from the stream") + " with " + used);
                return codec;
            } catch (RuntimeException e) {
                Log.i(LuchService.TAG, "configure with " + used + (attempt.color ? " and the colour" : "")
                        + " failed: " + e);
                try {
                    codec.reset();
                } catch (RuntimeException ignored) {
                }
            }
        }
        codec.release();
        return null;
    }

    /** One configure() attempt: the first {@code keep} low-latency keys, with the colour keys or not. */
    static final class Attempt {
        final int keep;
        final boolean color;

        Attempt(int keep, boolean color) {
            this.keep = keep;
            this.color = color;
        }
    }

    /**
     * The attempts in order: every low-latency key, then one fewer each time, down to none, all with the colour keys
     * when there are any; then, last, the plain format without them, so a decoder that refuses a colour key (or the
     * HDR static info) is still used, reading the colour from the stream's VUI alone.
     */
    static List<Attempt> attempts(int keys, boolean color) {
        List<Attempt> out = new ArrayList<>();
        for (int keep = keys; keep >= 0; keep--) out.add(new Attempt(keep, color));
        if (color) out.add(new Attempt(0, false));
        return out;
    }

    /** Whether decoder {@code name} has a 10-bit profile of {@code mime} (HEVC Main10, AV1 Main10, VP9 Profile 2). */
    private static boolean tenBit(String name, String mime) {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder() || !info.getName().equals(name)) continue;
            for (String t : info.getSupportedTypes()) {
                if (!t.equalsIgnoreCase(mime)) continue;
                try {
                    return Caps.tenBit(mime, info.getCapabilitiesForType(t));
                } catch (RuntimeException e) {
                    return false;
                }
            }
        }
        return false;
    }

    /** The first hardware decoder for the type, or any decoder if none says it is hardware (API < 29). */
    static String hardwareDecoder(String mime) {
        String fallback = null;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder()) continue;
            boolean types = false;
            for (String t : info.getSupportedTypes()) types |= t.equalsIgnoreCase(mime);
            if (!types) continue;
            if (Build.VERSION.SDK_INT >= 29) {
                if (info.isHardwareAccelerated() && !info.isSoftwareOnly()) return info.getName();
            } else if (!softwareName(info.getName())) {
                return info.getName();
            }
            if (fallback == null) fallback = info.getName();
        }
        return fallback;
    }

    /** Android's own software codecs, by name: vendors write names in any case, so compared in lower case. */
    static boolean softwareName(String name) {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        return n.startsWith("omx.google.") || n.startsWith("c2.android.");
    }
}
