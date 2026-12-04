// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ImageSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * The way to a TV on screen (Ways): a row's small line (the way's icon and name, its badges) and "Other ways…", a
 * dialog with each way to that TV, its icon and one line on what it is, the automatic one marked.
 */
final class WayViews {
    private WayViews() {
    }

    interface Pick {
        void way(Ways.Way w);
    }

    /** The way a row will use and what it can do: icon, name, badges, then {@code extra} (the address) muted. */
    static LinearLayout line(Context c, Ways.Way w, boolean screen, String extra) {
        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(icon(c, Ways.icon(w.key), Ways.color(w.key), 16));
        TextView name = Ui.text(c, c.getString(Ways.name(w.key)), 14, Ui.MUTED, false);
        name.setPadding(Ui.dp(c, 4), 0, Ui.dp(c, 6), 0);
        row.addView(name);
        StringBuilder said = new StringBuilder(c.getString(Ways.name(w.key)));
        for (String b : Ways.badges(w, screen)) {
            View v = icon(c, Ways.badgeIcon(b), Ui.MUTED, 12);
            ((LinearLayout.LayoutParams) v.getLayoutParams()).rightMargin = Ui.dp(c, 4);
            row.addView(v);
            said.append(", ").append(c.getString(Ways.badgeName(b)));
        }
        if (extra != null && !extra.isEmpty()) {
            TextView t = Ui.text(c, "· " + extra, 14, Ui.MUTED, false);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            t.setPadding(Ui.dp(c, 2), 0, 0, 0);
            row.addView(t);
        }
        // Read out as words: the badges are pictures.
        row.setContentDescription(said);
        return row;
    }

    /** "Other ways…" for one TV: each way with its icon and line, the automatic one marked, the picked one ticked. */
    static AlertDialog choose(Context c, String tv, List<Ways.Way> ways, String picked, Pick pick) {
        Ways.Way auto = Ways.chosen(ways, null), now = Ways.chosen(ways, picked);
        BaseAdapter list = new BaseAdapter() {
            @Override
            public int getCount() {
                return ways.size();
            }

            @Override
            public Object getItem(int i) {
                return ways.get(i);
            }

            @Override
            public long getItemId(int i) {
                return i;
            }

            @Override
            public View getView(int i, View old, ViewGroup parent) {
                Ways.Way w = ways.get(i);
                LinearLayout row = new LinearLayout(c);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(Ui.dp(c, 24), Ui.dp(c, 12), Ui.dp(c, 24), Ui.dp(c, 12));
                row.addView(icon(c, Ways.icon(w.key), Ways.color(w.key), 28));
                LinearLayout col = new LinearLayout(c);
                col.setOrientation(LinearLayout.VERTICAL);
                col.setPadding(Ui.dp(c, 16), 0, Ui.dp(c, 8), 0);
                String title = c.getString(Ways.name(w.key));
                if (w == auto) title += " · " + c.getString(R.string.ways_auto);
                col.addView(Ui.text(c, title, 16, Ui.TEXT, w == now));
                col.addView(Ui.text(c, c.getString(Ways.line(w)), 13, Ui.MUTED, false));
                TextView badges = Ui.text(c, "", 12, Ui.MUTED, false);
                badges.setText(badgeText(c, Ways.badges(w, true)));
                badges.setPadding(0, Ui.dp(c, 4), 0, 0);
                col.addView(badges);
                row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                if (w == now) row.addView(Ui.text(c, "✓", 18, Ui.AMBER, true));
                return row;
            }
        };
        return new AlertDialog.Builder(c, Compat.alertTheme())
                .setTitle(c.getString(R.string.ways_ways) + ": " + tv)
                .setAdapter(list, (d, which) -> pick.way(ways.get(which)))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /**
     * The badges with their names as one text that wraps between badges, never inside one: a row of views would
     * squeeze the last name into a column of letters on a narrow screen.
     */
    private static CharSequence badgeText(Context c, List<String> badges) {
        SpannableStringBuilder s = new SpannableStringBuilder();
        int size = Ui.dp(c, 12);
        for (String b : badges) {
            if (s.length() > 0) s.append("   ");
            Drawable d = c.getResources().getDrawable(Ways.badgeIcon(b), c.getTheme()).mutate();
            d.setColorFilter(Ui.MUTED, PorterDuff.Mode.SRC_IN);
            d.setBounds(0, 0, size, size);
            int at = s.length();
            s.append("￼");
            s.setSpan(new ImageSpan(d, ImageSpan.ALIGN_BASELINE), at, at + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            s.append(' ').append(c.getString(Ways.badgeName(b)).replace(' ', ' '));
        }
        return s;
    }

    private static View icon(Context c, int res, int color, int sizeDp) {
        ImageView v = new ImageView(c);
        v.setImageResource(res);
        v.setColorFilter(color);
        v.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(c, sizeDp), Ui.dp(c, sizeDp)));
        return v;
    }
}
