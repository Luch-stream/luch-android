// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.common.HybridBinarizer;

import java.nio.ByteBuffer;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The camera for a receiver's code (the QR of a TV or a computer, {@code luch://connect}): the code found goes to the
 * home screen as if the system camera had opened it, which asks and then shows this screen there (StatusActivity).
 */
public class ScanActivity extends ComponentActivity {
    private static final int CAMERA = 7;
    private final AtomicBoolean handled = new AtomicBoolean();

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }

    @Override
    protected void onCreate(Bundle state) {
        Ui.theme(this, false);
        setTheme(Ui.windowTheme());
        super.onCreate(state);
        Ui.bars(this, android.graphics.Color.BLACK);
        // Before Android 6 the camera is granted at install, and neither call exists
        if (android.os.Build.VERSION.SDK_INT < 23
                || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            start();
        } else {
            requestPermissions(new String[] {Manifest.permission.CAMERA}, CAMERA);
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != CAMERA) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            start();
        } else {
            Toast.makeText(this, R.string.scan_denied, Toast.LENGTH_LONG).show();
            finish();
        }
    }

    private void start() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(android.graphics.Color.BLACK);
        PreviewView preview = new PreviewView(this);
        root.addView(preview, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(new ScanFrameView(this), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        TextView hint = Ui.text(this, getString(R.string.scan_hint), 16, android.graphics.Color.WHITE, false);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(Ui.dp(this, 32), Ui.dp(this, 12), Ui.dp(this, 32), Ui.dp(this, 56));
        root.addView(hint, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        ImageButton close = new ImageButton(this);
        close.setImageResource(R.drawable.ic_close);
        close.setColorFilter(android.graphics.Color.WHITE);
        close.setBackground(Ui.round(this, 0x66000000, 24, 0));
        close.setContentDescription(getString(android.R.string.cancel));
        close.setOnClickListener(v -> finish());
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48), Gravity.TOP | Gravity.END);
        cp.setMargins(0, Ui.dp(this, 40), Ui.dp(this, 16), 0);
        root.addView(close, cp);
        setContentView(root);
        // the camera's picture from edge to edge (Ui.bars), under the bars and the cutout; the hint and the close key
        // clear of them
        root.setOnApplyWindowInsetsListener((v, in) -> {
            android.graphics.Rect s = Ui.safe(in, false);
            hint.setPadding(Ui.dp(this, 32) + s.left, Ui.dp(this, 12), Ui.dp(this, 32) + s.right, Ui.dp(this, 56) + s.bottom);
            FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) close.getLayoutParams();
            p.setMargins(0, Ui.dp(this, 16) + s.top, Ui.dp(this, 16) + s.right, 0);
            close.setLayoutParams(p);
            return in;
        });

        ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            try {
                ProcessCameraProvider provider = future.get();
                Preview p = new Preview.Builder().build();
                p.setSurfaceProvider(preview.getSurfaceProvider());
                ImageAnalysis analysis = new ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build();
                MultiFormatReader reader = new MultiFormatReader();
                analysis.setAnalyzer(Executors.newSingleThreadExecutor(), (ImageProxy img) -> {
                    try {
                        ImageProxy.PlaneProxy plane = img.getPlanes()[0];
                        ByteBuffer buf = plane.getBuffer();
                        byte[] data = new byte[buf.remaining()];
                        buf.get(data);
                        PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(data, plane.getRowStride(),
                                img.getHeight(), 0, 0, img.getWidth(), img.getHeight(), false);
                        String text = reader.decodeWithState(new BinaryBitmap(new HybridBinarizer(src))).getText();
                        if (text != null && text.startsWith("luch://connect?") && handled.compareAndSet(false, true)) {
                            runOnUiThread(() -> found(text));
                        }
                    } catch (Exception none) {
                        // no code in this frame
                    } finally {
                        reader.reset();
                        img.close();
                    }
                });
                provider.unbindAll();
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, p, analysis);
            } catch (Exception e) {
                Toast.makeText(this, String.valueOf(e.getMessage()), Toast.LENGTH_LONG).show();
                finish();
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void found(String link) {
        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link), this, StatusActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP));
        finish();
    }
}
