// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A phone's camera for a computer (PROTOCOL.md 4q) against a fake computer: it says what protocol/examples say a
 * computer says, checks every answer against protocol/schema, and reads the media off its own UDP ports as luchd
 * does. luch-linux's camera tests play the phone against luchd with the same examples and the same
 * examples/camera_media.json, so the two sides are held to one text.
 */
public class CameraSessionTest {
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    /** A phone with two lenses, both encoders and a microphone; its "camera" sends what the test hands it. */
    private static final class Phone implements CameraSession.Host {
        final List<CameraWire.Lens> lenses = Arrays.asList(
                new CameraWire.Lens("0", "back", sizes(1920, 1080, 1280, 720, 640, 480), Arrays.asList(30, 60), true, 8f, 90),
                new CameraWire.Lens("1", "front", sizes(1280, 720, 640, 480), Collections.singletonList(30), false, 4f, 270));
        Set<String> encodable = new HashSet<>(Arrays.asList("video/hevc", "video/avc"));
        boolean permitted = true, background;
        CameraSession.Answer asked;
        boolean askedTapOnly;
        CameraSession.Plan plan;
        CameraSession.Events events;
        CameraOut out;
        int keyframes, opened, closed;

        @Override
        public List<CameraWire.Lens> lenses() {
            return lenses;
        }

        @Override
        public Set<String> encodable() {
            return encodable;
        }

        @Override
        public boolean microphone() {
            return true;
        }

        @Override
        public boolean opus() {
            return true;
        }

        @Override
        public boolean permitted(boolean video, boolean audio) {
            return permitted;
        }

        @Override
        public void ask(String computer, boolean video, boolean audio, boolean tapOnly, CameraSession.Answer answer) {
            asked = answer;
            askedTapOnly = tapOnly;
        }

        @Override
        public void withdraw() {
            asked = null;
        }

        @Override
        public void open(CameraSession.Plan p, CameraSession.Events e) {
            if (background) {
                background = false;
                e.failed("background", null);
                return;
            }
            opened++;
            plan = p;
            events = e;
            try {
                out = new CameraOut(p.local, p.peer, p.videoPort, p.audioPort, p.key);
            } catch (java.io.IOException io) {
                e.failed("failed", io.toString());
                return;
            }
            tell();
        }

        @Override
        public void change(CameraSession.Plan p) {
            plan = p;
            tell();
        }

        private void tell() {
            CameraWire.Video v = null;
            if (plan.lens != null) {
                v = new CameraWire.Video();
                v.codec = plan.videoMime;
                v.width = plan.width;
                v.height = plan.height;
                v.fps = plan.fps;
                v.lens = plan.lens.id;
                v.facing = plan.lens.facing;
                v.torch = plan.torch;
                v.zoom = plan.zoom;
                v.rotation = CameraWire.rotation(plan.lens.sensor, 0, "front".equals(plan.lens.facing));
            }
            events.on(v, plan.audioCodec);
        }

        @Override
        public void keyframe() {
            keyframes++;
        }

        @Override
        public void close() {
            closed++;
            if (out != null) out.close();
            out = null;
        }
    }

    private static List<int[]> sizes(int... wh) {
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < wh.length; i += 2) out.add(new int[] {wh[i], wh[i + 1]});
        return out;
    }

    /** The computer's end of a control connection: what the phone said on it, each line checked against its schema. */
    private static final class Computer implements MirrorSession.Control {
        final List<JSONObject> heard = new ArrayList<>();
        final DatagramSocket video, audio;

        Computer() throws Exception {
            video = new DatagramSocket(0, LOOPBACK);
            audio = new DatagramSocket(0, LOOPBACK);
            video.setSoTimeout(2000);
            audio.setSoTimeout(2000);
        }

        @Override
        public void send(JSONObject msg) {
            try {
                assertEquals(msg.toString(), Collections.emptyList(), ProtocolSchema.errors("camera_state", msg.toString()));
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
            heard.add(msg);
        }

        JSONObject last() {
            return heard.get(heard.size() - 1);
        }

        /** An example's camera_start with this computer's own ports, as luchd fills them in. */
        JSONObject start(String example) throws Exception {
            JSONObject m = example("camera_start/" + example);
            if (m.has("video_port")) m.put("video_port", video.getLocalPort());
            if (m.has("audio_port")) m.put("audio_port", audio.getLocalPort());
            assertEquals(Collections.emptyList(), ProtocolSchema.errors("camera_start", m.toString()));
            return m;
        }

        void close() {
            video.close();
            audio.close();
        }
    }

    private static JSONObject example(String path) throws Exception {
        File f = new File(ProtocolSchema.DIR, "examples/" + path + (path.endsWith(".json") ? "" : ".json"));
        return new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
    }

    private static CameraConsent consent() {
        String[] kept = {""};
        return new CameraConsent(new CameraConsent.Store() {
            @Override
            public String load() {
                return kept[0];
            }

            @Override
            public void save(String json) {
                kept[0] = json;
            }
        });
    }

    private Phone phone;
    private CameraConsent consent;
    private CameraSession session;
    private Computer laptop;
    private static final String FP = "aa11";

    @Before
    public void up() throws Exception {
        phone = new Phone();
        consent = consent();
        session = new CameraSession(phone, consent);
        laptop = new Computer();
    }

    @After
    public void down() {
        phone.close();
        laptop.close();
    }

    private void start(Computer c, String fp, String example) throws Exception {
        session.start(c, fp, "Linux Laptop", c.start(example), LOOPBACK, LOOPBACK);
    }

    @Test
    public void theFirstTimeThePersonIsAskedAndAYesStartsBoth() throws Exception {
        start(laptop, FP, "camera-and-microphone");
        assertEquals("asking", laptop.last().getString("state"));
        assertNotNull(phone.asked);
        assertFalse(phone.askedTapOnly);
        assertEquals(0, phone.opened);
        phone.asked.allow(false);
        JSONObject on = laptop.last();
        assertEquals("on", on.getString("state"));
        assertFalse(on.has("remembered"));
        // the computer's first codec the phone encodes, the size asked for, the back lens
        JSONObject v = on.getJSONObject("video");
        assertEquals("video/hevc", v.getString("codec"));
        assertEquals(1280, v.getInt("width"));
        assertEquals(720, v.getInt("height"));
        assertEquals(30, v.getInt("fps"));
        assertEquals("0", v.getString("lens"));
        assertEquals("back", v.getString("facing"));
        assertEquals(90, v.getInt("rotation"));
        JSONObject a = on.getJSONObject("audio");
        assertEquals("audio/pcm", a.getString("codec"));
        assertEquals(1, a.getInt("channels"));
        assertEquals(5, a.getInt("frame_ms"));
        // Allow is for this connection, not for ever
        assertEquals(CameraConsent.Rule.ASK, consent.rule(FP));
        assertEquals("Linux Laptop", session.usedBy());
    }

    @Test
    public void theMediaIsTheSharedVectorsByteForByte() throws Exception {
        JSONObject vector = example("camera_media");
        consent.setRule(FP, CameraConsent.Rule.START);
        start(laptop, FP, "camera-and-microphone");
        assertEquals("on", laptop.last().getString("state"));
        // the example's key is the vector's
        assertArrayEquals(CameraWire.base64(vector.getString("key")), phone.plan.key);

        JSONObject video = vector.getJSONObject("video");
        byte[] frame = unhex(video.getString("frame"));
        for (int i = 0; i < video.getInt("seq"); i++) {
            phone.out.video(new byte[] {1, 2, 3}, false, 5, 0);
            laptop.video.receive(new DatagramPacket(new byte[2048], 2048));
        }
        phone.out.video(frame, video.getBoolean("idr"), video.getLong("pts_us"), video.getInt("host"));
        JSONArray want = video.getJSONArray("datagrams");
        byte[][] got = new byte[want.length()][];
        for (int i = 0; i < want.length(); i++) {
            got[i] = receive(laptop.video);
            assertEquals("video datagram " + i, want.getString(i), Pairing.hex(got[i]));
        }
        // and the computer's way back: the shards joined, opened under the key, are the frame
        assertArrayEquals(frame, open(phone.plan.key, got));

        JSONObject head = vector.getJSONObject("opus_head");
        phone.out.sound(unhex(head.getString("frame")), true, head.getLong("pts_us"));
        assertEquals(head.getString("datagram"), Pairing.hex(receive(laptop.audio)));
        assertArrayEquals(unhex(head.getString("frame")), CameraWire.opusHead());

        JSONObject audio = vector.getJSONObject("audio");
        for (int i = 0; i < audio.getInt("seq"); i++) {
            phone.out.sound(new byte[480], false, 5);
            receive(laptop.audio);
        }
        phone.out.sound(unhex(audio.getString("frame")), false, audio.getLong("pts_us"));
        byte[] packet = receive(laptop.audio);
        assertEquals(audio.getString("datagram"), Pairing.hex(packet));
        assertArrayEquals(unhex(audio.getString("frame")), open(phone.plan.key, new byte[][] {packet}));
    }

    private static byte[] receive(DatagramSocket s) throws Exception {
        DatagramPacket p = new DatagramPacket(new byte[2048], 2048);
        s.receive(p);
        return Arrays.copyOf(p.getData(), p.getLength());
    }

    /** A frame out of its datagrams, as a receiver of section 4 opens it. */
    private static byte[] open(byte[] key, byte[][] datagrams) throws Exception {
        ByteBuffer h = ByteBuffer.wrap(datagrams[0]);
        int kind = h.get(0);
        long seq = h.getInt(8) & 0xFFFFFFFFL;
        int len = h.getInt(16);
        assertEquals(datagrams.length, h.getShort(4));
        byte[] wire = new byte[len];
        int at = 0;
        for (byte[] d : datagrams) {
            System.arraycopy(d, MirrorSession.HEADER, wire, at, d.length - MirrorSession.HEADER);
            at += d.length - MirrorSession.HEADER;
        }
        assertEquals(len, at);
        int n = new MediaCrypt(key).open(kind, seq, MediaCrypt.aad(datagrams[0], 0), wire, 0, len);
        assertTrue("the frame opens", n >= 0);
        return Arrays.copyOf(wire, n);
    }

    private static byte[] unhex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    @Test
    public void alwaysAllowStartsTheNextOneAtOnce() throws Exception {
        start(laptop, FP, "microphone-only");
        phone.asked.allow(true);
        assertEquals(CameraConsent.Rule.START, consent.rule(FP));
        session.closeFrom(laptop);
        assertNull(session.usedBy());

        Computer again = new Computer();
        try {
            start(again, FP, "microphone-only");
            assertEquals(1, again.heard.size());
            JSONObject on = again.last();
            assertEquals("on", on.getString("state"));
            assertTrue(on.getBoolean("remembered"));
            // the microphone alone: no picture, no lens opened
            assertFalse(on.has("video"));
            assertNull(phone.plan.lens);
            assertEquals(0, phone.plan.videoPort);
            assertEquals("audio/pcm", on.getJSONObject("audio").getString("codec"));
        } finally {
            again.close();
        }
    }

    @Test
    public void theCameraAloneAtTheSizeAndRateAsked() throws Exception {
        consent.setRule(FP, CameraConsent.Rule.START);
        start(laptop, FP, "camera-only");
        JSONObject on = laptop.last();
        assertFalse(on.has("audio"));
        JSONObject v = on.getJSONObject("video");
        assertEquals("video/avc", v.getString("codec"));
        assertEquals(1920, v.getInt("width"));
        assertEquals(1080, v.getInt("height"));
        assertEquals(60, v.getInt("fps"));
        assertNull(phone.plan.audioCodec);
    }

    @Test
    public void denyTimeoutAndNever() throws Exception {
        start(laptop, FP, "camera-only");
        phone.asked.deny();
        assertEquals("denied", laptop.last().getString("reason"));
        assertNull(session.usedBy());

        start(laptop, FP, "camera-only");
        phone.asked.timeout();
        assertEquals("timeout", laptop.last().getString("reason"));

        start(laptop, FP, "camera-only");
        phone.asked.dismissed();
        assertEquals("dismissed", laptop.last().getString("reason"));

        consent.setRule(FP, CameraConsent.Rule.NEVER);
        int before = laptop.heard.size();
        start(laptop, FP, "camera-only");
        assertEquals(before + 1, laptop.heard.size());
        assertEquals("never", laptop.last().getString("reason"));
        assertEquals(0, phone.opened);

        consent.setRule(FP, CameraConsent.Rule.ASK);
        consent.setOffered(false);
        start(laptop, FP, "camera-only");
        assertEquals("never", laptop.last().getString("reason"));
    }

    @Test
    public void oneComputerAtATime() throws Exception {
        consent.setRule(FP, CameraConsent.Rule.START);
        consent.setRule("bb22", CameraConsent.Rule.START);
        start(laptop, FP, "camera-only");
        Computer other = new Computer();
        try {
            session.start(other, "bb22", "Office PC", other.start("camera-only"), LOOPBACK, LOOPBACK);
            assertEquals("off", other.last().getString("state"));
            assertEquals("busy", other.last().getString("reason"));
            assertEquals("Linux Laptop is using the camera", other.last().getString("detail"));
            // and the first goes on
            assertEquals("Linux Laptop", session.usedBy());
            session.closeFrom(laptop);
            session.start(other, "bb22", "Office PC", other.start("camera-only"), LOOPBACK, LOOPBACK);
            assertEquals("on", other.last().getString("state"));
        } finally {
            other.close();
        }
    }

    @Test
    public void aLaterStartOnTheConnectionReplacesTheFirstWithoutAsking() throws Exception {
        start(laptop, FP, "camera-only");
        phone.asked.allow(false);
        assertEquals(1, phone.opened);
        phone.asked = null;
        start(laptop, FP, "camera-and-microphone");
        assertNull("nobody is asked again", phone.asked);
        assertEquals(2, phone.opened);
        JSONObject on = laptop.last();
        assertEquals("on", on.getString("state"));
        assertTrue(on.has("audio"));
        assertFalse(on.has("remembered"));
    }

    @Test
    public void cameraSetChangesLensTorchZoomAndSize() throws Exception {
        consent.setRule(FP, CameraConsent.Rule.START);
        start(laptop, FP, "camera-and-microphone");

        JSONObject set = example("camera_set/torch-and-zoom");
        assertEquals(Collections.emptyList(), ProtocolSchema.errors("camera_set", set.toString()));
        session.set(laptop, set);
        JSONObject v = laptop.last().getJSONObject("video");
        assertTrue(v.getBoolean("torch"));
        assertEquals(2.5, v.getDouble("zoom"), 1e-6);

        session.set(laptop, example("camera_set/lens"));
        v = laptop.last().getJSONObject("video");
        assertEquals("1", v.getString("lens"));
        assertEquals("front", v.getString("facing"));
        assertTrue(v.getBoolean("mirrored"));
        // the front lens has no light, and a new lens starts unzoomed
        assertFalse(v.getBoolean("torch"));
        assertEquals(1.0, v.getDouble("zoom"), 1e-6);
        assertEquals(270, v.getInt("rotation"));

        // 1920x1080 is more than the front lens makes: its largest of that shape
        session.set(laptop, example("camera_set/size"));
        v = laptop.last().getJSONObject("video");
        assertEquals(1280, v.getInt("width"));
        assertEquals(720, v.getInt("height"));

        session.set(laptop, new JSONObject().put("t", "camera_set").put("torch", true).put("zoom", 99));
        v = laptop.last().getJSONObject("video");
        assertFalse(v.getBoolean("torch"));
        assertEquals(4.0, v.getDouble("zoom"), 1e-6);

        session.set(laptop, new JSONObject().put("t", "camera_set").put("lens", "next"));
        assertEquals("0", laptop.last().getJSONObject("video").getString("lens"));
        // the lens last used for this computer is what its next start without one gets
        assertEquals("0", consent.lens(FP));

        session.keyframe(laptop);
        assertEquals(1, phone.keyframes);
        // the audio stays said in every state
        assertEquals("audio/pcm", laptop.last().getJSONObject("audio").getString("codec"));
    }

    @Test
    public void stopAndStopOnThePhone() throws Exception {
        consent.setRule(FP, CameraConsent.Rule.START);
        start(laptop, FP, "camera-only");
        session.stop(laptop);
        assertEquals("stopped", laptop.last().getString("reason"));
        assertNull(session.usedBy());
        assertTrue(phone.closed > 0);

        start(laptop, FP, "camera-only");
        session.stopHere();
        assertEquals("stopped_here", laptop.last().getString("reason"));
        assertNull(session.usedBy());
    }

    @Test
    public void aStartTheSystemRefusesFromTheBackgroundWaitsForATap() throws Exception {
        consent.setRule(FP, CameraConsent.Rule.START);
        phone.background = true;
        start(laptop, FP, "camera-only");
        assertEquals("asking", laptop.last().getString("state"));
        assertTrue("only a tap is wanted", phone.askedTapOnly);
        phone.asked.allow(false);
        assertEquals("on", laptop.last().getString("state"));

        // nobody taps: the reason is Android's, not the person's
        session.closeFrom(laptop);
        phone.background = true;
        start(laptop, FP, "camera-only");
        phone.asked.timeout();
        assertEquals("background", laptop.last().getString("reason"));
    }

    @Test
    public void withoutTheSystemsPermissionThePersonIsAskedEvenWhenItStartsAtOnce() throws Exception {
        consent.setRule(FP, CameraConsent.Rule.START);
        phone.permitted = false;
        start(laptop, FP, "camera-only");
        assertEquals("asking", laptop.last().getString("state"));
        phone.asked.noPermission();
        assertEquals("no_permission", laptop.last().getString("reason"));
    }

    @Test
    public void whatThePhoneCannotMakeIsRefusedInWords() throws Exception {
        consent.setRule(FP, CameraConsent.Rule.START);
        phone.encodable = new HashSet<>(Collections.singletonList("video/hevc"));
        start(laptop, FP, "camera-only");   // asks for H.264 alone
        assertEquals("failed", laptop.last().getString("reason"));

        JSONObject m = laptop.start("camera-and-microphone");
        m.getJSONObject("video").put("lens", "external");
        session.start(laptop, FP, "Linux Laptop", m, LOOPBACK, LOOPBACK);
        assertEquals("no_camera", laptop.last().getString("reason"));

        m = laptop.start("camera-only");
        m.put("key", "AAAA");
        session.start(laptop, FP, "Linux Laptop", m, LOOPBACK, LOOPBACK);
        assertEquals("failed", laptop.last().getString("reason"));
        assertEquals(0, phone.opened);
    }

    @Test
    public void everyExampleOfTheSchemasIsOneAndEveryWrongOneIsNot() throws Exception {
        int seen = 0;
        for (String message : new String[] {"camera_start", "camera_state", "camera_set"}) {
            for (File f : list("examples/" + message)) {
                assertEquals(f.getPath(), Collections.emptyList(), ProtocolSchema.errors(message, text(f)));
                seen++;
            }
            for (File f : list("invalid/" + message)) {
                assertFalse(f.getPath(), ProtocolSchema.errors(message, text(f)).isEmpty());
                seen++;
            }
        }
        assertTrue(seen >= 25);
    }

    @Test
    public void theWelcomeSaysTheLensesAndValidates() throws Exception {
        JSONObject camera = CameraWire.welcome(phone.lenses, Arrays.asList("video/hevc", "video/avc"),
                Arrays.asList("audio/pcm", "audio/opus"));
        JSONObject w = new JSONObject().put("t", "welcome").put("v", 1).put("id", "7d3c2b1a-0f9e-4d8c-b7a6-5e4d3c2b1a09")
                .put("name", "Pixel").put("camera", camera);
        assertEquals(Collections.emptyList(), ProtocolSchema.errors("welcome", w.toString()));
        JSONObject back = camera.getJSONArray("lenses").getJSONObject(0);
        assertEquals("back", back.getString("facing"));
        assertEquals("1920x1080", back.getString("max"));
        // a phone with a microphone and no camera still offers the microphone; one with neither offers nothing
        JSONObject mic = CameraWire.welcome(Collections.emptyList(), Collections.emptyList(), Collections.singletonList("audio/pcm"));
        assertEquals(0, mic.getJSONArray("lenses").length());
        assertEquals(Collections.emptyList(), ProtocolSchema.errors("welcome", w.put("camera", mic).toString()));
        assertNull(CameraWire.welcome(phone.lenses, Collections.emptyList(), Collections.emptyList()));
    }

    private static List<File> list(String dir) {
        File[] files = new File(ProtocolSchema.DIR, dir).listFiles((d, n) -> n.endsWith(".json"));
        assertNotNull(dir, files);
        Arrays.sort(files);
        return Arrays.asList(files);
    }

    private static String text(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void startWithoutAskingFromAnAllowedComputerOnlyAndTakenBack() throws Exception {
        consent.setRule(FP, CameraConsent.Rule.START);
        start(laptop, FP, "camera-and-microphone");
        assertNull("not asked", phone.asked);
        assertEquals("on", laptop.last().getString("state"));
        assertTrue(laptop.last().optBoolean("remembered"));
        session.stop(laptop);
        // another computer is asked about
        Computer other = new Computer();
        try {
            start(other, "bb22", "camera-and-microphone");
            assertEquals("asking", other.last().getString("state"));
            phone.asked.deny();
            assertEquals("denied", other.last().getString("reason"));
        } finally {
            other.close();
        }
        // the decision taken back on the phone: asked about again
        consent.setRule(FP, CameraConsent.Rule.ASK);
        Computer again = new Computer();
        try {
            start(again, FP, "camera-and-microphone");
            assertEquals("asking", again.last().getString("state"));
        } finally {
            again.close();
        }
    }

    @Test
    public void theMicrophoneAloneWhenThePersonSaidSo() throws Exception {
        consent.setRule(FP, CameraConsent.Rule.START);
        consent.setMicOnly(true);
        start(laptop, FP, "camera-and-microphone");
        JSONObject on = laptop.last();
        assertEquals("on", on.getString("state"));
        assertFalse("no picture", on.has("video"));
        assertTrue(on.has("audio"));
        assertNull(phone.plan.lens);
        session.stop(laptop);
        // the picture alone asked for: refused, said why
        Computer cam = new Computer();
        try {
            JSONObject m = cam.start("camera-and-microphone");
            m.remove("audio");
            m.remove("audio_port");
            session.start(cam, FP, "Linux Laptop", m, LOOPBACK, LOOPBACK);
            assertEquals("off", cam.last().getString("state"));
            assertEquals("no_camera", cam.last().getString("reason"));
        } finally {
            cam.close();
        }
    }

    @Test
    public void theCapsAndTheFacingThePersonChoseHold() throws Exception {
        consent.setRule(FP, CameraConsent.Rule.START);
        consent.setMaxHeight(480);
        consent.setMaxFps(15);
        consent.setFacing("front");
        // a computer that names no lens: the person's facing
        JSONObject m = laptop.start("camera-and-microphone");
        m.getJSONObject("video").remove("lens");
        session.start(laptop, FP, "Linux Laptop", m, LOOPBACK, LOOPBACK);
        JSONObject v = laptop.last().getJSONObject("video");
        assertEquals("1", v.getString("lens"));
        assertEquals("front", v.getString("facing"));
        assertEquals(480, v.getInt("height"));
        // the lens has 30 only: its lowest when every rate is over the cap
        assertEquals(30, v.getInt("fps"));
        // a bigger size asked later is held too
        session.set(laptop, new JSONObject().put("lens", "0").put("width", 1920).put("height", 1080).put("fps", 60));
        v = laptop.last().getJSONObject("video");
        assertEquals("0", v.getString("lens"));
        assertEquals(480, v.getInt("height"));
        assertEquals(30, v.getInt("fps"));
    }

    @Test
    public void aChangeOnThePhoneIsToldToTheComputer() throws Exception {
        consent.setRule(FP, CameraConsent.Rule.START);
        assertNull(session.current());
        start(laptop, FP, "camera-and-microphone");
        CameraSession.Plan p = session.current();
        assertNotNull(p);
        assertEquals("0", p.lens.id);
        session.setHere(new JSONObject().put("torch", true).put("zoom", 2.5));
        JSONObject v = laptop.last().getJSONObject("video");
        assertTrue(v.getBoolean("torch"));
        assertEquals(2.5, v.getDouble("zoom"), 0.001);
        session.setHere(new JSONObject().put("lens", "next"));
        assertEquals("front", laptop.last().getJSONObject("video").getString("facing"));
        // the copy given out is not the session's own
        p.zoom = 7f;
        assertEquals(1f, session.current().zoom, 0.001);
        session.stopHere();
        assertEquals("stopped_here", laptop.last().getString("reason"));
        assertNull(session.current());
    }
}
