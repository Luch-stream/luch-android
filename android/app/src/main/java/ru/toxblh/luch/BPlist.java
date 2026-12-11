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
        return encodeAny(dict);
    }

    /**
     * A binary property list of any value: a Map (keys in their order), a List, byte[] (data), a String, a Boolean, a
     * Double or Float (real), a BigInteger or another Number (integer). As AirPlay 2's SETUP and its play queue's
     * commands nest them.
     */
    static byte[] encodeAny(Object top) {
        List<Object> objects = new ArrayList<>();
        java.util.IdentityHashMap<Object, Integer> firsts = flatten(top, objects);
        int n = objects.size();
        int refSize = n < 256 ? 1 : n < 65536 ? 2 : 4;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write("bplist00".getBytes(StandardCharsets.US_ASCII), 0, 8);
        long[] offsets = new long[n];
        for (int i = 0; i < n; i++) {
            offsets[i] = out.size();
            Object o = objects.get(i);
            if (o instanceof Map) {
                Map<?, ?> m = (Map<?, ?>) o;
                marker(out, 0xD, m.size());
                int first = firsts.get(o);
                for (int k = 0; k < 2 * m.size(); k++) sized(out, first + k, refSize);
            } else if (o instanceof List) {
                List<?> l = (List<?>) o;
                marker(out, 0xA, l.size());
                int first = firsts.get(o);
                for (int k = 0; k < l.size(); k++) sized(out, first + k, refSize);
            } else if (o instanceof byte[]) {
                byte[] b = (byte[]) o;
                marker(out, 0x4, b.length);
                out.write(b, 0, b.length);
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

    /**
     * Breadth first: each container's children (a dictionary's keys, then its values) as one run of objects; where each
     * container's run starts.
     */
    private static java.util.IdentityHashMap<Object, Integer> flatten(Object top, List<Object> objects) {
        java.util.IdentityHashMap<Object, Integer> firsts = new java.util.IdentityHashMap<>();
        objects.add(top);
        for (int i = 0; i < objects.size(); i++) {
            Object o = objects.get(i);
            if (o instanceof Map) {
                firsts.put(o, objects.size());
                Map<?, ?> m = (Map<?, ?>) o;
                for (Object k : m.keySet()) objects.add(String.valueOf(k));
                for (Object v : m.values()) objects.add(v == null ? "" : v);
            } else if (o instanceof List) {
                firsts.put(o, objects.size());
                for (Object v : (List<?>) o) objects.add(v == null ? "" : v);
            }
        }
        return firsts;
    }

    private static void scalar(ByteArrayOutputStream out, Object o) {
        if (o instanceof Boolean) {
            out.write((Boolean) o ? 0x09 : 0x08);
        } else if (o instanceof Double || o instanceof Float) {
            out.write(0x23);
            sized(out, Double.doubleToLongBits(((Number) o).doubleValue()), 8);
        } else if (o instanceof java.math.BigInteger && ((java.math.BigInteger) o).bitLength() >= 64) {
            // past a signed 64-bit integer: 16 bytes, as Apple writes an unsigned 64-bit value
            out.write(0x14);
            byte[] b = ((java.math.BigInteger) o).toByteArray();
            for (int i = 0; i < 16; i++) {
                int from = b.length - 16 + i;
                out.write(from >= 0 ? b[from] : (((java.math.BigInteger) o).signum() < 0 ? 0xFF : 0));
            }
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

    @SuppressWarnings("unchecked")
    private static Map<String, Object> binary(byte[] b) {
        Object top = binaryAny(b);
        return top instanceof Map ? (Map<String, Object>) top : new LinkedHashMap<>();
    }

    /**
     * Any binary property list: dictionaries (LinkedHashMap), arrays (List), data (byte[]), strings, integers (Long; a
     * 16-byte one as BigInteger when past a Long), reals (Double), booleans. Null when unreadable. Nested at most 32 deep.
     */
    static Object decodeAny(byte[] b) {
        try {
            if (b.length >= 8 && new String(b, 0, 8, StandardCharsets.US_ASCII).equals("bplist00")) return binaryAny(b);
        } catch (RuntimeException bad) {
            // unreadable
        }
        return null;
    }

    /** Objects one list may decode to, shared references counted each time: a few bytes cannot fan out into gigabytes. */
    static final int MAX_NODES = 10000;

    private static Object binaryAny(byte[] b) {
        if (b.length < 40) return null;
        int t = b.length - 32;
        int offSize = b[t + 6], refSize = b[t + 7];
        long objects = get(b, t + 8, 8), top = get(b, t + 16, 8), table = get(b, t + 24, 8);
        // each object takes a byte at least: a count past the data is a broken (or hostile) list, not an allocation
        if (objects < 1 || objects > t || offSize < 1 || offSize > 8 || refSize < 1 || refSize > 8) return null;
        if (top < 0 || top >= objects || table < 8 || table + objects * offSize > t) return null;
        int n = (int) objects;
        long[] offsets = new long[n];
        for (int i = 0; i < n; i++) {
            offsets[i] = get(b, (int) table + i * offSize, offSize);
            if (offsets[i] < 8 || offsets[i] >= t) return null;
        }
        return new Reader(b, offsets, refSize, t).object((int) top, 0);
    }

    /** One list being read: every count and reference checked against the data before it is used. */
    private static final class Reader {
        final byte[] b;
        final long[] offsets;
        final int refSize, end;
        /** Each object decoded once and shared where referenced again: fan-out cannot multiply copies of data. */
        final Object[] done;
        int nodes;
        /** Bytes copied out of the list (data, strings) at most twice its size. */
        long copied;

        Reader(byte[] b, long[] offsets, int refSize, int end) {
            this.b = b;
            this.offsets = offsets;
            this.refSize = refSize;
            this.end = end;
            this.done = new Object[offsets.length];
        }

        Object object(int index, int depth) {
            if (depth > 32) throw new IllegalArgumentException("nested too deep");
            if (++nodes > MAX_NODES) throw new IllegalArgumentException("too many objects");
            if (index < 0 || index >= offsets.length) throw new IllegalArgumentException("a reference past the list");
            Object seen = done[index];
            if (seen != null) return seen;
            Object o = decode(index, depth);
            if (o != null) done[index] = o;
            return o;
        }

        private void copy(long n) {
            copied += n;
            if (copied > 2L * b.length) throw new IllegalArgumentException("more copied than the list holds");
        }

        private Object decode(int index, int depth) {
            int at = (int) offsets[index];
            int m = b[at] & 0xFF;
            switch (m >> 4) {
                case 0xD: {
                    int[] c = count(b, at, 2L * refSize, end);
                    Map<String, Object> out = new LinkedHashMap<>();
                    for (int k = 0; k < c[0]; k++) {
                        Object key = object(ref(c[1] + k * refSize), depth + 1);
                        Object val = object(ref(c[1] + (c[0] + k) * refSize), depth + 1);
                        if (key instanceof String) out.put((String) key, val);
                    }
                    return out;
                }
                case 0xA: {
                    int[] c = count(b, at, refSize, end);
                    List<Object> out = new ArrayList<>();
                    for (int k = 0; k < c[0]; k++) out.add(object(ref(c[1] + k * refSize), depth + 1));
                    return out;
                }
                case 0x4: {
                    int[] c = count(b, at, 1, end);
                    copy(c[0]);
                    return java.util.Arrays.copyOfRange(b, c[1], c[1] + c[0]);
                }
                case 0x1: {
                    int size = 1 << (m & 0xF);
                    if (size > 16 || at + 1 + size > end) throw new IllegalArgumentException("a broken integer");
                    if (size == 16) {
                        java.math.BigInteger v = new java.math.BigInteger(java.util.Arrays.copyOfRange(b, at + 1, at + 17));
                        return v.bitLength() < 64 ? (Object) v.longValue() : v;
                    }
                    return get(b, at + 1, size);
                }
                default: {
                    Object v = scalarAt(b, at, end);
                    if (v instanceof String) copy(((String) v).length() * 2L);
                    return v;
                }
            }
        }

        private int ref(int at) {
            long r = get(b, at, refSize);
            if (r < 0 || r >= offsets.length) throw new IllegalArgumentException("a reference past the list");
            return (int) r;
        }
    }

    /**
     * {count, where its contents start} of the object at {@code at}, its contents ({@code unit} bytes per item) wholly
     * before {@code end}: a count claiming more than the data is refused before anything is allocated for it.
     */
    private static int[] count(byte[] b, int at, long unit, int end) {
        int low = b[at] & 0xF;
        long n;
        int from;
        if (low != 0xF) {
            n = low;
            from = at + 1;
        } else {
            if (at + 1 >= end) throw new IllegalArgumentException("a broken count");
            int size = 1 << (b[at + 1] & 0xF);
            if (size > 8 || at + 2 + size > end) throw new IllegalArgumentException("a broken count");
            n = get(b, at + 2, size);
            from = at + 2 + size;
        }
        if (n < 0 || n > end || from + n * unit > end) throw new IllegalArgumentException("a count past the data");
        return new int[]{(int) n, from};
    }

    private static Object scalarAt(byte[] b, int at, int end) {
        int m = b[at] & 0xFF;
        switch (m >> 4) {
            case 0x0: return m == 0x09 ? Boolean.TRUE : m == 0x08 ? Boolean.FALSE : null;
            case 0x1: {
                int size = 1 << (m & 0xF);
                if (size > 8 || at + 1 + size > end) throw new IllegalArgumentException("a broken integer");
                return get(b, at + 1, size);
            }
            case 0x2: {
                int size = 1 << (m & 0xF);
                if ((size != 4 && size != 8) || at + 1 + size > end) throw new IllegalArgumentException("a broken real");
                long bits = get(b, at + 1, size);
                return size == 4 ? (double) Float.intBitsToFloat((int) bits) : Double.longBitsToDouble(bits);
            }
            case 0x5: {
                int[] c = count(b, at, 1, end);
                return new String(b, c[1], c[0], StandardCharsets.US_ASCII);
            }
            case 0x6: {
                int[] c = count(b, at, 2, end);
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
