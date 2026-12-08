// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;

/**
 * Apple's property lists, as far as AirPlay 1's video needs them: a binary one written ({@code POST /play} takes a
 * dictionary of strings and numbers), and a dictionary read back from {@code /playback-info} in either form, binary
 * (newer receivers) or XML (an Apple TV 3, XGIMI). Values: String, Double, Long, Boolean. Plain Java.
 */
final class BPlist {
    static final String MIME = "application/x-apple-binary-plist";

    private BPlist() {
    }

    /** A binary property list ("bplist00") of one dictionary, its keys in the order given. */
    static byte[] encode(Map<String, Object> dict) {
        List<Object> objects = new ArrayList<>();
        objects.add(dict);
        objects.addAll(dict.keySet());
        objects.addAll(dict.values());
        int n = objects.size();
        int refSize = n < 256 ? 1 : 2;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write("bplist00".getBytes(StandardCharsets.US_ASCII), 0, 8);
        long[] offsets = new long[n];
        for (int i = 0; i < n; i++) {
            offsets[i] = out.size();
            Object o = objects.get(i);
            if (o instanceof Map) {
                marker(out, 0xD, dict.size());
                for (int k = 0; k < dict.size(); k++) sized(out, 1 + k, refSize);
                for (int k = 0; k < dict.size(); k++) sized(out, 1 + dict.size() + k, refSize);
            } else {
                scalar(out, o);
            }
        }
        long table = out.size();
        int offSize = table < 256 ? 1 : table < 65536 ? 2 : 4;
        for (long off : offsets) sized(out, off, offSize);
        byte[] trailer = new byte[32];
        trailer[6] = (byte) offSize;
        trailer[7] = (byte) refSize;
        put8(trailer, 8, n);
        put8(trailer, 16, 0);
        put8(trailer, 24, table);
        out.write(trailer, 0, 32);
        return out.toByteArray();
    }

    private static void scalar(ByteArrayOutputStream out, Object o) {
        if (o instanceof Boolean) {
            out.write((Boolean) o ? 0x09 : 0x08);
        } else if (o instanceof Double || o instanceof Float) {
            out.write(0x23);
            sized(out, Double.doubleToLongBits(((Number) o).doubleValue()), 8);
        } else if (o instanceof Number) {
            long v = ((Number) o).longValue();
            if (v >= 0 && v < 256) {
                out.write(0x10);
                sized(out, v, 1);
            } else if (v >= 0 && v < 65536) {
                out.write(0x11);
                sized(out, v, 2);
            } else {
                out.write(0x13);
                sized(out, v, 8);
            }
        } else {
            String s = String.valueOf(o);
            boolean ascii = true;
            for (int i = 0; i < s.length(); i++) if (s.charAt(i) > 127) ascii = false;
            byte[] b = s.getBytes(ascii ? StandardCharsets.US_ASCII : StandardCharsets.UTF_16BE);
            marker(out, ascii ? 0x5 : 0x6, s.length());
            out.write(b, 0, b.length);
        }
    }

    /** A type nibble with its count, the count as an int object after it from 15 on. */
    private static void marker(ByteArrayOutputStream out, int type, int count) {
        if (count < 15) {
            out.write(type << 4 | count);
            return;
        }
        out.write(type << 4 | 0xF);
        scalar(out, (long) count);
    }

    private static void sized(ByteArrayOutputStream out, long v, int size) {
        for (int i = size - 1; i >= 0; i--) out.write((int) (v >>> (8 * i)) & 0xFF);
    }

    private static void put8(byte[] b, int at, long v) {
        for (int i = 0; i < 8; i++) b[at + i] = (byte) (v >>> (8 * (7 - i)));
    }

    // ---- reading ----

    /** The top dictionary of a binary or XML property list; its numbers, strings and booleans. Empty when unreadable. */
    static Map<String, Object> decode(byte[] b) {
        try {
            if (b.length >= 8 && new String(b, 0, 8, StandardCharsets.US_ASCII).equals("bplist00")) return binary(b);
            return xml(new String(b, StandardCharsets.UTF_8));
        } catch (RuntimeException bad) {
            return new LinkedHashMap<>();
        }
    }

    private static Map<String, Object> binary(byte[] b) {
        int t = b.length - 32;
        int offSize = b[t + 6], refSize = b[t + 7];
        long objects = get(b, t + 8, 8);
        // each object takes a byte at least: a count past the data is a broken (or hostile) list, not an allocation
        if (objects < 0 || objects > b.length || offSize < 1 || refSize < 1) return new LinkedHashMap<>();
        int n = (int) objects, top = (int) get(b, t + 16, 8), table = (int) get(b, t + 24, 8);
        long[] offsets = new long[n];
        for (int i = 0; i < n; i++) offsets[i] = get(b, table + i * offSize, offSize);
        Map<String, Object> out = new LinkedHashMap<>();
        int at = (int) offsets[top];
        int m = b[at] & 0xFF;
        if (m >> 4 != 0xD) return out;
        int[] count = count(b, at);
        int keys = count[1];
        for (int k = 0; k < count[0]; k++) {
            Object key = object(b, (int) offsets[(int) get(b, keys + k * refSize, refSize)]);
            Object val = object(b, (int) offsets[(int) get(b, keys + (count[0] + k) * refSize, refSize)]);
            if (key instanceof String) out.put((String) key, val);
        }
        return out;
    }

    /** {count, where its contents start} of the object at {@code at}. */
    private static int[] count(byte[] b, int at) {
        int low = b[at] & 0xF;
        if (low != 0xF) return new int[]{low, at + 1};
        int size = 1 << (b[at + 1] & 0xF);
        return new int[]{(int) get(b, at + 2, size), at + 2 + size};
    }

    private static Object object(byte[] b, int at) {
        int m = b[at] & 0xFF;
        switch (m >> 4) {
            case 0x0: return m == 0x09 ? Boolean.TRUE : m == 0x08 ? Boolean.FALSE : null;
            case 0x1: return get(b, at + 1, 1 << (m & 0xF));
            case 0x2: {
                int size = 1 << (m & 0xF);
                long bits = get(b, at + 1, size);
                return size == 4 ? (double) Float.intBitsToFloat((int) bits) : Double.longBitsToDouble(bits);
            }
            case 0x5: {
                int[] c = count(b, at);
                return new String(b, c[1], c[0], StandardCharsets.US_ASCII);
            }
            case 0x6: {
                int[] c = count(b, at);
                return new String(b, c[1], c[0] * 2, StandardCharsets.UTF_16BE);
            }
            default: return null;
        }
    }

    private static long get(byte[] b, int at, int size) {
        long v = 0;
        for (int i = 0; i < size; i++) v = v << 8 | (b[at + i] & 0xFF);
        return v;
    }

    private static Map<String, Object> xml(String s) {
        Map<String, Object> out = new LinkedHashMap<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "<key>([^<]*)</key>\\s*(?:<(real|integer|string)>([^<]*)</\\2>|<(true|false)\\s*/>)").matcher(s);
        while (m.find()) {
            String key = TvXml.unescape(m.group(1));
            if (m.group(4) != null) {
                out.put(key, "true".equals(m.group(4)));
            } else if ("string".equals(m.group(2))) {
                out.put(key, TvXml.unescape(m.group(3)));
            } else {
                try {
                    out.put(key, "real".equals(m.group(2)) ? (Object) Double.parseDouble(m.group(3).trim())
                            : (Object) Long.parseLong(m.group(3).trim()));
                } catch (NumberFormatException ignored) {
                    // left out
                }
            }
        }
        return out;
    }

    /** A number of a decoded dictionary, null when missing or not a number. */
    static Double number(Map<String, Object> d, String key) {
        Object o = d.get(key);
        return o instanceof Number ? ((Number) o).doubleValue() : null;
    }
}
