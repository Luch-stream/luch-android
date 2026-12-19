// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The old way of AirPlay mirroring, for a TV without HomeKit pairing that announces FairPlay (an Apple TV 3, a
 * projector's or an Android TV's AirPlay receiver such as XGIMI's), as luch-linux's session.rs {@code legacy_link}:
 * {@code /info} on its RTSP port, the raw pair-verify where it has feature 27 ({@link FairPlay.RawVerify}), FairPlay's
 * setup ({@code POST /fp-setup} m1 to m4, {@link FairPlay.Sap}) and our key wrapped for it ({@code ekey}, {@code eiv},
 * {@code et} 32 at the session's root). The RTSP stays plain; the sound goes under AES-128-CBC from {@code eiv}, the
 * frames under one AES-128-CTR keystream (fairplay.rs). Plain Java.
 */
final class AirPlayLegacy {
    /** The raw pairing of the old way (feature 27 in /info or the announcements). */
    static final int F_LEGACY_PAIRING = 27;
    /** XGIMI's RTSP port: its _airplay._tcp port (7000) is AirPlay 1's web server, which answers a bare 200 to all. */
    static final int XGIMI_RTSP = 7001;

    private AirPlayLegacy() {
    }

    /** What FairPlay's setup gave: ekey and eiv for the session's SETUP, and the key the TV decrypts with. */
    static final class Fair {
        final byte[] ekey, eiv, key;

        Fair(byte[] ekey, byte[] eiv, byte[] key) {
            this.ekey = ekey;
            this.eiv = eiv;
            this.key = key;
        }

        /** The session root's keys of the old way. */
        Map<String, Object> root() {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("ekey", ekey);
            d.put("eiv", eiv);
            d.put("et", 32L);
            return d;
        }

        /** The frames of the picture stream {@code videoId}: their header (the plain length), then AES-CTR on. */
        AirPlayMirror.Sealer pictureSealer(long videoId) {
            byte[][] k = FairPlay.videoKeys(key, videoId);
            FairPlay.Ctr ctr = new FairPlay.Ctr(k[0], k[1]);
            return (idr, time, plain) -> ctrFrame(ctr, idr, time, plain);
        }

        /** A sound packet: the RTP header, the payload's whole 16-byte blocks under AES-128-CBC from eiv. */
        byte[] audioPacket(int seq, int rtptime, byte[] payload) {
            return legacyAudioPacket(seq, rtptime, payload, key, eiv);
        }
    }

    /** A frame of the old way: its header (the plain length) and the access unit under the stream's AES-CTR. */
    static byte[] ctrFrame(FairPlay.Ctr ctr, boolean idr, long time, byte[] plain) {
        byte[] out = Hap.concat(AirPlayMirror.frameHeader(plain.length, idr, time), plain);
        ctr.apply(out, AirPlayMirror.HEADER, plain.length);
        return out;
    }

    /** As screen.rs legacy_audio_packet: payload type 96, SSRC 0, whole blocks under AES-128-CBC from {@code iv}. */
    static byte[] legacyAudioPacket(int seq, int rtptime, byte[] payload, byte[] key, byte[] iv) {
        byte[] p = Hap.concat(new byte[] {(byte) 0x80, 0x60, (byte) (seq >>> 8), (byte) seq, (byte) (rtptime >>> 24),
                (byte) (rtptime >>> 16), (byte) (rtptime >>> 8), (byte) rtptime, 0, 0, 0, 0}, payload);
        FairPlay.cbcEncrypt(key, iv, p, 12, payload.length);
        return p;
    }

    /** A connection of the old way, ready for a session. */
    static final class Link {
        final AirPlayConn rtsp;
        final byte[] secret;
        final Map<String, Object> info;
        final String how;
        final Fair fair;

        Link(AirPlayConn rtsp, byte[] secret, Map<String, Object> info, String how, Fair fair) {
            this.rtsp = rtsp;
            this.secret = secret;
            this.info = info;
            this.how = how;
            this.fair = fair;
        }
    }

    /** The port its RTSP is on: its _raop._tcp one when heard, else the announced one. */
    static int rtspPort(OtherTv tv) {
        return tv.raopPort > 0 ? tv.raopPort : tv.port;
    }

    static Link link(OtherTv tv) throws IOException {
        int port = rtspPort(tv);
        try {
            return link(tv, port);
        } catch (WebServer w) {
            // its RAOP announcement not heard: XGIMI's RTSP is on 7001
            if (port == XGIMI_RTSP) throw w;
            return link(tv, XGIMI_RTSP);
        }
    }

    /** The port answers as AirPlay 1's web server, not as RTSP. */
    static final class WebServer extends IOException {
        WebServer(int port) {
            super("its port " + port + " answers as AirPlay 1's web server, not as AirPlay's RTSP");
        }
    }

    static Link link(OtherTv tv, int port) throws IOException {
        AirPlayConn c = AirPlayConn.open(tv.address, port);
        try {
            AirPlayConn.Message r = c.request("GET", "/info", null, null, null);
            Object i = BPlist.decodeAny(r.body);
            if (!(i instanceof Map) && !r.headers.containsKey("cseq")) throw new WebServer(port);
            @SuppressWarnings("unchecked")
            Map<String, Object> info = i instanceof Map ? (Map<String, Object>) i : Collections.<String, Object>emptyMap();
            long flags = info.get("statusFlags") instanceof Number ? ((Number) info.get("statusFlags")).longValue()
                    : tv.statusFlags;
            if ((flags & OtherTv.SF_BUSY) != 0) throw new ru.toxblh.luch.Link.Failure("busy", "it is busy playing for another device");
            if ((flags & (OtherTv.SF_PASSWORD | OtherTv.SF_PIN)) != 0) {
                throw new ru.toxblh.luch.Link.Failure("not_allowed", "it asks for a code or a password, which Luch does not send the "
                        + "old (FairPlay) way yet: turn it off in its AirPlay settings");
            }
            long features = (info.get("features") instanceof Number ? ((Number) info.get("features")).longValue() : 0)
                    | tv.features;
            String how = "fairplay";
            byte[] secret = new byte[0];
            if (OtherTv.bit(features, F_LEGACY_PAIRING)) {
                byte[] s = rawPair(c);
                if (s != null) {
                    secret = s;
                    how = "fairplay+pairing";
                }
            }
            FairPlay.Sap sap = new FairPlay.Sap();
            Map<String, String> et = Collections.singletonMap("X-Apple-ET", "32");
            r = c.request("POST", "/fp-setup", et, "application/octet-stream", sap.m1());
            if (r.code() != 200) throw new IOException("it answered FairPlay's setup with " + r.code());
            byte[] m3 = sap.m3(r.body);
            r = c.request("POST", "/fp-setup", et, "application/octet-stream", m3);
            if (r.code() != 200) throw new IOException("it answered FairPlay's setup with " + r.code());
            sap.m4(r.body);
            byte[] raw = Hap.random(16);
            Fair fair = new Fair(sap.wrap(raw), Hap.random(16), FairPlay.streamKey(raw, secret));
            return new Link(c, secret, info, how, fair);
        } catch (IOException | RuntimeException e) {
            c.close();
            throw e;
        }
    }

    /** The raw pairing with a key of this session: the X25519 secret, or null when the TV takes no pair-setup. */
    private static byte[] rawPair(AirPlayConn c) throws IOException {
        byte[] seed = Hap.random(32);
        AirPlayConn.Message r = c.request("POST", "/pair-setup", null, "application/octet-stream", Hap.seedPublic(seed));
        if (r.body.length != 32 || r.code() != 200) return null;
        byte[] theirs = Arrays.copyOf(r.body, 32);
        // Apple's senders ask for the key's mixture with X-Apple-PD: 1 (doubletake), which the TV then does
        Map<String, String> h = new LinkedHashMap<>();
        h.put("X-Apple-PD", "1");
        h.put("X-Apple-ProtocolVersion", "1");
        FairPlay.RawVerify v = FairPlay.RawVerify.start(seed);
        r = c.request("POST", "/pair-verify", h, "application/octet-stream", v.m1());
        if (r.code() != 200) throw new IOException("it answered the raw pair-verify with " + r.code());
        byte[][] m3 = v.m3(r.body, theirs);
        r = c.request("POST", "/pair-verify", h, "application/octet-stream", m3[0]);
        if (r.code() != 200) throw new IOException("it answered the raw pair-verify with " + r.code());
        return m3[1];
    }
}
