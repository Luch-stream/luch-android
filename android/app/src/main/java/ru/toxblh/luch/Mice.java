// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Miracast over Infrastructure (MS-MICE)'s messages: a sink on the normal network, found as {@code _display._tcp},
 * told on TCP 7250 that a source is ready (SOURCE_READY: our name, our RTSP port, our id); STOP_PROJECTION ends it;
 * the secure way's SESSION_REQUEST, SECURITY_HANDSHAKE, PIN_CHALLENGE and PIN_RESPONSE. luchd's wfd/mice.rs; MiceTest
 * holds it to the spec's examples, as luchd's tests do. Plain Java.
 */
final class Mice {
    static final String SERVICE = "_display._tcp";
    static final int PORT = 7250;
    private static final int VERSION = 1;

    static final int SOURCE_READY = 1, STOP_PROJECTION = 2, SECURITY_HANDSHAKE = 3, SESSION_REQUEST = 4,
            PIN_CHALLENGE = 5, PIN_RESPONSE = 6;
    static final int TLV_FRIENDLY_NAME = 0, TLV_RTSP_PORT = 2, TLV_SOURCE_ID = 3, TLV_SECURITY_TOKEN = 4,
            TLV_SECURITY_OPTIONS = 5, TLV_PIN_CHALLENGE = 6, TLV_PIN_RESPONSE_REASON = 7;
    /** Security options: DTLS stream encryption, and the sink showing a PIN (which needs the first). */
    static final int OPT_DTLS = 1, OPT_PIN = 2;
    static final int PIN_ACCEPTED = 0, PIN_WRONG = 1;
    /** The sink shows a PIN of this many digits (MS-MICE 3.1.5.4). */
    static final int PIN_DIGITS = 8;
    /** A friendly name is at most this many UTF-16 units (520 bytes). */
    private static final int NAME_UNITS = 260;

    private Mice() {
    }

    /** One MICE message: a command and its TLVs. */
    static final class Msg {
        final int command;
        final List<Object[]> tlvs = new ArrayList<>();

        Msg(int command) {
            this.command = command;
        }

        Msg tlv(int type, byte[] value) {
            tlvs.add(new Object[] {type, value});
            return this;
        }

        byte[] tlv(int type) {
            for (Object[] t : tlvs) if ((Integer) t[0] == type) return (byte[]) t[1];
            return null;
        }

        /** Each TLV: type, length (2 bytes), value; all big-endian (MS-MICE 2.2). */
        byte[] tlvBytes() {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            for (Object[] t : tlvs) {
                byte[] v = (byte[]) t[1];
                b.write((Integer) t[0]);
                b.write(v.length >> 8);
                b.write(v.length);
                b.write(v, 0, v.length);
            }
            return b.toByteArray();
        }

        byte[] toBytes() {
            return frame(command, tlvBytes());
        }
    }

    /** Size (2 bytes, the whole message), version, command, then the payload. */
    static byte[] frame(int command, byte[] payload) {
        byte[] b = new byte[4 + payload.length];
        b[0] = (byte) (b.length >> 8);
        b[1] = (byte) b.length;
        b[2] = VERSION;
        b[3] = (byte) command;
        System.arraycopy(payload, 0, b, 4, payload.length);
        return b;
    }

    /** The whole message length at the start of {@code b}, 0 until 4 bytes are in; an IOException for a broken one. */
    static int frameLength(byte[] b, int len) throws IOException {
        if (len < 4) return 0;
        int size = ((b[0] & 0xff) << 8) | (b[1] & 0xff);
        if (size < 4) throw new IOException("a MICE message of " + size + " bytes");
        if ((b[2] & 0xff) != VERSION && len >= 3) throw new IOException("MICE version " + (b[2] & 0xff));
        return size;
    }

    static List<Object[]> parseTlvs(byte[] p, int off, int len) throws IOException {
        List<Object[]> out = new ArrayList<>();
        int at = off;
        while (at < off + len) {
            if (at + 3 > off + len) throw new IOException("a MICE TLV cut short");
            int l = ((p[at + 1] & 0xff) << 8) | (p[at + 2] & 0xff);
            if (at + 3 + l > off + len) throw new IOException("a MICE TLV longer than its message");
            out.add(new Object[] {p[at] & 0xff, Arrays.copyOfRange(p, at + 3, at + 3 + l)});
            at += 3 + l;
        }
        return out;
    }

    /** The first whole message of {@code b}, or null until one is in. */
    static Msg parse(byte[] b, int len) throws IOException {
        int size = frameLength(b, len);
        if (size == 0 || len < size) return null;
        Msg m = new Msg(b[3] & 0xff);
        m.tlvs.addAll(parseTlvs(b, 4, size - 4));
        return m;
    }

    /** A name in UTF-16, little-endian as in the spec's example, cut to what the TLV holds. */
    static byte[] utf16(String name) {
        char[] c = name.toCharArray();
        int n = Math.min(c.length, NAME_UNITS);
        byte[] b = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            b[2 * i] = (byte) c[i];
            b[2 * i + 1] = (byte) (c[i] >> 8);
        }
        return b;
    }

    static String fromUtf16(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i + 1 < b.length; i += 2) {
            char c = (char) ((b[i] & 0xff) | (b[i + 1] & 0xff) << 8);
            if (c != 0xfeff) s.append(c);
        }
        return s.toString();
    }

    private static byte[] port(int p) {
        return new byte[] {(byte) (p >> 8), (byte) p};
    }

    static Msg sourceReady(String name, int rtspPort, byte[] id) {
        return new Msg(SOURCE_READY).tlv(TLV_FRIENDLY_NAME, utf16(name)).tlv(TLV_RTSP_PORT, port(rtspPort))
                .tlv(TLV_SOURCE_ID, id.clone());
    }

    static Msg stopProjection(String name, byte[] id) {
        return new Msg(STOP_PROJECTION).tlv(TLV_FRIENDLY_NAME, utf16(name)).tlv(TLV_SOURCE_ID, id.clone());
    }

    static Msg sessionRequest(String name, byte[] id, int options) {
        return new Msg(SESSION_REQUEST).tlv(TLV_SECURITY_OPTIONS, new byte[] {(byte) options})
                .tlv(TLV_FRIENDLY_NAME, utf16(name)).tlv(TLV_SOURCE_ID, id.clone());
    }

    static Msg securityHandshake(byte[] token, byte[] id) {
        return new Msg(SECURITY_HANDSHAKE).tlv(TLV_SECURITY_TOKEN, token.clone()).tlv(TLV_SOURCE_ID, id.clone());
    }

    static Msg pinChallenge(byte[] hash, byte[] id) {
        return new Msg(PIN_CHALLENGE).tlv(TLV_PIN_CHALLENGE, hash.clone()).tlv(TLV_SOURCE_ID, id.clone());
    }

    /** The PIN as ASCII, then the sender's address in binary, through SHA-256 (MS-MICE 3.1.5.6.1). */
    static byte[] pinHash(String pin, InetAddress sender) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            d.update(pin.getBytes(StandardCharsets.US_ASCII));
            d.update(sender.getAddress());
            return d.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The 8 digits of a typed PIN (spaces and dashes allowed), or null. */
    static String cleanPin(String typed) {
        StringBuilder s = new StringBuilder();
        for (char c : typed.toCharArray()) if (c != ' ' && c != '-') s.append(c);
        if (s.length() != PIN_DIGITS) return null;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) < '0' || s.charAt(i) > '9') return null;
        return s.toString();
    }
}
