// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * What the phone shows of a TV's show and the controls it offers (PROTOCOL.md 4o; rows of luch-parity's
 * spec/show.json, which runs them all through the parity driver), and a press sent on a connection of its own.
 */
public class TvShowTest {
    private static TvShow of(String show) throws Exception {
        TvShow s = new TvShow();
        s.welcome(new JSONObject("{\"t\":\"welcome\"" + (show == null ? "" : ",\"show\":" + show) + "}"));
        return s;
    }

    private static String buttons(TvShow s) {
        StringBuilder b = new StringBuilder();
        for (TvShow.Button x : s.buttons()) b.append(x.label).append('|');
        return b.toString();
    }

    @Test
    public void aVideoFromTheLaptop() throws Exception {
        TvShow s = of("{\"kind\":\"media\",\"from\":{\"id\":\"l\",\"name\":\"Linux Laptop\"},\"title\":\"Big Buck Bunny\","
                + "\"state\":\"paused\",\"can\":[\"play\",\"pause\",\"toggle\",\"seek\",\"skip\",\"stop\",\"next\",\"prev\"]}");
        assertEquals("⏸ paused Big Buck Bunny from Linux Laptop", s.text("me"));
        assertEquals("Previous|Play|Back 10 s|Forward 10 s|Next|Stop the show|", buttons(s));
        assertEquals("{\"t\":\"media_cmd\",\"do\":\"skip\",\"by\":-10}".length(), s.buttons().get(2).command().toString().length());
    }

    @Test
    public void anAppOpenedOnTheTv() throws Exception {
        TvShow s = of("{\"kind\":\"app\",\"from\":{\"id\":\"p\",\"name\":\"Pixel 8\"},\"title\":\"YouTube\",\"can\":[\"stop\"]}");
        assertEquals("▶ showing YouTube from Pixel 8", s.text("me"));
        assertEquals("Stop the show|", buttons(s));
        assertEquals("▶ showing an app from this device", of("{\"kind\":\"app\",\"from\":{\"id\":\"me\"},\"can\":[\"stop\"]}").text("me"));
    }

    @Test
    public void ownBusyNoneAndOld() throws Exception {
        assertEquals("▶ showing screen from this device", of("{\"kind\":\"mirror\",\"from\":{\"id\":\"me\",\"name\":\"X\"}}").text("me"));
        assertEquals("▶ busy", of("{\"kind\":\"busy\"}").text("me"));
        assertEquals("", of("{\"kind\":\"none\"}").text("me"));
        assertEquals("", of(null).text("me"));
        assertEquals("", of("{\"kind\":\"game\"}").text("me"));
        assertEquals("▶ showing Film from another device", of("{\"kind\":\"media\",\"title\":\"Film\"}").text("me"));
    }

    @Test
    public void pagesTitlesAndCuts() throws Exception {
        assertEquals("▶ showing slides.pdf 3/12 from L",
                of("{\"kind\":\"doc\",\"from\":{\"id\":\"l\",\"name\":\"L\"},\"title\":\"slides.pdf\",\"at\":2,\"of\":12}").text("me"));
        String a59 = new String(new char[59]).replace('\0', 'A');
        assertEquals("▶ showing " + a59 + "… from L",
                of("{\"kind\":\"media\",\"from\":{\"id\":\"l\",\"name\":\"L\"},\"title\":\"" + a59 + " BCDEF\"}").text("me"));
        assertEquals("▶ showing Big Buck Bunny from L",
                of("{\"kind\":\"media\",\"from\":{\"id\":\"l\",\"name\":\"L\"},\"title\":\"  Big\\n\\nBuck\\u200b Bunny \"}").text("me"));
        assertEquals("Play|", buttons(of("{\"kind\":\"mirror\",\"state\":\"paused\",\"can\":[\"toggle\"]}")));
        assertEquals("toggle", of("{\"kind\":\"mirror\",\"state\":\"paused\",\"can\":[\"toggle\"]}").buttons().get(0).what);
    }

    @Test
    public void laterLines() throws Exception {
        TvShow s = of("{\"kind\":\"media\",\"title\":\"Film\",\"from\":{\"id\":\"l\",\"name\":\"L\"}}");
        s.heard(new JSONObject("{\"t\":\"show_state\"}"));
        assertEquals("▶ showing Film from L", s.text("me"));
        s.probeFailed(60_000);
        assertEquals("▶ showing Film from L", s.text("me"));
        s.probeFailed(121_000);
        assertEquals("", s.text("me"));
        s.heard(new JSONObject("{\"t\":\"show_state\",\"show\":{\"kind\":\"busy\"}}"));
        assertEquals("▶ busy", s.text("me"));
    }

    /** A TV on localhost: takes the hello, sends the welcome, then answers the media_cmd with {@code answer}. */
    private static String press(String answer, List<String> got) throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            Thread tv = new Thread(() -> {
                try (Socket c = server.accept()) {
                    BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
                    OutputStream out = c.getOutputStream();
                    for (String line; (line = in.readLine()) != null; ) {
                        got.add(line);
                        String t = new JSONObject(line).optString("t");
                        if (t.equals("media_cmd") && answer != null) out.write((answer + "\n").getBytes(StandardCharsets.UTF_8));
                        if (t.equals("bye")) return;
                    }
                } catch (Exception ignored) {
                    // the test's end
                }
            });
            tv.start();
            Socket s = new Socket();
            s.connect(new InetSocketAddress("127.0.0.1", server.getLocalPort()), 1000);
            Link l = new Link(s, null, null);
            l.send(new JSONObject().put("t", "hello").put("id", "me").put("want", new org.json.JSONArray().put("control")));
            String no = ShowControl.send(l, new TvShow.Button("pause", null, "Pause").command(), null);
            tv.join(3000);
            return no;
        }
    }

    /**
     * The short query on a plain port (a TV not paired with, or paired but heard only there) takes its show as busy or
     * none, whatever the receiver says there: no title, sender or buttons from it (PROTOCOL.md 4o).
     */
    @Test
    public void aPlainPortsShowIsBusyAtMost() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            Thread tv = new Thread(() -> {
                try (Socket c = server.accept()) {
                    new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8)).readLine();
                    OutputStream o = c.getOutputStream();
                    o.write(("{\"t\":\"welcome\",\"volume\":{\"level\":35,\"muted\":false},\"show\":{\"kind\":\"media\","
                            + "\"from\":{\"id\":\"x\",\"name\":\"Phone\"},\"title\":\"Film\",\"can\":[\"pause\",\"stop\"]}}\n")
                            .getBytes(StandardCharsets.UTF_8));
                    o.flush();
                    Thread.sleep(300);
                } catch (Exception ignored) {
                }
            });
            tv.start();
            Luch.Receiver to = new Luch.Receiver("r1", "TV", "TV", "127.0.0.1", server.getLocalPort(), "", 0);
            Link.Pins none = new Link.Pins() {
                @Override
                public String get(String id) {
                    return null;
                }

                @Override
                public void put(String id, String fp) {
                }
            };
            JSONObject w = Link.query(() -> {
                throw new AssertionError("no key for an unpaired TV");
            }, none, (s, at) -> false, to, new JSONObject().put("t", "hello").put("id", "me"), 1500);
            tv.join(3000);
            TvShow s = new TvShow();
            s.welcome(w);
            assertEquals(35, w.getJSONObject("volume").getInt("level"));
            assertEquals("▶ busy", s.text("me"));
            assertEquals("", buttons(s));
        }
        assertEquals("{\"show\":{\"kind\":\"none\"}}",
                Link.plainShow(new JSONObject("{\"show\":{\"kind\":\"none\"}}")).toString());
        assertEquals("{\"t\":\"welcome\"}", Link.plainShow(new JSONObject("{\"t\":\"welcome\"}")).toString());
        assertNull(Link.plainShow(null));
    }

    @Test
    public void aPressIsTheCommandThenBye() throws Exception {
        List<String> got = new ArrayList<>();
        long t = System.currentTimeMillis();
        assertNull(press(null, got));
        assertTrue("silence is a yes, after a moment", System.currentTimeMillis() - t < ShowControl.REFUSAL_MS + 1000);
        assertEquals("media_cmd", new JSONObject(got.get(1)).getString("t"));
        assertEquals("pause", new JSONObject(got.get(1)).getString("do"));
        assertEquals("bye", new JSONObject(got.get(got.size() - 1)).getString("t"));
    }

    @Test
    public void theTvsRefusalIsSaid() throws Exception {
        assertEquals("this show cannot pause now",
                press("{\"t\":\"error\",\"code\":\"cannot\",\"for\":\"media_cmd\",\"detail\":\"this show cannot pause now\"}",
                        new ArrayList<>()));
    }
}
