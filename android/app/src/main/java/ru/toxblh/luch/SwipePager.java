// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;

/**
 * The gallery's full screen: one page at a time, swiped left and right, the neighbours ready on both sides. Three
 * pages, given again as it moves on (no AndroidX ViewPager: the APK's only library is Media3).
 */
final class SwipePager extends FrameLayout {
    interface Pages {
        int count();

        /** Fills {@code page} (one of the three made by {@link #make}) for {@code position}. */
        void bind(View page, int position);

        View make(Context c);
    }

    /** Takes a page's touches while it is pinched or zoomed into, before they can turn the page. */
    interface Zoomer {
        /** Whether this event (and the rest of its gesture) is the zoom's. Sees every event while pages rest. */
        boolean touch(MotionEvent e);
    }

    interface Listener {
        /** The page at {@code position} is the one shown now, after a swipe or a jump. */
        void settled(int position);

        void tapped();
    }

    private final View[] pages = new View[3];   // before, this, after
    private final int slop, minFling;
    private Pages adapter;
    private Listener listener;
    private int position;
    private float offset, downX, downY;
    private boolean dragging, tracking;
    private VelocityTracker velocity;
    private ValueAnimator settle;
    private Zoomer zoomer;
    private boolean zoomTook;

    SwipePager(Context c) {
        super(c);
        ViewConfiguration vc = ViewConfiguration.get(c);
        slop = vc.getScaledTouchSlop();
        minFling = vc.getScaledMinimumFlingVelocity() * 4;
    }

    void setPages(Pages p, Listener l) {
        adapter = p;
        listener = l;
        removeAllViews();
        for (int i = 0; i < 3; i++) {
            pages[i] = p.make(getContext());
            addView(pages[i], new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        }
    }

    int position() {
        return position;
    }

    /** The page shown now. */
    View current() {
        return pages[1];
    }

    void setZoomer(Zoomer z) {
        zoomer = z;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) zoomTook = false;
        if (zoomer != null && !dragging && zoomer.touch(e)) {
            if (!zoomTook) {
                // the page's own handling of this gesture so far is called off
                zoomTook = true;
                MotionEvent cancel = MotionEvent.obtain(e);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                super.dispatchTouchEvent(cancel);
                cancel.recycle();
            }
            return true;
        }
        if (zoomTook) return true;   // the rest of a gesture the zoom took
        return super.dispatchTouchEvent(e);
    }

    /** A finger is moving the pages, or they are still sliding to rest. */
    boolean dragging() {
        return dragging || settle != null && settle.isRunning();
    }

    /** Shows {@code p} at once. {@code tell}: the listener hears of it, as after a swipe. */
    void show(int p, boolean tell) {
        if (settle != null) settle.cancel();
        position = Math.max(0, Math.min(p, adapter.count() - 1));
        offset = 0;
        for (int i = 0; i < 3; i++) bindAt(i);
        place();
        if (tell && listener != null) listener.settled(position);
    }

    /** The list changed under the same position (a file gone): every page again. */
    void refresh() {
        show(position, false);
    }

    private void bindAt(int i) {
        int p = position + i - 1;
        boolean there = p >= 0 && p < adapter.count();
        pages[i].setVisibility(there ? VISIBLE : INVISIBLE);
        if (there) adapter.bind(pages[i], p);
    }

    private void place() {
        int w = getWidth();
        for (int i = 0; i < 3; i++) pages[i].setTranslationX((i - 1) * w + offset);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        if (adapter != null && w != ow) show(position, false);   // turned: the pictures fitted again
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        // the buttons over a page get their taps; a horizontal drag is the pager's
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                start(e);
                return false;
            case MotionEvent.ACTION_MOVE:
                return moved(e);
            default:
                return false;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (adapter == null || adapter.count() == 0) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                start(e);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (velocity != null) velocity.addMovement(e);
                if (!dragging) moved(e);
                if (dragging) {
                    float dx = e.getX() - downX;
                    boolean edge = dx > 0 && position == 0 || dx < 0 && position == adapter.count() - 1;
                    offset = edge ? dx / 3 : dx;   // resists past the first and the last
                    place();
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (velocity != null) velocity.addMovement(e);
                if (!dragging && tracking) {
                    performClick();
                } else if (dragging) {
                    velocity.computeCurrentVelocity(1000);
                    float vx = velocity.getXVelocity();
                    int w = getWidth();
                    int step = 0;
                    if ((offset < -w / 4f || vx < -minFling) && offset < 0 && position < adapter.count() - 1) step = 1;
                    else if ((offset > w / 4f || vx > minFling) && offset > 0 && position > 0) step = -1;
                    animateTo(step);
                }
                end();
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (dragging) animateTo(0);
                end();
                return true;
            default:
                return true;
        }
    }

    /** A tap that was no swipe: the pictures' buttons show or hide. */
    @Override
    public boolean performClick() {
        super.performClick();
        if (listener != null) listener.tapped();
        return true;
    }

    private void start(MotionEvent e) {
        if (settle != null && settle.isRunning()) settle.end();
        downX = e.getX() - offset;
        downY = e.getY();
        dragging = false;
        tracking = true;
        if (velocity != null) velocity.recycle();
        velocity = VelocityTracker.obtain();
        velocity.addMovement(e);
    }

    private boolean moved(MotionEvent e) {
        float dx = e.getX() - downX, dy = e.getY() - downY;
        if (Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy)) {
            dragging = true;
            getParent().requestDisallowInterceptTouchEvent(true);
            return true;
        }
        if (Math.abs(dy) > slop) tracking = false;   // not a tap
        return false;
    }

    private void end() {
        dragging = false;
        tracking = false;
        if (velocity != null) {
            velocity.recycle();
            velocity = null;
        }
    }

    /** Slides on to the next page ({@code step} 1), the one before (-1), or back to this one (0). */
    private void animateTo(int step) {
        float target = -step * getWidth();
        settle = ValueAnimator.ofFloat(offset, target);
        settle.setDuration(220);
        settle.setInterpolator(new DecelerateInterpolator());
        settle.addUpdateListener(a -> {
            offset = (float) a.getAnimatedValue();
            place();
        });
        settle.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;

            @Override
            public void onAnimationCancel(Animator a) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator a) {
                if (cancelled || step == 0) {
                    if (step == 0) {
                        offset = 0;
                        place();
                    }
                    return;
                }
                position += step;
                // the pages move round: the one that went off one side comes in on the other
                if (step > 0) {
                    View first = pages[0];
                    pages[0] = pages[1];
                    pages[1] = pages[2];
                    pages[2] = first;
                    offset = 0;
                    bindAt(2);
                } else {
                    View last = pages[2];
                    pages[2] = pages[1];
                    pages[1] = pages[0];
                    pages[0] = last;
                    offset = 0;
                    bindAt(0);
                }
                place();
                if (listener != null) listener.settled(position);
            }
        });
        settle.start();
    }
}
