// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Path;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

import java.util.ArrayDeque;
import java.util.List;

/**
 * Lets a TV this phone shows its screen on control it (PROTOCOL.md 4i), once the person allowed it (SenderInput).
 * An app cannot inject touches; an accessibility service may make gestures (Android 7+, {@code dispatchGesture}) and
 * ask for Back and Home. It listens to no events and reads no windows. What it does with the tracked events
 * (InputTracker): one contact at a time (the first finger, the stylus touching, or the pointer with its left button
 * held) is a stroke, continued as it moves on Android 8+ and made at its release before; the right and back buttons,
 * Esc and the Back key are Back, the Home key is Home; the wheel and two-finger scrolling are swipes. Text cannot be
 * typed this way (that would need the windows' content).
 */
public class ControlService extends AccessibilityService {
    private static volatile ControlService running;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** evdev keys this service does something with. */
    static final int KEY_ESC = 1, KEY_BACK = 158, KEY_HOMEPAGE = 172;
    /** One wheel notch, a swipe of so many dp; a smooth scroll is swiped once this much has gathered. */
    private static final float NOTCH_DP = 64, SCROLL_STEP_DP = 32;
    private static final long SEGMENT_MS = 16, SWIPE_MS = 200;

    @Override
    protected void onServiceConnected() {
        running = this;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        running = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        running = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }

    /** Whether the service runs now (turned on in Accessibility) and this Android makes gestures. */
    static boolean on() {
        return Build.VERSION.SDK_INT >= InputWords.MIN_SDK && running != null;
    }

    static ComponentName component(Context c) {
        return new ComponentName(c, ControlService.class);
    }

    /** The page where the person turns the service on: its own on Android 11+ phones, else the accessibility list. */
    static Intent settings(Context c) {
        if (Build.VERSION.SDK_INT >= 30 && !Ui.isTv(c)) {
            Intent i = new Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                    .putExtra(Intent.EXTRA_COMPONENT_NAME, component(c).flattenToString());
            if (i.resolveActivity(c.getPackageManager()) != null) return i;
        }
        return new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS);
    }

    /** Carries out tracked events on the main thread; nothing when the service is not running. */
    static void inject(List<InputTracker.Event> events) {
        if (events.isEmpty()) return;
        MAIN.post(() -> {
            ControlService s = running;
            if (s == null || Build.VERSION.SDK_INT < InputWords.MIN_SDK) return;
            for (InputTracker.Event e : events) s.handle(e);
        });
    }

    // ---- on the main thread -------------------------------------------------------------------------------------

    private static final int NONE = -1, PEN = -2, LEFT = -3;
    private static final int DOWN = 0, MOVE = 1, UP = 2;
    /** Whose contact the stroke is: a finger's id, PEN, LEFT or NONE. */
    private int source = NONE;
    /** The pointer, a fraction of the screen. */
    private double cx = 0.5, cy = 0.5;
    private double scrollX, scrollY;
    /** Android 8+: the stroke's steps waiting (moves merged), the stroke going on, whether a gesture is in flight. */
    private final ArrayDeque<float[]> steps = new ArrayDeque<>();
    private GestureDescription.StrokeDescription stroke;
    private boolean continuing, inFlight;
    private float lastX, lastY;
    /** Android 7: the stroke's points, made into one gesture at its release. */
    private Path path;
    private long pathStart;

    private DisplayMetrics metrics() {
        DisplayMetrics dm = new DisplayMetrics();
        ((WindowManager) getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
        return dm;
    }

    private void handle(InputTracker.Event e) {
        switch (e.type) {
            case TOUCH_DOWN:
                if (source == NONE) contact(e.code, DOWN, e.x, e.y);
                break;
            case TOUCH_MOVE:
                if (source == e.code) contact(e.code, MOVE, e.x, e.y);
                break;
            case TOUCH_UP:
                if (source == e.code) contact(e.code, UP, 0, 0);
                break;
            case PEN:
                if (e.flag) {
                    if (source == NONE) contact(PEN, DOWN, e.x, e.y);
                    else if (source == PEN) contact(PEN, MOVE, e.x, e.y);
                } else if (source == PEN) {
                    contact(PEN, UP, 0, 0);
                }
                break;
            case PEN_OUT:
                if (source == PEN) contact(PEN, UP, 0, 0);
                break;
            case POINTER_ABS:
                cx = e.x;
                cy = e.y;
                if (source == LEFT) contact(LEFT, MOVE, cx, cy);
                break;
            case POINTER_REL: {
                // the area granted is the screen in dp (SenderInput.area)
                DisplayMetrics dm = metrics();
                cx = clamp(cx + e.x * dm.density / dm.widthPixels);
                cy = clamp(cy + e.y * dm.density / dm.heightPixels);
                if (source == LEFT) contact(LEFT, MOVE, cx, cy);
                break;
            }
            case BUTTON:
                if (e.code == InputTracker.BTN_LEFT) {
                    if (e.down && source == NONE) contact(LEFT, DOWN, cx, cy);
                    else if (!e.down && source == LEFT) contact(LEFT, UP, 0, 0);
                } else if (e.down && (e.code == InputTracker.BTN_RIGHT || e.code == InputTracker.BTN_BACK)) {
                    performGlobalAction(GLOBAL_ACTION_BACK);
                }
                break;
            case KEY:
                if (!e.down) break;
                if (e.code == KEY_ESC || e.code == KEY_BACK) performGlobalAction(GLOBAL_ACTION_BACK);
                else if (e.code == KEY_HOMEPAGE) performGlobalAction(GLOBAL_ACTION_HOME);
                break;
            case NOTCHES:
                swipe(e.x * NOTCH_DP, e.code * NOTCH_DP);
                break;
            case SCROLL:
                scrollX += e.x;
                scrollY += e.y;
                if (e.flag || Math.hypot(scrollX, scrollY) >= SCROLL_STEP_DP) {
                    if (swipe(scrollX, scrollY)) scrollX = scrollY = 0;
                    if (e.flag) scrollX = scrollY = 0;
                }
                break;
            default:
                break;
        }
    }

    private static double clamp(double v) {
        return Math.max(0, Math.min(1, v));
    }

    private void contact(int who, int kind, double fx, double fy) {
        DisplayMetrics dm = metrics();
        float x = (float) Math.min(dm.widthPixels - 1, clamp(fx) * dm.widthPixels);
        float y = (float) Math.min(dm.heightPixels - 1, clamp(fy) * dm.heightPixels);
        if (kind == DOWN) source = who;
        if (kind == UP) source = NONE;
        if (Build.VERSION.SDK_INT >= 26) {
            float[] last = steps.peekLast();
            if (kind == MOVE && last != null && last[0] == MOVE) steps.pollLast();   // only the newest position
            steps.addLast(new float[] {kind, x, y});
            pump();
            return;
        }
        // Android 7: one gesture at the release, along the points it went through
        long now = SystemClock.uptimeMillis();
        if (kind == DOWN) {
            path = new Path();
            path.moveTo(x, y);
            pathStart = now;
        } else if (kind == MOVE && path != null) {
            path.lineTo(x, y);
        } else if (kind == UP && path != null) {
            long ms = Math.max(1, Math.min(GestureDescription.getMaxGestureDuration(), now - pathStart));
            dispatch(new GestureDescription.StrokeDescription(path, 0, ms));
            path = null;
        }
    }

    /** Android 8+: the next step of the stroke, once the last one is done. */
    private void pump() {
        if (Build.VERSION.SDK_INT < 26) return;
        while (!inFlight && !steps.isEmpty()) {
            float[] s = steps.pollFirst();
            int kind = (int) s[0];
            Path p = new Path();
            if (kind == DOWN) {
                p.moveTo(s[1], s[2]);
                continuing = true;
                stroke = new GestureDescription.StrokeDescription(p, 0, 1, true);
            } else if (stroke == null) {
                continue;   // its start was lost (cancelled): the rest of it goes too
            } else if (kind == MOVE) {
                float[] next = steps.peekFirst();
                boolean ends = next != null && next[0] == UP;
                if (ends) steps.pollFirst();
                p.moveTo(lastX, lastY);
                p.lineTo(s[1], s[2]);
                continuing = !ends;
                stroke = stroke.continueStroke(p, 0, SEGMENT_MS, continuing);
            } else {
                p.moveTo(lastX, lastY);
                continuing = false;
                stroke = stroke.continueStroke(p, 0, 1, false);
                s[1] = lastX;
                s[2] = lastY;
            }
            lastX = s[1];
            lastY = s[2];
            inFlight = dispatch(stroke);
            if (!inFlight) stroke = null;
        }
    }

    /** A swipe that scrolls by (dx, dy) dp (positive: the content goes down / right), when no contact is down. */
    private boolean swipe(double dx, double dy) {
        if (source != NONE || inFlight || stroke != null || (dx == 0 && dy == 0)) return false;
        DisplayMetrics dm = metrics();
        float x = (float) (clamp(cx) * (dm.widthPixels - 1)), y = (float) (clamp(cy) * (dm.heightPixels - 1));
        double max = 0.4 * Math.min(dm.widthPixels, dm.heightPixels);
        double mx = Math.max(-max, Math.min(max, dx * dm.density)), my = Math.max(-max, Math.min(max, dy * dm.density));
        Path p = new Path();
        p.moveTo(x, y);
        // the finger moves against the scroll: down the page is a swipe up
        p.lineTo((float) Math.max(0, Math.min(dm.widthPixels - 1, x - mx)),
                (float) Math.max(0, Math.min(dm.heightPixels - 1, y - my)));
        return dispatch(new GestureDescription.StrokeDescription(p, 0, SWIPE_MS));
    }

    private boolean dispatch(GestureDescription.StrokeDescription s) {
        GestureDescription g = new GestureDescription.Builder().addStroke(s).build();
        boolean tracked = Build.VERSION.SDK_INT >= 26 && s == stroke;
        try {
            return dispatchGesture(g, new GestureResultCallback() {
                @Override
                public void onCompleted(GestureDescription d) {
                    if (!tracked) return;
                    inFlight = false;
                    if (!continuing) stroke = null;
                    pump();
                }

                @Override
                public void onCancelled(GestureDescription d) {
                    if (!tracked) return;
                    inFlight = false;
                    stroke = null;   // the system let it go: the rest of this stroke is dropped
                    pump();
                }
            }, null);
        } catch (RuntimeException refused) {   // a path outside the screen, a continuation that does not fit
            Log.w(LuchService.TAG, "control: gesture refused: " + refused);
            return false;
        }
    }
}
