// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The pull to refresh on the phone's TVs page: luch-parity's spec/refresh.json (copied into resources/parity/) through
 * {@link Recheck} (what leaves the list) and {@link Refresh} (the looks, when the spinner stops, what the person is
 * told), and the phone's refresh always searching Wi-Fi Direct.
 */
public class RefreshTest {
    private static String resource(String name) throws Exception {
        try (InputStream in = RefreshTest.class.getResourceAsStream(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static List<String> strings(JSONArray a) throws Exception {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        return out;
    }

    // ---- merge: seen again, gone, new, changed ----

    @Test
    public void everyMergeCase() throws Exception {
        JSONObject spec = new JSONObject(resource("/parity/refresh.json"));
        JSONArray cases = spec.getJSONArray("merge");
        assertEquals("luch-parity spec/refresh.json has 7 merge cases", 7, cases.length());
        for (int c = 0; c < cases.length(); c++) {
            JSONObject k = cases.getJSONObject(c);
            String id = k.getString("id");
            // the registry as the app keeps one: a key's place stays as it changes, a new one goes last
            Map<String, String> list = new LinkedHashMap<>();
            JSONObject listed = k.getJSONObject("listed");
            for (Iterator<String> i = orderedKeys(resource("/parity/refresh.json"), id); i.hasNext(); ) {
                String key = i.next();
                list.put(key, listed.getString(key));
            }
            Recheck r = new Recheck(Recheck::prefix);
            r.begin(list.keySet());
            JSONArray events = k.getJSONArray("events");
            for (int e = 0; e < events.length(); e++) {
                JSONArray ev = events.getJSONArray(e);
                String key = ev.getString(1);
                switch (ev.getString(0)) {
                    case "found":
                        list.put(key, ev.getString(2));
                        r.seen(key);
                        break;
                    case "seen":
                        r.seen(key);
                        break;
                    default:
                        list.remove(key);
                        break;
                }
            }
            for (String stale : r.end(strings(k.getJSONArray("finished")))) list.remove(stale);
            List<List<String>> got = new ArrayList<>();
            for (Map.Entry<String, String> e : list.entrySet()) got.add(Arrays.asList(e.getKey(), e.getValue()));
            List<List<String>> want = new ArrayList<>();
            JSONArray w = k.getJSONArray("want");
            for (int i = 0; i < w.length(); i++) want.add(strings(w.getJSONArray(i)));
            assertEquals(id, want, got);
            assertFalse(id + ": over", r.running());
        }
    }

    /** org.json's objects keep no order: the keys of a case's {@code listed} as the file has them. */
    private static Iterator<String> orderedKeys(String json, String caseId) {
        int at = json.indexOf("\"id\": \"" + caseId + "\"");
        int from = json.indexOf("\"listed\": {", at) + "\"listed\": {".length();
        int to = json.indexOf('}', from);
        List<String> keys = new ArrayList<>();
        for (String part : json.substring(from, to).split(",")) {
            String p = part.trim();
            if (!p.isEmpty()) keys.add(p.substring(1, p.indexOf('"', 1)));
        }
        return keys.iterator();
    }

    @Test
    public void outsideARefreshNothingIsStale() {
        Recheck r = new Recheck(Recheck::prefix);
        r.seen("luch:a");
        assertTrue(r.end(Arrays.asList("luch")).isEmpty());
        assertFalse(r.running());
    }

    @Test
    public void theRegistryOfOtherTvsForgetsWhatItDidNotHearAgain() {
        OtherTvs.goneAll("");
        OtherTv kitchen = OtherTv.cast(java.util.Collections.singletonMap("id", "k1"), "Kitchen", "192.168.1.60", 8009);
        OtherTv office = OtherTv.cast(java.util.Collections.singletonMap("id", "o1"), "Office", "192.168.1.61", 8009);
        OtherTvs.found("mdns:_googlecast._tcp:Kitchen", kitchen);
        OtherTvs.found("mdns:_googlecast._tcp:Office", office);
        OtherTvs.recheckBegin();
        OtherTvs.seen("mdns:_googlecast._tcp:Office");
        OtherTvs.recheckEnd(Arrays.asList("ssdp"));   // mDNS cut short: both stay
        assertEquals(2, OtherTvs.keys().size());
        OtherTvs.recheckBegin();
        OtherTvs.seen("mdns:_googlecast._tcp:Office");
        OtherTvs.recheckEnd(Arrays.asList("mdns", "ssdp"));
        assertEquals(Arrays.asList("mdns:_googlecast._tcp:Office"), OtherTvs.keys());
        OtherTvs.goneAll("");
    }

    // ---- the run: looks, spinner, hints ----

    /** A clock that moves only when told: what is due runs in time order. */
    static final class Clock implements Refresh.Timer {
        long now;
        final TreeMap<Long, List<Runnable>> due = new TreeMap<>();

        @Override
        public Runnable after(long ms, Runnable r) {
            due.computeIfAbsent(now + ms, t -> new ArrayList<>()).add(r);
            return () -> {
                for (List<Runnable> l : due.values()) l.remove(r);
            };
        }

        void runUntil(long until) {
            while (!due.isEmpty() && due.firstKey() <= until) {
                Map.Entry<Long, List<Runnable>> e = due.pollFirstEntry();
                now = e.getKey();
                for (Runnable r : e.getValue()) r.run();
            }
            now = until;
        }
    }

    /** A look that starts as told and is done at a time, or never. */
    static final class FakeScan implements Refresh.Scan {
        final String source;
        final Refresh.Start start;
        final Long doneAtMs;
        final boolean whole;
        final Clock clock;
        boolean started, cancelled;

        FakeScan(String source, Refresh.Start start, Long doneAtMs, boolean whole, Clock clock) {
            this.source = source;
            this.start = start;
            this.doneAtMs = doneAtMs;
            this.whole = whole;
            this.clock = clock;
        }

        @Override
        public String source() {
            return source;
        }

        @Override
        public Refresh.Start start(Refresh.Done done) {
            started = true;
            if (start == Refresh.Start.OK && doneAtMs != null) clock.after(doneAtMs, () -> done.done(whole));
            return start;
        }

        @Override
        public void cancel() {
            cancelled = true;
        }
    }

    @Test
    public void everyRunCase() throws Exception {
        JSONObject spec = new JSONObject(resource("/parity/refresh.json"));
        assertEquals(spec.getLong("timeout") * 1000, Refresh.TIMEOUT_MS);
        JSONArray cases = spec.getJSONArray("run");
        assertEquals("luch-parity spec/refresh.json has 8 run cases", 8, cases.length());
        for (int c = 0; c < cases.length(); c++) {
            JSONObject k = cases.getJSONObject(c);
            String id = k.getString("id");
            Clock clock = new Clock();
            List<Refresh.Scan> scans = new ArrayList<>();
            JSONArray s = k.getJSONArray("scans");
            for (int i = 0; i < s.length(); i++) {
                JSONObject o = s.getJSONObject(i);
                JSONArray done = o.optJSONArray("done");
                scans.add(new FakeScan(o.getString("source"), Refresh.Start.valueOf(o.getString("start").toUpperCase()),
                        done == null ? null : done.getLong(0) * 1000, done != null && done.getBoolean(1), clock));
            }
            Refresh.Result[] got = new Refresh.Result[1];
            long[] endedAt = {-1};
            Refresh r = new Refresh(scans, clock, result -> {
                assertEquals(id + ": ends once", null, got[0]);
                got[0] = result;
                endedAt[0] = clock.now;
            });
            r.start();
            clock.runUntil(60_000);
            JSONObject want = k.getJSONObject("want");
            assertEquals(id, want.getLong("ends_at") * 1000, endedAt[0]);
            assertEquals(id, strings(want.getJSONArray("finished")), got[0].finished);
            List<String> hints = new ArrayList<>();
            for (Refresh.Start h : got[0].hints) hints.add(h.name().toLowerCase());
            assertEquals(id, strings(want.getJSONArray("hints")), hints);
            assertEquals(id, want.getBoolean("wfd_searched"), got[0].wfdSearched);
            for (Refresh.Scan sc : scans) {
                FakeScan f = (FakeScan) sc;
                boolean unfinished = f.start == Refresh.Start.OK && (f.doneAtMs == null || f.doneAtMs > want.getLong("ends_at") * 1000);
                assertEquals(id + ": " + f.source + " cancelled at the end", unfinished, f.cancelled);
            }
        }
    }

    @Test
    public void thePhonesRefreshSearchesWifiDirect() {
        Clock clock = new Clock();
        FakeScan luch = new FakeScan("luch", Refresh.Start.OK, 4000L, true, clock);
        FakeScan sweep = new FakeScan("sweep", Refresh.Start.OK, 2000L, true, clock);
        FakeScan others = new FakeScan("others", Refresh.Start.OK, 5000L, true, clock);
        FakeScan wfd = new FakeScan(Refresh.WFD, Refresh.Start.OK, 8000L, true, clock);
        Refresh r = new Refresh(Refresh.phone(luch, sweep, others, wfd), clock, result -> {
        });
        r.start();
        assertTrue("Wi-Fi Direct searched on every pull", wfd.started);
        assertTrue(luch.started && sweep.started && others.started);
    }

    @Test
    public void aRefreshLeftEarlyEndsNothingAndStopsItsLooks() {
        Clock clock = new Clock();
        FakeScan wfd = new FakeScan(Refresh.WFD, Refresh.Start.OK, 8000L, true, clock);
        boolean[] ended = {false};
        Refresh r = new Refresh(Refresh.phone(wfd), clock, result -> ended[0] = true);
        r.start();
        r.cancel();
        clock.runUntil(60_000);
        assertTrue(wfd.cancelled);
        assertFalse("the page that left is not told", ended[0]);
    }
}
