// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The app's two faces on a real screen: a phone's gallery listing what is in the phone's media library, and a TV's
 * home gone through with the remote's arrows alone. Each runs on the kind of device it is about and is skipped on the
 * other.
 */
@RunWith(AndroidJUnit4.class)
public class GalleryUxTest {
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context context = instrumentation.getTargetContext();
    private final List<Activity> opened = new ArrayList<>();
    private final List<String> seeded = new ArrayList<>();

    @After
    public void tearDown() throws Exception {
        for (Activity a : opened) instrumentation.runOnMainSync(a::finish);
        for (String path : seeded) {
            shell("rm -r " + new File(path).getParent());
            shell("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file://" + path);   // its row goes too
        }
    }

    /**
     * Photos put in the phone's Pictures (as a camera would) show in the gallery under Today, with their albums. Two
     * albums, as the chips show only when there is a choice: a new emulator has no other pictures.
     */
    @Test
    public void thePhonesGalleryListsItsMediaLibrary() throws Exception {
        assumeTrue("a phone's screen", !DeviceClass.tv(context));
        assumeTrue("this build reads the library", GalleryStore.library());
        // the person's yes to the gallery's question, as a fresh install of the tests has none
        for (String p : GalleryStore.permissions()) shell("pm grant " + context.getPackageName() + " " + p);
        File mine = new File(context.getExternalCacheDir(), "ux-test.jpg");   // where the shell can read it
        Bitmap b = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888);
        new Canvas(b).drawColor(Color.CYAN);
        try (OutputStream out = new FileOutputStream(mine)) {
            b.compress(Bitmap.CompressFormat.JPEG, 85, out);
        }
        // the shell may write in the shared storage; this app may not, before Android 10
        for (String album : new String[] {"LuchUxTest", "LuchUxOther"}) {
            String path = "/sdcard/Pictures/" + album + "/" + album + ".jpg";
            seeded.add(path);
            shell("mkdir -p /sdcard/Pictures/" + album);
            shell("cp " + mine.getPath() + " " + path);
            shell("chmod 644 " + path);
            shell("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file://" + path);
        }
        waitFor("the library has them", 15_000, () -> {
            int found = 0;
            for (GalleryList.Item it : GalleryStore.library(context)) {
                if ("LuchUxTest.jpg".equals(it.name) || "LuchUxOther.jpg".equals(it.name)) found++;
            }
            return found == 2;
        });

        Activity a = open(new Intent(context, GalleryActivity.class));
        waitFor("its album and Today in the gallery", 10_000, () -> hasText(a, "LuchUxTest") && hasText(a,
                context.getString(R.string.gallery_today)));
    }

    /**
     * The TV's home with the remote: something has the focus from the start, every arrow down reaches a new control
     * that is wholly on the screen, and the receiver's card stays in view while the panel beside it scrolls.
     */
    @Test
    public void theTvsHomeGoesWithTheRemotesArrows() throws Exception {
        assumeTrue("a TV's screen", DeviceClass.tv(context));
        Activity a = open(new Intent(context, StatusActivity.class).putExtra("demo", true));
        waitFor("a focus from the start", 5_000, () -> focus(a) != null);
        Set<View> seen = new LinkedHashSet<>();
        Rect screen = new Rect();
        instrumentation.runOnMainSync(() -> a.getWindow().getDecorView().getGlobalVisibleRect(screen));
        View card = textView(a, context.getString(R.string.state_ready_big));
        assertNotNull("the receiver's card", card);
        for (int i = 0; i < 8; i++) {
            View f = focus(a);
            assertNotNull("focus after " + i + " arrows", f);
            Rect r = new Rect();
            boolean[] whole = new boolean[1];
            instrumentation.runOnMainSync(() -> whole[0] = f.getGlobalVisibleRect(r) && r.height() == f.getHeight());
            assertTrue("the focused control wholly on the screen: " + r, whole[0] && screen.contains(r));
            seen.add(f);
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN);
            instrumentation.waitForIdleSync();
            SystemClock.sleep(150);
        }
        assertTrue("the arrows went somewhere: " + seen.size() + " controls", seen.size() >= 4);
        Rect r = new Rect();
        boolean[] shown = new boolean[1];
        instrumentation.runOnMainSync(() -> shown[0] = card.getGlobalVisibleRect(r));
        assertTrue("the receiver's card still in view", shown[0]);
        // and the arrows back up reach the tabs at the top again
        for (int i = 0; i < 12; i++) instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_UP);
        instrumentation.waitForIdleSync();
        View top = focus(a);
        assertNotNull(top);
        Rect t = new Rect(), c = new Rect();
        instrumentation.runOnMainSync(() -> {
            top.getGlobalVisibleRect(t);
            card.getGlobalVisibleRect(c);
        });
        assertTrue("back at the bar above the cards: " + t, t.bottom <= c.top);
    }

    private Activity open(Intent i) {
        Activity a = instrumentation.startActivitySync(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        opened.add(a);
        instrumentation.waitForIdleSync();
        return a;
    }

    private View focus(Activity a) {
        View[] f = new View[1];
        instrumentation.runOnMainSync(() -> f[0] = a.getWindow().getDecorView().findFocus());
        return f[0];
    }

    private boolean hasText(Activity a, String s) {
        return textView(a, s) != null;
    }

    private TextView textView(Activity a, String s) {
        TextView[] t = new TextView[1];
        instrumentation.runOnMainSync(() -> t[0] = find(a.getWindow().getDecorView(), s));
        return t[0];
    }

    private static TextView find(View v, String s) {
        if (v instanceof TextView && v.isShown() && ((TextView) v).getText().toString().startsWith(s)) return (TextView) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView t = find(g.getChildAt(i), s);
                if (t != null) return t;
            }
        }
        return null;
    }

    interface Cond {
        boolean ok() throws Exception;
    }

    private static void waitFor(String what, long ms, Cond c) throws Exception {
        long until = SystemClock.uptimeMillis() + ms;
        while (!c.ok()) {
            if (SystemClock.uptimeMillis() > until) throw new AssertionError("timed out waiting for " + what);
            SystemClock.sleep(100);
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
