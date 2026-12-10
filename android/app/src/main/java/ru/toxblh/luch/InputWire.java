// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * The input state of one mirroring session and its datagrams (PROTOCOL.md, section 4i). The records carry state, not
 * events: every contact down now, running totals of relative motion and wheel, the gamepads as they are; only keys go as
 * numbered events, repeated for a while. So a lost datagram loses nothing but an in-between position. The UI thread
 * changes the state, the sending thread encodes it; both under this object's lock. No Android classes: tested on the JVM.
 * With a sender that asked for sealed input ({@code "sealed":true} in its grant) the records go sealed (version 1).
 */
final class InputWire {
    static final int KIND = 3, VERSION = 0, VERSION_SEALED = 1, HEADER = 20, MAX_DATAGRAM = 1400;
    /** The first byte of a sealed datagram's nonce: high bit receiver → sender, low bits input (kind 3). */
    static final int NONCE_KIND = 0x83;
    static final int T_TOUCH = 1, T_POINTER = 2, T_KEYS = 3, T_GAMEPAD = 4, T_PEN = 5;
    /** Record 5's "valid" bits. */
    static final int PEN_TILT = 1, PEN_ROTATION = 2, PEN_DISTANCE = 4, PEN_BUTTONS = 8;
    /** Record 5's buttons. */
    static final int PEN_BARREL = 1, PEN_BARREL2 = 2, PEN_SQUEEZE = 4, PEN_DOUBLE_TAP = 8;
    static final int TOOL_FINGER = 1, TOOL_STYLUS = 2, TOOL_ERASER = 3, TOOL_BUTTON = 0x40, TOOL_HOVER = 0x80;
    static final int MAX_CONTACTS = 16, MAX_PADS = 4;
    /** Pointer buttons, as in the record. */
    static final int LEFT = 1, RIGHT = 2, MIDDLE = 4, BACK = 8, FORWARD = 16;
    /** How long a key event is repeated, and how many are kept at most. */
    static final long KEY_REPEAT_MS = 300;
    static final int MAX_KEY_EVENTS = 32, MAX_HELD = 16;

    /** One contact on the screen, in picture coordinates 0…65535; a stylus's or eraser's may carry its details. */
    static final class Contact {
        final int id, tool, x, y, pressure;
        /** Record 5's details of a pen, or null. */
        final Pen pen;

        Contact(int id, int tool, int x, int y, int pressure) {
            this(id, tool, x, y, pressure, null);
        }

        Contact(int id, int tool, int x, int y, int pressure, Pen pen) {
            this.id = id & 15;
            this.tool = tool & 0xff;
            this.x = clamp16(x);
            this.y = clamp16(y);
            this.pressure = clamp16(pressure);
            this.pen = pen;
        }
    }

    /** What record 5 adds to a pen's contact (PROTOCOL.md 4i): only what {@code valid} says was measured. */
    static final class Pen {
        final int valid, tiltX, tiltY, rotation, distance, buttons;

        /** Tilt in hundredths of a degree (−9000…9000), rotation 0…35999, distance 0…65535, buttons as PEN_*. */
        Pen(int valid, int tiltX, int tiltY, int rotation, int distance, int buttons) {
            this.valid = valid & 15;
            this.tiltX = Math.max(-9000, Math.min(9000, tiltX));
            this.tiltY = Math.max(-9000, Math.min(9000, tiltY));
            this.rotation = ((rotation % 36000) + 36000) % 36000;   // Math.floorMod is Android 7+
            this.distance = clamp16(distance);
            this.buttons = buttons & 0xff;
        }
    }

    /**
     * Android's stylus tilt (AXIS_TILT, 0 upright … π/2 flat) and orientation (AXIS_ORIENTATION, 0 the pen pointing up,
     * π/2 right) as record 5's tilt x / tilt y: the angle towards +x (right) / +y (down) of the pen's top from the
     * screen's normal, in hundredths of a degree. The convention Chromium uses for PointerEvent tiltX/tiltY on Android.
     */
    static int[] tilt(double tiltRad, double orientationRad) {
        double s = Math.sin(tiltRad), c = Math.max(0, Math.cos(tiltRad));
        double sx = -Math.sin(orientationRad) * s, sy = Math.cos(orientationRad) * s;
        // Rounding noise (sin π ≈ 1e-16) would make a pen lying flat lean sideways at 90°.
        if (Math.abs(sx) < 1e-9) sx = 0;
        if (Math.abs(sy) < 1e-9) sy = 0;
        if (c < 1e-9) c = 0;
        double x = Math.toDegrees(Math.atan2(sx, c));
        double y = Math.toDegrees(Math.atan2(sy, c));
        return new int[] {(int) Math.round(x * 100), (int) Math.round(y * 100)};
    }

    /** One gamepad as it is now. */
    static final class Pad {
        boolean connected;
        int buttons;
        short lx, ly, rx, ry;
        int lt, rt;
        /** When it was unplugged: the record says so for a while, then it is forgotten. */
        long goneAt;

        boolean neutral() {
            return buttons == 0 && Math.abs(lx) < 2048 && Math.abs(ly) < 2048 && Math.abs(rx) < 2048 && Math.abs(ry) < 2048
                    && lt < 2048 && rt < 2048;
        }
    }

    private static final class KeyEvent {
        final int number, code;
        final boolean down;
        final long at;

        KeyEvent(int number, int code, boolean down, long at) {
            this.number = number;
            this.code = code;
            this.down = down;
            this.at = at;
        }
    }

    private final long token;
    /** Sealed input (version 1) under the session's media key, or null: version 0 in the clear. */
    private final MediaCrypt crypt;
    private int seq;
    private int changedUs;

    private boolean touchUsed;
    private List<Contact> contacts = new ArrayList<>();
    /** Whether {@link #contacts} has gone out in a datagram; a state held back to go before it, or null. */
    private boolean contactsSent = true;
    private List<Contact> heldBack;

    private boolean pointerUsed, absValid, smooth;
    private int buttons, x, y;
    /** Running totals; the fractions are kept until they make a whole unit. */
    private int relX, relY, wheelY, wheelX;
    private double relXf, relYf, wheelYf, wheelXf;

    private boolean keysUsed;
    private int nextKey;
    private final ArrayDeque<KeyEvent> keyEvents = new ArrayDeque<>();
    private final LinkedHashSet<Integer> held = new LinkedHashSet<>();

    private final Pad[] pads = new Pad[MAX_PADS];

    InputWire(long token) {
        this(token, null);
    }

    InputWire(long token, MediaCrypt crypt) {
        this.token = token;
        this.crypt = crypt;
    }

    long token() {
        return token;
    }

    boolean sealed() {
        return crypt != null;
    }

    /** "0123456789abcdef" from the grant; 0 for anything else. */
    static long parseToken(String hex) {
        if (hex == null || hex.length() != 16) return 0;
        try {
            return new java.math.BigInteger(hex, 16).longValue();   // Long.parseUnsignedLong is Android 8+
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static int clamp16(long v) {
        return (int) Math.max(0, Math.min(65535, v));
    }

    /** A position across the picture, 0…1, as the record's 0…65535. */
    static int norm(float f) {
        return clamp16(Math.round(f * 65535f));
    }

    private void touched(int us) {
        changedUs = us;
    }

    // ---- what the UI thread changes ---------------------------------------------------------------------------

    synchronized void setContacts(List<Contact> now, int us) {
        touchUsed = true;
        List<Contact> next = new ArrayList<>(now.subList(0, Math.min(now.size(), MAX_CONTACTS)));
        // A contact that comes and goes before a datagram took it (a quick tap while the last one was being sealed
        // and sent) would never reach the sender: the state with it goes first, the newer one right after.
        if (!contactsSent && unsentGoes(contacts, next) && heldBack == null) heldBack = contacts;
        contacts = next;
        contactsSent = false;
        touched(us);
    }

    /** Whether a contact of {@code before} is missing from {@code after}. */
    private static boolean unsentGoes(List<Contact> before, List<Contact> after) {
        outer:
        for (Contact b : before) {
            for (Contact a : after) if (a.id == b.id) continue outer;
            return true;
        }
        return false;
    }

    /** Whether a state is waiting behind the one about to go (heldBack): the sender sends again at once. */
    synchronized boolean pending() {
        return heldBack != null;
    }

    synchronized void setButtons(int b, int us) {
        pointerUsed = true;
        buttons = b & 0x1f;
        touched(us);
    }

    synchronized int buttons() {
        return buttons;
    }

    synchronized void moveTo(float nx, float ny, int us) {
        pointerUsed = true;
        absValid = true;
        x = norm(nx);
        y = norm(ny);
        touched(us);
    }

    /** Relative motion in logical pixels of the sender's area (the record counts 1/16 of one). */
    synchronized void moveBy(double dx, double dy, int us) {
        pointerUsed = true;
        relXf += dx * 16;
        relYf += dy * 16;
        int ix = (int) relXf, iy = (int) relYf;
        relX += ix;
        relY += iy;
        relXf -= ix;
        relYf -= iy;
        touched(us);
    }

    /** Wheel motion, 120 per notch, positive down / right; {@code smooth} for a touchpad's two fingers. */
    synchronized void wheel(double dy, double dx, boolean smooth, int us) {
        pointerUsed = true;
        this.smooth = smooth;
        wheelYf += dy;
        wheelXf += dx;
        int iy = (int) wheelYf, ix = (int) wheelXf;
        wheelY += iy;
        wheelX += ix;
        wheelYf -= iy;
        wheelXf -= ix;
        touched(us);
    }

    /** A key went down or up (an evdev code); repeats of a held key are the sender's business, not ours. */
    synchronized void key(int code, boolean down, long nowMs, int us) {
        if (code <= 0 || code > 0x2ff) return;
        if (down == held.contains(code)) return;
        keysUsed = true;
        if (down) {
            if (held.size() >= MAX_HELD) return;
            held.add(code);
        } else {
            held.remove(code);
        }
        keyEvents.addLast(new KeyEvent(nextKey, code, down, nowMs));
        nextKey = (nextKey + 1) & 0xffff;
        while (keyEvents.size() > MAX_KEY_EVENTS) keyEvents.removeFirst();
        touched(us);
    }

    synchronized void pad(int index, Pad p, long nowMs, int us) {
        if (index < 0 || index >= MAX_PADS) return;
        Pad c = new Pad();
        c.connected = p.connected;
        c.buttons = p.buttons;
        c.lx = p.lx;
        c.ly = p.ly;
        c.rx = p.rx;
        c.ry = p.ry;
        c.lt = clamp16(p.lt);
        c.rt = clamp16(p.rt);
        Pad was = pads[index];
        c.goneAt = c.connected ? 0 : was != null && !was.connected ? was.goneAt : nowMs;
        pads[index] = c;
        touched(us);
    }

    /** Everything let go: the screen is leaving, or control was taken back. */
    synchronized void releaseAll(long nowMs, int us) {
        if (!contacts.isEmpty()) contacts = new ArrayList<>();
        buttons = 0;
        for (Integer k : new ArrayList<>(held)) key(k, false, nowMs, us);
        for (Pad p : pads) {
            if (p == null) continue;
            p.buttons = 0;
            p.lx = p.ly = p.rx = p.ry = 0;
            p.lt = p.rt = 0;
        }
        touched(us);
    }

    /** Anything held or moving: the state is sent again every 50 ms while this is so. */
    synchronized boolean active(long nowMs) {
        if (!contacts.isEmpty() || buttons != 0 || !held.isEmpty()) return true;
        KeyEvent last = keyEvents.peekLast();
        if (last != null && nowMs - last.at < KEY_REPEAT_MS) return true;
        for (Pad p : pads) if (p != null && (!p.connected || !p.neutral())) return true;
        return false;
    }

    // ---- the datagram -----------------------------------------------------------------------------------------

    /** The next datagram, with every record of a device used in this session. */
    synchronized byte[] encode(long nowMs) {
        ByteBuffer b = ByteBuffer.allocate(MAX_DATAGRAM).order(ByteOrder.BIG_ENDIAN);
        int number = seq++;
        b.put((byte) KIND).put((byte) (crypt != null ? VERSION_SEALED : VERSION)).putShort((short) 0).putInt(number)
                .putInt(changedUs).putLong(token);
        if (touchUsed) {
            List<Contact> contacts = heldBack != null ? heldBack : this.contacts;
            if (heldBack != null) heldBack = null;
            else contactsSent = true;
            b.put((byte) T_TOUCH).put((byte) (1 + contacts.size() * 8)).put((byte) contacts.size());
            int pens = 0;
            for (Contact c : contacts) {
                b.put((byte) c.id).put((byte) c.tool).putShort((short) c.x).putShort((short) c.y).putShort((short) c.pressure);
                if (c.pen != null) pens++;
            }
            if (pens > 0) {
                b.put((byte) T_PEN).put((byte) (1 + pens * 11)).put((byte) pens);
                for (Contact c : contacts) {
                    Pen p = c.pen;
                    if (p == null) continue;
                    b.put((byte) c.id).put((byte) p.valid).putShort((short) p.tiltX).putShort((short) p.tiltY)
                            .putShort((short) p.rotation).putShort((short) p.distance).put((byte) p.buttons);
                }
            }
        }
        if (pointerUsed) {
            b.put((byte) T_POINTER).put((byte) 22).put((byte) buttons).put((byte) ((absValid ? 1 : 0) | (smooth ? 2 : 0)))
                    .putShort((short) x).putShort((short) y).putInt(relX).putInt(relY).putInt(wheelY).putInt(wheelX);
        }
        if (keysUsed) {
            for (Iterator<KeyEvent> it = keyEvents.iterator(); it.hasNext(); ) {
                if (nowMs - it.next().at >= KEY_REPEAT_MS) it.remove();
            }
            int n = keyEvents.size();
            int first = n == 0 ? nextKey : keyEvents.peekFirst().number;
            b.put((byte) T_KEYS).put((byte) (3 + n * 3 + 1 + held.size() * 2)).putShort((short) first).put((byte) n);
            for (KeyEvent e : keyEvents) b.putShort((short) e.code).put((byte) (e.down ? 1 : 0));
            b.put((byte) held.size());
            for (int code : held) b.putShort((short) code);
        }
        for (int i = 0; i < MAX_PADS; i++) {
            Pad p = pads[i];
            if (p != null && !p.connected && nowMs - p.goneAt >= KEY_REPEAT_MS) pads[i] = p = null;
            if (p == null) continue;
            b.put((byte) T_GAMEPAD).put((byte) 18).put((byte) i).put((byte) (p.connected ? 1 : 0)).putInt(p.buttons)
                    .putShort(p.lx).putShort(p.ly).putShort(p.rx).putShort(p.ry)
                    .putShort((short) p.lt).putShort((short) p.rt);
        }
        byte[] out = new byte[b.position()];
        System.arraycopy(b.array(), 0, out, 0, out.length);
        if (crypt == null || out.length == HEADER) return out;   // nothing used yet: nothing to seal or send
        return seal(crypt, out);
    }

    /**
     * Version 1 (PROTOCOL.md 4i, sealed input): the 20-byte header as it is, then the records sealed with AES-128-GCM
     * under the session's media key, the 16-byte tag at the end. Nonce {@code 0x83 | 0 0 0 | sequence | 0 0 0 0}, the
     * header the associated data. Null when sealing fails (the datagram is then not sent).
     */
    static byte[] seal(MediaCrypt crypt, byte[] plain) {
        byte[] header = java.util.Arrays.copyOf(plain, HEADER);
        long number = ByteBuffer.wrap(plain, 4, 4).getInt() & 0xffffffffL;
        try {
            byte[] sealed = crypt.seal(NONCE_KIND, number, header,
                    java.util.Arrays.copyOfRange(plain, HEADER, plain.length));
            byte[] out = java.util.Arrays.copyOf(header, HEADER + sealed.length);
            System.arraycopy(sealed, 0, out, HEADER, sealed.length);
            return out;
        } catch (java.security.GeneralSecurityException e) {
            return null;
        }
    }

    // ---- the sender's side: reading a datagram -------------------------------------------------------------------

    /** A datagram that is not taken: not input, cut short, not sealed where it must be, not opening. */
    static final class Bad extends Exception {
        Bad(String why) {
            super(why);
        }
    }

    /** One datagram as read: the header and its records in order (Touch, Pointer, Keys; pads and pens are skipped). */
    static final class Packet {
        final long seq;
        final long timeUs;
        final long token;
        final List<Object> records;

        Packet(long seq, long timeUs, long token, List<Object> records) {
            this.seq = seq;
            this.timeUs = timeUs;
            this.token = token;
            this.records = records;
        }
    }

    /** Record 1: every contact down now. */
    static final class Touch {
        final List<Contact> contacts;

        Touch(List<Contact> contacts) {
            this.contacts = contacts;
        }
    }

    /** Record 2 as it came. */
    static final class Pointer {
        final int buttons;
        final boolean absValid, smooth;
        final int x, y, relX, relY, wheelY, wheelX;

        Pointer(int buttons, boolean absValid, boolean smooth, int x, int y, int relX, int relY, int wheelY, int wheelX) {
            this.buttons = buttons;
            this.absValid = absValid;
            this.smooth = smooth;
            this.x = x;
            this.y = y;
            this.relX = relX;
            this.relY = relY;
            this.wheelY = wheelY;
            this.wheelX = wheelX;
        }
    }

    /** Record 3: numbered key events (the first's number, then one by one) and the keys held now. */
    static final class Keys {
        final int first;
        final int[] codes;
        final boolean[] down;
        final int[] held;

        Keys(int first, int[] codes, boolean[] down, int[] held) {
            this.first = first;
            this.codes = codes;
            this.down = down;
            this.held = held;
        }
    }

    /** {@code a} comes after {@code b} (u32, wrap-around). */
    static boolean newer(long a, long b) {
        long d = (a - b) & 0xffffffffL;
        return d != 0 && d < 1L << 31;
    }

    /** {@code a} comes after {@code b} (u16, wrap-around). */
    static boolean newer16(int a, int b) {
        int d = (a - b) & 0xffff;
        return d != 0 && d < 1 << 15;
    }

    /**
     * Reads a datagram as the sender takes it (PROTOCOL.md 4i). {@code seal}: the session's media key when the grant
     * said {@code "sealed":true}; a version-0 datagram is then refused (no downgrade), and a version-1 one must open.
     * Unknown record types are skipped; a record cut short refuses the whole datagram.
     */
    static Packet parse(byte[] buf, int len, MediaCrypt seal) throws Bad {
        if (len < HEADER) throw new Bad("short");
        if ((buf[0] & 0xff) != KIND) throw new Bad("not input");
        byte[] body;
        int version = buf[1] & 0xff;
        if (version == VERSION) {
            if (seal != null) throw new Bad("in the clear where sealed input was granted");
            body = java.util.Arrays.copyOfRange(buf, HEADER, len);
        } else if (version == VERSION_SEALED) {
            if (seal == null) throw new Bad("sealed, without a key");
            byte[] header = java.util.Arrays.copyOf(buf, HEADER);
            byte[] sealed = java.util.Arrays.copyOfRange(buf, HEADER, len);
            long number = ByteBuffer.wrap(buf, 4, 4).getInt() & 0xffffffffL;
            int n = seal.open(NONCE_KIND, number, header, sealed, 0, sealed.length);
            if (n < 0) throw new Bad("does not open");
            body = java.util.Arrays.copyOf(sealed, n);
        } else {
            throw new Bad("unknown version " + version);
        }
        ByteBuffer h = ByteBuffer.wrap(buf, 0, HEADER).order(ByteOrder.BIG_ENDIAN);
        long seq = h.getInt(4) & 0xffffffffL, time = h.getInt(8) & 0xffffffffL, token = h.getLong(12);
        ByteBuffer r = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN);
        List<Object> records = new ArrayList<>();
        try {
            while (r.hasRemaining()) {
                int type = r.get() & 0xff;
                if (!r.hasRemaining()) throw new Bad("bad record");
                int n = r.get() & 0xff;
                if (r.remaining() < n) throw new Bad("record cut short");
                ByteBuffer rec = ByteBuffer.wrap(body, r.position(), n).slice().order(ByteOrder.BIG_ENDIAN);
                r.position(r.position() + n);
                switch (type) {
                    case T_TOUCH: {
                        int count = rec.get() & 0xff;
                        List<Contact> cs = new ArrayList<>(count);
                        for (int i = 0; i < count; i++) {
                            int id = rec.get() & 0xff, tool = rec.get() & 0xff;
                            int kind = tool & 0x3f;
                            if (kind < TOOL_FINGER || kind > TOOL_ERASER) throw new Bad("unknown tool " + tool);
                            int x = rec.getShort() & 0xffff, y = rec.getShort() & 0xffff, p = rec.getShort() & 0xffff;
                            cs.add(new Contact(id, tool, x, y, p));
                        }
                        records.add(new Touch(cs));
                        break;
                    }
                    case T_POINTER: {
                        int buttons = rec.get() & 0xff, flags = rec.get() & 0xff;
                        int x = rec.getShort() & 0xffff, y = rec.getShort() & 0xffff;
                        records.add(new Pointer(buttons, (flags & 1) != 0, (flags & 2) != 0, x, y, rec.getInt(),
                                rec.getInt(), rec.getInt(), rec.getInt()));
                        break;
                    }
                    case T_KEYS: {
                        int first = rec.getShort() & 0xffff, count = rec.get() & 0xff;
                        int[] codes = new int[count];
                        boolean[] down = new boolean[count];
                        for (int i = 0; i < count; i++) {
                            codes[i] = rec.getShort() & 0xffff;
                            down[i] = rec.get() != 0;
                        }
                        int[] held = new int[rec.get() & 0xff];
                        for (int i = 0; i < held.length; i++) held[i] = rec.getShort() & 0xffff;
                        records.add(new Keys(first, codes, down, held));
                        break;
                    }
                    case T_GAMEPAD:
                        if (n < 18) throw new Bad("record cut short");   // read, but nothing on a phone takes it
                        break;
                    case T_PEN:
                        if (n < 1 || n < 1 + (rec.get(0) & 0xff) * 11) throw new Bad("record cut short");
                        break;
                    default:
                        break;   // unknown types are skipped
                }
            }
        } catch (java.nio.BufferUnderflowException cut) {
            throw new Bad("record cut short");
        }
        return new Packet(seq, time, token, records);
    }
}
