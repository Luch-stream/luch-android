// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.ScrollView;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.List;

/**
 * A phone's screens from edge to edge (Ui.bars): each window laid out under the status bar, the navigation bar and the
 * camera's cutout with the bars transparent, nothing in it fitting itself to the bars, and the parts that hold words
 * and keys padded by just what the bars and the cutout take, upright and turned sideways.
 */
@RunWith(AndroidJUnit4.class)
public class EdgeToEdgeTest {
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context context = instrumentation.getTargetContext();
    private final List<Activity> opened = new ArrayList<>();

    @After
    public void tearDown() {
        for (Activity a : opened) instrumentation.runOnMainSync(a::finish);
        instrumentation.getUiAutomation().setRotation(UiAutomation.ROTATION_UNFREEZE);
    }

    @Test
    public void homeUpright() {
        home(UiAutomation.ROTATION_FREEZE_0);
    }

    @Test
    public void homeSideways() {
        home(UiAutomation.ROTATION_FREEZE_90);
    }

    @Test
    public void galleryUpright() {
        gallery(UiAutomation.ROTATION_FREEZE_0);
    }

    @Test
    public void gallerySideways() {
        gallery(UiAutomation.ROTATION_FREEZE_90);
    }

    @Test
    public void reportUpright() {
        report(UiAutomation.ROTATION_FREEZE_0);
    }

    @Test
    public void reportSideways() {
        report(UiAutomation.ROTATION_FREEZE_90);
    }

    /** The bar of pages to the bottom (or the rail to the left) under the navigation bar; the page under the status bar. */
    private void home(int rotation) {
        Activity a = open(StatusActivity.class, rotation);
        Rect safe = edgeToEdge(a);
        View tvs = find(a.getWindow().getDecorView(), context.getString(R.string.nav_tvs));
        assertNotNull("the bar of pages", tvs);
        ViewGroup bar = (ViewGroup) tvs.getParent();
        ScrollView page = first(a.getWindow().getDecorView(), ScrollView.class);
        assertNotNull("the page", page);
        on(() -> {
            View decor = a.getWindow().getDecorView();
            int[] at = new int[2];
            bar.getLocationInWindow(at);
            if (bar instanceof android.widget.LinearLayout
                    && ((android.widget.LinearLayout) bar).getOrientation() == android.widget.LinearLayout.VERTICAL) {
                assertEquals("the rail from the left edge", 0, at[0]);
                assertEquals("the rail clear of the cutout and the bars", safe.left, bar.getPaddingLeft());
                assertEquals(safe.bottom, bar.getPaddingBottom());
                assertEquals(safe.right, page.getPaddingRight());
            } else {
                assertEquals("the bar of pages down to the bottom edge", decor.getHeight(), at[1] + bar.getHeight());
                assertEquals("its keys above the navigation bar", safe.bottom, bar.getPaddingBottom());
                assertEquals(safe.left, bar.getPaddingLeft());
                assertEquals(safe.right, bar.getPaddingRight());
                assertEquals("the page clear of the cutout on the left", safe.left, page.getPaddingLeft());
                assertEquals(safe.right, page.getPaddingRight());
            }
            assertEquals("the page below the status bar", safe.top, page.getPaddingTop());
            assertFalse("the page scrolls under the status bar", page.getClipToPadding());
        });
    }

    /** The gallery's column clear of the bars and the cutout, its background under them. */
    private void gallery(int rotation) {
        Activity a = open(GalleryActivity.class, rotation);
        Rect safe = edgeToEdge(a);
        on(() -> {
            ViewGroup content = a.findViewById(android.R.id.content);
            ViewGroup root = (ViewGroup) content.getChildAt(0);
            ViewGroup pane = (ViewGroup) root.getChildAt(0);
            View column = pane.getChildAt(0);
            assertEquals("the pane's background over the whole window", content.getHeight(), pane.getHeight());
            assertEquals(safe.top, column.getPaddingTop());
            assertEquals(safe.left, column.getPaddingLeft());
            assertEquals(safe.right, column.getPaddingRight());
        });
    }

    /** The form clear of the bars, the cutout (and the keyboard), scrolling under them. */
    private void report(int rotation) {
        Activity a = open(ReportActivity.class, rotation);
        Rect safe = edgeToEdge(a);
        ScrollView form = first(a.getWindow().getDecorView(), ScrollView.class);
        assertNotNull("the form", form);
        on(() -> {
            assertFalse(form.getClipToPadding());
            assertEquals(safe.top, form.getPaddingTop());
            assertEquals(safe.left, form.getPaddingLeft());
            assertEquals(safe.right, form.getPaddingRight());
            assertEquals(safe.bottom, form.getPaddingBottom());
        });
    }

    /**
     * The window drawn under the bars, which are transparent: its content as large as the screen's window, nothing in it
     * fitting itself to the bars. What the bars and the cutout take of each edge now.
     */
    private Rect edgeToEdge(Activity a) {
        Rect[] safe = new Rect[1];
        on(() -> {
            View decor = a.getWindow().getDecorView();
            WindowInsets in = decor.getRootWindowInsets();
            assertNotNull(in);
            // what the bars and the cutout take, read here and not through the app's own Ui.safe
            android.graphics.Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            safe[0] = new Rect(i.left, i.top, i.right, i.bottom);
            if (Build.VERSION.SDK_INT >= 26) {
                assertEquals("a transparent status bar", Color.TRANSPARENT, a.getWindow().getStatusBarColor());
                assertEquals("a transparent navigation bar", Color.TRANSPARENT, a.getWindow().getNavigationBarColor());
            }
            if (Build.VERSION.SDK_INT >= 29) {
                assertFalse(a.getWindow().isNavigationBarContrastEnforced());
            }
            if (Build.VERSION.SDK_INT >= 28) {
                assertTrue("laid out in the cutout", a.getWindow().getAttributes().layoutInDisplayCutoutMode
                        != android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER);
            }
            View content = a.findViewById(android.R.id.content);
            int[] at = new int[2];
            content.getLocationInWindow(at);
            assertEquals("the content from the top edge, under the status bar", 0, at[1]);
            assertEquals("and from the left edge", 0, at[0]);
            assertEquals("down to the bottom edge, under the navigation bar", decor.getHeight(), content.getHeight());
            assertEquals("across to the right edge", decor.getWidth(), content.getWidth());
            assertTrue("a status bar to keep clear of", safe[0].top > 0);
            noneFits(((ViewGroup) content).getChildAt(0));
        });
        return safe[0];
    }

    private static void noneFits(View v) {
        assertFalse("fitsSystemWindows on " + v, v.getFitsSystemWindows());
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) noneFits(g.getChildAt(i));
        }
    }

    private Activity open(Class<? extends Activity> screen, int rotation) {
        assumeTrue("a phone's screens", !DeviceClass.tv(context));
        assumeTrue("the insets by type (Android 11+)", Build.VERSION.SDK_INT >= 30);
        UiAutomation ui = instrumentation.getUiAutomation();
        if (screen == StatusActivity.class) {
            // the TVs page, whatever page was open last; no notification question over it
            context.getSharedPreferences("luch", Context.MODE_PRIVATE).edit().putInt("phone_page", 0).commit();
            if (Build.VERSION.SDK_INT >= 33) {
                ui.grantRuntimePermission(context.getPackageName(), "android.permission.POST_NOTIFICATIONS");
            }
        }
        Intent i = new Intent(context, screen).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (screen == StatusActivity.class) i.putExtra("demo", true);
        Activity a = instrumentation.startActivitySync(i);
        opened.add(a);
        instrumentation.waitForIdleSync();
        // Turned with the screen in front (a launcher held upright would keep the display from turning), then the
        // screen as it is after the turn: made again (the home) or the same one laid out anew (the others).
        ui.setRotation(rotation);
        int want = rotation == UiAutomation.ROTATION_FREEZE_90 ? android.view.Surface.ROTATION_90
                : android.view.Surface.ROTATION_0;
        int orientation = want == android.view.Surface.ROTATION_90 ? android.content.res.Configuration.ORIENTATION_LANDSCAPE
                : android.content.res.Configuration.ORIENTATION_PORTRAIT;
        android.view.Display display = ((android.hardware.display.DisplayManager) context
                .getSystemService(Context.DISPLAY_SERVICE)).getDisplay(android.view.Display.DEFAULT_DISPLAY);
        long until = android.os.SystemClock.uptimeMillis() + 10000;
        Activity now = null;
        while (android.os.SystemClock.uptimeMillis() < until) {
            Activity[] front = new Activity[1];
            instrumentation.runOnMainSync(() -> {
                for (Activity r : androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)) {
                    if (screen.isInstance(r)) front[0] = r;
                }
            });
            if (display.getRotation() == want && front[0] != null
                    && front[0].getResources().getConfiguration().orientation == orientation
                    && front[0].getWindow().getDecorView().getWidth() > front[0].getWindow().getDecorView().getHeight()
                    == (orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)) {
                now = front[0];
                break;
            }
            android.os.SystemClock.sleep(50);
        }
        assertNotNull("the screen turned", now);
        if (now != a) opened.add(now);
        instrumentation.waitForIdleSync();
        // the insets come after the first layout; one more frame for the padding they set
        now.getWindow().getDecorView().postInvalidate();
        instrumentation.waitForIdleSync();
        return now;
    }

    private void on(Runnable r) {
        Throwable[] failed = new Throwable[1];
        instrumentation.runOnMainSync(() -> {
            try {
                r.run();
            } catch (Throwable t) {
                failed[0] = t;
            }
        });
        if (failed[0] instanceof AssertionError) throw (AssertionError) failed[0];
        if (failed[0] != null) throw new RuntimeException(failed[0]);
    }

    private View find(View v, String description) {
        View[] f = new View[1];
        instrumentation.runOnMainSync(() -> f[0] = findIn(v, description));
        return f[0];
    }

    private static View findIn(View v, String description) {
        if (description.contentEquals(String.valueOf(v.getContentDescription()))) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = findIn(g.getChildAt(i), description);
                if (f != null) return f;
            }
        }
        return null;
    }

    private <T extends View> T first(View v, Class<T> type) {
        Object[] f = new Object[1];
        instrumentation.runOnMainSync(() -> f[0] = firstIn(v, type));
        return type.cast(f[0]);
    }

    private static View firstIn(View v, Class<? extends View> type) {
        if (type.isInstance(v) && v.getVisibility() == View.VISIBLE) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = firstIn(g.getChildAt(i), type);
                if (f != null) return f;
            }
        }
        return null;
    }
}
