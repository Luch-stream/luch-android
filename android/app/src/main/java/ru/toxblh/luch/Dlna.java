// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * DLNA / UPnP AV renderers: found by SSDP (an M-SEARCH for {@code MediaRenderer:1}, then the description at its
 * LOCATION), driven over SOAP: AVTransport's SetAVTransportURI (with DIDL-Lite saying what it is) and Play, polled
 * with GetTransportInfo and GetPositionInfo; RenderingControl's GetVolume and GetMute for its levels. As luch-linux's
 * tv/ssdp.rs and tv/dlna.rs. Plain Java.
 */
final class Dlna {
    static final String AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:";
    static final String RENDERING = "urn:schemas-upnp-org:service:RenderingControl:";
    static final String CONNECTION_MANAGER = "urn:schemas-upnp-org:service:ConnectionManager:";
    static final String RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1";
    static final String SSDP_HOST = "239.255.255.250";
    static final int SSDP_PORT = 1900;
    /** DLNA's flags for a file served whole or by ranges (seekable by bytes, streaming), and for a photo. */
    static final String DLNA_STREAM = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000";
    static final String DLNA_PHOTO = ShareServer.DLNA_PHOTO;
    /** A converted playlist (PROTOCOL.md 4b): made by the phone, no byte seeks. */
    static final String DLNA_PLAYLIST = "DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000";
    private static final int MAX_DESCRIPTION = 256 * 1024;

    private Dlna() {
    }

    // ---- SSDP ----

    /** The M-SEARCH that asks renderers to answer, within {@code mx} s. */
    static String mSearch(int mx) {
        return "M-SEARCH * HTTP/1.1\r\nHOST: " + SSDP_HOST + ":" + SSDP_PORT + "\r\nMAN: \"ssdp:discover\"\r\nMX: " + mx
                + "\r\nST: " + RENDERER + "\r\nUSER-AGENT: Android/1 UPnP/1.1 Luch/1\r\n\r\n";
    }

    /**
     * An SSDP answer or NOTIFY's headers, names in lower case; null for anything else (an M-SEARCH of another device,
     * a byebye has no location and is still returned: its {@code nts} says so).
     */
    static Map<String, String> parse(String msg) {
        String[] lines = msg.split("\r?\n");
        if (lines.length == 0) return null;
        String first = lines[0].toUpperCase(Locale.ROOT);
        if (!first.startsWith("HTTP/1.1 200") && !first.startsWith("NOTIFY ")) return null;
        Map<String, String> h = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) h.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT), lines[i].substring(colon + 1).trim());
        }
        return h;
    }

    /** The renderer described at {@code location}, null when it is none; IOException when it cannot be fetched. */
    static OtherTv describe(String location, int timeoutMs) throws IOException {
        HttpURLConnection c = OtherTvs.open(location);
        try {
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            if (c.getResponseCode() / 100 != 2) throw new IOException(location + ": HTTP " + c.getResponseCode());
            return OtherTv.dlna(location, new String(readCapped(c.getInputStream(), MAX_DESCRIPTION), StandardCharsets.UTF_8));
        } finally {
            c.disconnect();
        }
    }

    // ---- SOAP ----

    /** The SOAP request for {@code action} of service type {@code type}, as UDA 1.1 section 3.2.1 spells it. */
    static String envelope(String type, String action, String... args) {
        StringBuilder a = new StringBuilder();
        for (int i = 0; i + 1 < args.length; i += 2) {
            a.append('<').append(args[i]).append('>').append(TvXml.escape(args[i + 1])).append("</").append(args[i]).append('>');
        }
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\r\n<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:" + action + " xmlns:u=\"" + type
                + "\">" + a + "</u:" + action + "></s:Body></s:Envelope>\r\n";
    }

    /** Calls {@code action}; the answer's body, or an IOException with the UPnP error. */
    static String call(String url, String type, int timeoutMs, String action, String... args) throws IOException {
        HttpURLConnection c = OtherTvs.open(url);
        try {
            c.setConnectTimeout(Math.min(timeoutMs, 5000));   // a TV that is there takes a connection at once
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            c.setRequestProperty("SOAPAction", "\"" + type + "#" + action + "\"");
            byte[] body = envelope(type, action, args).getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream o = c.getOutputStream()) {
                o.write(body);
            }
            int code = c.getResponseCode();
            InputStream in = code / 100 == 2 ? c.getInputStream() : c.getErrorStream();
            String answer = in == null ? "" : new String(readCapped(in, MAX_DESCRIPTION), StandardCharsets.UTF_8);
            if (code / 100 == 2) return answer;
            String err = TvXml.text(answer, "errorCode"), what = TvXml.text(answer, "errorDescription");
            throw new IOException(action + ": " + (err == null ? "HTTP " + code : "UPnP error " + err
                    + (what == null ? "" : " (" + what + ")")));
        } finally {
            c.disconnect();
        }
    }

    private static byte[] readCapped(InputStream in, int max) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = i.read(b)) > 0; ) {
                o.write(b, 0, n);
                if (o.size() > max) throw new IOException("too long");
            }
            return o.toByteArray();
        }
    }

    /** The DIDL-Lite of {@code item} for SetAVTransportURI: its title, class, and the protocolInfo TVs check. */
    static String didl(OtherLink.Item item) {
        String mime = item.mime.isEmpty() ? (item.photo ? "image/jpeg" : "video/mp4") : item.mime;
        String cls = item.photo ? "object.item.imageItem.photo"
                : mime.startsWith("audio/") ? "object.item.audioItem.musicTrack" : "object.item.videoItem";
        // a photo made to fit (PhotoFit: at most 3840x2160) is a JPEG_LRG; the HTTP answer says the same words
        String features = item.photo ? PhotoFit.features(item.fitted ? PhotoFit.FIT_PROFILE : null)
                : item.playlist ? DLNA_PLAYLIST : DLNA_STREAM;
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" "
                + "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" xmlns:dlna=\"urn:schemas-dlna-org:metadata-1-0/\">"
                + "<item id=\"luch\" parentID=\"0\" restricted=\"1\"><dc:title>" + TvXml.escape(item.title.isEmpty() ? "Luch" : item.title)
                + "</dc:title><upnp:class>" + cls + "</upnp:class><res protocolInfo=\"http-get:*:" + TvXml.escape(mime) + ":"
                + features + "\">" + TvXml.escape(item.url) + "</res></item></DIDL-Lite>";
    }

    /** "1:02:03.5" in seconds; -1 when it is not a time ("NOT_IMPLEMENTED"). */
    static double seconds(String hms) {
        if (hms == null) return -1;
        String[] p = hms.trim().split(":");
        if (p.length != 3) return -1;
        try {
            return Integer.parseInt(p[0]) * 3600 + Integer.parseInt(p[1]) * 60 + Double.parseDouble(p[2]);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Seconds as "H:MM:SS". */
    static String hms(double s) {
        long t = Math.max(0, Math.round(s));
        return String.format(Locale.ROOT, "%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60);
    }

    /**
     * What a renderer says it plays: its ConnectionManager's GetProtocolInfo {@code Sink}, one protocolInfo each
     * ("http-get:*:video/mp4:DLNA.ORG_PN=..."); empty when it has no ConnectionManager or does not answer.
     */
    static java.util.List<String> sink(OtherTv tv, int ms) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (tv.connectionManager == null) return out;
        try {
            String a = TvXml.text(call(tv.connectionManager, tv.connectionManagerType, ms, "GetProtocolInfo"), "Sink");
            if (a == null) return out;
            for (String p : TvXml.unescape(a).split(",")) if (!p.trim().isEmpty()) out.add(p.trim());
        } catch (IOException e) {
            // none said: taken as listing nothing
        }
        return out;
    }

    /** A renderer's GetVolume and GetMute answers ({@code CurrentVolume}, {@code CurrentMute}), both within {@code ms}. */
    static String[] volume(OtherTv tv, int ms) throws IOException {
        if (tv.rendering == null) throw new IOException("no RenderingControl");
        long until = System.nanoTime() / 1_000_000 + ms;
        String v = call(tv.rendering, tv.renderingType, ms, "GetVolume", "InstanceID", "0", "Channel", "Master");
        String muted;
        try {
            int left = (int) Math.max(1, until - System.nanoTime() / 1_000_000);
            muted = TvXml.text(call(tv.rendering, tv.renderingType, left, "GetMute", "InstanceID", "0", "Channel", "Master"),
                    "CurrentMute");
        } catch (IOException noMute) {
            muted = null;   // some renderers have no mute: the volume alone
        }
        return new String[]{TvXml.text(v, "CurrentVolume"), muted};
    }

    /** A renderer, as OtherLink drives it. */
    static final class Player implements OtherLink.Player {
        /** How long a renderer may take to start playing what it was given before it counts as refused. */
        static final long START_WITHIN_MS = 30_000;
        /** How long a Play answered 701 (the TV still taking the link) is asked again. */
        static final long PLAY_WITHIN_MS = 5000;
        private static final int TIMEOUT_MS = 5000;
        /**
         * How long a new link and its Play may take, as luchd's dlna.rs: a TV may fetch the link before it answers;
         * Play of a live stream may be answered only once the TV has buffered enough of it.
         */
        private static final int LINK_ANSWER_MS = 20_000, LIVE_PLAY_MS = 30_000;
        private final OtherTv tv;
        private volatile String uri;
        private volatile boolean photo;
        /** The last show's link was taken (SetAVTransportURI answered). */
        private volatile boolean linkSet;
        private boolean played;
        private long shownAt;
        private double pos = -1, dur;

        Player(OtherTv tv) {
            this.tv = tv;
        }

        private String av(String action, String... args) throws IOException {
            return av(TIMEOUT_MS, action, args);
        }

        private String av(int withinMs, String action, String... args) throws IOException {
            return call(tv.avTransport, tv.avType, withinMs, action, args);
        }

        @Override
        public org.json.JSONObject connect() {
            return null;   // asked by the levels' query, not here: a show must not wait for it
        }

        @Override
        public void show(OtherLink.Item item) throws IOException {
            showRaw(item.url, didl(item), LINK_ANSWER_MS);
            synchronized (this) {
                uri = item.url;
                photo = item.photo;
                played = false;
                shownAt = System.nanoTime() / 1_000_000;
                pos = -1;
                dur = 0;
            }
        }

        /** The live screen (DlnaScreen): its own {@code didl}, and Play answered as late as the TV's buffer fills. */
        void showLive(String url, String didl) throws IOException {
            showRaw(url, didl, LIVE_PLAY_MS);
        }

        /** SetAVTransportURI with {@code didl}, then Play, answered within {@code playMs}. */
        private void showRaw(String url, String didl, int playMs) throws IOException {
            linkSet = false;
            // Some TVs take a new link only when stopped; one already stopped answers 701, which is fine.
            try {
                av(LINK_ANSWER_MS, "SetAVTransportURI", "InstanceID", "0", "CurrentURI", url, "CurrentURIMetaData", didl);
            } catch (IOException busy) {
                try {
                    av("Stop", "InstanceID", "0");
                } catch (IOException ignored) {
                    // nothing played
                }
                av(LINK_ANSWER_MS, "SetAVTransportURI", "InstanceID", "0", "CurrentURI", url, "CurrentURIMetaData", didl);
            }
            linkSet = true;   // it has the link: a Play that fails leaves it ours to stop
            play(playMs);
        }

        @Override
        public boolean mayHaveTaken() {
            return linkSet;
        }

        @Override
        public void command(String what, double p) throws IOException {
            if ("seek".equals(what)) av("Seek", "InstanceID", "0", "Unit", "REL_TIME", "Target", hms(p));
            else if ("pause".equals(what)) pause();
            else av("Play", "InstanceID", "0", "Speed", "1");
        }

        /**
         * Play; a TV still taking the link it was just given (an LG among them) answers 701, "transition not
         * available", for a moment: asked again for up to {@link #PLAY_WITHIN_MS}, not a failed show.
         */
        private void play(int answerMs) throws IOException {
            long until = System.nanoTime() / 1_000_000 + PLAY_WITHIN_MS;
            while (true) {
                try {
                    av(answerMs, "Play", "InstanceID", "0", "Speed", "1");
                    return;
                } catch (IOException e) {
                    if (System.nanoTime() / 1_000_000 > until || e.getMessage() == null || !e.getMessage().contains("UPnP error 701")) {
                        throw e;
                    }
                }
                try {
                    Thread.sleep(250);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
            }
        }

        /** Pause; a TV still starting the link (TRANSITIONING) answers 701 until it plays, so it is asked again. */
        private void pause() throws IOException {
            long until = System.nanoTime() / 1_000_000 + START_WITHIN_MS / 3;
            while (true) {
                try {
                    av("Pause", "InstanceID", "0");
                    return;
                } catch (IOException e) {
                    if (System.nanoTime() / 1_000_000 > until || e.getMessage() == null || !e.getMessage().contains("UPnP error 701")) {
                        throw e;
                    }
                }
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
            }
        }

        @Override
        public OtherLink.Seen poll(long waitMs) throws IOException {
            try {
                Thread.sleep(waitMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
            String t = av("GetTransportInfo", "InstanceID", "0");
            String p = av("GetPositionInfo", "InstanceID", "0");
            OtherLink.Seen s = new OtherLink.Seen();
            String state = TvXml.text(t, "CurrentTransportState");
            if ("ERROR_OCCURRED".equals(TvXml.text(t, "CurrentTransportStatus"))) state = "ERROR";
            s.raw = state;
            String track = TvXml.text(p, "TrackURI");
            synchronized (this) {
                double was = pos, wasDur = dur;
                pos = seconds(TvXml.text(p, "RelTime"));
                double d = seconds(TvXml.text(p, "TrackDuration"));
                if (d > 0) dur = d;
                s.pos = pos;
                s.dur = dur;
                if ((played || photo) && track != null && !track.isEmpty() && !same(track, uri)) {
                    s.state = "replaced";
                    return s;
                }
                if (photo) {
                    // a TV says STOPPED or PLAYING of a picture as it likes: only another link or an error ends it
                    s.state = "ERROR".equals(state) ? "error" : null;
                    if (s.state != null) s.detail = "the TV could not show it";
                    return s;
                }
                switch (state == null ? "" : state) {
                    case "PLAYING":
                        played = true;
                        s.state = "playing";
                        break;
                    case "PAUSED_PLAYBACK":
                    case "PAUSED_RECORDING":
                        played = true;
                        s.state = "paused";
                        break;
                    case "ERROR":
                        s.state = "error";
                        s.detail = "the TV could not play it";
                        break;
                    case "STOPPED":
                    case "NO_MEDIA_PRESENT":
                        if (played) {
                            // stopped near the end: played out; anywhere else: stopped on the TV
                            s.state = wasDur > 0 && was >= wasDur - 3 ? "ended" : "idle";
                            break;
                        }
                        // fall through: not started yet
                    default:
                        if (System.nanoTime() / 1_000_000 - shownAt > START_WITHIN_MS) {
                            s.state = "error";
                            s.detail = "the TV did not start playing it (it may not know this kind of file)";
                        } else {
                            s.state = "loading";
                        }
                }
            }
            return s;
        }

        /** Links are the same for a TV that echoes them percent-decoded or with its own escaping. */
        private static boolean same(String a, String b) {
            return b != null && TvXml.unescape(a).replace("%20", " ").equals(TvXml.unescape(b).replace("%20", " "));
        }

        @Override
        public void stop() throws IOException {
            av("Stop", "InstanceID", "0");
        }

        /** RenderingControl's SetVolume and SetMute on channel Master. */
        @Override
        public org.json.JSONObject setVolume(Integer level, Boolean muted) throws IOException {
            if (tv.rendering == null) throw new IOException("no RenderingControl");
            if (level != null) {
                call(tv.rendering, tv.renderingType, TIMEOUT_MS, "SetVolume", "InstanceID", "0", "Channel", "Master",
                        "DesiredVolume", Integer.toString(level));
            }
            if (muted != null) {
                call(tv.rendering, tv.renderingType, TIMEOUT_MS, "SetMute", "InstanceID", "0", "Channel", "Master",
                        "DesiredMute", muted ? "1" : "0");
            }
            return null;   // as asked: a renderer answers nothing more
        }

        @Override
        public void close() {
            // plain HTTP requests: nothing stays open
        }
    }
}
