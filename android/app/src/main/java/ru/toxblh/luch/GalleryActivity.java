// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The phone's photos and videos, to show on a TV in their own quality: a tap puts the original file on the TV (the
 * share machinery: ShareActivity picks the TV, CastService serves the file and keeps the show), a swipe in the full
 * screen view turns the TV to the next one, and a video plays there with the buttons here. Android does not tell an
 * app which photo another app's gallery has open, so following that gallery would mean showing the phone's screen.
 */
public class GalleryActivity extends Activity implements CastService.Watcher {
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }

    private static final int REQUEST_ACCESS = 81, REQUEST_PICK = 82;
    /** After a turn on the phone, a turn said by the TV is an older one still on its way, for this long. */
    private static final long OWN_TURN_MS = 1500;
    /** A swipe onto something the TV does not have yet sends it once the pages rest this long. */
    private static final long SEND_AFTER_MS = 300;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private Thumbs thumbs;
    private List<GalleryList.Item> all = Collections.emptyList(), items = Collections.emptyList();
    private List<GalleryList.Album> albums = Collections.emptyList();
    private String album = "";
    private GalleryStore.Access access = GalleryStore.Access.NONE;
    private boolean loaded;

    private LinearLayout body, nowBar;
    private GridView grid;
    private final Cells cells = new Cells();
    private int cellPx, columns;
    private TextView nowTitle, nowSub;
    private String lastUp;

    private FrameLayout pagerLayer;
    private SwipePager pager;
    private LinearLayout pagerTop, pagerBottom, mediaRow;
    private TextView pagerName, pagerTv, time;
    private ImageButton playButton;
    private SeekBar seek;
    private Button pagerAction;
    private boolean chromeShown = true, seeking;
    private android.window.OnBackInvokedCallback backCb;

    /** What was sent to the TV last, as positions in {@code shownList}. */
    private GalleryShow.Step shown;
    private List<GalleryList.Item> shownList;
    private long ownTurnAt;
    private Runnable pendingSend;
    private String reopen;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            updateMedia();
            if (pagerLayer.getVisibility() == View.VISIBLE) main.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        thumbs = new Thumbs(this);
        if (state != null) {
            album = state.getString("album", "");
            reopen = state.getString("open");
        }
        getWindow().setStatusBarColor(Ui.BG);
        getWindow().setNavigationBarColor(Ui.BG);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.BG);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(header());
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        column.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        column.addView(nowBar());
        root.addView(column, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(pagerLayer());
        setContentView(root);
        grid = new GridView(this);
        grid.setAdapter(cells);
        int gap = Ui.dp(this, 2);
        grid.setHorizontalSpacing(gap);
        grid.setVerticalSpacing(gap);
        grid.setStretchMode(GridView.NO_STRETCH);
        grid.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        grid.setClipToPadding(false);
        grid.setPadding(0, 0, 0, Ui.dp(this, 8));
        grid.setOnItemClickListener((p, v, position, id) -> open(position, true));
        fitColumns(getResources().getDisplayMetrics().widthPixels);   // until the grid is laid out
        grid.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol) v.post(() -> fitColumns(r - l));   // not within the layout pass
        });
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("album", album);
        if (pagerLayer.getVisibility() == View.VISIBLE && pager.position() < items.size()) {
            out.putString("open", items.get(pager.position()).uri);
        }
    }

    /** While it can be seen: the share screen and the pairing code come up over it, and it shows their progress. */
    @Override
    protected void onStart() {
        super.onStart();
        CastService.watch(this);
        load();
        changed();
    }

    @Override
    protected void onStop() {
        CastService.unwatch(this);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        loader.shutdownNow();
        thumbs.close();
        super.onDestroy();
    }

    // ---- what there is ----

    /** Reads the list again (a permission given, a pick, coming back), off the main thread. */
    private void load() {
        Context app = getApplicationContext();
        loader.execute(() -> {
            GalleryStore.Access a = GalleryStore.access(app);
            List<GalleryList.Item> list = a != GalleryStore.Access.NONE ? GalleryStore.library(app) : GalleryStore.pickedItems(app);
            main.post(() -> {
                if (isDestroyed()) return;
                access = a;
                all = list;
                loaded = true;
                albums = a == GalleryStore.Access.NONE ? Collections.emptyList() : GalleryList.albums(list);
                boolean known = album.isEmpty();
                for (GalleryList.Album al : albums) known |= al.id.equals(album);
                if (!known) album = "";
                setItems(GalleryList.in(all, album));
                render();
                if (reopen != null) {
                    int p = GalleryList.find(items, reopen);
                    reopen = null;
                    if (p >= 0) open(p, false);
                }
            });
        });
    }

    private void setItems(List<GalleryList.Item> next) {
        if (GalleryList.sameFiles(items, next)) return;   // read again, unchanged: what is shown keeps its places
        // a send waiting for the pages to rest counted in the old list
        if (pendingSend != null) main.removeCallbacks(pendingSend);
        pendingSend = null;
        String open = pagerLayer.getVisibility() == View.VISIBLE && pager.position() < items.size()
                ? items.get(pager.position()).uri : null;
        items = next;
        cells.notifyDataSetChanged();
        if (open != null) {
            if (items.isEmpty()) {
                closePager();
            } else {
                int p = GalleryList.find(items, open);   // the same file, where it is now
                pager.show(p >= 0 ? p : Math.min(pager.position(), items.size() - 1), false);
                chrome();
            }
        }
    }

    private View header() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 8));
        row.addView(iconButton(R.drawable.ic_back, getString(R.string.gallery_close), v -> finish()));
        TextView title = Ui.text(this, getString(R.string.gallery_title), 22, Ui.TEXT, true);
        title.setPadding(Ui.dp(this, 8), 0, 0, 0);
        row.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView pick = Ui.text(this, getString(R.string.gallery_pick_short), 15, Ui.AMBER, true);
        pick.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));
        pick.setBackground(Ui.round(this, Color.TRANSPARENT, 20, Ui.OUTLINE));
        pick.setOnClickListener(v -> pick());
        pick.setTag("pick");
        row.addView(pick);
        return row;
    }

    /** The list, the albums, or what to do to see anything. */
    private void render() {
        body.removeAllViews();
        View pick = findViewWithTagCompat("pick");
        boolean library = access != GalleryStore.Access.NONE;
        // the picker's button: where the picked files are listed, and for a person who gave access to some only
        if (pick != null) pick.setVisibility(!library && !all.isEmpty() ? View.VISIBLE : View.GONE);
        if (!loaded) return;
        if (!library && all.isEmpty()) {
            body.addView(askCard());
            return;
        }
        if (access == GalleryStore.Access.SELECTED) body.addView(selectedBanner());
        if (albums.size() > 1) body.addView(albumChips());
        if (all.isEmpty()) {
            TextView none = Ui.text(this, getString(R.string.gallery_empty), 16, Ui.MUTED, false);
            none.setGravity(Gravity.CENTER);
            none.setPadding(Ui.dp(this, 24), Ui.dp(this, 48), Ui.dp(this, 24), 0);
            body.addView(none);
            return;
        }
        if (grid.getParent() != null) ((ViewGroup) grid.getParent()).removeView(grid);
        body.addView(grid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        if (grid.getWidth() > 0) fitColumns(grid.getWidth());
    }

    private View findViewWithTagCompat(String tag) {
        return getWindow().getDecorView().findViewWithTag(tag);
    }

    /** No access yet: why it is asked for, and the two ways to give it (the play build has only the picker). */
    private View askCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.tile(this, R.drawable.ic_gallery, Ui.TILE, Ui.AMBER, 56));
        TextView t = Ui.text(this, getString(R.string.gallery_access_title), 20, Ui.TEXT, true);
        t.setPadding(0, Ui.dp(this, 16), 0, Ui.dp(this, 8));
        card.addView(t);
        card.addView(Ui.text(this, getString(GalleryStore.library() ? R.string.gallery_access_text : R.string.gallery_pick_text),
                15, Ui.MUTED, false));
        if (GalleryStore.library()) {
            boolean refused = refusedForGood();
            card.addView(Ui.button(this, getString(refused ? R.string.gallery_open_settings : R.string.gallery_allow), true,
                    v -> askAccess()), pill(20));
            card.addView(Ui.button(this, getString(R.string.gallery_pick), false, v -> pick()), pill(10));
        } else {
            card.addView(Ui.button(this, getString(R.string.gallery_pick), true, v -> pick()), pill(20));
        }
        LinearLayout wrap = new LinearLayout(this);
        wrap.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), 0);
        wrap.addView(card, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return wrap;
    }

    private View selectedBanner() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(Ui.round(this, Ui.CARD, 16, 0));
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10));
        row.addView(Ui.text(this, getString(R.string.gallery_selected), 14, Ui.MUTED, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView change = Ui.text(this, getString(R.string.gallery_change), 15, Ui.AMBER, true);
        change.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        change.setOnClickListener(v -> askAccess());
        row.addView(change);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 8));
        row.setLayoutParams(lp);
        return row;
    }

    private View albumChips() {
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 10));
        row.addView(chip(getString(R.string.gallery_all), all.size(), ""));
        for (GalleryList.Album a : albums) row.addView(chip(a.name, a.count, a.id));
        scroll.addView(row);
        return scroll;
    }

    private View chip(String name, int count, String id) {
        boolean on = id.equals(album);
        TextView t = Ui.text(this, name + "  " + count, 15, on ? Ui.TEXT : Ui.MUTED, on);
        t.setSingleLine(true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), 0);
        t.setBackground(on ? Ui.round(this, Ui.TILE, 12, 0) : Ui.round(this, Color.TRANSPARENT, 12, Ui.OUTLINE));
        t.setOnClickListener(v -> {
            if (id.equals(album)) return;
            album = id;
            setItems(GalleryList.in(all, album));
            render();
            grid.setSelection(0);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 40));
        lp.rightMargin = Ui.dp(this, 8);
        t.setLayoutParams(lp);
        return t;
    }

    /** About 120 dp a cell, three at least. */
    private void fitColumns(int width) {
        if (width <= 0) return;
        float dp = width / getResources().getDisplayMetrics().density;
        int cols = Math.max(3, Math.round(dp / 120f));
        int gap = Ui.dp(this, 2);
        int px = (width - gap * (cols - 1)) / cols;
        if (cols == columns && px == cellPx) return;
        columns = cols;
        cellPx = px;
        grid.setNumColumns(cols);
        grid.setColumnWidth(px);
        cells.notifyDataSetChanged();
    }

    // ---- access ----

    private void askAccess() {
        if (Build.VERSION.SDK_INT < 23) return;   // granted at install
        if (refusedForGood()) {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null)));
            } catch (ActivityNotFoundException ignored) {
                // no settings app
            }
            return;
        }
        getSharedPreferences("luch", MODE_PRIVATE).edit().putBoolean("gallery_asked", true).apply();
        requestPermissions(GalleryStore.permissions(), REQUEST_ACCESS);
    }

    /** Refused with "don't ask again" (or twice, on 11+): Android shows no question any more, only its settings do. */
    private boolean refusedForGood() {
        if (Build.VERSION.SDK_INT < 23 || !getSharedPreferences("luch", MODE_PRIVATE).getBoolean("gallery_asked", false)) {
            return false;
        }
        if (access != GalleryStore.Access.NONE) return false;
        return !shouldShowRequestPermissionRationale(GalleryStore.permissions()[0]);
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == REQUEST_ACCESS) load();
    }

    private void pick() {
        try {
            startActivityForResult(GalleryStore.picker(this), REQUEST_PICK);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.gallery_no_picker, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQUEST_PICK && result == RESULT_OK && data != null) {
            GalleryStore.picked(this, data);
            load();
        }
    }

    // ---- the grid ----

    private final class Cells extends BaseAdapter {
        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int i) {
            return items.get(i);
        }

        @Override
        public long getItemId(int i) {
            return i;
        }

        @Override
        public View getView(int i, View old, ViewGroup parent) {
            Cell c = old instanceof Cell ? (Cell) old : new Cell(GalleryActivity.this);
            GalleryList.Item it = items.get(i);
            int px = Math.max(1, cellPx);
            c.setLayoutParams(new android.widget.AbsListView.LayoutParams(px, px));
            thumbs.thumb(c.image, it, px);
            c.badge.setVisibility(it.video ? View.VISIBLE : View.GONE);
            if (it.video) c.badge.setText("▶ " + GalleryList.duration(it.durationMs));
            c.ring.setVisibility(it.uri.equals(lastUp) ? View.VISIBLE : View.GONE);
            c.setContentDescription(it.name);
            return c;
        }
    }

    /** A square of the grid: the thumbnail, a video's length, and a ring round the one on the TV. */
    private static final class Cell extends FrameLayout {
        final ImageView image;
        final TextView badge;
        final View ring;

        Cell(Context c) {
            super(c);
            image = new ImageView(c);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setBackgroundColor(Ui.CARD);
            addView(image, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            badge = Ui.text(c, "", 12, Color.WHITE, true);
            badge.setShadowLayer(4, 0, 1, Color.BLACK);
            badge.setPadding(0, 0, Ui.dp(c, 6), Ui.dp(c, 4));
            addView(badge, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END));
            ring = new View(c);
            android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
            g.setColor(0x33FFBA5F);
            g.setStroke(Ui.dp(c, 3), Ui.AMBER);
            ring.setBackground(g);
            addView(ring, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        }
    }

    // ---- the show on the TV ----

    private View nowBar() {
        nowBar = new LinearLayout(this);
        nowBar.setGravity(Gravity.CENTER_VERTICAL);
        nowBar.setBackground(Ui.round(this, Ui.CARD_HIGH, 24, 0));
        nowBar.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10));
        View dot = new View(this);
        dot.setBackground(Ui.round(this, Ui.AMBER, 6, 0));
        nowBar.addView(dot, new LinearLayout.LayoutParams(Ui.dp(this, 12), Ui.dp(this, 12)));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 8), 0);
        nowTitle = Ui.text(this, "", 16, Ui.TEXT, true);
        nowTitle.setSingleLine(true);
        nowTitle.setEllipsize(TextUtils.TruncateAt.END);
        nowSub = Ui.text(this, "", 14, Ui.MUTED, false);
        nowSub.setSingleLine(true);
        nowSub.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        words.addView(nowTitle);
        words.addView(nowSub);
        nowBar.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button stop = Ui.button(this, getString(R.string.action_stop), true, R.drawable.ic_stop, v -> CastService.cancel());
        stop.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 18), 0);
        nowBar.addView(stop, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 44)));
        nowBar.setOnClickListener(v -> {
            CastService.Now n = CastService.now();
            int p = n == null || n.up == null ? -1 : GalleryList.find(items, n.up.toString());
            if (p >= 0) open(p, false);
        });
        nowBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(Ui.dp(this, 12), Ui.dp(this, 4), Ui.dp(this, 12), Ui.dp(this, 12));
        nowBar.setLayoutParams(lp);
        return nowBar;
    }

    /** CastService.Watcher: the show began, turned, played or ended. */
    @Override
    public void changed() {
        CastService.Now n = CastService.now();
        String up = n == null || n.up == null ? null : n.up.toString();
        if (!TextUtils.equals(up, lastUp)) {
            lastUp = up;
            cells.notifyDataSetChanged();
        }
        nowBar.setVisibility(n == null ? View.GONE : View.VISIBLE);
        if (n != null) {
            nowTitle.setText(getString(R.string.cast_notification, n.tv));
            nowSub.setText(subtitle(n));
        }
        // the TV's remote turned on: the phone follows, unless it just turned itself
        if (n != null && n.turnedOnTv && up != null && pagerLayer.getVisibility() == View.VISIBLE
                && SystemClock.uptimeMillis() - ownTurnAt > OWN_TURN_MS) {
            int p = GalleryList.find(items, up);
            if (p >= 0 && p != pager.position()) {
                pager.show(p, false);
                if (shown != null && shownList == items && shown.indexOf(p) >= 0) shown = moved(shown, shown.indexOf(p));
            }
        }
        chrome();
    }

    private String subtitle(CastService.Now n) {
        if (n.status != null) return n.status;
        if (!n.showing) return getString(R.string.cast_connecting, n.tv);
        if (n.loading) return getString(R.string.gallery_loading);
        int p = n.up == null ? -1 : GalleryList.find(all, n.up.toString());
        String name = p >= 0 ? all.get(p).name : "";
        if (n.kind == SharePlan.Kind.MEDIA && n.paused) return name + " · " + getString(R.string.media_paused);
        return name;
    }

    /** A tap: the full screen view at {@code position}, and ({@code cast}) that file on the TV. */
    private void open(int position, boolean cast) {
        if (position < 0 || position >= items.size()) return;
        boolean was = pagerLayer.getVisibility() == View.VISIBLE;
        pagerLayer.setVisibility(View.VISIBLE);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        pager.show(position, false);
        chromeShown = true;
        if (!was) {
            main.removeCallbacks(tick);
            main.post(tick);
            if (Build.VERSION.SDK_INT >= 33) {
                if (backCb == null) backCb = this::closePager;
                getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCb);
            }
        }
        if (cast) cast(position, false);
        chrome();
    }

    private void closePager() {
        if (pagerLayer.getVisibility() != View.VISIBLE) return;
        pagerLayer.setVisibility(View.GONE);
        main.removeCallbacks(tick);
        getWindow().setStatusBarColor(Ui.BG);
        getWindow().setNavigationBarColor(Ui.BG);
        if (Build.VERSION.SDK_INT >= 33 && backCb != null) getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCb);
        int p = pager.position();
        if (p < items.size()) grid.setSelection(p);
    }

    @Override
    public void onBackPressed() {
        if (pagerLayer.getVisibility() == View.VISIBLE) closePager();
        else super.onBackPressed();
    }

    /**
     * Puts {@code items[position]} on the TV: over the show going on when there is one, else through the share
     * screen, which picks the TV, pairs, and wakes it as for any share.
     */
    private void cast(int position, boolean paused) {
        send(items, GalleryShow.at(items, position), paused);
    }

    /** Sends {@code step}, whose positions are in {@code list}. */
    private void send(List<GalleryList.Item> list, GalleryShow.Step step, boolean paused) {
        List<Uri> uris = new ArrayList<>();
        List<SharePlan.Shared> shared = new ArrayList<>();
        for (int p : step.positions) {
            GalleryList.Item it = list.get(p);
            uris.add(Uri.parse(it.uri));
            shared.add(new SharePlan.Shared(it.mime, it.name));
        }
        shown = step;
        shownList = list;
        ownTurnAt = SystemClock.uptimeMillis();
        if (CastService.replace(uris, shared, step.index, paused)) return;
        startActivity(CastService.share(this, uris, shared, step.index, paused));
    }

    /** The pages came to rest on {@code position}: the TV turns there too, while something is shown. */
    private void settled(int position) {
        chrome();
        if (pendingSend != null) main.removeCallbacks(pendingSend);
        pendingSend = null;
        if (CastService.now() == null || position >= items.size()) return;
        GalleryShow.Turn t = GalleryShow.turn(shownList == items ? shown : null, items, position);
        ownTurnAt = SystemClock.uptimeMillis();
        if (t.index >= 0) {
            CastService.turn(t.index);
            shown = moved(shown, t.index);
        } else if (t.send != null) {
            // a video paged onto waits for Play on the TV; a photo out of the TV's list comes with a new list
            GalleryShow.Step step = t.send;
            List<GalleryList.Item> list = items;   // the step's positions are in this one (setItems drops it)
            pendingSend = () -> {
                pendingSend = null;
                if (items == list && CastService.now() != null) send(list, step, step.video);
            };
            main.postDelayed(pendingSend, SEND_AFTER_MS);
        }
    }

    private static GalleryShow.Step moved(GalleryShow.Step s, int index) {
        return new GalleryShow.Step(s.video, new ArrayList<>(s.positions), index);
    }

    // ---- the full screen view ----

    private View pagerLayer() {
        pagerLayer = new FrameLayout(this);
        pagerLayer.setBackgroundColor(Color.BLACK);
        pagerLayer.setClickable(true);
        pager = new SwipePager(this);
        pager.setPages(new SwipePager.Pages() {
            @Override
            public int count() {
                return items.size();
            }

            @Override
            public View make(Context c) {
                FrameLayout page = new FrameLayout(c);
                ImageView img = new ImageView(c);
                img.setScaleType(ImageView.ScaleType.FIT_CENTER);
                page.addView(img, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                ImageView play = new ImageView(c);
                play.setImageResource(R.drawable.ic_play);
                play.setColorFilter(Color.WHITE);
                play.setBackground(Ui.round(c, 0x88000000, 36, 0));
                int pad = Ui.dp(c, 16);
                play.setPadding(pad, pad, pad, pad);
                page.addView(play, new FrameLayout.LayoutParams(Ui.dp(c, 72), Ui.dp(c, 72), Gravity.CENTER));
                return page;
            }

            @Override
            public void bind(View page, int position) {
                FrameLayout f = (FrameLayout) page;
                GalleryList.Item it = items.get(position);
                // not laid out yet (just opened): the screen's size, which it is about to be
                android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
                int w = pager.getWidth() > 0 ? pager.getWidth() : dm.widthPixels;
                int h = pager.getHeight() > 0 ? pager.getHeight() : dm.heightPixels;
                thumbs.full((ImageView) f.getChildAt(0), it, w, h, Math.max(1, cellPx));
                f.getChildAt(1).setVisibility(it.video ? View.VISIBLE : View.GONE);
            }
        }, new SwipePager.Listener() {
            @Override
            public void settled(int position) {
                GalleryActivity.this.settled(position);
            }

            @Override
            public void tapped() {
                chromeShown = !chromeShown;
                chrome();
            }
        });
        pagerLayer.addView(pager, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        pagerTop = new LinearLayout(this);
        pagerTop.setGravity(Gravity.CENTER_VERTICAL);
        pagerTop.setBackgroundColor(0x99000000);
        pagerTop.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        pagerTop.addView(iconButton(R.drawable.ic_back, getString(R.string.gallery_close), v -> closePager()));
        pagerName = Ui.text(this, "", 16, Color.WHITE, false);
        pagerName.setSingleLine(true);
        pagerName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        pagerName.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 8), 0);
        pagerTop.addView(pagerName, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        pagerTv = Ui.text(this, "", 14, Ui.ON_AMBER, true);
        pagerTv.setSingleLine(true);
        pagerTv.setEllipsize(TextUtils.TruncateAt.END);
        pagerTv.setMaxWidth(Ui.dp(this, 200));
        pagerTv.setBackground(Ui.round(this, Ui.AMBER, 16, 0));
        pagerTv.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        pagerTv.setOnClickListener(v -> CastService.cancel());
        pagerTop.addView(pagerTv);
        pagerLayer.addView(pagerTop, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        pagerBottom = new LinearLayout(this);
        pagerBottom.setOrientation(LinearLayout.VERTICAL);
        pagerBottom.setGravity(Gravity.CENTER_HORIZONTAL);
        pagerBottom.setBackgroundColor(0x99000000);
        pagerBottom.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 16), Ui.dp(this, 16));
        mediaRow = new LinearLayout(this);
        mediaRow.setOrientation(LinearLayout.VERTICAL);
        LinearLayout seekRow = new LinearLayout(this);
        seekRow.setGravity(Gravity.CENTER_VERTICAL);
        seek = new SeekBar(this);
        seek.setMax(1000);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                CastService.Now n = CastService.now();
                if (user && n != null && n.dur > 0) time.setText(times(p / 1000.0 * n.dur, n.dur));
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
                seeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                seeking = false;
                CastService.Now n = CastService.now();
                if (n != null && n.dur > 0) CastService.media("seek", s.getProgress() / 1000.0 * n.dur);
            }
        });
        seekRow.addView(seek, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        time = Ui.text(this, "", 13, Color.WHITE, false);
        seekRow.addView(time);
        mediaRow.addView(seekRow);
        LinearLayout buttons = new LinearLayout(this);
        buttons.setGravity(Gravity.CENTER);
        buttons.addView(iconButton(R.drawable.ic_rewind, getString(R.string.gallery_back10), v -> CastService.media("skip", -10)));
        playButton = iconButton(R.drawable.ic_pause, getString(R.string.cast_pause), v -> CastService.media("toggle", 0));
        playButton.setBackground(Ui.round(this, Ui.AMBER, 28, 0));
        playButton.setColorFilter(Ui.ON_AMBER);
        LinearLayout.LayoutParams big = new LinearLayout.LayoutParams(Ui.dp(this, 56), Ui.dp(this, 56));
        big.setMargins(Ui.dp(this, 24), 0, Ui.dp(this, 24), 0);
        buttons.addView(playButton, big);
        buttons.addView(iconButton(R.drawable.ic_forward, getString(R.string.gallery_fwd10), v -> CastService.media("skip", 10)));
        mediaRow.addView(buttons, Ui.below(this, 4));
        pagerBottom.addView(mediaRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        pagerAction = Ui.button(this, getString(R.string.share_label), true, R.drawable.ic_tv, v -> {
            int p = pager.position();
            if (p < items.size()) cast(p, false);
        });
        pagerBottom.addView(pagerAction, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 52)));
        pagerLayer.addView(pagerBottom, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        pagerLayer.setVisibility(View.GONE);
        return pagerLayer;
    }

    /** What is over the full screen picture: its name, the TV it is on, and a video's buttons or "Show on TV". */
    private void chrome() {
        if (pagerLayer == null || pagerLayer.getVisibility() != View.VISIBLE) return;
        int p = pager.position();
        GalleryList.Item it = p < items.size() ? items.get(p) : null;
        CastService.Now n = CastService.now();
        pagerTop.setVisibility(chromeShown ? View.VISIBLE : View.GONE);
        pagerName.setText(it == null ? "" : it.name);
        pagerTv.setVisibility(n != null ? View.VISIBLE : View.GONE);
        if (n != null) pagerTv.setText(getString(R.string.gallery_on_tv, n.tv) + "  ✕");
        boolean onTv = it != null && n != null && n.up != null && it.uri.equals(n.up.toString());
        boolean controls = onTv && it.video && n.kind == SharePlan.Kind.MEDIA;
        boolean action = it != null && (n == null || it.video && !onTv);
        mediaRow.setVisibility(controls ? View.VISIBLE : View.GONE);
        pagerAction.setVisibility(action && !controls ? View.VISIBLE : View.GONE);
        if (action) pagerAction.setText(n == null ? R.string.share_label : R.string.gallery_play_on_tv);
        pagerBottom.setVisibility(chromeShown && (controls || action) ? View.VISIBLE : View.GONE);
        updateMedia();
    }

    private void updateMedia() {
        if (mediaRow.getVisibility() != View.VISIBLE) return;
        CastService.Now n = CastService.now();
        if (n == null) return;
        boolean playing = !n.paused;
        playButton.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        playButton.setContentDescription(getString(playing ? R.string.cast_pause : R.string.cast_play));
        if (seeking) return;
        double pos = n.position();
        seek.setEnabled(n.dur > 0);
        seek.setProgress(n.dur > 0 ? (int) Math.round(pos / n.dur * 1000) : 0);
        time.setText(times(pos, n.dur));
    }

    private static String times(double pos, double dur) {
        String p = GalleryList.duration((long) (pos * 1000));
        return dur > 0 ? p + " / " + GalleryList.duration((long) (dur * 1000)) : p;
    }

    // ---- helpers ----

    private ImageButton iconButton(int icon, String what, View.OnClickListener click) {
        ImageButton b = new ImageButton(this);
        b.setImageResource(icon);
        b.setColorFilter(Color.WHITE);
        b.setBackground(Ui.round(this, Color.TRANSPARENT, 24, 0));
        b.setContentDescription(what);
        b.setOnClickListener(click);
        b.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)));
        return b;
    }

    private LinearLayout.LayoutParams pill(int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 52));
        p.topMargin = Ui.dp(this, topDp);
        return p;
    }
}
