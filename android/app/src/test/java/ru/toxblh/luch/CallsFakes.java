// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** What the calls tests share: a phone whose telephony is a list of what was asked of it, a computer, the examples. */
final class CallsFakes {
    private CallsFakes() {
    }

    /** protocol/examples/&lt;message&gt;/&lt;name&gt;.json, the same files luch-linux's tests read. */
    static JSONObject example(String message, String name) throws Exception {
        File f = new File(ProtocolSchema.DIR, "examples/" + message + "/" + name + ".json");
        return new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
    }

    static String[] examples(String message) {
        String[] names = new File(ProtocolSchema.DIR, "examples/" + message).list();
        Arrays.sort(names);
        for (int i = 0; i < names.length; i++) names[i] = names[i].replace(".json", "");
        return names;
    }

    /** Whether two JSON texts are the same value, whatever the order of their fields. */
    static boolean same(JSONObject a, JSONObject b) throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper m = new com.fasterxml.jackson.databind.ObjectMapper();
        return m.readTree(a.toString()).equals(m.readTree(b.toString()));
    }

    /** The phone's telephony: remembers what it was asked, fails as told. */
    static final class Phone implements CallActions {
        final List<String> did = new ArrayList<>();
        Set<String> can = new HashSet<>(Arrays.asList("answer", "decline", "hangup", "dial", "mute"));
        String fail;

        @Override
        public Set<String> can() {
            return can;
        }

        private String did(String what) {
            did.add(what);
            return fail;
        }

        @Override
        public String answer() {
            return did("answer");
        }

        @Override
        public String decline() {
            return did("decline");
        }

        @Override
        public String hangup() {
            return did("hangup");
        }

        @Override
        public String dial(String number) {
            return did("dial " + number);
        }

        @Override
        public String mute(boolean on) {
            return did("mute " + on);
        }
    }

    /** A computer's connection: what the phone sent it. */
    static final class Computer implements CallsHub.Sink {
        final List<JSONObject> got = new ArrayList<>();

        @Override
        public void send(JSONObject msg) {
            got.add(msg);
        }

        JSONObject last() {
            return got.get(got.size() - 1);
        }
    }

    static final class Memory implements Gate.Store {
        String json = "";

        @Override
        public String load() {
            return json;
        }

        @Override
        public void save(String j) {
            json = j;
        }
    }

    /** A hub over fakes: {@link #paired} is who is paired, {@link #lines} its log, {@link #watching} its last word. */
    static final class Rig {
        final Collection<String> paired = new HashSet<>();
        final List<String> lines = new ArrayList<>();
        final Phone phone = new Phone();
        final Memory memory = new Memory();
        final CallsConsent consent = new CallsConsent(memory);
        Boolean watching;
        String voiceUnavailable = "no shell access";
        CallVoice.Port port;
        final CallsHub hub = new CallsHub(consent, () -> paired, phone, new CallsHub.Watch() {
            @Override
            public void watching(boolean on) {
                watching = on;
            }

            @Override
            public boolean permitted() {
                return permitted;
            }
        }, new CallsHub.Voices() {
            @Override
            public String unavailable() {
                return voiceUnavailable;
            }

            @Override
            public CallVoice.Port open(int rate, int frameMs) {
                return port;
            }
        }, lines::add);

        /** The phone's person: what they were asked, answered by the test. */
        final List<String> asked = new ArrayList<>();
        CallsHub.Answer answer;
        /** What was said on computers' ask ports. */
        final List<String> told = new ArrayList<>();
        final Radio radio = new Radio();
        long now = 1_000_000;
        boolean permitted = true;

        {
            hub.wire((fp, name, want, a) -> {
                asked.add(name + " wants " + want);
                answer = a;
            }, (fp, mode) -> told.add(fp + " " + mode), new CallsBt(radio, () -> now), () -> now);
        }

        /** Pairs a computer and switches calls on for it. */
        Rig on(String fp) {
            paired.add(fp);
            hub.set(fp, true);
            return this;
        }
    }

    /** The phone's Bluetooth: bonds as told. */
    static final class Radio implements CallsBt.Radio {
        String problem;
        final Set<String> bonded = new HashSet<>(), hfp = new HashSet<>();
        final List<String> did = new ArrayList<>();
        boolean refuses;
        CallsBt.Events events;

        @Override
        public String problem() {
            return problem;
        }

        @Override
        public boolean bonded(String addr) {
            return bonded.contains(addr);
        }

        @Override
        public boolean bond(String addr, CallsBt.Events e) {
            did.add("bond " + addr);
            events = e;
            return !refuses;
        }

        @Override
        public boolean hfp(String addr) {
            return hfp.contains(addr);
        }

        @Override
        public void done() {
            did.add("done");
        }
    }
}
