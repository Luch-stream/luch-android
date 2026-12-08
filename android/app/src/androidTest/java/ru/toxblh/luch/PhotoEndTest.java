// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * A photo show that ends while its photo is still coming: the screen's loader used to go on and fetch the next photo
 * too, downloading and decoding it (and holding the closed screen and its picture) for a show nobody sees any more.
 */
@RunWith(AndroidJUnit4.class)
public class PhotoEndTest {
    private Instrumentation instrumentation;
    private TestSender sender;
    private TestHttp http;
    private ServerSocket slow;

    @Before
    public void setUp() throws Exception {
        instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        shell("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW allow");
        shell("input keyevent KEYCODE_WAKEUP");
        LuchService.start(context);
        http = new TestHttp(instrumentation.getContext().getAssets());
        sender = TestSender.connect(10_000);
        sender.hello("photo");
    }

    @After
    public void tearDown() throws Exception {
        if (sender != null) sender.close();
        if (http != null) http.close();
        if (slow != null) slow.close();
        shell("input keyevent KEYCODE_HOME");
    }

    @Test
    public void aShowThatEndsDoesNotFetchTheNextPhoto() throws Exception {
        byte[] jpeg = asset("media/photo50.jpg");
        // The first photo comes after 3 s, as over a slow network.
        slow = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            try (Socket s = slow.accept()) {
                SystemClock.sleep(3000);
                OutputStream o = s.getOutputStream();
                o.write(("HTTP/1.0 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: " + jpeg.length + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                o.write(jpeg);
            } catch (Exception ignored) {
                // closed
            }
        }, "test-slow-photo");
        t.setDaemon(true);
        t.start();
        JSONArray items = new JSONArray()
                .put(new JSONObject().put("url", "http://127.0.0.1:" + slow.getLocalPort() + "/a.jpg")
                        .put("mime", "image/jpeg").put("name", "IMG_1.jpg"))
                .put(new JSONObject().put("url", http.url("photo.heic")).put("mime", "image/heic").put("name", "IMG_2"));
        sender.send(new JSONObject().put("t", "photo").put("index", 0).put("items", items));
        long until = SystemClock.uptimeMillis() + 10_000;
        boolean ready = false;
        while (!ready && SystemClock.uptimeMillis() < until) ready = "photo_ready".equals(sender.next(10_000).optString("t"));
        assertTrue("photo_ready", ready);
        SystemClock.sleep(500);
        sender.close();   // the show ends while the first photo is still on its way
        sender = null;
        SystemClock.sleep(8000);   // the first photo comes, is decoded and dropped
        assertFalse("the next photo was fetched for an ended show: " + http.requests,
                http.requests.toString().contains("photo.heic"));
    }

    private byte[] asset(String name) throws Exception {
        try (InputStream in = instrumentation.getContext().getAssets().open(name)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[65536];
            for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n);
            return o.toByteArray();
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
