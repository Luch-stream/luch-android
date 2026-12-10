// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.widget.TextView;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Every screen a TV's remote reaches, walked with the arrows alone: after each press something has the focus, it is
 * wholly on the screen, and it looks focused (its background, foreground or text changes with the focus, or it
 * grows or rises). Runs on a TV (emulator: the API 34 android-tv image).
 */
@RunWith(AndroidJUnit4.class)
public class FocusWalkTest {
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context context = instrumentation.getTargetContext();
    private final List<Activity> opened = new ArrayList<>();

    @After
    public void tearDown() {
        for (Activity a : opened) instrumentation.runOnMainSync(a::finish);
    }

    private static final int[] WALK = keys(
            KeyEvent.KEYCODE_DPAD_DOWN, 12, KeyEvent.KEYCODE_DPAD_RIGHT, 4, KeyEvent.KEYCODE_DPAD_DOWN, 6,
            KeyEvent.KEYCODE_DPAD_UP, 20, KeyEvent.KEYCODE_DPAD_LEFT, 4);

    @Test
    public void theTvsHome() throws Exception {
        assumeTrue("a TV's screen", DeviceClass.tv(context));
        walk("home", open(new Intent(context, StatusActivity.class).putExtra("demo", true)));
    }

    @Test
    public void reportAProblem() throws Exception {
        assumeTrue("a TV's screen", DeviceClass.tv(context));
        walk("report", open(new Intent(context, ReportActivity.class)));
    }

    private void walk(String screen, Activity a) throws Exception {
        long until = SystemClock.uptimeMillis() + 5_000;
        while (focus(a) == null && SystemClock.uptimeMillis() < until) SystemClock.sleep(100);
        List<String> wrong = new ArrayList<>();
        Set<View> seen = new LinkedHashSet<>();
        Rect window = new Rect();
        instrumentation.runOnMainSync(() -> a.getWindow().getDecorView().getGlobalVisibleRect(window));
        for (int i = 0; i <= WALK.length; i++) {
            String where = screen + (i == 0 ? " at the start" : " after " + i + " presses (" + KeyEvent.keyCodeToString(WALK[i - 1]) + ")");
            View f = focus(a);
            // the screen made anew (a TV's home is, on every change) between the press and this look: look again
            for (int n = 0; n < 5 && f != null && !attached(f); n++) {
                instrumentation.waitForIdleSync();
                f = focus(a);
            }
            if (f == null) {
                wrong.add(where + ": nothing has the focus");
            } else {
                seen.add(f);
                String[] why = new String[1];
                View shown = f;
                instrumentation.runOnMainSync(() -> why[0] = shown.isAttachedToWindow() ? problem(shown, window) : null);
                if (why[0] != null) wrong.add(where + ": " + describe(f) + " " + why[0]);
            }
            if (i == WALK.length) break;
            instrumentation.sendKeyDownUpSync(WALK[i]);
            instrumentation.waitForIdleSync();
            SystemClock.sleep(120);
        }
        assertTrue(screen + ": the arrows went somewhere (" + seen.size() + ")", seen.size() >= 2);
        assertTrue(String.join("\n", new LinkedHashSet<>(wrong)), wrong.isEmpty());
    }

    /** Null when {@code f} is wholly on the screen and looks focused, else what is wrong. */
    private static String problem(View f, Rect window) {
        Rect r = new Rect();
        if (!f.getGlobalVisibleRect(r) || r.height() < f.getHeight() || r.width() < f.getWidth() || !window.contains(r)) {
            return "is not wholly on the screen: " + r;
        }
        return looksFocused(f) ? null : "does not look focused";
    }

    static boolean looksFocused(View f) {
        if (f.getScaleX() > 1.01f || f.getTranslationZ() > 0.5f) return true;
        if (differs(f.getBackground(), f)) return true;
        // a look its focus listener gives it (a ring as its foreground, a colour): drawn with it and without
        View.OnFocusChangeListener l = f.getOnFocusChangeListener();
        if (l != null && f.getWidth() > 0 && f.getHeight() > 0) {
            Bitmap with = render(f);
            l.onFocusChange(f, false);
            Bitmap without = render(f);
            l.onFocusChange(f, true);
            boolean diff = !with.sameAs(without);
            with.recycle();
            without.recycle();
            if (diff) return true;
        }
        if (Build.VERSION.SDK_INT >= 23 && differs(f.getForeground(), f)) return true;
        if (f instanceof TextView) {
            android.content.res.ColorStateList c = ((TextView) f).getTextColors();
            if (c.isStateful() && c.getColorForState(f.getDrawableState(), 0) != c.getColorForState(unfocused(f), 0)) {
                return true;
            }
        }
        // Android 8+ draws its own highlight over a focused view that has no focused look of its own
        return Build.VERSION.SDK_INT >= 26 && f.getDefaultFocusHighlightEnabled() && f.isFocused()
                && !hasStatefulLook(f);
    }

    private static boolean hasStatefulLook(View f) {
        Drawable b = f.getBackground();
        return b != null && b.isStateful();
    }

    private static int[] unfocused(View f) {
        int[] s = f.getDrawableState();
        List<Integer> out = new ArrayList<>();
        for (int x : s) if (x != android.R.attr.state_focused) out.add(x);
        int[] o = new int[out.size()];
        for (int i = 0; i < o.length; i++) o[i] = out.get(i);
        return o;
    }

    /** Whether {@code d} draws otherwise without the focus. */
    private static boolean differs(Drawable d, View f) {
        if (d == null || !d.isStateful() || f.getWidth() <= 0 || f.getHeight() <= 0) return false;
        int[] now = f.getDrawableState();
        Bitmap with = draw(d, f, now), without = draw(d, f, unfocused(f));
        d.setState(now);
        boolean diff = !with.sameAs(without);
        with.recycle();
        without.recycle();
        return diff;
    }

    private static Bitmap render(View f) {
        Bitmap b = Bitmap.createBitmap(f.getWidth(), f.getHeight(), Bitmap.Config.ARGB_8888);
        f.draw(new Canvas(b));
        return b;
    }

    private static Bitmap draw(Drawable d, View f, int[] state) {
        Bitmap b = Bitmap.createBitmap(f.getWidth(), f.getHeight(), Bitmap.Config.ARGB_8888);
        d.setState(state);
        if (d.getCurrent() != null) d.getCurrent().setBounds(0, 0, f.getWidth(), f.getHeight());
        d.setBounds(0, 0, f.getWidth(), f.getHeight());
        d.draw(new Canvas(b));
        return b;
    }

    private static String describe(View f) {
        String text = f instanceof TextView ? " \"" + ((TextView) f).getText() + "\"" : "";
        CharSequence cd = f.getContentDescription();
        return f.getClass().getSimpleName() + text + (cd != null ? " (" + cd + ")" : "")
                + " [focused " + f.isFocused() + ", listener " + (f.getOnFocusChangeListener() != null)
                + (Build.VERSION.SDK_INT >= 23 ? ", foreground " + f.getForeground() : "") + ", attached "
                + f.isAttachedToWindow() + ", " + f.getWidth() + "x" + f.getHeight() + "]";
    }

    private static int[] keys(int... pairs) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < pairs.length; i += 2) for (int n = 0; n < pairs[i + 1]; n++) out.add(pairs[i]);
        int[] o = new int[out.size()];
        for (int i = 0; i < o.length; i++) o[i] = out.get(i);
        return o;
    }

    private Activity open(Intent i) {
        Activity a = instrumentation.startActivitySync(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        opened.add(a);
        instrumentation.waitForIdleSync();
        return a;
    }

    private boolean attached(View f) {
        boolean[] on = new boolean[1];
        instrumentation.runOnMainSync(() -> on[0] = f.isAttachedToWindow());
        return on[0];
    }

    private View focus(Activity a) {
        View[] f = new View[1];
        instrumentation.runOnMainSync(() -> f[0] = a.getWindow().getDecorView().findFocus());
        return f[0];
    }

}
