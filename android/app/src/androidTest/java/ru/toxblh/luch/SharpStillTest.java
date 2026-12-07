// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.pdf.PdfDocument;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Collection;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A document page at the panel's resolution (SharpStill), on a device made to look like a TV whose menus are drawn
 * smaller than its panel: {@code wm size} at half the physical size, as a Horizon 20 Pro's 1920x1080 menus on its
 * 3840x2160 panel. Checks that the still screen is made only there (nowhere else does the window change), that its
 * buffer has the panel's pixels and the page shows, and that a try that never finished keeps it off on this firmware.
 * <p>
 * It changes the display's size for its run: run it alone, by class, on an emulator or a device set aside for it
 * ({@code wm size reset} puts it back, also after a failure). Not run by the agent that wrote it.
 */
@RunWith(AndroidJUnit4.class)
public class SharpStillTest {
    private Instrumentation instrumentation;
    private Context context;
    private TestSender sender;
    private TestHttp http;
    private int physicalW, physicalH;

    @Before
    public void setUp() throws Exception {
        instrumentation = InstrumentationRegistry.getInstrumentation();
        context = instrumentation.getTargetContext();
        assumeTrue("Android 8+", Build.VERSION.SDK_INT >= Sharpness.MIN_SDK);
        Matcher m = Pattern.compile("Physical size: (\\d+)x(\\d+)").matcher(shell("wm size"));
        assertTrue("wm size answered", m.find());
        physicalW = Integer.parseInt(m.group(1));
        physicalH = Integer.parseInt(m.group(2));
        forgetFailures();
        shell("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW allow");
        shell("input keyevent KEYCODE_WAKEUP");
        LuchService.start(context);
        http = new TestHttp(instrumentation.getContext().getAssets());
        http.put("page.pdf", page());
        sender = TestSender.connect(10_000);
        sender.hello("doc");
    }

    @After
    public void tearDown() throws Exception {
        if (sender != null) sender.close();
        if (http != null) http.close();
        long until = SystemClock.uptimeMillis() + 5_000;
        while (DocActivity.current != null && SystemClock.uptimeMillis() < until) SystemClock.sleep(100);
        shell("wm size reset");
        forgetFailures();
        shell("input keyevent KEYCODE_HOME");
    }

    /** Menus at half the panel's size: the page is drawn into a buffer of the panel's pixels, and it shows. */
    @Test
    public void menusSmallerThanThePanelGetThePagesAtThePanelsSize() throws Exception {
        assumeTrue("memory for a still screen at the panel's size", enoughMemory());
        shell("wm size " + physicalW / 2 + "x" + physicalH / 2);
        SystemClock.sleep(1_500);
        openPage();
        SharpStill sharp = waitForStill();
        assertNotNull("no still screen under half-size menus", sharp);
        waitFor(() -> sharp.on(), 5_000, "the still screen never drew");
        Rect buffer = sharp.getHolder().getSurfaceFrame();
        assertTrue("a buffer of more pixels than the window: " + buffer + " for " + sharp.getWidth() + "x"
                + sharp.getHeight(), buffer.width() >= sharp.getWidth() * Sharpness.MIN_GAIN);
        assertTrue("about the panel's: " + buffer, buffer.width() > physicalW * 0.9f);
        // The page (white) in the middle of the screen, drawn by the SurfaceView, not a black hole in the window.
        waitFor(() -> {
            Bitmap shot = instrumentation.getUiAutomation().takeScreenshot();
            int c = shot.getPixel(shot.getWidth() / 2, shot.getHeight() / 2);
            return Color.red(c) > 200 && Color.green(c) > 200 && Color.blue(c) > 200;
        }, 5_000, "the page does not show");
        // What B-A1 asks of a real TV: the layer is there for SurfaceFlinger (its composition is the device's).
        String sf = shell("dumpsys SurfaceFlinger");
        assertTrue("the still screen's layer in SurfaceFlinger", sf.contains("SurfaceView") && sf.contains("DocActivity"));
        SystemClock.sleep(1_000);
        assertNull("the first frame was checked and nothing kept against it",
                prefs().getString("failed_on", null));
    }

    /** Menus at the panel's size (every phone, most TVs): no SurfaceView at all, the window as it always was. */
    @Test
    public void noLargerModeNoStillScreen() throws Exception {
        shell("wm size reset");
        SystemClock.sleep(1_000);
        openPage();
        waitFor(() -> resumed() instanceof DocActivity, 10_000, "the document did not open");
        SystemClock.sleep(500);
        assertNull("a still screen where nothing is gained", find(root(), SharpStill.class));
    }

    /** The process died between the first frame at the panel's size and its check: never tried again on this firmware. */
    @Test
    public void aTryThatNeverFinishedKeepsTheWindowsSize() throws Exception {
        prefs().edit().putString("trying_on", Build.FINGERPRINT).commit();
        shell("wm size " + physicalW / 2 + "x" + physicalH / 2);
        SystemClock.sleep(1_500);
        openPage();
        waitFor(() -> resumed() instanceof DocActivity, 10_000, "the document did not open");
        SystemClock.sleep(500);
        assertNull(find(root(), SharpStill.class));
        assertEquals(Build.FINGERPRINT, prefs().getString("failed_on", null));
        assertNull(prefs().getString("trying_on", null));
    }

    // MARK: helpers

    private void openPage() throws Exception {
        sender.send(new JSONObject().put("t", "doc").put("url", http.url("page.pdf")).put("mime", "application/pdf")
                .put("name", "Page").put("page", 0));
        long end = SystemClock.uptimeMillis() + 15_000;
        while (SystemClock.uptimeMillis() < end) {
            JSONObject msg = sender.next(Math.max(1, end - SystemClock.uptimeMillis()));
            if ("doc_page".equals(msg.optString("t"))) return;
            if ("error".equals(msg.optString("t"))) throw new AssertionError("receiver said " + msg);
        }
        throw new AssertionError("no doc_page");
    }

    /** One 4:3 page, white. */
    private static byte[] page() throws Exception {
        PdfDocument pdf = new PdfDocument();
        PdfDocument.Page p = pdf.startPage(new PdfDocument.PageInfo.Builder(400, 300, 1).create());
        pdf.finishPage(p);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        pdf.writeTo(out);
        pdf.close();
        return out.toByteArray();
    }

    private boolean enoughMemory() {
        ActivityManager am = context.getSystemService(ActivityManager.class);
        ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mem);
        return !am.isLowRamDevice() && mem.totalMem >= Sharpness.MIN_TOTAL_MEM;
    }

    private SharpStill waitForStill() throws Exception {
        final SharpStill[] found = new SharpStill[1];
        waitFor(() -> (found[0] = find(root(), SharpStill.class)) != null, 10_000, "no still screen");
        return found[0];
    }

    private android.content.SharedPreferences prefs() {
        return context.getSharedPreferences(SharpStill.PREFS, Context.MODE_PRIVATE);
    }

    private void forgetFailures() {
        prefs().edit().clear().commit();
    }

    private Activity resumed() {
        final Activity[] a = new Activity[1];
        instrumentation.runOnMainSync(() -> {
            Collection<Activity> on = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED);
            a[0] = on.isEmpty() ? null : on.iterator().next();
        });
        return a[0];
    }

    private View root() {
        Activity a = resumed();
        return a == null ? null : a.getWindow().getDecorView();
    }

    private static <T extends View> T find(View v, Class<T> type) {
        if (v == null) return null;
        if (type.isInstance(v)) return type.cast(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                T t = find(g.getChildAt(i), type);
                if (t != null) return t;
            }
        }
        return null;
    }

    interface Cond {
        boolean ok() throws Exception;
    }

    private static void waitFor(Cond c, long ms, String what) throws Exception {
        long end = SystemClock.uptimeMillis() + ms;
        while (!c.ok()) {
            if (SystemClock.uptimeMillis() > end) throw new AssertionError(what);
            SystemClock.sleep(100);
        }
    }

    private String shell(String cmd) throws Exception {
        ParcelFileDescriptor pfd = instrumentation.getUiAutomation().executeShellCommand(cmd);
        StringBuilder sb = new StringBuilder();
        try (InputStream in = new FileInputStream(pfd.getFileDescriptor())) {
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) sb.append(new String(buf, 0, n));
        }
        pfd.close();
        return sb.toString();
    }
}
