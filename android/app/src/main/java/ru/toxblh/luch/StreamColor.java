// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.media.MediaFormat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The colour of a mirror's picture, {@code start.video.color} (PROTOCOL.md 4): primaries, transfer, matrix, range,
 * bits and, for HDR, its static metadata. The receiver tells its decoder from it; the sender picks it by
 * {@link #choose} (the rule luchd, luch-win and the Mac app follow too: luch-parity's spec/hdr.json). Plain Java.
 */
final class StreamColor {
    final String primaries, transfer, matrix, range;
    final int bits;
    /** {@code hdr_meta}: MaxCLL, MaxFALL and the mastering display (SMPTE ST 2086); null when not said. */
    final JSONObject hdrMeta;

    private StreamColor(String primaries, String transfer, String matrix, String range, int bits, JSONObject hdrMeta) {
        this.primaries = primaries;
        this.transfer = transfer;
        this.matrix = matrix;
        this.range = range;
        this.bits = bits;
        this.hdrMeta = hdrMeta;
    }

    static final StreamColor SDR = new StreamColor("bt709", "bt709", "bt709", "limited", 8, null);
    static final StreamColor PQ = new StreamColor("bt2020", "pq", "bt2020nc", "limited", 10, null);
    static final StreamColor HLG = new StreamColor("bt2020", "hlg", "bt2020nc", "limited", 10, null);

    /** The {@code color} of a start's {@code video}; null without one (the decoder reads the stream's VUI alone). */
    static StreamColor parse(JSONObject video) {
        JSONObject c = video == null ? null : video.optJSONObject("color");
        if (c == null) return null;
        return new StreamColor(c.optString("primaries"), c.optString("transfer"), c.optString("matrix"),
                c.optString("range"), c.optInt("bits", 8), c.optJSONObject("hdr_meta"));
    }

    boolean tenBit() {
        return bits >= 10;
    }

    /** MediaFormat's colour keys (Android 7+) for what is known; an unknown value leaves its key out. */
    Map<String, Integer> formatKeys() {
        Map<String, Integer> k = new LinkedHashMap<>();
        if ("bt709".equals(primaries)) k.put(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
        else if ("bt2020".equals(primaries)) k.put(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
        switch (transfer) {
            case "bt709": k.put(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO); break;
            case "pq": k.put(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084); break;
            case "hlg": k.put(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG); break;
            default: break;
        }
        if ("limited".equals(range)) k.put(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        else if ("full".equals(range)) k.put(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL);
        return k;
    }

    /**
     * {@code KEY_HDR_STATIC_INFO}: CTA-861.3 static metadata type 1, 25 bytes little-endian (descriptor 0; R, G, B and
     * white point x,y in 0.00002; mastering max in cd/m², min in 0.0001 cd/m²; MaxCLL; MaxFALL). Null without
     * {@code hdr_meta}; what it leaves out is 0 (unknown).
     */
    byte[] hdrStaticInfo() {
        if (hdrMeta == null) return null;
        JSONObject m = hdrMeta.optJSONObject("mastering");
        ByteBuffer b = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) 0);
        for (String p : new String[]{"r", "g", "b", "white"}) {
            JSONArray xy = m == null ? null : m.optJSONArray(p);
            for (int i = 0; i < 2; i++) b.putShort(u16(xy == null ? 0 : xy.optDouble(i, 0) / 0.00002));
        }
        b.putShort(u16(m == null ? 0 : m.optDouble("max_nits", 0)));
        b.putShort(u16(m == null ? 0 : m.optDouble("min_nits", 0) / 0.0001));
        b.putShort(u16(hdrMeta.optDouble("max_cll", 0)));
        b.putShort(u16(hdrMeta.optDouble("max_fall", 0)));
        return b.array();
    }

    private static short u16(double v) {
        long r = Math.round(v);
        return (short) Math.max(0, Math.min(0xFFFF, r));
    }

    /** The block as the start carries it. */
    JSONObject json() {
        try {
            JSONObject o = new JSONObject().put("primaries", primaries).put("transfer", transfer).put("matrix", matrix)
                    .put("range", range).put("bits", bits);
            if (hdrMeta != null) o.put("hdr_meta", hdrMeta);
            return o;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String toString() {
        return primaries + "/" + transfer + "/" + matrix + "/" + range + "/" + bits + "bit";
    }

    /** What {@link #choose} said: the colour, whether the sender's HDR screen goes as its SDR rendering, and why. */
    static final class Choice {
        final StreamColor color;
        final boolean toneMap;
        final String why;

        Choice(StreamColor color, boolean toneMap, String why) {
            this.color = color;
            this.toneMap = toneMap;
            this.why = why;
        }
    }

    /**
     * The colour a mirror goes in (PROTOCOL.md 4): HDR only when the sender's screen is captured in a transfer
     * ({@code senderHdr}, best first: "pq", "hlg"), the codec is HEVC or AV1, {@code hw.video[codec]["10bit"]} is
     * true, the sender's encoder does it in 10 bits ({@code tenBit}) and the TV's screen ({@code hw.display.hdr})
     * shows the transfer; else SDR BT.709, tone-mapped by the sender when its screen is HDR.
     */
    static Choice choose(JSONObject welcome, String codec, List<String> senderHdr, List<String> tenBit) {
        if (senderHdr.isEmpty()) return new Choice(SDR, false, "the screen is SDR");
        StreamColor hdr = null;
        String why;
        JSONObject hw = welcome == null ? null : welcome.optJSONObject("hw");
        JSONObject video = hw == null || hw.optJSONObject("video") == null ? null
                : hw.optJSONObject("video").optJSONObject(codec);
        if (!"video/hevc".equals(codec) && !"video/av01".equals(codec)) {
            why = codec + " goes in 8 bits";
        } else if (video == null || !Boolean.TRUE.equals(video.opt("10bit"))) {
            why = "its " + codec + " decoder does not say 10 bits";
        } else if (!tenBit.contains(codec)) {
            why = "no 10-bit " + codec + " encoder here";
        } else {
            List<String> shown = hdrTypes(hw);
            why = "its screen shows no HDR this sender makes";
            for (String t : senderHdr) {
                if ("pq".equals(t) && (shown.contains("hdr10") || shown.contains("hdr10plus"))) hdr = PQ;
                else if ("hlg".equals(t) && shown.contains("hlg")) hdr = HLG;
                if (hdr != null) break;
            }
        }
        return hdr != null ? new Choice(hdr, false, "HDR " + hdr.transfer) : new Choice(SDR, true, why);
    }

    /** {@code hw.display.hdr}: a list of types; an older receiver's true is hdr10, false or anything else none. */
    static List<String> hdrTypes(JSONObject hw) {
        JSONObject d = hw == null ? null : hw.optJSONObject("display");
        Object v = d == null ? null : d.opt("hdr");
        List<String> out = new ArrayList<>();
        if (Boolean.TRUE.equals(v)) return Arrays.asList("hdr10");
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            for (int i = 0; i < a.length(); i++) {
                Object t = a.opt(i);
                if (t instanceof String) out.add((String) t);
            }
        }
        return out;
    }

    /** Whether a decoder (by name) has a 10-bit profile for the picture's codec. */
    interface TenBit {
        boolean has(String name);
    }

    /** {@code names} with the decoders that do 10 bits first, each group in its order. */
    static List<String> tenBitFirst(List<String> names, TenBit tenBit) {
        List<String> yes = new ArrayList<>(), no = new ArrayList<>();
        for (String n : names) (tenBit.has(n) ? yes : no).add(n);
        yes.addAll(no);
        return yes;
    }
}
