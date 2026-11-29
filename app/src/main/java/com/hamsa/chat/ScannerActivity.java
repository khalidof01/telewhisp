package com.hamsa.chat;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.hardware.Camera;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Full-screen camera that reads one QR code and returns its text. Works offline (ZXing). */
public class ScannerActivity extends Activity implements SurfaceHolder.Callback, Camera.PreviewCallback {

    private static final int PERM_REQ = 7;
    private Camera camera;
    private SurfaceHolder holder;
    private boolean surfaceReady = false, done = false;
    private volatile boolean busy = false;
    private int frameW, frameH;
    private final QRCodeReader reader = new QRCodeReader();
    private final Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
    private HandlerThread worker;
    private Handler workHandler;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        worker = new HandlerThread("qr");
        worker.start();
        workHandler = new Handler(worker.getLooper());

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        SurfaceView surface = new SurfaceView(this);
        root.addView(surface, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView hint = new TextView(this);
        hint.setText(getIntent().getStringExtra("hint") != null ? getIntent().getStringExtra("hint") : "");
        hint.setTextColor(Color.WHITE);
        hint.setTextSize(16);
        hint.setGravity(Gravity.CENTER);
        hint.setBackgroundColor(0x99000000);
        hint.setPadding(32, 32, 32, 32);
        FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        root.addView(hint, hp);

        Button cancel = new Button(this);
        cancel.setText("✕");
        cancel.setOnClickListener(v -> finishWith(null));
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        cp.bottomMargin = 64;
        root.addView(cancel, cp);

        if (Build.VERSION.SDK_INT >= 35) {
            // Android 15+ draws edge to edge: keep the hint and the close button clear of the system bars
            root.setOnApplyWindowInsetsListener((v, in) -> {
                android.graphics.Insets b = in.getInsets(android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
                hint.setPadding(32, 32 + b.top, 32, 32);
                cp.bottomMargin = 64 + b.bottom;
                cancel.setLayoutParams(cp);
                return android.view.WindowInsets.CONSUMED;
            });
        }
        setContentView(root);
        holder = surface.getHolder();
        holder.addCallback(this);

        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, PERM_REQ);
        }
    }

    private boolean hasPermission() {
        return Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode != PERM_REQ) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (surfaceReady) startCamera();
        } else {
            finishWith(null);
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder h) {
        surfaceReady = true;
        if (hasPermission()) startCamera();
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int format, int width, int height) { }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        surfaceReady = false;
        releaseCamera();
    }

    private void startCamera() {
        if (camera != null || done) return;
        try {
            camera = Camera.open();
            if (camera == null) { finishWith(null); return; }
            Camera.Parameters p = camera.getParameters();
            List<String> focus = p.getSupportedFocusModes();
            if (focus != null && focus.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            } else if (focus != null && focus.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
            }
            Camera.Size best = null;
            for (Camera.Size s : p.getSupportedPreviewSizes()) {
                if (best == null || Math.abs(s.width * s.height - 1280 * 720) < Math.abs(best.width * best.height - 1280 * 720)) best = s;
            }
            if (best != null) p.setPreviewSize(best.width, best.height);
            camera.setParameters(p);
            Camera.Size used = camera.getParameters().getPreviewSize();
            frameW = used.width;
            frameH = used.height;
            camera.setDisplayOrientation(90);
            camera.setPreviewDisplay(holder);
            camera.setPreviewCallback(this);
            camera.startPreview();
        } catch (Exception e) {
            finishWith(null);
        }
    }

    @Override
    public void onPreviewFrame(byte[] data, Camera cam) {
        if (busy || done || data == null) return;
        busy = true;
        final byte[] frame = data;
        final int w = frameW, h = frameH;
        workHandler.post(() -> {
            String text = null;
            try {
                PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(frame, w, h, 0, 0, w, h, false);
                Result r = reader.decode(new BinaryBitmap(new HybridBinarizer(src)), hints);
                text = r.getText();
            } catch (Exception ignored) {
            } finally {
                reader.reset();
            }
            if (text != null) {
                final String found = text;
                runOnUiThread(() -> finishWith(found));
            }
            busy = false;
        });
    }

    private void releaseCamera() {
        if (camera != null) {
            try {
                camera.setPreviewCallback(null);
                camera.stopPreview();
            } catch (Exception ignored) { }
            camera.release();
            camera = null;
        }
    }

    private void finishWith(String text) {
        if (done) return;
        done = true;
        releaseCamera();
        Intent result = new Intent();
        if (text != null) result.putExtra("text", text);
        setResult(text != null ? RESULT_OK : RESULT_CANCELED, result);
        finish();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (!isFinishing()) finishWith(null);
    }

    @Override
    protected void onDestroy() {
        releaseCamera();
        if (worker != null) worker.quitSafely();
        super.onDestroy();
    }
}
