// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** A phone asked for its screen (PROTOCOL.md 4n): the real asker ({@link ScreenAsk}) against the real ask port. */
public class ScreenAnswerTest {
    private static final String ID = "6f1c2a9e-4b7d-4e3a-9c21-0d5e8f7a6b13";
    private static final String[] TV = {"/fake-tv.p12", "faketv"}, PHONE = {"/fake-cast.p12", "fakecast"};

    private static Identity identity(String[] of) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = ScreenAnswerTest.class.getResourceAsStream(of[0])) {
            ks.load(in, of[1].toCharArray());
        }
        String a = ks.aliases().nextElement();
        return new Identity((PrivateKey) ks.getKey(a, of[1].toCharArray()), (X509Certificate) ks.getCertificate(a));
    }

    private static final class Phone implements ScreenAnswer.Host {
        String pin;
        boolean showing, busy, canAsk = true;
        final LinkedBlockingQueue<ScreenAnswer.Question> asked = new LinkedBlockingQueue<>(), withdrawn = new LinkedBlockingQueue<>();

        @Override
        public String pin(String id) {
            return ID.equals(id) ? pin : null;
        }

        @Override
        public boolean showing(String id) {
            return showing;
        }

        @Override
        public boolean busy() {
            return busy;
        }

        @Override
        public boolean ask(ScreenAnswer.Question q) {
            if (canAsk) asked.add(q);
            return canAsk;
        }

        @Override
        public void withdraw(ScreenAnswer.Question q) {
            withdrawn.add(q);
        }

        @Override
        public void log(String line) {
        }
    }

    private final Phone phone = new Phone();
    private ScreenAnswer port;
    private int at;

    private void start(int askMs) throws Exception {
        phone.pin = Pairing.hex(identity(TV).fingerprint);
        port = new ScreenAnswer(phone, askMs);
        at = port.start(identity(PHONE), 0);
    }

    @After
    public void stop() {
        if (port != null) port.stop();
    }

    /** One device asking, its states as they come. */
    private final class Asker {
        final ScreenAsk.Run run = new ScreenAsk.Run();
        final LinkedBlockingQueue<ScreenAsk.State> states = new LinkedBlockingQueue<>();

        Asker(String[] as) throws Exception {
            Identity me = identity(as), other = identity(PHONE);
            JSONObject req = ScreenAsk.request(ID, "Desk\nPC", "luchd/test");
            new Thread(() -> run.ask(new Socket(), new InetSocketAddress("127.0.0.1", at),
                    Identity.keyManager(me.key, me.cert), Collections.singletonList(other.fingerprint), req, states::add)).start();
            assertEquals(ScreenAsk.Kind.CONNECTING, next().kind);
        }

        ScreenAsk.State next() throws Exception {
            ScreenAsk.State s = states.poll(10, TimeUnit.SECONDS);
            assertTrue("a state within 10 s", s != null);
            return s;
        }

        void refused(String reason) throws Exception {
            ScreenAsk.State s = next();
            assertEquals(String.valueOf(s.detail), ScreenAsk.Kind.NO, s.kind);
            assertEquals(reason, s.reason);
        }
    }

    private ScreenAnswer.Question question() throws Exception {
        ScreenAnswer.Question q = phone.asked.poll(10, TimeUnit.SECONDS);
        assertTrue("the person is asked", q != null);
        return q;
    }

    @Test
    public void aYesGoesOutAndThenTheShowStarts() throws Exception {
        start(60_000);
        Asker a = new Asker(TV);
        assertEquals(ScreenAsk.Kind.ASKING, a.next().kind);
        ScreenAnswer.Question q = question();
        assertEquals(ID, q.id);
        assertEquals("one line", "Desk PC", q.name);
        CountDownLatch started = new CountDownLatch(1);
        q.yes(started::countDown);
        q.deny();   // after the answer: nothing
        ScreenAsk.State s = a.next();
        assertEquals(ScreenAsk.Kind.YES, s.kind);
        assertEquals("the system asks each time: never remembered", false, s.remembered);
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertNull(phone.withdrawn.poll(200, TimeUnit.MILLISECONDS));
    }

    @Test
    public void onlyAPairedDeviceIsHeard() throws Exception {
        start(60_000);
        new Asker(PHONE).refused("not_paired");   // the right id, another key
        phone.pin = null;
        new Asker(TV).refused("not_paired");
        assertTrue(phone.asked.isEmpty());
    }

    @Test
    public void threeDeniesAndItIsQuiet() throws Exception {
        start(60_000);
        for (int i = 0; i < 3; i++) {
            Asker a = new Asker(TV);
            assertEquals(ScreenAsk.Kind.ASKING, a.next().kind);
            question().deny();
            a.refused("denied");
            freed();
        }
        Asker a = new Asker(TV);
        ScreenAsk.State s = a.next();
        assertEquals("denied", s.reason);
        assertTrue("" + s.retryS, s.retryS > 3500 && s.retryS <= 3600);
        assertTrue(phone.asked.isEmpty());
    }

    /** The question's thread lets the next one in a moment after the answer. */
    private void freed() throws InterruptedException {
        Thread.sleep(150);
    }

    @Test
    public void theDeviceLeavingTakesTheQuestionAway() throws Exception {
        start(60_000);
        Asker a = new Asker(TV);
        assertEquals(ScreenAsk.Kind.ASKING, a.next().kind);
        ScreenAnswer.Question q = question();
        new Asker(TV).refused("busy");   // one question at a time
        a.run.cancel();
        assertEquals(q, phone.withdrawn.poll(5, TimeUnit.SECONDS));
        CountDownLatch started = new CountDownLatch(1);
        q.yes(started::countDown);
        assertTrue("too late a yes shows nothing", !started.await(300, TimeUnit.MILLISECONDS));
    }

    @Test
    public void nobodyAnswersAndNobodyToAsk() throws Exception {
        start(300);
        Asker a = new Asker(TV);
        assertEquals(ScreenAsk.Kind.ASKING, a.next().kind);
        a.refused("timeout");
        assertTrue(phone.withdrawn.poll(5, TimeUnit.SECONDS) != null);
        freed();
        phone.canAsk = false;
        a = new Asker(TV);
        assertEquals(ScreenAsk.Kind.ASKING, a.next().kind);
        a.refused("unavailable");
    }

    @Test
    public void alreadyShowingThereIsAYesAndNothingNew() throws Exception {
        start(60_000);
        phone.showing = phone.busy = true;
        assertEquals(ScreenAsk.Kind.YES, new Asker(TV).next().kind);
        phone.showing = false;
        new Asker(TV).refused("busy");
        assertTrue(phone.asked.isEmpty());
    }

    /** luch-parity's spec/screen_request.json, the cases of the setting "ask". */
    @Test
    public void theLimits() throws Exception {
        List<Long> none = Collections.emptyList();
        assertNull(ScreenAnswer.decide(true, false, false, Arrays.asList(10L, 100L, 200L, 300L), Arrays.asList(10L, 20L)));
        assertEquals(100, ScreenAnswer.decide(true, false, false, Arrays.asList(10L, 100L, 200L, 300L, 500L), none).getInt("retry_s"));
        assertEquals(200, ScreenAnswer.decide(true, false, false, Arrays.asList(5L, 10L, 100L, 200L, 400L, 590L), none).getInt("retry_s"));
        assertNull(ScreenAnswer.decide(true, false, false, Arrays.asList(600L, 700L, 800L, 900L, 1000L), none));
        assertEquals(3570, ScreenAnswer.decide(true, false, true, none, Arrays.asList(3000L, 10L, 30L, 20L)).getInt("retry_s"));
        assertNull(ScreenAnswer.decide(true, false, false, none, Arrays.asList(3600L, 4000L, 5000L)));
        assertEquals("busy", ScreenAnswer.decide(true, false, true, none, none).getString("reason"));
        assertEquals("not_paired", ScreenAnswer.decide(false, true, false, none, none).getString("reason"));
        for (JSONObject o : new JSONObject[]{ScreenAnswer.answer("asking", null, 0), ScreenAnswer.answer("yes", null, 0),
                ScreenAnswer.answer("no", "busy", 30)}) {
            assertEquals(Collections.emptyList(), ProtocolSchema.errors("screen_answer", o.toString()));
        }
    }
}
