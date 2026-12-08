// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assume.assumeTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.os.Debug;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Map;
import java.util.TreeMap;

/**
 * Long sessions and many short ones, for profiling and leak hunting (not part of a normal run): each test runs only
 * when asked, {@code -e soak <name>} with {@code -e cycles N} or {@code -e minutes M}. Every few cycles it logs the
 * process's Java heap after a GC, native heap, threads and file descriptors under the tag LuchSoak.
 */
@RunWith(AndroidJUnit4.class)
public class SoakTest {
    private Instrumentation instrumentation;
    private Context context;

    @Before
    public void setUp() throws Exception {
        // Nothing is woken or started unless a soak is asked for: a run of every test passes through here.
        assumeTrue("no soak asked for", !arg("soak", "").isEmpty());
        instrumentation = InstrumentationRegistry.getInstrumentation();
        context = instrumentation.getTargetContext();
        shell("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW allow");
        shell("input keyevent KEYCODE_WAKEUP");
        shell("wm dismiss-keyguard");
        LuchService.start(context);
    }

    private static String arg(String name, String fallback) {
        String v = InstrumentationRegistry.getArguments().getString(name);
        return v == null ? fallback : v;
    }

    private static void want(String name) {
        assumeTrue("soak " + name + " not asked for", name.equals(arg("soak", "")));
    }

    @Test
    public void mirrorCycles() throws Exception {
        want("mirror");
        int cycles = Integer.parseInt(arg("cycles", "50"));
        long ms = Long.parseLong(arg("sessionMs", "3000"));
        sample("mirror", 0);
        for (int c = 1; c <= cycles; c++) {
            TestSender s = TestSender.connect(10_000);
            s.hello("mirror");
            waitBench();
            JSONObject ready = s.start(new JSONObject().put("codec", "audio/opus").put("rate", 48000)
                    .put("channels", 2).put("frame_ms", 5));
            s.sendOpusHead(ready.getInt("audio_port"));
            Thread audio = s.streamSilence(ready.getInt("audio_port"), ms);
            s.stream(ready.getInt("video_port"), ms);
            audio.join();
            s.close();
            waitGone(() -> MirrorSession.current == null && !MirrorActivity.isShown());
            shell("input keyevent KEYCODE_HOME");
            SystemClock.sleep(500);
            if (c % 5 == 0 || c == 1) sample("mirror", c);
            if (c == 2) dump("mirror-start");
        }
        SystemClock.sleep(3000);
        sample("mirror-end", cycles);
        threads("mirror-end");
        dump("mirror-end");
    }

    @Test
    public void mirrorLong() throws Exception {
        want("mirrorLong");
        int minutes = Integer.parseInt(arg("minutes", "30"));
        TestSender s = TestSender.connect(10_000);
        s.hello("mirror");
        waitBench();
        JSONObject ready = s.start(new JSONObject().put("codec", "audio/opus").put("rate", 48000)
                .put("channels", 2).put("frame_ms", 5));
        s.sendOpusHead(ready.getInt("audio_port"));
        // A real sender reads its control connection all along: the receiver's pings must be answered or it ends.
        Thread pong = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    s.next(1_000);
                } catch (InterruptedException | java.io.IOException gone) {
                    // interrupted, or the connection is closed: nothing more to answer (no spinning on a dead socket)
                    return;
                } catch (Throwable quiet) {
                    // a quiet second: read on
                }
            }
        }, "soak-pong");
        pong.setDaemon(true);
        pong.start();
        sample("long", 0);
        Thread warm = s.streamSilence(ready.getInt("audio_port"), 60_000);
        s.stream(ready.getInt("video_port"), 60_000);
        warm.join();
        dump("long-start");
        for (int m = 1; m <= minutes; m++) {
            Thread audio = s.streamSilence(ready.getInt("audio_port"), 60_000);
            s.stream(ready.getInt("video_port"), 60_000);
            audio.join();
            if (MirrorSession.current == null) throw new AssertionError("the session ended at minute " + m);
            sample("long", m);
        }
        pong.interrupt();
        s.close();
        waitGone(() -> MirrorSession.current == null);
        shell("input keyevent KEYCODE_HOME");
        SystemClock.sleep(3000);
        sample("long-end", minutes);
        threads("long-end");
        dump("long-end");
    }

    @Test
    public void mediaCycles() throws Exception {
        want("media");
        int cycles = Integer.parseInt(arg("cycles", "30"));
        TestHttp http = new TestHttp(instrumentation.getContext().getAssets());
        sample("media", 0);
        for (int c = 1; c <= cycles; c++) {
            TestSender s = TestSender.connect(10_000);
            s.hello("media");
            waitBench();
            s.send(new JSONObject().put("t", "media").put("via", "sender").put("title", "Test clip")
                    .put("src", new JSONArray().put(new JSONObject().put("url", http.url("clip.mp4"))
                            .put("mime", "video/mp4").put("w", 480).put("h", 270).put("codec", "avc1.4d401e")))
                    .put("subs", new JSONArray().put(new JSONObject().put("id", "en").put("url", http.url("en.vtt"))
                            .put("mime", "text/vtt").put("lang", "en").put("label", "English"))));
            until(s, "media_state", "playing", 20_000);
            SystemClock.sleep(3000);
            s.close();
            waitGone(() -> MediaCast.current == null);
            shell("input keyevent KEYCODE_HOME");
            SystemClock.sleep(500);
            if (c % 5 == 0 || c == 1) sample("media", c);
            if (c == 2) dump("media-start");
        }
        http.close();
        SystemClock.sleep(3000);
        sample("media-end", cycles);
        threads("media-end");
        dump("media-end");
    }

    @Test
    public void photoCycles() throws Exception {
        want("photo");
        int cycles = Integer.parseInt(arg("cycles", "30"));
        TestHttp http = new TestHttp(instrumentation.getContext().getAssets());
        sample("photo", 0);
        for (int c = 1; c <= cycles; c++) {
            TestSender s = TestSender.connect(10_000);
            s.hello("photo");
            JSONArray items = new JSONArray();
            for (int i = 0; i < 6; i++) {
                items.put(new JSONObject().put("url", http.url(i % 2 == 0 ? "photo50.jpg" : "photo.heic"))
                        .put("mime", i % 2 == 0 ? "image/jpeg" : "image/heic").put("name", "IMG_" + i));
            }
            s.send(new JSONObject().put("t", "photo").put("index", 0).put("items", items));
            until(s, "photo_ready", null, 10_000);
            for (int i = 1; i < 6; i++) {
                SystemClock.sleep(700);
                s.send(new JSONObject().put("t", "photo_index").put("index", i));
            }
            SystemClock.sleep(1000);
            s.close();
            SystemClock.sleep(1500);
            shell("input keyevent KEYCODE_HOME");
            SystemClock.sleep(500);
            if (c % 5 == 0 || c == 1) sample("photo", c);
            if (c == 2) dump("photo-start");
        }
        http.close();
        SystemClock.sleep(3000);
        sample("photo-end", cycles);
        threads("photo-end");
        dump("photo-end");
    }

    @Test
    public void docCycles() throws Exception {
        want("doc");
        int cycles = Integer.parseInt(arg("cycles", "30"));
        TestHttp http = new TestHttp(instrumentation.getContext().getAssets());
        sample("doc", 0);
        for (int c = 1; c <= cycles; c++) {
            TestSender s = TestSender.connect(10_000);
            s.hello("doc");
            s.send(new JSONObject().put("t", "doc").put("url", http.url("three.pdf")).put("mime", "application/pdf")
                    .put("name", "three.pdf"));
            until(s, "doc_ready", null, 10_000);
            for (int p = 1; p < 3; p++) {
                SystemClock.sleep(500);
                s.send(new JSONObject().put("t", "doc_page").put("page", p));
            }
            SystemClock.sleep(800);
            s.close();
            SystemClock.sleep(1500);
            shell("input keyevent KEYCODE_HOME");
            SystemClock.sleep(500);
            if (c % 5 == 0 || c == 1) sample("doc", c);
            if (c == 2) dump("doc-start");
        }
        http.close();
        SystemClock.sleep(3000);
        sample("doc-end", cycles);
        threads("doc-end");
        dump("doc-end");
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private void waitBench() {
        long until = SystemClock.uptimeMillis() + 60_000;
        while ((Bench.cached(context) == null || Bench.running()) && SystemClock.uptimeMillis() < until) {
            SystemClock.sleep(200);
        }
    }

    private interface Cond {
        boolean ok();
    }

    private static void waitGone(Cond c) {
        long until = SystemClock.uptimeMillis() + 10_000;
        while (!c.ok() && SystemClock.uptimeMillis() < until) SystemClock.sleep(100);
    }

    private static void until(TestSender s, String type, String state, long ms) throws Exception {
        long end = SystemClock.uptimeMillis() + ms;
        while (true) {
            JSONObject m = s.next(Math.max(1, end - SystemClock.uptimeMillis()));
            if (type.equals(m.optString("t")) && (state == null || state.equals(m.optString("state")))) return;
            if ("error".equals(m.optString("t"))) throw new AssertionError("receiver: " + m);
        }
    }

    /** One line of the process's numbers, after the collector has run. */
    static void sample(String what, int n) {
        for (int i = 0; i < 3; i++) {
            Runtime.getRuntime().gc();
            System.runFinalization();
        }
        Runtime rt = Runtime.getRuntime();
        long javaKb = (rt.totalMemory() - rt.freeMemory()) / 1024;
        long nativeKb = Debug.getNativeHeapAllocatedSize() / 1024;
        Debug.MemoryInfo mi = new Debug.MemoryInfo();
        Debug.getMemoryInfo(mi);
        String[] fds = new File("/proc/self/fd").list();
        String[] tasks = new File("/proc/self/task").list();
        android.util.Log.i("LuchSoak", what + " n=" + n + " java_kb=" + javaKb + " native_kb=" + nativeKb
                + " pss_kb=" + mi.getTotalPss() + " graphics_kb=" + mi.getMemoryStat("summary.graphics")
                + " fds=" + (fds == null ? -1 : fds.length) + " threads=" + (tasks == null ? -1 : tasks.length));
    }

    /** A heap dump in the app's files (-e dump 1), pulled with run-as for the leak comparison. */
    private void dump(String what) throws Exception {
        if (!"1".equals(arg("dump", ""))) return;
        sample("dump-" + what, 0);
        Debug.dumpHprofData(new File(context.getFilesDir(), "soak-" + what + ".hprof").getPath());
    }

    /** The process's threads by name (digits folded), to see which kind grows. */
    static void threads(String what) {
        Map<String, Integer> count = new TreeMap<>();
        String[] tasks = new File("/proc/self/task").list();
        if (tasks == null) return;
        for (String t : tasks) {
            String name = read("/proc/self/task/" + t + "/comm").trim().replaceAll("[0-9]+", "#");
            Integer k = count.get(name);
            count.put(name, k == null ? 1 : k + 1);
        }
        android.util.Log.i("LuchSoak", what + " threads " + count);
    }

    private static String read(String path) {
        try (InputStream in = new FileInputStream(path)) {
            byte[] b = new byte[256];
            int n = in.read(b);
            return n > 0 ? new String(b, 0, n) : "";
        } catch (Exception e) {
            return "?";
        }
    }

    private void shell(String cmd) throws Exception {
        ParcelFileDescriptor pfd = instrumentation.getUiAutomation().executeShellCommand(cmd);
        try (InputStream in = new FileInputStream(pfd.getFileDescriptor())) {
            byte[] buf = new byte[4096];
            while (in.read(buf) > 0) {
                // wait for the command to finish
            }
        }
        pfd.close();
    }
}
