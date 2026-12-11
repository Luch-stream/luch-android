// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

/**
 * TVs without Luch for the JVM tests, on 127.0.0.1, speaking the real protocols as luch-linux's fake_cast.rs,
 * fake_dlna.rs and airplay/fake.rs do: a Chromecast (CASTV2 over TLS, the Default Media Receiver), a DLNA renderer
 * (description, AVTransport, RenderingControl) and an AirPlay TV of the old way (AirPlay 1's /play). Each writes down
 * what it was asked, in order, and fetches the link it is given as a TV would, which proves the phone serves it.
 */
final class FakeTvs {
    private FakeTvs() {
    }

    /** What a fake was asked ("LAUNCH", "LOAD", "SetAVTransportURI", "POST /play", ...) and what it fetched. */
    abstract static class Fake implements Closeable {
        final List<String> log = Collections.synchronizedList(new ArrayList<>());
        final List<Integer> fetched = Collections.synchronizedList(new ArrayList<>());
        final ServerSocket server;
        /** Open connections: a TV switched off drops them too, not only its listening port. */
        final List<Socket> open = Collections.synchronizedList(new ArrayList<>());
        volatile boolean closed;

        Fake(ServerSocket server) {
            this.server = server;
            Thread t = new Thread(() -> {
                while (!closed) {
                    try {
                        Socket c = server.accept();
                        open.add(c);
                        Thread h = new Thread(() -> {
                            try (Socket s = c) {
                                serve(s);
                            } catch (Exception ignored) {
                                // the sender went
                            } finally {
                                open.remove(c);
                            }
                        });
                        h.setDaemon(true);
                        h.start();
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            t.setDaemon(true);
            t.start();
        }

        abstract void serve(Socket s) throws Exception;

        int port() {
            return server.getLocalPort();
        }

        /** Fetches what the sender handed it, as a TV does: the first bytes, by Range. */
        void fetch(String url) {
            new Thread(() -> {
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    c.setRequestProperty("Range", "bytes=0-1023");
                    c.setConnectTimeout(3000);
                    c.setReadTimeout(3000);
                    int code = c.getResponseCode();
                    try (InputStream in = c.getInputStream()) {
                        in.read(new byte[1024]);
                    }
                    fetched.add(code);
                } catch (IOException e) {
                    fetched.add(0);
                }
            }).start();
        }

        /** Waits up to {@code ms} for {@code entry} in the log. */
        boolean saw(String entry, long ms) throws InterruptedException {
            long until = System.currentTimeMillis() + ms;
            while (System.currentTimeMillis() < until) {
                synchronized (log) {
                    if (log.contains(entry)) return true;
                }
                Thread.sleep(20);
            }
            return false;
        }

        boolean fetchedOk(long ms) throws InterruptedException {
            long until = System.currentTimeMillis() + ms;
            while (System.currentTimeMillis() < until) {
                synchronized (fetched) {
                    for (int c : fetched) if (c == 200 || c == 206) return true;
                }
                Thread.sleep(20);
            }
            return false;
        }

        @Override
        public void close() {
            closed = true;
            try {
                server.close();
            } catch (IOException ignored) {
                // closed
            }
            synchronized (open) {
                for (Socket c : open) {
                    try {
                        c.close();
                    } catch (IOException ignored) {
                        // closed
                    }
                }
            }
        }
    }

    // ---- Google Cast ----

    static final class Cast extends Fake {
        volatile double level = 0.35;
        volatile boolean muted, launched;
        /** The media session: a new one each LOAD, the old one told IDLE INTERRUPTED first, as a Chromecast does. */
        volatile int session;
        /** Where the media is, and since when it plays from there (a Chromecast tells it on changes only). */
        volatile double posFrom = 0;
        volatile long playingSince = -1;
        /** LOADs answered LOAD_FAILED (a kind of file the device cannot play). */
        volatile boolean failLoads;
        /** LOADs never answered: the device still loading when the sender's ask runs out. */
        volatile boolean silentLoads;
        /** The media's tracks as a Chromecast lists them (trackId, type, language, name); null: none listed. */
        volatile JSONArray tracks;
        /** The tracks on (activeTrackIds), and the speed (playbackRate). */
        volatile JSONArray active = new JSONArray();
        volatile double rate = 1;
        /** The sender's connection to the app, for news the TV sends of itself (played out, stopped on the TV). */
        private volatile OutputStream app;
        private volatile String appPeer = "";

        Cast() throws Exception {
            super(tls());
        }

        private static ServerSocket tls() throws Exception {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (InputStream in = FakeTvs.class.getResourceAsStream("/fake-cast.p12")) {
                ks.load(in, "fakecast".toCharArray());
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, "fakecast".toCharArray());
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), null, null);
            return (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket(0, 8, InetAddress.getLoopbackAddress());
        }

        OtherTv tv() {
            java.util.Map<String, String> txt = new java.util.HashMap<>();
            txt.put("id", "0123456789abcdef");
            txt.put("fn", "Living room TV");
            txt.put("md", "Chromecast");
            return OtherTv.cast(txt, "Chromecast-0123", "127.0.0.1", port());
        }

        private JSONObject receiverStatus(int requestId) throws Exception {
            JSONArray apps = new JSONArray();
            if (launched) {
                apps.put(new JSONObject().put("appId", CastV2.DEFAULT_MEDIA_RECEIVER).put("sessionId", "s-1")
                        .put("transportId", "t-1").put("displayName", "Default Media Receiver"));
            }
            return new JSONObject().put("type", "RECEIVER_STATUS").put("requestId", requestId)
                    .put("status", new JSONObject().put("applications", apps)
                            .put("volume", new JSONObject().put("level", level).put("muted", muted)));
        }

        private JSONObject mediaStatus(int requestId, String state, String idle) throws Exception {
            return mediaStatus(requestId, session, state, idle);
        }

        private JSONObject mediaStatus(int requestId, int sessionId, String state, String idle) throws Exception {
            long since = playingSince;
            double pos = posFrom + (since >= 0 ? (System.currentTimeMillis() - since) / 1000.0 : 0);
            JSONObject media = new JSONObject().put("duration", 600.0);
            if (tracks != null) media.put("tracks", tracks);
            JSONObject st = new JSONObject().put("mediaSessionId", sessionId).put("playerState", state).put("currentTime", pos)
                    .put("media", media).put("playbackRate", rate).put("activeTrackIds", active);
            if (idle != null) st.put("idleReason", idle);
            return new JSONObject().put("type", "MEDIA_STATUS").put("requestId", requestId).put("status", new JSONArray().put(st));
        }

        @Override
        void serve(Socket s) throws Exception {
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            while (!closed) {
                CastV2.Message m = CastV2.read(in);
                JSONObject b = m.body();
                String type = b.optString("type");
                int id = b.optInt("requestId");
                log.add(type);
                JSONObject answer = null;
                String from = m.destination;
                switch (type) {
                    case "PING": reply(out, m, CastV2.NS_HEARTBEAT, new JSONObject().put("type", "PONG")); break;
                    case "GET_STATUS":
                        answer = CastV2.NS_MEDIA.equals(m.namespace) ? mediaStatus(id, "PLAYING", null) : receiverStatus(id);
                        break;
                    case "LAUNCH":
                        launched = true;
                        answer = receiverStatus(id);
                        break;
                    case "STOP":
                        launched = false;
                        answer = receiverStatus(id);
                        break;
                    case "SET_VOLUME": {
                        JSONObject v = b.getJSONObject("volume");
                        if (v.has("level")) level = v.getDouble("level");
                        if (v.has("muted")) muted = v.getBoolean("muted");
                        log.add("SET_VOLUME " + v);
                        answer = receiverStatus(id);
                        break;
                    }
                    case "LOAD":
                        app = out;
                        appPeer = m.source;
                        log.add("LOAD " + b.getJSONObject("media").getString("contentType") + " "
                                + b.getJSONObject("media").getString("streamType"));
                        if (failLoads) {
                            answer = new JSONObject().put("type", "LOAD_FAILED").put("requestId", id);
                            break;
                        }
                        if (silentLoads) break;
                        fetch(b.getJSONObject("media").getString("contentId"));
                        if (session > 0) {
                            // the media before is over: said unasked, before the new one's answer
                            reply(out, m, CastV2.NS_MEDIA, mediaStatus(0, session, "IDLE", "INTERRUPTED"));
                        }
                        session++;
                        posFrom = 0;
                        playingSince = System.currentTimeMillis();
                        answer = mediaStatus(id, "PLAYING", null);
                        break;
                    case "PAUSE":
                        posFrom = posNow();
                        playingSince = -1;
                        answer = mediaStatus(id, "PAUSED", null);
                        break;
                    case "PLAY":
                        posFrom = posNow();
                        playingSince = System.currentTimeMillis();
                        answer = mediaStatus(id, "PLAYING", null);
                        break;
                    case "SET_PLAYBACK_RATE":
                        rate = b.optDouble("playbackRate", 1);
                        log.add("RATE " + rate);
                        answer = mediaStatus(id, playingSince >= 0 ? "PLAYING" : "PAUSED", null);
                        break;
                    case "EDIT_TRACKS_INFO":
                        active = b.optJSONArray("activeTrackIds") == null ? new JSONArray() : b.getJSONArray("activeTrackIds");
                        log.add("TRACKS " + active);
                        answer = mediaStatus(id, playingSince >= 0 ? "PLAYING" : "PAUSED", null);
                        break;
                    case "SEEK":
                        log.add("SEEK " + Math.round(b.optDouble("currentTime")));
                        posFrom = b.optDouble("currentTime");
                        playingSince = System.currentTimeMillis();
                        answer = mediaStatus(id, "PLAYING", null);
                        break;
                    default: break;
                }
                if (answer != null) {
                    synchronized (out) {
                        CastV2.write(out, new CastV2.Message(from, m.source, m.namespace, answer.toString()));
                    }
                }
            }
        }

        double posNow() {
            long since = playingSince;
            return posFrom + (since >= 0 ? (System.currentTimeMillis() - since) / 1000.0 : 0);
        }

        private static void reply(OutputStream out, CastV2.Message to, String ns, JSONObject body) throws IOException {
            synchronized (out) {
                CastV2.write(out, new CastV2.Message(to.destination, to.source, ns, body.toString()));
            }
        }

        /** The video plays out on the TV: an IDLE FINISHED, as the receiver says it unasked. */
        void playOut() throws Exception {
            OutputStream o = app;
            synchronized (o) {
                CastV2.write(o, new CastV2.Message("t-1", appPeer, CastV2.NS_MEDIA, mediaStatus(0, "IDLE", "FINISHED").toString()));
            }
        }

        /** The TV's volume changes (its remote): told to the sender unasked. */
        void volumeTo(double l) throws Exception {
            level = l;
            OutputStream o = app;
            synchronized (o) {
                CastV2.write(o, new CastV2.Message(CastV2.PLATFORM, "*", CastV2.NS_RECEIVER, receiverStatus(0).toString()));
            }
        }
    }

    // ---- HTTP for the other two ----

    /** One HTTP request: method, path, headers in lower case, body. */
    static final class Request {
        String method, path;
        final java.util.Map<String, String> headers = new java.util.HashMap<>();
        byte[] body = new byte[0];
    }

    static Request read(InputStream in) throws IOException {
        String first = line(in);
        while (first != null && first.isEmpty()) first = line(in);
        if (first == null) return null;
        Request r = new Request();
        String[] p = first.split(" ");
        r.method = p[0];
        r.path = p.length > 1 ? p[1] : "";
        for (String l; (l = line(in)) != null && !l.isEmpty(); ) {
            int c = l.indexOf(':');
            if (c > 0) r.headers.put(l.substring(0, c).trim().toLowerCase(), l.substring(c + 1).trim());
        }
        int n = Integer.parseInt(r.headers.getOrDefault("content-length", "0"));
        r.body = new byte[n];
        for (int got = 0; got < n; ) {
            int k = in.read(r.body, got, n - got);
            if (k < 0) throw new IOException("short");
            got += k;
        }
        return r;
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0) return b.size() == 0 ? null : b.toString("ISO-8859-1");
            if (c != '\r') b.write(c);
        }
        return b.toString("ISO-8859-1");
    }

    static void answer(OutputStream out, int code, String type, byte[] body) throws IOException {
        String h = "HTTP/1.1 " + code + (code == 200 ? " OK" : " Error") + "\r\nContent-Length: " + body.length + "\r\n"
                + (type == null ? "" : "Content-Type: " + type + "\r\n") + "\r\n";
        out.write(h.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    // ---- DLNA ----

    static final class Renderer extends Fake {
        volatile String state = "NO_MEDIA_PRESENT", uri = "";
        volatile int volume = 10;
        volatile boolean muted;
        /** The upnp:class of the last SetAVTransportURI. */
        volatile String lastClass = "";
        /** How long Play takes to answer (TRANSITIONING meanwhile, the new link already its TrackURI), as slow TVs do. */
        volatile long slowPlayMs;
        /** How long it stays TRANSITIONING after Play answered; Pause meanwhile is refused with 701. */
        volatile long transitioningMs;
        /** Play refused (a fault) after the link was set: the renderer has it and does not play it. */
        volatile boolean failPlay;
        /** Play answered 701 for this long after a SetAVTransportURI, as a TV still taking the link (LG). */
        volatile long play701Ms;
        private volatile long setAt;
        /** The DIDL-Lite of the last SetAVTransportURI. */
        volatile String lastMeta = "";
        /** Whether it fetches the link it is given (false: a TV that cannot reach the phone, or never asks). */
        volatile boolean fetches = true;
        /** The state a picture stays in after Play (null: PLAYING), as an LG that shows black stays TRANSITIONING. */
        volatile String photoState;

        Renderer() throws IOException {
            super(new ServerSocket(0, 8, InetAddress.getLoopbackAddress()));
        }

        String location() {
            return "http://127.0.0.1:" + port() + "/description.xml";
        }

        String description() {
            return "<?xml version=\"1.0\"?><root xmlns=\"urn:schemas-upnp-org:device-1-0\"><device>"
                    + "<deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>"
                    + "<friendlyName>Living room TV</friendlyName><manufacturer>Parity</manufacturer>"
                    + "<modelName>Fake Renderer</modelName><UDN>uuid:fake-renderer-1</UDN><serviceList>"
                    + "<service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>"
                    + "<controlURL>/AVTransport/control</controlURL></service>"
                    + "<service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>"
                    + "<controlURL>RenderingControl/control</controlURL></service>"
                    + "</serviceList></device></root>";
        }

        @Override
        void serve(Socket s) throws Exception {
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            Request r;
            while ((r = read(in)) != null) {
                if ("GET".equals(r.method)) {
                    answer(out, 200, "text/xml", description().getBytes(StandardCharsets.UTF_8));
                    continue;
                }
                String action = r.headers.getOrDefault("soapaction", "").replace("\"", "");
                action = action.substring(action.indexOf('#') + 1);
                String body = new String(r.body, StandardCharsets.UTF_8);
                StringBuilder outArgs = new StringBuilder();
                switch (action) {
                    case "SetAVTransportURI":
                        uri = TvXml.text(body, "CurrentURI");
                        String meta = TvXml.text(body, "CurrentURIMetaData");
                        Matcher m = Pattern.compile("<upnp:class>([^<]*)<").matcher(meta == null ? "" : meta);
                        lastClass = m.find() ? m.group(1) : "";
                        lastMeta = meta == null ? "" : meta;
                        state = "STOPPED";
                        setAt = System.currentTimeMillis();
                        if (fetches) fetch(uri);
                        break;
                    case "Play": {
                        if (failPlay) {
                            log.add("Play refused");
                            answer(out, 500, "text/xml", ("<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                                    + "<s:Body><s:Fault><detail><UPnPError><errorCode>501</errorCode><errorDescription>Action failed"
                                    + "</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>").getBytes(StandardCharsets.UTF_8));
                            continue;
                        }
                        if (System.currentTimeMillis() - setAt < play701Ms) {
                            log.add("Play refused 701");
                            answer(out, 500, "text/xml", ("<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                                    + "<s:Body><s:Fault><detail><UPnPError><errorCode>701</errorCode><errorDescription>Transition not available"
                                    + "</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>").getBytes(StandardCharsets.UTF_8));
                            continue;
                        }
                        state = "TRANSITIONING";
                        if (photoState != null && "object.item.imageItem.photo".equals(lastClass)) {
                            state = photoState;
                            break;
                        }
                        if (slowPlayMs > 0) Thread.sleep(slowPlayMs);
                        long t = transitioningMs;
                        if (t <= 0) {
                            state = "PLAYING";
                        } else {
                            Thread p = new Thread(() -> {
                                try {
                                    Thread.sleep(t);
                                } catch (InterruptedException ignored) {
                                    return;
                                }
                                if ("TRANSITIONING".equals(state)) state = "PLAYING";
                            });
                            p.setDaemon(true);
                            p.start();
                        }
                        break;
                    }
                    case "Pause":
                        if ("TRANSITIONING".equals(state)) {
                            log.add("Pause refused");
                            answer(out, 500, "text/xml", ("<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                                    + "<s:Body><s:Fault><detail><UPnPError><errorCode>701</errorCode><errorDescription>Transition not available"
                                    + "</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>").getBytes(StandardCharsets.UTF_8));
                            continue;
                        }
                        state = "PAUSED_PLAYBACK";
                        break;
                    case "Seek":
                        if ("TRANSITIONING".equals(state)) {
                            log.add("Seek refused");
                            answer(out, 500, "text/xml", ("<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                                    + "<s:Body><s:Fault><detail><UPnPError><errorCode>701</errorCode><errorDescription>Transition not available"
                                    + "</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>").getBytes(StandardCharsets.UTF_8));
                            continue;
                        }
                        log.add("Seek " + TvXml.text(body, "Target"));
                        break;
                    case "Stop": state = "STOPPED"; break;
                    case "GetTransportInfo":
                        outArgs.append("<CurrentTransportState>").append(state).append("</CurrentTransportState>")
                                .append("<CurrentTransportStatus>OK</CurrentTransportStatus>");
                        break;
                    case "GetPositionInfo":
                        outArgs.append("<TrackDuration>0:00:10</TrackDuration><RelTime>0:00:01</RelTime><TrackURI>")
                                .append(TvXml.escape(uri)).append("</TrackURI>");
                        break;
                    case "SetVolume": volume = Integer.parseInt(TvXml.text(body, "DesiredVolume")); break;
                    case "SetMute": muted = "1".equals(TvXml.text(body, "DesiredMute")); break;
                    case "GetVolume": outArgs.append("<CurrentVolume>").append(volume).append("</CurrentVolume>"); break;
                    case "GetMute": outArgs.append("<CurrentMute>").append(muted ? 1 : 0).append("</CurrentMute>"); break;
                    default: break;
                }
                if (!action.startsWith("Get")) log.add(action);
                answer(out, 200, "text/xml", ("<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                        + "<s:Body><u:" + action + "Response xmlns:u=\"x\">" + outArgs + "</u:" + action + "Response></s:Body></s:Envelope>")
                        .getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    // ---- AirPlay 1 ----

    static final class AirPlay extends Fake {
        /** What /play answers (403: a TV that wants pairing). */
        volatile int playAnswer = 200;
        /** /playback-info tells duration, position and rate (an Apple TV 3), or nothing (XGIMI). */
        volatile boolean tells;
        volatile double rate;
        volatile String contentLocation, sessionId;
        volatile java.util.Map<String, Object> playBody;

        AirPlay() throws IOException {
            super(new ServerSocket(0, 8, InetAddress.getLoopbackAddress()));
        }

        OtherTv tv(String features) {
            java.util.Map<String, String> txt = new java.util.HashMap<>();
            txt.put("deviceid", "AA:BB:CC:00:11:22");
            txt.put("features", features);
            txt.put("model", "AppleTV3,2");
            return OtherTv.airplay(txt, "Living room TV", "127.0.0.1", port());
        }

        @Override
        void serve(Socket s) throws Exception {
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            Request r;
            while ((r = read(in)) != null) {
                String path = r.path.split("\\?")[0];
                log.add(r.method + " " + path);
                sessionId = r.headers.get("x-apple-session-id");
                byte[] body = new byte[0];
                int code = 200;
                if ("/play".equals(path)) {
                    playBody = BPlist.decode(r.body);
                    contentLocation = (String) playBody.get("Content-Location");
                    code = playAnswer;
                    if (code == 200) {
                        rate = 1;
                        fetch(contentLocation);
                    }
                } else if ("/playback-info".equals(path)) {
                    body = (tells ? "<?xml version=\"1.0\"?><plist version=\"1.0\"><dict><key>duration</key><real>10.0</real>"
                            + "<key>position</key><real>" + (rate == 0 ? 10.0 : 1.0) + "</real><key>rate</key><real>" + rate
                            + "</real></dict></plist>" : "<plist version=\"1.0\"><dict><key>readyToPlay</key><false/></dict></plist>")
                            .getBytes(StandardCharsets.UTF_8);
                } else if ("/rate".equals(path)) {
                    rate = r.path.contains("value=0") ? 0 : 1;
                }
                answer(out, code, "/playback-info".equals(path) ? "text/x-apple-plist+xml" : null, body);
            }
        }
    }
}
