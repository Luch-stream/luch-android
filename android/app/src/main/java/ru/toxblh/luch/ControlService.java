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
 * ask for Back and Home. It listens to no events; of the windows it reads only the text field that has the input
 * focus, and only to type into it (and the next field, for Tab). What it does with the tracked events
 * (InputTracker): one contact at a time (the first finger, the stylus touching, or the pointer with its left button
 * held) is a stroke, continued as it moves on Android 8+ and made at its release before; the right and back buttons,
 * Esc and the Back key are Back, the Home key is Home; the wheel and two-finger scrolling are swipes (one at a time,
 * what comes meanwhile gathered for the next); keys type into the focused field (KeyText, TextEdit).
 * The phone draws no pointer of its own: while the TV's pointer is used, a small arrow is drawn in an accessibility
 * overlay (not touchable), so the picture on the TV shows where a click goes.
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
        if (running == this) running = null;
        if (Build.VERSION.SDK_INT >= InputWords.MIN_SDK) safeReset();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (running == this) running = null;
        if (Build.VERSION.SDK_INT >= InputWords.MIN_SDK) safeReset();
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        screen = null;   // turned, or another size: measured again at the next event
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

    /**
     * Opens the page where the person turns the service on: its own on Android 11+ phones where Settings lets Luch
     * open it, else the accessibility list. Newer Android may refuse that page to an app with a SecurityException though
     * it resolves (Android 16 on the emulator does), so it is tried and the list follows, as in SleepService.
     */
    static void openSettings(Context c) {
        if (Build.VERSION.SDK_INT >= 30 && !Ui.isTv(c)) {
            Intent i = new Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                    .putExtra(Intent.EXTRA_COMPONENT_NAME, component(c).flattenToString());
            try {
                if (i.resolveActivity(c.getPackageManager()) != null) {
                    c.startActivity(i);
                    return;
                }
            } catch (RuntimeException refused) {
                Log.w(LuchService.TAG, "control: no own settings page: " + refused);
            }
        }
        try {
            c.startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (RuntimeException none) {
            Log.w(LuchService.TAG, "control: no accessibility settings: " + none);
        }
    }

    /** Carries out tracked events on the main thread; nothing when the service is not running. */
    /**
     * The session whose input this is now (SenderInput, at its grant). Events and ends of another (an old session
     * still ending while a show moved to another TV, PROTOCOL.md 4p) are ignored when they come to be carried out.
     */
    private static final ControlOwner OWNER = new ControlOwner();   // the main thread's only

    /**
     * {@code session} takes control, on the main thread in order with the events and ends posted before and after it:
     * a session it takes over from has what it left (a stroke held, the pointer, gathered scrolling) cleared first.
     */
    static void claim(Object session) {
        MAIN.post(() -> {
            if (!OWNER.claim(session)) return;
            ControlService s = running;
            if (s == null || Build.VERSION.SDK_INT < InputWords.MIN_SDK) return;
            s.scroll.clear();
            s.safeReset();
        });
    }

    /** Carries out tracked events of {@code from} on the main thread; nothing when the service is not running. */
    static void inject(Object from, List<InputTracker.Event> events) {
        if (events.isEmpty()) return;
        MAIN.post(() -> {
            ControlService s = running;
            if (s == null || !OWNER.owns(from) || Build.VERSION.SDK_INT < InputWords.MIN_SDK) return;
            s.handleAll(events);
        });
    }

    /**
     * Control of {@code from} ended (its session, or taken back): its last events ({@code release}: what was held
     * let go), then the pointer goes, a stroke still held is let go, and gathered scrolling is dropped (not swiped).
     */
    static void end(Object from, List<InputTracker.Event> release) {
        MAIN.post(() -> {
            if (!OWNER.end(from)) return;
            ControlService s = running;
            if (s == null || Build.VERSION.SDK_INT < InputWords.MIN_SDK) return;
            s.scroll.clear();
            s.handleAll(release);
            s.safeReset();
        });
    }

    private void handleAll(List<InputTracker.Event> events) {
        for (InputTracker.Event e : events) {
            try {
                handle(e);
            } catch (RuntimeException broken) {   // nothing of the TV's input may break the phone's main thread
                Log.w(LuchService.TAG, "control: " + e.type + ": " + broken);   // no key codes: the log goes in reports
            }
        }
    }

    private void safeReset() {
        try {
            reset();
        } catch (RuntimeException broken) {
            Log.w(LuchService.TAG, "control: reset: " + broken);
        }
    }

    // ---- on the main thread -------------------------------------------------------------------------------------

    private static final int NONE = -1, PEN = -2, LEFT = -3;
    private static final int DOWN = 0, MOVE = 1, UP = 2;
    /** Whose contact the stroke is: a finger's id, PEN, LEFT or NONE. */
    private int source = NONE;
    /** The pointer, a fraction of the screen. */
    private double cx = 0.5, cy = 0.5;
    private final ControlPlan.Scroll scroll = new ControlPlan.Scroll(SCROLL_STEP_DP);
    /** Android 8+: the stroke's steps waiting (moves merged), the stroke going on, whether a part is in flight. */
    private final ArrayDeque<int[]> steps = new ArrayDeque<>();
    private GestureDescription.StrokeDescription stroke;
    private boolean continuing, inFlight;
    private int lastX, lastY;
    /** Android 7: the stroke's points, made into one gesture at its release. */
    private Path path;
    private long pathStart;
    /** The pointer drawn over the screen, or null. */
    private PointerView pointer;

    /** The screen as measured, kept until the configuration changes (not measured per datagram). */
    private DisplayMetrics screen;
    /** Android 7: a whole stroke in flight (a swipe now would cancel it). */
    private int wholeGen, wholeAt;

    private DisplayMetrics metrics() {
        DisplayMetrics dm = screen;
        if (dm == null) {
            dm = new DisplayMetrics();
            ((WindowManager) getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
            screen = dm;
        }
        return dm;
    }

    /** Control ended: a stroke held is let go, gathered scrolling dropped, the pointer gone. */
    private void reset() {
        scroll.clear();
        hidePointer();
        keys.releaseAll();
        stopRepeat();
        forgetTyped();
        screen = null;
        if (source == NONE) return;
        source = NONE;
        path = null;   // Android 7: a stroke not made yet is not made
        if (Build.VERSION.SDK_INT >= 26) {
            steps.clear();
            if (stroke != null && continuing) {
                steps.addLast(new int[] {UP, lastX, lastY});
                pump();
            }
        }
    }

    private void handle(InputTracker.Event e) {
        switch (e.type) {
            case TOUCH_DOWN:
                hidePointer();   // touch is used, not the pointer
                typedField = null;   // a tap may move the cursor
                if (source == NONE) contact(e.code, DOWN, e.x, e.y);
                break;
            case TOUCH_MOVE:
                if (source == e.code) contact(e.code, MOVE, e.x, e.y);
                break;
            case TOUCH_UP:
                if (source == e.code) contact(e.code, UP, 0, 0);
                break;
            case PEN:
                hidePointer();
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
                pointerMoved();
                break;
            case POINTER_REL: {
                // the area granted is the screen in dp (SenderInput.area)
                DisplayMetrics dm = metrics();
                cx = ControlPlan.clamp01(cx + e.x * dm.density / dm.widthPixels);
                cy = ControlPlan.clamp01(cy + e.y * dm.density / dm.heightPixels);
                pointerMoved();
                break;
            }
            case BUTTON:
                if (e.down) showPointer();   // a release (also control's end) shows nothing
                if (e.down) typedField = null;
                if (e.code == InputTracker.BTN_LEFT) {
                    if (e.down && source == NONE) contact(LEFT, DOWN, cx, cy);
                    else if (!e.down && source == LEFT) contact(LEFT, UP, 0, 0);
                } else if (e.down && (e.code == InputTracker.BTN_RIGHT || e.code == InputTracker.BTN_BACK)) {
                    performGlobalAction(GLOBAL_ACTION_BACK);
                }
                break;
            case KEY:
                key(e.code, e.down);
                break;
            case NOTCHES:
                showPointer();
                swipe(scroll.add(e.x * NOTCH_DP, e.code * NOTCH_DP, true, free()));
                break;
            case SCROLL:
                if (!e.flag) showPointer();   // the end of a run shows nothing
                swipe(scroll.add(e.x, e.y, e.flag, free()));
                break;
            default:
                break;
        }
    }

    private void pointerMoved() {
        showPointer();
        if (source == LEFT) contact(LEFT, MOVE, cx, cy);
    }

    /** No stroke on the screen or waiting: a swipe would cancel it. */
    private boolean free() {
        return source == NONE && stroke == null && !inFlight && steps.isEmpty() && path == null && wholeAt == 0;
    }

    private void contact(int who, int kind, double fx, double fy) {
        // gestures are Android 7 (InputWords.MIN_SDK): inject() lets nothing in before, said here for lint too
        if (Build.VERSION.SDK_INT < 24) return;
        DisplayMetrics dm = metrics();
        // whole pixels: a continued stroke must start exactly where its last part ended
        int[] at = ControlPlan.px(fx, fy, dm.widthPixels, dm.heightPixels);
        if (kind == DOWN) source = who;
        if (kind == UP) source = NONE;
        if (Build.VERSION.SDK_INT >= 26) {
            int[] last = steps.peekLast();
            if (kind == MOVE && last != null && last[0] == MOVE) steps.pollLast();   // only the newest position
            steps.addLast(new int[] {kind, at[0], at[1]});
            pump();
            return;
        }
        // Android 7: one gesture at the release, along the points it went through
        long now = SystemClock.uptimeMillis();
        if (kind == DOWN) {
            path = new Path();
            path.moveTo(at[0], at[1]);
            pathStart = now;
        } else if (kind == MOVE && path != null) {
            path.lineTo(at[0], at[1]);
        } else if (kind == UP && path != null) {
            Path p = path;
            path = null;
            long ms = Math.max(1, Math.min(GestureDescription.getMaxGestureDuration(), now - pathStart));
            try {
                int gen = ++wholeGen;
                if (gen == 0) gen = ++wholeGen;
                if (dispatch(new GestureDescription.StrokeDescription(p, 0, ms), WHOLE, gen)) wholeAt = gen;
            } catch (RuntimeException refused) {
                Log.w(LuchService.TAG, "control: stroke refused: " + refused);
            }
            swipe(scroll.next(free()));
        }
    }

    /** Android 8+: the next part of the stroke, once the last one is done. */
    private void pump() {
        if (Build.VERSION.SDK_INT < 26) return;
        while (!inFlight && !steps.isEmpty()) {
            int[] s = steps.pollFirst();
            int kind = s[0];
            Path p = new Path();
            try {
                if (kind == DOWN) {
                    p.moveTo(s[1], s[2]);
                    continuing = true;
                    stroke = new GestureDescription.StrokeDescription(p, 0, 1, true);
                } else if (stroke == null) {
                    continue;   // its start was lost (cancelled): the rest of it goes too
                } else if (kind == MOVE) {
                    int[] next = steps.peekFirst();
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
            } catch (RuntimeException refused) {   // a continuation that does not fit: the stroke is dropped
                Log.w(LuchService.TAG, "control: stroke refused: " + refused);
                stroke = null;
                continue;
            }
            lastX = s[1];
            lastY = s[2];
            inFlight = dispatch(stroke, PART, 0);
            if (!inFlight) stroke = null;
        }
        swipe(scroll.next(free()));
    }

    /** A swipe that scrolls by {dx, dy} dp (positive: the content goes down / right); null: none now. */
    private void swipe(double[] by) {
        if (by == null || Build.VERSION.SDK_INT < 24) return;   // gestures are Android 7, as contact()'s
        DisplayMetrics dm = metrics();
        int[] at = ControlPlan.px(cx, cy, dm.widthPixels, dm.heightPixels);
        int[] s = ControlPlan.swipe(at[0], at[1], dm.widthPixels, dm.heightPixels, dm.density, by[0], by[1]);
        boolean sent = false;
        if (s != null) {
            Path p = new Path();
            p.moveTo(s[0], s[1]);
            p.lineTo(s[2], s[3]);
            try {
                sent = dispatch(new GestureDescription.StrokeDescription(p, 0, SWIPE_MS), SWIPE, 0);
            } catch (RuntimeException refused) {
                Log.w(LuchService.TAG, "control: swipe refused: " + refused);
            }
        }
        if (!sent) swipe(scroll.done(free()));
    }

    /** What a gesture is: a part of a stroke (Android 8+), a whole stroke (Android 7), a swipe. */
    private static final int PART = 0, WHOLE = 1, SWIPE = 2;

    /** {@code gen}: a whole stroke's number, so a cancelled earlier one's end does not count for the one in flight. */
    @android.annotation.TargetApi(24)   // its callers (contact, swipe, pump) return before Android 7
    private boolean dispatch(GestureDescription.StrokeDescription s, int part, int gen) {
        GestureDescription g = new GestureDescription.Builder().addStroke(s).build();
        return dispatchGesture(g, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription d) {
                ended(part, gen, true);
            }

            @Override
            public void onCancelled(GestureDescription d) {
                ended(part, gen, false);
            }
        }, null);
    }

    private void ended(int part, int gen, boolean completed) {
        try {
            if (part == PART) {
                inFlight = false;
                if (!completed || !continuing) stroke = null;   // cancelled: the rest of this stroke is dropped
                pump();
            } else if (part == WHOLE) {
                if (gen == wholeAt) wholeAt = 0;
                swipe(scroll.next(free()));
            } else if (scroll.inFlight()) {
                swipe(scroll.done(free()));
            }
        } catch (RuntimeException broken) {   // dispatchGesture under it: never the phone's crash
            Log.w(LuchService.TAG, "control: " + broken);
        }
    }

    // ---- the keyboard -------------------------------------------------------------------------------------------

    /** Held keys repeat after this long, this often (the sender's own key repeat, PROTOCOL.md 4i). */
    private static final long REPEAT_DELAY_MS = 500, REPEAT_EVERY_MS = 40;
    private final KeyText keys = new KeyText();
    private int repeating;
    private final Runnable repeat = new Runnable() {
        @Override
        public void run() {
            if (repeating == 0) return;
            try {
                if (!type(repeating)) {   // the field is gone: nothing more goes into the next one
                    repeating = 0;
                    return;
                }
            } catch (RuntimeException broken) {
                Log.w(LuchService.TAG, "control: key repeat: " + broken);
                repeating = 0;
                return;
            }
            MAIN.postDelayed(this, REPEAT_EVERY_MS);
        }
    };
    /** A password field's text as Luch typed it there (its own text cannot be read), and which field that is. */
    private android.view.accessibility.AccessibilityNodeInfo secretField;
    private String secret = "";
    /**
     * The field Luch last typed into, the text it set there and the selection with its direction (Shift+Left selects
     * backwards; a field holds start <= end). Taken over the field's own when the field reads the same text and range
     * within {@link #TYPED_FRESH_MS}: keys a few milliseconds apart can find the field not yet updated. A tap, a click
     * or another action on the field forgets it.
     */
    private android.view.accessibility.AccessibilityNodeInfo typedField;
    private String typedText;
    private int typedStart, typedEnd;
    private long typedAt;
    private static final long TYPED_FRESH_MS = 250;

    private void forgetTyped() {
        typedField = null;
        typedText = null;
        secretField = null;
        secret = "";
    }

    private void stopRepeat() {
        repeating = 0;
        MAIN.removeCallbacks(repeat);
    }

    private void key(int code, boolean down) {
        if (keys.modifier(code, down)) {
            stopRepeat();   // a held key does not turn into a shortcut, or select, when a modifier changes
            return;
        }
        if (!down) {
            if (code == repeating) stopRepeat();
            return;
        }
        stopRepeat();
        if (code == KEY_ESC || code == KEY_BACK) {
            performGlobalAction(GLOBAL_ACTION_BACK);
            return;
        }
        if (code == KEY_HOMEPAGE) {
            performGlobalAction(GLOBAL_ACTION_HOME);
            return;
        }
        KeyText.Kind k = keys.kind(code);
        if (k == KeyText.Kind.NONE) return;
        if (type(code) && k != KeyText.Kind.ENTER && k != KeyText.Kind.TAB && k.ordinal() < KeyText.Kind.SELECT_ALL.ordinal()) {
            repeating = code;
            MAIN.postDelayed(repeat, REPEAT_DELAY_MS);
        }
    }

    /**
     * A key into the text field that has the input focus, the only part of the windows the service reads: its text,
     * its selection, whether it is one line or a password. False when no field is being edited.
     */
    private boolean type(int code) {
        android.view.accessibility.AccessibilityNodeInfo f =
                findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT);
        // the node as the field is now, not as the last events left it in the service's cache
        if (f == null || !f.refresh() || !f.isEditable()) return false;
        KeyText.Kind kind = keys.kind(code);
        boolean password = f.isPassword();
        CharSequence now = f.getText();
        if (Build.VERSION.SDK_INT >= 26 && f.isShowingHintText()) now = "";
        String text;
        int start, end;
        if (password) {
            // its text reads as dots, or not at all before Android 8: Luch's own record of what it typed there, which
            // a field typed in otherwise (its length differs, where it can be read) starts again from empty
            boolean same = f.equals(secretField) && (now == null || now.length() == secret.length());
            if (!same) secret = "";
            secretField = f;
            text = secret;
            start = end = text.length();
        } else {
            text = now == null ? "" : now.toString();
            start = f.getTextSelectionStart();
            end = f.getTextSelectionEnd();
            if (f.equals(typedField) && text.equals(typedText)
                    && android.os.SystemClock.uptimeMillis() - typedAt < TYPED_FRESH_MS) {
                // the field as Luch left it a moment ago: its selection with the direction the field does not hold
                start = typedStart;
                end = typedEnd;
            } else if (f.equals(typedField) && text.equals(typedText) && Math.min(typedStart, typedEnd) == start
                    && Math.max(typedStart, typedEnd) == end) {
                start = typedStart;   // the same range: Shift+Left keeps selecting backwards
                end = typedEnd;
            }
        }
        typedField = null;
        TextEdit e = TextEdit.apply(text, start, end, kind, keys.typed(code), keys.shift(),
                Build.VERSION.SDK_INT >= 19 && f.isMultiLine());
        android.os.Bundle args = new android.os.Bundle();
        if (e.changed) {
            args.putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    e.text);
            if (!f.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return false;   // a field that takes no text this way: nothing typed, nothing repeated
            }
            if (password) secret = e.text;
        }
        if (!password && (e.changed || e.start != start || e.end != end)) {
            args = new android.os.Bundle();
            args.putInt(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT,
                    Math.min(e.start, e.end));
            args.putInt(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,
                    Math.max(e.start, e.end));
            f.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_SELECTION, args);
        }
        if (!password && e.action == TextEdit.Action.NONE) {
            typedField = f;
            typedText = e.text;
            typedStart = e.start;
            typedEnd = e.end;
            typedAt = android.os.SystemClock.uptimeMillis();
        }
        switch (e.action) {
            case IME_ENTER:
                if (Build.VERSION.SDK_INT >= 30) {
                    f.performAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER
                            .getId());
                }
                break;
            case NEXT_FIELD:
            case PREVIOUS_FIELD: {
                android.view.accessibility.AccessibilityNodeInfo next = f.focusSearch(
                        e.action == TextEdit.Action.NEXT_FIELD ? android.view.View.FOCUS_FORWARD
                                : android.view.View.FOCUS_BACKWARD);
                if (next != null) next.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS);
                break;
            }
            case COPY:
                f.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_COPY);
                break;
            case CUT:
                f.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CUT);
                break;
            case PASTE:
                f.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE);
                break;
            default:
                break;
        }
        return true;
    }

    // ---- the pointer ----------------------------------------------------------------------------------------------

    private void showPointer() {
        DisplayMetrics dm = metrics();
        int[] at = ControlPlan.px(cx, cy, dm.widthPixels, dm.heightPixels);
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        try {
            if (pointer == null) {
                PointerView v = new PointerView(this, dm.density);
                wm.addView(v, v.params(at[0], at[1]));
                pointer = v;
            } else {
                wm.updateViewLayout(pointer, pointer.params(at[0], at[1]));
            }
        } catch (RuntimeException refused) {   // the overlay was not allowed: clicks still work
            Log.w(LuchService.TAG, "control: no pointer: " + refused);
            hidePointer();
        }
    }

    private void hidePointer() {
        PointerView v = pointer;
        pointer = null;
        if (v == null) return;
        try {
            ((WindowManager) getSystemService(Context.WINDOW_SERVICE)).removeView(v);
        } catch (RuntimeException gone) {
            // removed with the service already
        }
    }

    /** A small arrow, its tip at the pointer; drawn over everything, never touched. */
    private static final class PointerView extends android.view.View {
        private final android.graphics.Paint fill = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint edge = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final Path arrow = new Path();
        private final int size;
        private final int tip;   // the arrow's point sits this far into the view: the view moves back by it

        PointerView(Context c, float density) {
            super(c);
            size = Math.round(20 * density);
            float u = size / 20f;
            tip = Math.round(u);
            arrow.moveTo(u, u);
            arrow.lineTo(u, 17 * u);
            arrow.lineTo(5.5f * u, 12.5f * u);
            arrow.lineTo(12.5f * u, 12.5f * u);
            arrow.close();
            fill.setColor(0xffffffff);
            edge.setColor(0xff000000);
            edge.setStyle(android.graphics.Paint.Style.STROKE);
            edge.setStrokeWidth(1.5f * u);
            edge.setStrokeJoin(android.graphics.Paint.Join.ROUND);
        }

        WindowManager.LayoutParams params(int x, int y) {
            WindowManager.LayoutParams p = new WindowManager.LayoutParams(size, size,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    android.graphics.PixelFormat.TRANSLUCENT);
            // LEFT, not START: x counts from the screen's left edge in a right-to-left language too
            p.gravity = android.view.Gravity.TOP | android.view.Gravity.LEFT;
            if (Build.VERSION.SDK_INT >= 30) p.setFitInsetsTypes(0);   // not moved off the bars
            p.x = x - tip;
            p.y = y - tip;
            if (Build.VERSION.SDK_INT >= 28) {
                p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            return p;
        }

        @Override
        protected void onDraw(android.graphics.Canvas c) {
            c.drawPath(arrow, fill);
            c.drawPath(arrow, edge);
        }
    }
}
