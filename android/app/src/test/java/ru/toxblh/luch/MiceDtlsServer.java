// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static ru.toxblh.luch.MiceDtls.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The sink's side of MiceDtls, for the fake sink: a cookie round first, a certificate request when asked (dtls.rs Server). */
final class MiceDtlsServer {
    private Layer layer = new Layer();
    private final MiceDtls.Identity me = new MiceDtls.Identity("Living room TV");
    private final byte[] cookie = new byte[16], random = new byte[32];
    private final boolean askCert;
    private byte[] clientRandom = new byte[32], master = new byte[0], clientCert = new byte[0];
    private KeyPair eph;
    Session done;

    MiceDtlsServer(boolean askCert) {
        this.askCert = askCert;
        SecureRandom r = new SecureRandom();
        r.nextBytes(cookie);
        r.nextBytes(random);
    }

    List<byte[]> handle(byte[] d) throws IOException {
        List<byte[]> send = new ArrayList<>();
        for (byte[] rec : split(d)) {
            for (Object[] hm : layer.takeIn(rec, new ArrayList<>())) {
                int ht = (Integer) hm[0];
                byte[] m = (byte[]) hm[1];
                byte[] body = Arrays.copyOfRange(m, 12, m.length);
                if (ht == HT_CLIENT_HELLO) {
                    clientRandom = Arrays.copyOfRange(body, 2, 34);
                    int at = (Integer) vec(body, 34, 1)[1];
                    Object[] c = vec(body, at, 1);
                    byte[] theirCookie = (byte[]) c[0];
                    byte[] suites = (byte[]) vec(body, (Integer) c[1], 2)[0];
                    if (!Arrays.equals(theirCookie, cookie)) {
                        ByteArrayOutputStream hv = new ByteArrayOutputStream();
                        hv.write(VERSION, 0, 2);
                        putVec(hv, 1, cookie);
                        layer.handshake(HT_HELLO_VERIFY, hv.toByteArray(), false);
                        send.add(layer.take());
                        continue;
                    }
                    boolean ecdsa = false;
                    for (int i = 0; i + 1 < suites.length; i += 2) ecdsa |= u16(suites, i) == ECDHE_ECDSA_AES128_GCM;
                    if (!ecdsa) throw new IOException("the client offers no ECDHE-ECDSA-AES128-GCM");
                    layer.transcript = new ByteArrayOutputStream();
                    layer.keep(m);
                    ByteArrayOutputStream sh = new ByteArrayOutputStream();
                    sh.write(VERSION, 0, 2);
                    sh.write(random, 0, 32);
                    sh.write(0);
                    sh.write(u16(ECDHE_ECDSA_AES128_GCM), 0, 2);
                    sh.write(0);
                    ByteArrayOutputStream ext = new ByteArrayOutputStream();
                    ext.write(u16(0xff01), 0, 2);
                    putVec(ext, 2, new byte[] {0});
                    putVec(sh, 2, ext.toByteArray());
                    layer.handshake(HT_SERVER_HELLO, sh.toByteArray(), true);
                    layer.handshake(HT_CERTIFICATE, me.certificateMsg(), true);
                    eph = p256();
                    ByteArrayOutputStream params = new ByteArrayOutputStream();
                    params.write(3);
                    params.write(u16(SECP256R1), 0, 2);
                    putVec(params, 1, point((ECPublicKey) eph.getPublic()));
                    byte[] p = params.toByteArray();
                    ByteArrayOutputStream ske = new ByteArrayOutputStream();
                    ske.write(p, 0, p.length);
                    ske.write(u16(ECDSA_SHA256), 0, 2);
                    putVec(ske, 2, me.sign(cat(clientRandom, random, p)));
                    layer.handshake(HT_SERVER_KEY_EXCHANGE, ske.toByteArray(), true);
                    if (askCert) {
                        ByteArrayOutputStream cr = new ByteArrayOutputStream();
                        cr.write(new byte[] {1, 64}, 0, 2);   // one type: ecdsa_sign, as luchd's fake sink asks
                        putVec(cr, 2, u16(ECDSA_SHA256));
                        putVec(cr, 2, new byte[0]);
                        byte[] crb = cr.toByteArray();
                        // in two fragments, as a stack with a small MTU sends it
                        int seq = layer.sendMsgSeq++;
                        layer.keep(cat(Layer.header(HT_CERTIFICATE_REQUEST, crb.length, seq, 0, crb.length), crb));
                        layer.record(CT_HANDSHAKE, cat(Layer.header(HT_CERTIFICATE_REQUEST, crb.length, seq, 0, 3),
                                Arrays.copyOf(crb, 3)));
                        layer.record(CT_HANDSHAKE, cat(Layer.header(HT_CERTIFICATE_REQUEST, crb.length, seq, 3, crb.length - 3),
                                Arrays.copyOfRange(crb, 3, crb.length)));
                    }
                    layer.handshake(HT_SERVER_HELLO_DONE, new byte[0], true);
                    send.add(layer.take());
                } else if (ht == HT_CERTIFICATE) {
                    layer.keep(m);
                    byte[] list = (byte[]) vec(body, 0, 3)[0];
                    clientCert = (byte[]) vec(list, 0, 3)[0];
                } else if (ht == HT_CLIENT_KEY_EXCHANGE) {
                    layer.keep(m);
                    byte[] pms = agree(eph, (byte[]) vec(body, 0, 1)[0]);
                    master = masterSecret(pms, clientRandom, random);
                    Gcm[] k = keys(master, clientRandom, random);
                    layer.read = k[0];
                    layer.write = k[1];
                } else if (ht == HT_CERTIFICATE_VERIFY) {
                    int alg = u16(body, 0);
                    verify(clientCert, alg, layer.transcript.toByteArray(), (byte[]) vec(body, 2, 2)[0]);
                    layer.keep(m);
                } else if (ht == HT_FINISHED) {
                    if (askCert && clientCert.length == 0) throw new IOException("the client sent no certificate");
                    byte[] want = prf(master, "client finished".getBytes(StandardCharsets.US_ASCII), layer.hash(), 12);
                    if (!Arrays.equals(body, want)) throw new IOException("the client's Finished does not match");
                    layer.keep(m);
                    layer.changeCipher();
                    layer.handshake(HT_FINISHED, prf(master, "server finished".getBytes(StandardCharsets.US_ASCII), layer.hash(), 12), true);
                    send.add(layer.take());
                    done = new Session(layer, master, clientRandom, random);
                    layer = new Layer();
                    return send;
                } else {
                    throw new IOException("handshake message " + ht + " out of turn");
                }
            }
        }
        return send;
    }
}
