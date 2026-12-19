// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * What the phone sends a computer as its webcam, on the phone's own screen (PROTOCOL.md 4q): the picture as the
 * computer gets it, a second target of the same capture, with the lens, the torch, the zoom and Stop. Opened from the
 * camera's notification. A change made here goes as the computer's camera_set would, and the computer is told.
 */
public class CameraPreview extends Activity {
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }

    private static final long POLL_MS = 500;
    /** The zoom slider's steps; the zoom asked for is at most this many times. */
    private static final int STEPS = 100;
    private static final float MOST_ZOOM = 10f;
    private static final long ZOOM_EVERY_MS = 100;
    private long zoomSent;

    private final Handler main = new Handler(Looper.getMainLooper());
    private FrameLayout stage;
    private TextureView picture;
    private TextView title, note;
    private View lensButton, torchButton;
    private SeekBar zoom;
    private LinearLayout zoomRow;
    private boolean everOn, dragging;
    private String shownKey = "";
    private CameraSession.Plan plan;

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            refresh();
            main.postDelayed(this, POLL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Ui.theme(this, true);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(Color.BLACK);
        int pad = Ui.dp(this, 16);
        page.setPadding(pad, pad, pad, pad);

        title = Ui.text(this, "", 17, Color.WHITE, true);
        page.addView(title);

        stage = new FrameLayout(this);
        page.addView(stage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        picture = new TextureView(this);
        picture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture t, int w, int h) {
                CameraService.preview(t);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture t, int w, int h) {
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture t) {
                CameraService.preview(null);
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture t) {
            }
        });
        stage.addView(picture, new FrameLayout.LayoutParams(0, 0, Gravity.CENTER));
        note = Ui.text(this, getString(R.string.camera_preview_waiting), 15, 0xFFC4C6D0, false);
        note.setGravity(Gravity.CENTER);
        stage.addView(note, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        stage.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> fit());

        zoomRow = new LinearLayout(this);
        zoomRow.setGravity(Gravity.CENTER_VERTICAL);
        zoomRow.addView(Ui.text(this, getString(R.string.camera_preview_zoom), 15, Color.WHITE, false));
        zoom = new SeekBar(this);
        zoom.setMax(STEPS);
        zoom.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean byPerson) {
                // at most ten a second while it is dragged: each one is a camera_state to the computer
                long now = android.os.SystemClock.uptimeMillis();
                if (byPerson && now - zoomSent >= ZOOM_EVERY_MS) {
                    zoomSent = now;
                    change("zoom", zoomAt(p));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
                dragging = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                dragging = false;
                change("zoom", zoomAt(s.getProgress()));
            }
        });
        zoomRow.addView(zoom, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        page.addView(zoomRow, Ui.below(this, 12));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setGravity(Gravity.CENTER);
        lensButton = Ui.button(this, getString(R.string.camera_preview_lens), false, v -> change("lens", "next"));
        torchButton = Ui.button(this, getString(R.string.camera_preview_torch), false,
                v -> change("torch", plan == null || !plan.torch));
        View stop = Ui.button(this, getString(R.string.camera_stop_button), true, v -> {
            CameraHost.session(this).stopHere();
            finish();
        });
        LinearLayout.LayoutParams each = new LinearLayout.LayoutParams(0, Ui.dp(this, 52), 1);
        each.leftMargin = each.rightMargin = Ui.dp(this, 4);
        buttons.addView(lensButton, each);
        buttons.addView(torchButton, new LinearLayout.LayoutParams(each));
        buttons.addView(stop, new LinearLayout.LayoutParams(each));
        page.addView(buttons, Ui.below(this, 12));
        setContentView(page);
        Ui.padSafe(page, Ui.ALL_EDGES, false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        main.post(poll);
    }

    @Override
    protected void onPause() {
        main.removeCallbacks(poll);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        CameraService.preview(null);
        super.onDestroy();
    }

    /** The slider's whole length is the lens's own zoom (at most {@link #MOST_ZOOM}). */
    private float zoomAt(int step) {
        return 1f + (most() - 1f) * step / STEPS;
    }

    private float most() {
        return plan == null || plan.lens == null ? 1f : Math.min(MOST_ZOOM, plan.lens.zoom);
    }

    private void change(String key, Object value) {
        if (value instanceof Float) value = Math.min(most(), (Float) value);
        try {
            CameraHost.session(this).setHere(new JSONObject().put(key, value));
        } catch (JSONException ignored) {
            // a key and a plain value
        }
    }

    private void refresh() {
        CameraSession session = CameraHost.session(this);
        CameraSession.Plan p = session.current();
        String who = session.usedBy();
        if (p == null) {
            if (everOn) {
                // the computer stopped, or Stop in the notification: nothing left to show
                finish();
                return;
            }
            title.setText(R.string.camera_preview_title);
            note.setVisibility(View.VISIBLE);
            note.setText(R.string.camera_preview_waiting);
            picture.setVisibility(View.INVISIBLE);
            zoomRow.setVisibility(View.GONE);
            lensButton.setVisibility(View.GONE);
            torchButton.setVisibility(View.GONE);
            return;
        }
        everOn = true;
        plan = p;
        boolean video = p.lens != null, audio = p.audioCodec != null;
        title.setText(getString(video && audio ? R.string.camera_using_both : video ? R.string.camera_using_camera
                : R.string.camera_using_mic, who == null ? p.computer : who));
        if (!video) {
            note.setVisibility(View.VISIBLE);
            note.setText(R.string.camera_preview_mic_only);
            picture.setVisibility(View.INVISIBLE);
            zoomRow.setVisibility(View.GONE);
            lensButton.setVisibility(View.GONE);
            torchButton.setVisibility(View.GONE);
            return;
        }
        note.setVisibility(View.GONE);
        picture.setVisibility(View.VISIBLE);
        lensButton.setVisibility(CameraHost.lensCount(this) > 1 ? View.VISIBLE : View.GONE);
        torchButton.setVisibility(p.lens.torch ? View.VISIBLE : View.GONE);
        ((android.widget.Button) torchButton).setText(p.torch ? R.string.camera_preview_torch_off
                : R.string.camera_preview_torch);
        zoomRow.setVisibility(most() > 1.01f ? View.VISIBLE : View.GONE);
        if (!dragging) zoom.setProgress(Math.round((p.zoom - 1f) / Math.max(0.01f, most() - 1f) * STEPS));
        String key = p.lens.id + " " + p.width + "x" + p.height;
        if (!key.equals(shownKey)) {
            shownKey = key;
            fit();
        }
    }

    /**
     * The picture as large as the stage takes it at its own shape. The screen stands upright (the activity is held
     * so), and the camera's frames reach a texture turned for that way up: its width is the picture's shorter side.
     */
    private void fit() {
        CameraSession.Plan p = plan;
        int w = stage.getWidth(), h = stage.getHeight();
        if (p == null || p.lens == null || w == 0 || h == 0) return;
        float aspect = (float) p.height / p.width;   // upright: narrower than tall
        int vw = w, vh = Math.round(w / aspect);
        if (vh > h) {
            vh = h;
            vw = Math.round(h * aspect);
        }
        ViewGroup.LayoutParams lp = picture.getLayoutParams();
        if (lp.width != vw || lp.height != vh) {
            lp.width = vw;
            lp.height = vh;
            picture.setLayoutParams(lp);
        }
    }
}
