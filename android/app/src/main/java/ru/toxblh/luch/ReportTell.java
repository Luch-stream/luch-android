// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.List;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;

/**
 * A report opened on this TV is told to the computers it paired with that take requests (PROTOCOL.md 6d): over their
 * ask port (4n), TLS with both certificates, the sender's checked against its pairing, one {@code report_started}
 * line, then closed. The computer asks its person whether to add to the report; nothing more comes back.
 */
final class ReportTell {
    private ReportTell() {
    }

    /** report_started.json. */
    static JSONObject message(String id, String name, String report, String app) throws JSONException {
        JSONObject m = new JSONObject().put("t", "report_started").put("id", id)
                .put("name", ScreenAsk.name(name, "TV")).put("report", report);
        if (app != null) m.put("app", app);
        return m;
    }

    /**
     * The line to the sender at {@code at} on {@code raw} (unconnected): true when it went to a computer whose
     * certificate is one of {@code pins}. Never throws.
     */
    static boolean tell(Socket raw, InetSocketAddress at, KeyManager keys, List<byte[]> pins, JSONObject message) {
        try (Socket closing = raw) {
            raw.connect(at, 4000);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(new KeyManager[]{keys}, new TrustManager[]{new Identity.AnyCertificate()}, null);
            try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(raw, at.getHostString(), at.getPort(),
                    true)) {
                s.setSoTimeout(8000);
                s.setEnabledProtocols(ScreenAsk.tls12and13(s.getSupportedProtocols()));
                s.startHandshake();
                Certificate[] chain = s.getSession().getPeerCertificates();
                byte[] seen = chain.length > 0 && chain[0] instanceof X509Certificate
                        ? Identity.fingerprint((X509Certificate) chain[0]) : null;
                // Only a computer this TV paired with hears that a report is being made here.
                if (seen == null || !ScreenAsk.pinned(pins, seen)) return false;
                OutputStream out = s.getOutputStream();
                out.write((message.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                // The sender closes once it has read the line: wait for that, briefly, so it is not cut off.
                s.getInputStream().read();
                return true;
            }
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    /** Tells every paired computer nearby that takes requests, each on a thread of its own. */
    static void all(Context context, String report) {
        Context app = context.getApplicationContext();
        List<Gate.Sender> paired = ControlServer.gate(app).paired();
        List<String> ids = ScreenAsk.ids(paired);
        for (Luch.Peer p : Luch.nearby()) {
            if (p.askPort <= 0 || !ids.contains(p.id)) continue;   // paired, with an ask port (for the screen or not)
            new Thread(() -> {
                try {
                    Identity me = Identity.load(app, Identity.ALIAS);
                    JSONObject m = message(Luch.id(app), ScreenAsk.name(Luch.name(app), Luch.model()), report,
                            "luch-android/" + BuildConfig.VERSION_NAME);
                    Socket raw = new Socket();
                    InetSocketAddress at = Address.socketAddress(p.address, p.askPort);
                    LanRoute.bind(app, raw, at.getAddress());
                    boolean told = tell(raw, at, Identity.keyManager(me.key, me.cert), ScreenAsk.pinsOf(paired, p.id), m);
                    Log.i(LuchService.TAG, "report " + ReportUpload.number(report) + ": " + p.name
                            + (told ? " told" : " not reached"));
                } catch (IOException | GeneralSecurityException | JSONException | RuntimeException e) {
                    Log.w(LuchService.TAG, "report: telling " + p.name + " failed: " + e);
                }
            }, "luch-report-tell").start();
        }
    }
}
