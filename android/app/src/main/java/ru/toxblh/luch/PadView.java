// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

/** A gamepad, or trackpads and keys, drawn over the picture of a sender that takes one (a Steam Deck's games), for a screen that is touched. */
@SuppressLint("ViewConstructor")
final class PadView extends View {
    interface Host {
        /** What the gamepad holds now. */
        void pad(InputWire.Pad p);

        /** Fingers that are not the gamepad's: {@code mine} tells its own pointer ids. */
        void others(MotionEvent e, PadTouch mine);

        /** Luch's own panel was asked for. */
        void panel();

        /** The other layout was asked for. */
        void swap();

        /** The mouse and the keyboard, for {@link PadMouse}; its ticks are made here. */
        void moveBy(int dx, int dy);

        void notches(int down);

        void buttons(int b);

        void key(int code, boolean down);

        /** How wide the sender's screen is, in its logical pixels. */
        int area();
    }

    /** Steam's quick access menu with an Xbox gamepad is the guide button with A: this long for each step. */
    static final long STEP_MS = 80;
    private static final int GUIDE = 1 << 5, SOUTH = 1;

    private final Host host;
    private final Rect clear = new Rect();
    private final InputWire.Pad pad = new InputWire.Pad();
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG), fill = new Paint(Paint.ANTI_ALIAS_FLAG),
            text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private final Path path = new Path();
    private PadLayout layout;
    private PadTouch touch;
    private boolean mouse;
    /** The fingers that are down came down on another layout: nobody's until they all lift. */
    private boolean stale;
    private final PadTicks ticks;
    private final PadMouse keys = new PadMouse(new PadMouse.Out() {
        @Override
        public void moveBy(int dx, int dy) {
            host.moveBy(dx, dy);
        }

        @Override
        public void notches(int down) {
            host.notches(down);
        }

        @Override
        public void buttons(int b) {
            host.buttons(b);
        }

        @Override
        public void key(int code, boolean down) {
            host.key(code, down);
        }

        @Override
        public void tick(float speed) {
            ticks.tick(speed);
        }

        @Override
        public void detent() {
            ticks.detent();
        }

        @Override
        public void later(Runnable r, long ms) {
            postDelayed(r, ms);
        }
    });
    private final Runnable rolling = this::roll;
    /** Buttons held by the quick access chord. */
    private int chord;

    PadView(Context c, Host host) {
        super(c);
        this.host = host;
        ticks = new PadTicks(this);
        line.setStyle(Paint.Style.STROKE);
        text.setTextAlign(Paint.Align.CENTER);
        text.setFakeBoldText(true);
    }

    /** What to stay clear of: the camera, the bars. */
    void keepClear(Rect r) {
        if (clear.equals(r)) return;
        clear.set(r);
        lay(getWidth(), getHeight());
    }

    /** Trackpads and keys in place of the gamepad, or back. */
    void mouse(boolean on) {
        if (mouse == on) return;
        keys.clear();
        mouse = on;
        lay(getWidth(), getHeight());
    }

    private void roll() {
        if (keys.roll(android.os.SystemClock.uptimeMillis())) postOnAnimation(rolling);
    }

    PadLayout layoutNow() {
        return layout;
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        lay(w, h);
    }

    private void lay(int w, int h) {
        if (w <= 0 || h <= 0) return;
        layout = new PadLayout(clear.left, clear.top, w - clear.right, h - clear.bottom,
                getResources().getDisplayMetrics().density, mouse);
        keys.clear();
        keys.unit(layout.unit);
        stale = true;
        if (touch != null) touch.layout(layout);
        else touch = new PadTouch(layout);
        if (Build.VERSION.SDK_INT >= 29) {
            // The system's Back swipe does not begin under a thumb.
            int side = Math.round(170 * layout.unit), from = Math.max(0, h - Math.round(340 * layout.unit));
            setSystemGestureExclusionRects(java.util.Arrays.asList(new Rect(0, from, side, h), new Rect(w - side, from, w, h)));
        }
        if (getVisibility() == VISIBLE) tell();
        invalidate();
    }

    /** Everything is let go, and the sender told so. */
    void release() {
        if (touch != null) touch.clear();
        keys.clear();
        removeCallbacks(press);
        removeCallbacks(lift);
        removeCallbacks(done);
        chord = 0;
        tell();
    }

    private void tell() {
        if (touch == null) return;
        touch.state(pad);
        pad.buttons |= chord;
        host.pad(pad);
        invalidate();
    }

    private final Runnable press = () -> chord(GUIDE | SOUTH);
    private final Runnable lift = () -> chord(GUIDE);
    private final Runnable done = () -> chord(0);

    private void chord(int buttons) {
        chord = buttons;
        tell();
    }

    private void quickAccess() {
        if (chord != 0) return;
        chord(GUIDE);
        postDelayed(press, STEP_MS);
        postDelayed(lift, 2 * STEP_MS);
        postDelayed(done, 3 * STEP_MS);
    }

    @SuppressLint("ClickableViewAccessibility")   // a gamepad has no click of its own
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (touch == null || e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) return false;
        int i = e.getActionIndex(), id = e.getPointerId(i);
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) stale = false;
        if (stale) return true;
        boolean gone = false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touch.clear();
                keys.clear();
                keys.area(host.area());
                // fall through
            case MotionEvent.ACTION_POINTER_DOWN:
                int control = touch.down(id, e.getX(i), e.getY(i), e.getEventTime());
                if (control == PadLayout.NONE) break;
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                PadLayout.Control c = layout.get(control);
                if (PadMouse.mine(c)) keys.down(id, c, e.getX(i), e.getY(i), e.getEventTime());
                if (control == PadLayout.PANEL) host.panel();
                else if (control == PadLayout.SWAP) {
                    MotionEvent off = MotionEvent.obtain(e);   // a finger on the picture lets go of it
                    off.setAction(MotionEvent.ACTION_CANCEL);
                    host.others(off, touch);
                    off.recycle();
                    host.swap();
                    return true;
                }
                else if (control == PadLayout.QUICK) quickAccess();
                break;
            case MotionEvent.ACTION_MOVE:
                for (int n = 0; n < e.getPointerCount(); n++) {
                    keys.move(e.getPointerId(n), e.getX(n), e.getY(n), e.getEventTime());
                    if (touch.move(e.getPointerId(n), e.getX(n), e.getY(n))) {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    }
                }
                break;
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP:
                gone = touch.has(id);
                break;
            case MotionEvent.ACTION_CANCEL:
                touch.clear();
                keys.clear();
                break;
            default:
                return true;
        }
        host.others(e, touch);   // while a finger that lifts is still known as the gamepad's
        if (gone) touch.up(id, e.getEventTime());
        if (keys.up(gone ? id : -1, e.getEventTime())) {
            removeCallbacks(rolling);
            postOnAnimation(rolling);
        }
        tell();
        return true;
    }

    // ---- drawing ------------------------------------------------------------------------------------------------

    private static final int[] FACE = {0xFF6BD16B, 0xFFFF6A5A, 0xFF6AA8FF, 0xFFFFD24A};

    @Override
    protected void onDraw(Canvas g) {
        if (layout == null) return;
        float u = layout.unit;
        for (PadLayout.Control c : layout.controls) {
            boolean on = touch.held(c.id) || (c.id == PadLayout.QUICK && chord != 0);
            fill.setColor(on ? 0x99FFFFFF : 0x40000000);
            line.setColor(on ? 0xFFFFFFFF : 0xB0FFFFFF);
            line.setStrokeWidth(1.6f * u);
            if (c.id == PadLayout.DPAD) {
                cross(g, c, u);
                continue;
            }
            if (c.id == PadLayout.BALL || c.id == PadLayout.WHEEL || c.id == PadLayout.WALK) {
                ground(g, c, u);
                continue;
            }
            if (c.round) {
                if (c.id == PadLayout.LEFT_STICK || c.id == PadLayout.RIGHT_STICK) {
                    fill.setColor(0x30000000);
                    g.drawCircle(c.cx, c.cy, c.hw, fill);
                    g.drawCircle(c.cx, c.cy, c.hw, line);
                    boolean left = c.id == PadLayout.LEFT_STICK;
                    float x = (left ? pad.lx : pad.rx) / 32767f, y = (left ? pad.ly : pad.ry) / 32767f;
                    fill.setColor(on ? 0x99FFFFFF : 0x60FFFFFF);
                    g.drawCircle(c.cx + x * c.hw * 0.5f, c.cy + y * c.hw * 0.5f, c.hw * 0.5f, fill);
                    continue;
                }
                g.drawCircle(c.cx, c.cy, c.hw, fill);
                g.drawCircle(c.cx, c.cy, c.hw, line);
                label(g, c, "ABXY".substring(c.id - PadLayout.A, c.id - PadLayout.A + 1), 20 * u,
                        on ? 0xFF101014 : FACE[c.id - PadLayout.A]);
                continue;
            }
            box.set(c.cx - c.hw, c.cy - c.hh, c.cx + c.hw, c.cy + c.hh);
            g.drawRoundRect(box, 9 * u, 9 * u, fill);
            g.drawRoundRect(box, 9 * u, 9 * u, line);
            if (c.button != 0) {
                mouseIcon(g, c, u, on);
                continue;
            }
            if (c.key != 0) {
                label(g, c, c.label, (c.label.length() > 2 ? 11 : 16) * u, on ? 0xFF101014 : 0xFFFFFFFF);
                continue;
            }
            label(g, c, name(c.id), (c.id == PadLayout.STEAM ? 10 : 16) * u, on ? 0xFF101014 : 0xFFFFFFFF);
        }
    }

    /** A pad or the walking stick, with the thumb where it is. */
    private void ground(Canvas g, PadLayout.Control c, float u) {
        fill.setColor(0x30000000);
        float[] thumb = keys.thumb(c.id);
        line.setColor(thumb != null ? 0xFFFFFFFF : 0xB0FFFFFF);
        if (c.round) {
            g.drawCircle(c.cx, c.cy, c.hw, fill);
            g.drawCircle(c.cx, c.cy, c.hw, line);
            text.setTextSize(15 * u);
            text.setColor(0xFFFFFFFF);
            float d = c.hw * 0.72f, mid = (text.ascent() + text.descent()) / 2;
            g.drawText("W", c.cx, c.cy - d - mid, text);
            g.drawText("S", c.cx, c.cy + d - mid, text);
            g.drawText("A", c.cx - d, c.cy - mid, text);
            g.drawText("D", c.cx + d, c.cy - mid, text);
            float x = 0, y = 0;
            if (thumb != null) {
                x = thumb[0] - thumb[2];
                y = thumb[1] - thumb[3];
                float far = Math.max(c.hw, (float) Math.hypot(x, y));
                x = x / far * c.hw * 0.5f;
                y = y / far * c.hw * 0.5f;
            }
            fill.setColor(thumb != null ? 0x99FFFFFF : 0x60FFFFFF);
            g.drawCircle(c.cx + x, c.cy + y, c.hw * 0.38f, fill);
            return;
        }
        box.set(c.cx - c.hw, c.cy - c.hh, c.cx + c.hw, c.cy + c.hh);
        g.drawRoundRect(box, 14 * u, 14 * u, fill);
        g.drawRoundRect(box, 14 * u, 14 * u, line);
        if (c.id == PadLayout.WHEEL) label(g, c, "↕", 24 * u, 0x80FFFFFF);
        if (thumb == null) return;
        fill.setColor(0x50FFFFFF);
        g.drawCircle(Math.max(box.left, Math.min(box.right, thumb[0])), Math.max(box.top, Math.min(box.bottom, thumb[1])),
                16 * u, fill);
    }

    /** A mouse with the button this is filled. */
    private void mouseIcon(Canvas g, PadLayout.Control c, float u, boolean on) {
        float w = 8 * u, h = 12 * u;
        int ink = on ? 0xFF101014 : 0xFFFFFFFF;
        box.set(c.cx - w, c.cy - h, c.cx + w, c.cy + h);
        path.reset();
        path.addRoundRect(box, w, w, Path.Direction.CW);
        g.save();
        g.clipPath(path);
        fill.setColor(ink);
        boolean left = c.button == InputWire.LEFT;
        g.drawRect(left ? c.cx - w : c.cx, c.cy - h, left ? c.cx : c.cx + w, c.cy - 1 * u, fill);
        g.restore();
        line.setColor(ink);
        g.drawPath(path, line);
    }

    private static String name(int id) {
        switch (id) {
            case PadLayout.LB: return "L1";
            case PadLayout.RB: return "R1";
            case PadLayout.LT: return "L2";
            case PadLayout.RT: return "R2";
            case PadLayout.VIEW: return "◀";
            case PadLayout.STEAM: return "STEAM";
            case PadLayout.QUICK: return "•••";
            case PadLayout.MENU: return "▶";
            case PadLayout.SWAP: return "⇄";
            default: return "⋮";
        }
    }

    private void label(Canvas g, PadLayout.Control c, String s, float size, int color) {
        text.setTextSize(size);
        text.setColor(color);
        g.drawText(s, c.cx, c.cy - (text.ascent() + text.descent()) / 2, text);
    }

    private void cross(Canvas g, PadLayout.Control c, float u) {
        float a = c.hw * 0.34f, r = c.hw;
        path.reset();
        path.moveTo(c.cx - a, c.cy - r);
        path.lineTo(c.cx + a, c.cy - r);
        path.lineTo(c.cx + a, c.cy - a);
        path.lineTo(c.cx + r, c.cy - a);
        path.lineTo(c.cx + r, c.cy + a);
        path.lineTo(c.cx + a, c.cy + a);
        path.lineTo(c.cx + a, c.cy + r);
        path.lineTo(c.cx - a, c.cy + r);
        path.lineTo(c.cx - a, c.cy + a);
        path.lineTo(c.cx - r, c.cy + a);
        path.lineTo(c.cx - r, c.cy - a);
        path.lineTo(c.cx - a, c.cy - a);
        path.close();
        fill.setColor(0x40000000);
        g.drawPath(path, fill);
        fill.setColor(0x99FFFFFF);
        int b = pad.buttons;
        if ((b & PadTouch.UP) != 0) g.drawRect(c.cx - a, c.cy - r, c.cx + a, c.cy - a, fill);
        if ((b & PadTouch.DOWN) != 0) g.drawRect(c.cx - a, c.cy + a, c.cx + a, c.cy + r, fill);
        if ((b & PadTouch.LEFT) != 0) g.drawRect(c.cx - r, c.cy - a, c.cx - a, c.cy + a, fill);
        if ((b & PadTouch.RIGHT) != 0) g.drawRect(c.cx + a, c.cy - a, c.cx + r, c.cy + a, fill);
        g.drawPath(path, line);
    }
}
