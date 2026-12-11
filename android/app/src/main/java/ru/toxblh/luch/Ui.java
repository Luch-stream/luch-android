// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * The look of the app's screens and of the panel over the picture: Material 3 Expressive with an amber accent. One
 * palette and one set of builders for all. A TV, and every screen over a picture, is dark; a phone or a tablet follows
 * the system's dark or light (Android 10+, which has the switch; dark before it, as it always was).
 */
final class Ui {
    // Taken from the reference design (luch-material-expressive): Material 3 dark with an amber primary.
    private static final int[] DARK = {0xFF121318, 0xFF1E1F24, 0xFF292A2F, 0xFF292A2F, 0xFF3E4758, 0xFFE3E2E8, 0xFFC4C6D0,
            0xFF47484D, 0xFF47484D, 0xFF939499, 0xFFFFBA5F, 0xFF472A00, 0xFF674100, 0xFF302C29, 0xFF534333};
    // The same roles in Material 3's light scheme of the same amber: warm surfaces, the primary dark enough for white
    // text on it and for amber words on a card.
    private static final int[] LIGHT = {0xFFFFF8F3, 0xFFF8ECE1, 0xFFF1E5DA, 0xFFF1E5DA, 0xFFDDE3F6, 0xFF201B15, 0xFF51453A,
            0xFFD5C4B5, 0xFFE7DACE, 0xFF837468, 0xFF845400, 0xFFFFFFFF, 0xFFFFDDB8, 0xFFFFEEDC, 0xFFFFDDB8};

    static int BG, CARD, CARD_HIGH, BUTTON_TONAL, TILE, TEXT, MUTED, OUTLINE, DIVIDER, OUTLINE_BUTTON, AMBER, ON_AMBER,
            AMBER_CONTAINER, HALO_OUTER, HALO_INNER;
    /** Whether the palette in use is the dark one. */
    static boolean dark;

    static {
        use(true);
    }

    private Ui() {
    }

    private static void use(boolean night) {
        int[] p = night ? DARK : LIGHT;
        BG = p[0];
        CARD = p[1];
        CARD_HIGH = p[2];
        BUTTON_TONAL = p[3];
        TILE = p[4];
        TEXT = p[5];
        MUTED = p[6];
        OUTLINE = p[7];
        DIVIDER = p[8];
        OUTLINE_BUTTON = p[9];
        AMBER = p[10];
        ON_AMBER = p[11];
        AMBER_CONTAINER = p[12];
        HALO_OUTER = p[13];
        HALO_INNER = p[14];
        dark = night;
    }

    /** The phone's choice of look (settings): the system's, or always dark or light. */
    static final String LOOK = "look", LOOK_SYSTEM = "system", LOOK_DARK = "dark", LOOK_LIGHT = "light";

    /**
     * Whether {@code c} gets the light palette: never on a TV; on a phone or a tablet as chosen in the settings, by
     * default as the system's dark theme says (Android 10+; before it there is no such switch, and the app stays dark).
     */
    static boolean light(Context c) {
        if (isTv(c)) return false;
        String look = c.getSharedPreferences("luch", Context.MODE_PRIVATE).getString(LOOK, LOOK_SYSTEM);
        if (!LOOK_SYSTEM.equals(look)) return LOOK_LIGHT.equals(look);
        if (android.os.Build.VERSION.SDK_INT < 29) return false;
        int night = c.getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        return night == android.content.res.Configuration.UI_MODE_NIGHT_NO;
    }

    /**
     * The palette for the screen about to be drawn, before it is: the device's (see {@link #light}), or dark for a
     * screen over a picture ({@code alwaysDark}). Called in onCreate and onResume of each screen, before setTheme's
     * super call for the window's own theme to match ({@link #windowTheme}).
     */
    static void theme(Context c, boolean alwaysDark) {
        use(alwaysDark || !light(c));
    }

    /** The window theme that goes with the palette: dialogs, switches and text fields drawn by Android match it. */
    static int windowTheme() {
        return dark ? android.R.style.Theme_DeviceDefault_NoActionBar : android.R.style.Theme_DeviceDefault_Light_NoActionBar;
    }

    /**
     * The page's window from edge to edge on a phone or a tablet: drawn under the status bar, the navigation bar (gesture
     * or buttons) and the camera's cutout, the bars themselves transparent with their icons dark on a light page and
     * light on a dark one. The page keeps its words and keys out of them by {@link #safe}. A TV keeps its bars in the
     * page's colour, as it always had them (it has none to speak of).
     */
    @SuppressWarnings("deprecation")   // the flags of Android 5 to 10, which have no insets controller
    static void bars(android.app.Activity a, int color) {
        android.view.Window w = a.getWindow();
        // light by its weighted channels: Color.luminance is Android 7+, the app runs from 5
        boolean lightPage = 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color) > 160;
        View d = w.getDecorView();
        if (isTv(a)) {
            w.setStatusBarColor(color);
            w.setNavigationBarColor(color);
            int flags = d.getSystemUiVisibility();
            int lightBars = (android.os.Build.VERSION.SDK_INT >= 23 ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR : 0)
                    | (android.os.Build.VERSION.SDK_INT >= 27 ? View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
            d.setSystemUiVisibility(lightPage ? flags | lightBars : flags & ~lightBars);
            return;
        }
        // the window's own background in the page's colour: what shows for a moment while the keyboard or a rotation moves
        w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(color));
        w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                | android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        // Dark icons on a light page need Android 6 (status bar) and 8 (navigation bar); before them the bar's white
        // icons get a dim scrim on a light page, as androidx's enableEdgeToEdge does.
        w.setStatusBarColor(lightPage && android.os.Build.VERSION.SDK_INT < 23 ? SCRIM : Color.TRANSPARENT);
        w.setNavigationBarColor(lightPage && android.os.Build.VERSION.SDK_INT < 26 ? SCRIM : Color.TRANSPARENT);
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            // no translucent band of the system's own over the three buttons: the icons' colour gives the contrast
            w.setStatusBarContrastEnforced(false);
            w.setNavigationBarContrastEnforced(false);
        }
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            android.view.WindowManager.LayoutParams lp = w.getAttributes();
            lp.layoutInDisplayCutoutMode = android.os.Build.VERSION.SDK_INT >= 30
                    ? android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    : android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            w.setAttributes(lp);
        }
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            android.view.WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                int light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                c.setSystemBarsAppearance(lightPage ? light : 0, light);
            }
        } else {
            int lightBars = (android.os.Build.VERSION.SDK_INT >= 23 ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR : 0)
                    | (android.os.Build.VERSION.SDK_INT >= 26 ? View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
            int flags = d.getSystemUiVisibility() | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            d.setSystemUiVisibility(lightPage ? flags | lightBars : flags & ~lightBars);
        }
    }

    /** The dim behind a bar's white icons on a light page, where Android cannot draw them dark (androidx's own). */
    private static final int SCRIM = 0x801B1B1B;

    /**
     * What a page laid out from edge to edge ({@link #bars}) keeps its words and keys clear of: the system bars and the
     * camera's cutout, with {@code ime} the keyboard too, in pixels from each edge.
     */
    @SuppressWarnings("deprecation")   // the window's own insets before Android 11
    static android.graphics.Rect safe(android.view.WindowInsets in, boolean ime) {
        android.graphics.Rect r = new android.graphics.Rect();
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            int types = android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout();
            if (ime) types |= android.view.WindowInsets.Type.ime();
            android.graphics.Insets i = in.getInsets(types);
            r.set(i.left, i.top, i.right, i.bottom);
            return r;
        }
        // Android 5 to 10: the bars (and with adjustResize the keyboard) as the window's insets, the cutout (9+) apart
        r.set(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(), in.getSystemWindowInsetRight(),
                in.getSystemWindowInsetBottom());
        if (android.os.Build.VERSION.SDK_INT >= 28 && in.getDisplayCutout() != null) {
            android.view.DisplayCutout c = in.getDisplayCutout();
            r.set(Math.max(r.left, c.getSafeInsetLeft()), Math.max(r.top, c.getSafeInsetTop()),
                    Math.max(r.right, c.getSafeInsetRight()), Math.max(r.bottom, c.getSafeInsetBottom()));
        }
        return r;
    }

    /**
     * {@code v} padded by the safe area ({@link #safe}) on top of its own padding, on the edges {@code edges} names
     * ({@link #LEFT}, {@link #TOP}, {@link #RIGHT}, {@link #BOTTOM}), again whenever the insets change (rotation,
     * keyboard); its content still scrolls under the bars ({@code clipToPadding} off).
     */
    static void padSafe(View v, int edges, boolean ime) {
        final int l = v.getPaddingLeft(), t = v.getPaddingTop(), r = v.getPaddingRight(), b = v.getPaddingBottom();
        if (v instanceof ViewGroup) ((ViewGroup) v).setClipToPadding(false);
        v.setOnApplyWindowInsetsListener((view, in) -> {
            android.graphics.Rect s = safe(in, ime);
            int before = view.getPaddingBottom();
            view.setPadding(l + ((edges & LEFT) != 0 ? s.left : 0),
                    t + ((edges & TOP) != 0 ? s.top : 0),
                    r + ((edges & RIGHT) != 0 ? s.right : 0),
                    b + ((edges & BOTTOM) != 0 ? s.bottom : 0));
            // The window no longer shrinks for the keyboard, so a scroll view does not bring the focused field into
            // sight by itself: when the keyboard comes up, scroll it above the keyboard.
            if (ime && view instanceof android.widget.ScrollView && view.getPaddingBottom() > before) {
                view.post(() -> showFocused((android.widget.ScrollView) view));
            }
            return in;
        });
        v.requestApplyInsets();
    }

    /**
     * The bars' protection on a page that scrolls under them (edge to edge, {@link #bars}): the page's own colour, a
     * little see-through, behind the status bar and, with {@code bottom}, behind the navigation bar's three buttons
     * (not the gesture handle, which keeps its own contrast). At rest it is the page's colour over the page's colour,
     * so no band shows; only what scrolls under the clock or the buttons is dimmed. Added to {@code parent} at
     * {@code index}, below whatever lies over the whole page.
     */
    @SuppressWarnings("deprecation")   // the window's own insets before Android 10
    static void protect(android.widget.FrameLayout parent, int index, int color, boolean bottom) {
        int veil = (color & 0x00FFFFFF) | 0xE6000000;
        View top = new View(parent.getContext());
        top.setBackgroundColor(veil);
        top.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        parent.addView(top, index, new android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0,
                Gravity.TOP));
        top.setOnApplyWindowInsetsListener((v, in) -> {
            size(v, safe(in, false).top);
            return in;
        });
        if (!bottom) return;
        View low = new View(parent.getContext());
        low.setBackgroundColor(veil);
        low.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        parent.addView(low, index + 1, new android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0,
                Gravity.BOTTOM));
        low.setOnApplyWindowInsetsListener((v, in) -> {
            // the buttons' height, nothing for the gesture handle; before Android 10 there are only buttons
            int h = android.os.Build.VERSION.SDK_INT >= 29 ? in.getTappableElementInsets().bottom
                    : in.getSystemWindowInsetBottom();
            size(v, h);
            return in;
        });
    }

    private static void size(View v, int height) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp.height == height) return;
        lp.height = height;
        v.setLayoutParams(lp);
    }

    /** The focused view in {@code s} scrolled into the part its padding leaves (above the keyboard), if it is not. */
    private static void showFocused(android.widget.ScrollView s) {
        View f = s.findFocus();
        if (f == null) return;
        android.graphics.Rect r = new android.graphics.Rect();
        f.getDrawingRect(r);
        s.offsetDescendantRectToMyCoords(f, r);
        int top = s.getScrollY() + s.getPaddingTop(), bottom = s.getScrollY() + s.getHeight() - s.getPaddingBottom();
        int gap = dp(s.getContext(), 16);
        int by = Math.min(r.bottom + gap - bottom, r.top - top);   // its top kept in sight if it is taller
        if (by > 0) s.smoothScrollBy(0, by);
    }

    /** The edges {@link #padSafe} pads. */
    static final int LEFT = 1, TOP = 2, RIGHT = 4, BOTTOM = 8, ALL_EDGES = LEFT | TOP | RIGHT | BOTTOM;

    /** A switch in the palette's colours: an amber track when on, an outlined one when off. */
    static void skin(android.widget.Switch sw) {
        Context c = sw.getContext();
        android.graphics.drawable.StateListDrawable track = new android.graphics.drawable.StateListDrawable();
        GradientDrawable on = round(c, AMBER, 16, 0);
        on.setSize(dp(c, 52), dp(c, 32));
        GradientDrawable off = round(c, CARD_HIGH, 16, 0);
        off.setStroke(dp(c, 2), OUTLINE_BUTTON);
        off.setSize(dp(c, 52), dp(c, 32));
        track.addState(new int[]{android.R.attr.state_checked}, on);
        track.addState(new int[]{}, off);
        android.graphics.drawable.StateListDrawable thumb = new android.graphics.drawable.StateListDrawable();
        thumb.addState(new int[]{android.R.attr.state_checked}, dot(c, ON_AMBER, 24));
        thumb.addState(new int[]{}, dot(c, OUTLINE_BUTTON, 14));
        sw.setTrackDrawable(track);
        sw.setThumbDrawable(thumb);
    }

    /**
     * A dot {@code sizeDp} across in the middle of a 32 dp square: a switch's thumb. Drawn here, not inset: a Switch
     * takes a drawable's insets for padding and draws the thumb that much bigger.
     */
    private static android.graphics.drawable.Drawable dot(Context c, int color, int sizeDp) {
        final int side = dp(c, 32);
        final float radius = dp(c, sizeDp) / 2f;
        final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        paint.setColor(color);
        return new android.graphics.drawable.Drawable() {
            @Override
            public void draw(android.graphics.Canvas canvas) {
                android.graphics.Rect b = getBounds();
                canvas.drawCircle(b.exactCenterX(), b.exactCenterY(), radius, paint);
            }

            @Override
            public int getIntrinsicWidth() {
                return side;
            }

            @Override
            public int getIntrinsicHeight() {
                return side;
            }

            @Override
            public void setAlpha(int alpha) {
                paint.setAlpha(alpha);
            }

            @Override
            public void setColorFilter(android.graphics.ColorFilter filter) {
                paint.setColorFilter(filter);
            }

            @Override
            public int getOpacity() {
                return android.graphics.PixelFormat.TRANSLUCENT;
            }
        };
    }

    static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    /**
     * The whole screen for a picture: the status and navigation bars hidden (a swipe brings them back for a moment) and
     * the window laid out where they were, under the gesture bar too. {@code underCutout} also takes the camera's side
     * of the screen (and its rounded corners); without it that side stays black, the safe way for a picture that has
     * something near its edge.
     */
    static void immersive(android.app.Activity a, boolean underCutout) {
        android.view.Window w = a.getWindow();
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            android.view.WindowManager.LayoutParams lp = w.getAttributes();
            lp.layoutInDisplayCutoutMode = !underCutout
                    ? android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
                    : android.os.Build.VERSION.SDK_INT >= 30
                            ? android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                            : android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            w.setAttributes(lp);
        }
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        if (android.os.Build.VERSION.SDK_INT >= 29) w.setNavigationBarContrastEnforced(false);
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            android.view.WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                c.hide(android.view.WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        }
    }

    /** What the camera's cutout and the gesture bar take of each edge now, to keep words and keys clear of them. */
    static android.graphics.Rect keepClear(android.view.WindowInsets in) {
        android.graphics.Rect r = new android.graphics.Rect();
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            android.graphics.Insets i = in.getInsets(android.view.WindowInsets.Type.displayCutout()
                    | android.view.WindowInsets.Type.mandatorySystemGestures());
            r.set(i.left, i.top, i.right, i.bottom);
        } else if (android.os.Build.VERSION.SDK_INT >= 28 && in.getDisplayCutout() != null) {
            android.view.DisplayCutout d = in.getDisplayCutout();
            r.set(d.getSafeInsetLeft(), d.getSafeInsetTop(), d.getSafeInsetRight(), d.getSafeInsetBottom());
        }
        return r;
    }

    /** A TV, or a projector or stick with Android TV's launcher and no touch screen (DeviceClass). */
    static boolean isTv(Context c) {
        return DeviceClass.tv(c);
    }

    /** 0 phone, 1 tablet, 2 TV. */
    static int kind(Context c) {
        DeviceClass.Kind k = DeviceClass.of(c);
        return k == DeviceClass.Kind.TV ? 2 : k == DeviceClass.Kind.TABLET ? 1 : 0;
    }

    static String clock(long ms) {
        long s = ms / 1000;
        return String.format(Locale.US, "%02d:%02d", s / 60, s % 60);
    }

    static String number(String format, double v) {
        return String.format(Locale.getDefault(), format, v);
    }

    static GradientDrawable round(Context c, int fill, int radiusDp, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(c, radiusDp));
        if (stroke != 0) g.setStroke(dp(c, 1), stroke);
        return g;
    }

    /** A button's background: {@code fill} and {@code stroke} as usual, a thick light ring while it has the focus. */
    static android.graphics.drawable.StateListDrawable focusable(Context c, int fill, int stroke) {
        GradientDrawable focused = round(c, fill == Color.TRANSPARENT ? 0x33FFFFFF : fill, 28, 0);
        focused.setStroke(dp(c, 3), TEXT);
        android.graphics.drawable.StateListDrawable bg = new android.graphics.drawable.StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused}, focused);
        bg.addState(new int[]{}, round(c, fill, 28, stroke));
        return bg;
    }

    static TextView text(Context c, String s, int sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    static TextView label(Context c, String s) {
        TextView t = text(c, s.toUpperCase(Locale.getDefault()), 12, MUTED, false);
        t.setLetterSpacing(0.08f);
        return t;
    }

    static LinearLayout card(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(round(c, CARD, 28, 0));
        int p = dp(c, 20);
        l.setPadding(p, p, p, p);
        return l;
    }

    static LinearLayout.LayoutParams below(Context c, int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(c, topDp);
        return p;
    }

    /** A pill button: filled amber, or an outline. {@code icon} 0 for none. */
    static Button button(Context c, String label, boolean primary, int icon, View.OnClickListener click) {
        Button b = new Button(c);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        int ink = primary ? ON_AMBER : TEXT;
        b.setTextColor(ink);
        b.setStateListAnimator(null);
        b.setBackground(focusable(c, primary ? AMBER : Color.TRANSPARENT, primary ? 0 : OUTLINE_BUTTON));
        // On a TV the remote moves the focus: it must show which button OK presses, the filled one or not.
        b.setOnFocusChangeListener((v, has) -> {
            // Grown, it reaches past its row: the rows around it must not cut its ring off.
            for (android.view.ViewParent p = v.getParent(); p instanceof android.view.ViewGroup; p = p.getParent()) {
                ((android.view.ViewGroup) p).setClipChildren(false);
                ((android.view.ViewGroup) p).setClipToPadding(false);
            }
            v.animate().scaleX(has ? 1.08f : 1f).scaleY(has ? 1.08f : 1f).setDuration(120).start();
        });
        if (icon != 0) {
            android.graphics.drawable.Drawable d = c.getResources().getDrawable(icon).mutate();
            d.setColorFilter(ink, android.graphics.PorterDuff.Mode.SRC_IN);
            int s = dp(c, 22);
            d.setBounds(0, 0, s, s);
            b.setCompoundDrawables(d, null, null, null);
            b.setCompoundDrawablePadding(dp(c, 10));
            b.setPadding(dp(c, 24), 0, dp(c, 24), 0);
            b.setGravity(Gravity.CENTER);
        }
        b.setOnClickListener(click);
        return b;
    }

    static Button button(Context c, String label, boolean primary, View.OnClickListener click) {
        return button(c, label, primary, 0, click);
    }

    /** What a row of choices calls with the index picked (java.util.function only exists from Android 7). */
    interface Pick {
        void accept(int index);
    }

    /** A row of choices, the chosen one filled; {@code pick} gets the index. */
    static LinearLayout chips(Context c, String[] labels, int chosen, Pick pick) {
        LinearLayout row = new LinearLayout(c);
        for (int i = 0; i < labels.length; i++) {
            final int index = i;
            boolean on = i == chosen;
            TextView t = text(c, labels[i], 16, on ? TEXT : MUTED, on);
            t.setGravity(Gravity.CENTER);
            t.setBackground(on ? round(c, TILE, 12, 0) : round(c, Color.TRANSPARENT, 12, OUTLINE));
            t.setOnClickListener(v -> pick.accept(index));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(c, 44), 1);
            lp.setMargins(i == 0 ? 0 : dp(c, 4), 0, i == labels.length - 1 ? 0 : dp(c, 4), 0);
            row.addView(t, lp);
        }
        return row;
    }

    /** A rounded square with an icon in it. */
    static View tile(Context c, int icon, int fill, int ink, int sizeDp) {
        ImageView v = new ImageView(c);
        v.setImageResource(icon);
        v.setColorFilter(ink);
        v.setBackground(round(c, fill, 16, 0));
        int p = dp(c, sizeDp / 4);
        v.setPadding(p, p, p, p);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp)));
        return v;
    }

    /** A sender's icon by its name: its kind as every platform tells it (Icons.kind; a computer when nothing says). */
    static int senderIcon(String name) {
        return Icons.drawable(Icons.kind(name, null, null, false, true));
    }

    /** A receiver's icon by its name: its kind as every platform tells it (Icons.kind; a TV when nothing says). */
    static int receiverIcon(String name) {
        return receiverIcon(name, null);
    }

    static int receiverIcon(String name, String model) {
        return Icons.drawable(Icons.kind(name, model, null, false, false));
    }

    static View device(Context c, String title, String sub, int icon, int tile, int ink) {
        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(c, 8), 0, 0);
        row.addView(tile(c, icon, tile, ink, 48));
        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(c, 16), 0, 0, 0);
        col.addView(text(c, title, 18, TEXT, false));
        if (!sub.isEmpty()) col.addView(text(c, sub, 15, MUTED, false));
        row.addView(col);
        return row;
    }

    /** From whom, over what, to this device. */
    static View flowCard(Context c, Luch.Peer from, MirrorSession.Live live, boolean tv, String name) {
        LinearLayout card = card(c);
        card.addView(label(c, c.getString(R.string.flow_from)));
        String fromName = from == null ? c.getString(R.string.offer_someone) : from.name;
        card.addView(device(c, fromName, from == null ? "" : from.address, senderIcon(fromName), TILE, TEXT));
        LinearLayout mid = new LinearLayout(c);
        mid.setPadding(dp(c, 12), dp(c, 8), 0, dp(c, 8));
        ImageView arrow = new ImageView(c);
        arrow.setImageResource(R.drawable.ic_arrow_down);
        arrow.setColorFilter(AMBER);
        mid.addView(arrow, new LinearLayout.LayoutParams(dp(c, 24), dp(c, 24)));
        LinearLayout caption = new LinearLayout(c);
        caption.setOrientation(LinearLayout.VERTICAL);
        caption.setPadding(dp(c, 32), dp(c, 8), 0, 0);
        caption.addView(text(c, String.format(Locale.getDefault(), "%s %s, %d %s", live.codec, live.res, live.shownFps,
                c.getString(R.string.unit_fps)), 18, AMBER, true));
        caption.addView(text(c, number("%.1f", live.recvMbps) + " " + c.getString(R.string.unit_mbit) + ", "
                + (live.lost == 0 ? c.getString(R.string.no_loss) : c.getString(R.string.lost_n, live.lost)), 15, MUTED, false));
        mid.addView(caption, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        card.addView(mid);
        card.addView(label(c, c.getString(R.string.flow_to)));
        card.addView(device(c, c.getString(tv ? R.string.this_tv : R.string.this_phone),
                name + ", " + c.getString(R.string.on_screen), tv ? R.drawable.ic_kind_tv : R.drawable.ic_kind_phone, AMBER, ON_AMBER));
        return card;
    }

    /** Delay, frames shown, packets lost, decoder. */
    static View stats(Context c, MirrorSession.Live live) {
        LinearLayout grid = new LinearLayout(c);
        grid.setOrientation(LinearLayout.VERTICAL);
        LinearLayout a = new LinearLayout(c);
        a.addView(stat(c, c.getString(R.string.stat_latency), number("%.0f", live.latencyMs), c.getString(R.string.unit_ms)),
                statParams(c, true));
        a.addView(stat(c, c.getString(R.string.stat_shown), String.valueOf(live.shownFps), c.getString(R.string.unit_fps)),
                statParams(c, false));
        LinearLayout b = new LinearLayout(c);
        b.addView(stat(c, c.getString(R.string.stat_lost), String.valueOf(live.lost), ""), statParams(c, true));
        b.addView(stat(c, c.getString(R.string.stat_decoder), live.decoder.replaceFirst("\\.decoder$", ""), ""),
                statParams(c, false));
        grid.addView(a);
        grid.addView(b);
        return grid;
    }

    static View stat(Context c, String name, String value, String unit) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(round(c, CARD, 24, 0));
        l.setPadding(dp(c, 20), dp(c, 16), dp(c, 20), dp(c, 16));
        l.addView(text(c, name, 15, MUTED, false));
        LinearLayout v = new LinearLayout(c);
        v.setGravity(Gravity.BOTTOM);
        v.setPadding(0, dp(c, 4), 0, 0);
        boolean big = value.length() <= 4;
        v.addView(text(c, value, big ? 36 : 20, TEXT, false));
        if (!unit.isEmpty()) {
            TextView u = text(c, unit, 16, MUTED, false);
            u.setPadding(dp(c, 6), 0, 0, dp(c, 5));
            v.addView(u);
        }
        l.addView(v);
        return l;
    }

    static LinearLayout.LayoutParams statParams(Context c, boolean left) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        p.setMargins(left ? 0 : dp(c, 6), dp(c, 6), left ? dp(c, 6) : 0, dp(c, 6));
        return p;
    }
}
