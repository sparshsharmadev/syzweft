package dev.syzweft.signingtest;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Camera;
import android.os.Bundle;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@SuppressWarnings("deprecation")
public final class InviteScannerActivity extends Activity implements SurfaceHolder.Callback {
    static final String RESULT_LINK = "invite_link";
    static final String SCAN_MOVE = "scan_move";
    private static final int PERMISSION = 1;
    private final ExecutorService decoder = Executors.newSingleThreadExecutor();
    private SurfaceView preview;
    private TextView status;
    private Camera camera;
    private boolean resumed;
    private boolean moving;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff090a0d);
        FrameLayout viewport = new FrameLayout(this);
        preview = new SurfaceView(this);
        preview.getHolder().addCallback(this);
        viewport.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        View reticle = new View(this) {
            private final Paint corner = new Paint(Paint.ANTI_ALIAS_FLAG);
            {
                corner.setStyle(Paint.Style.STROKE);
                corner.setColor(0xff8c96ff);
                corner.setStrokeCap(Paint.Cap.ROUND);
            }
            @Override protected void onDraw(Canvas canvas) {
                float size = Math.min(getWidth(), getHeight()) * 0.62f;
                float left = (getWidth() - size) / 2f;
                float top = (getHeight() - size) / 2f;
                float right = left + size;
                float bottom = top + size;
                float stroke = 4f * getResources().getDisplayMetrics().density;
                float arm = size * 0.16f;
                float r = 20f * getResources().getDisplayMetrics().density;
                corner.setStrokeWidth(stroke);
                canvas.drawArc(new RectF(left, top, left + r * 2, top + r * 2), 180, 90, false, corner);
                canvas.drawLine(left + r, top, left + arm, top, corner);
                canvas.drawLine(left, top + r, left, top + arm, corner);
                canvas.drawArc(new RectF(right - r * 2, top, right, top + r * 2), 270, 90, false, corner);
                canvas.drawLine(right - arm, top, right - r, top, corner);
                canvas.drawLine(right, top + r, right, top + arm, corner);
                canvas.drawArc(new RectF(left, bottom - r * 2, left + r * 2, bottom), 90, 90, false, corner);
                canvas.drawLine(left + r, bottom, left + arm, bottom, corner);
                canvas.drawLine(left, bottom - arm, left, bottom - r, corner);
                canvas.drawArc(new RectF(right - r * 2, bottom - r * 2, right, bottom), 0, 90, false, corner);
                canvas.drawLine(right - arm, bottom, right - r, bottom, corner);
                canvas.drawLine(right, bottom - arm, right, bottom - r, corner);
            }
        };
        viewport.addView(reticle, new FrameLayout.LayoutParams(-1, -1));
        root.addView(viewport, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.setBackgroundColor(0xff12141b);
        int unit = Math.round(16 * getResources().getDisplayMetrics().density);
        footer.setPadding(unit, unit, unit, unit);
        status = new TextView(this);
        moving = getIntent().getBooleanExtra(SCAN_MOVE, false);
        status.setText(moving ? "Scan the move QR code on your new phone."
            : "Point your camera at a Syzweft invite QR code.");
        status.setPadding(0, 0, 0, unit);
        status.setGravity(Gravity.CENTER);
        status.setTextSize(14);
        status.setTextColor(0xfff4f5f8);
        footer.addView(status);
        Button close = new Button(this);
        close.setText("Cancel");
        close.setAllCaps(false);
        close.setTypeface(Typeface.DEFAULT_BOLD);
        close.setTextSize(14);
        close.setTextColor(0xfff4f5f8);
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setColor(0xff1c1f29);
        closeBg.setStroke(Math.round(getResources().getDisplayMetrics().density), 0xff262936);
        closeBg.setCornerRadius(10 * getResources().getDisplayMetrics().density);
        close.setBackground(closeBg);
        close.setStateListAnimator(null);
        close.setMinimumHeight(Math.round(46 * getResources().getDisplayMetrics().density));
        close.setOnClickListener(view -> finish());
        footer.addView(close, new LinearLayout.LayoutParams(-1, -2));
        root.addView(footer, new LinearLayout.LayoutParams(-1, -2));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets safe = insets.getInsets(android.view.WindowInsets.Type.systemBars());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });
        setContentView(root);
        getWindow().setStatusBarColor(0xff090a0d);
        getWindow().setNavigationBarColor(0xff12141b);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.CAMERA}, PERMISSION);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        startPreview();
    }

    @Override protected void onPause() {
        resumed = false;
        stopPreview();
        super.onPause();
    }

    @Override protected void onDestroy() {
        decoder.shutdown();
        super.onDestroy();
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != PERMISSION) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startPreview();
        else status.setText(moving ? "Allow camera access to scan the move code."
            : "Camera access is off. You can paste an invite link from Add contact.");
    }

    @Override public void surfaceCreated(SurfaceHolder holder) { startPreview(); }
    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}
    @Override public void surfaceDestroyed(SurfaceHolder holder) { stopPreview(); }

    private void startPreview() {
        if (!resumed || camera != null || !preview.getHolder().getSurface().isValid()
                || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        try {
            int rear = 0;
            Camera.CameraInfo info = new Camera.CameraInfo();
            for (int index = 0; index < Camera.getNumberOfCameras(); index++) {
                Camera.getCameraInfo(index, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) {
                    rear = index;
                    break;
                }
            }
            camera = Camera.open(rear);
            Camera.getCameraInfo(rear, info);
            int rotation = preview.getDisplay().getRotation() * 90;
            int orientation = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT
                ? (720 - info.orientation - rotation) % 360 : (360 + info.orientation - rotation) % 360;
            camera.setDisplayOrientation(orientation);
            Camera.Parameters params = camera.getParameters();
            Camera.Size size = params.getSupportedPreviewSizes().stream()
                .filter(candidate -> candidate.width * candidate.height <= 1280 * 720)
                .max(java.util.Comparator.comparingInt(candidate -> candidate.width * candidate.height))
                .orElse(params.getPreviewSize());
            params.setPreviewSize(size.width, size.height);
            params.setPreviewFormat(ImageFormat.NV21);
            List<String> focusModes = params.getSupportedFocusModes();
            if (focusModes != null && focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            }
            camera.setParameters(params);
            camera.setPreviewDisplay(preview.getHolder());
            camera.startPreview();
            nextFrame(camera, size);
        } catch (RuntimeException | IOException failure) {
            stopPreview();
            status.setText(moving ? "Camera unavailable."
                : "Camera unavailable. You can paste an invite link from Add contact.");
        }
    }

    private void nextFrame(Camera source, Camera.Size size) {
        if (camera != source) return;
        source.setOneShotPreviewCallback((bytes, active) -> {
            if (camera != active) return;
            decoder.execute(() -> {
                String link = NativeTransfer.scanInvite(bytes, size.width, size.height, moving);
                runOnUiThread(() -> {
                    if (camera != active || isFinishing()) return;
                    if (link != null) {
                        setResult(RESULT_OK, new Intent().putExtra(RESULT_LINK, link));
                        finish();
                    } else {
                        preview.postDelayed(() -> nextFrame(active, size), 120);
                    }
                });
            });
        });
    }

    private void stopPreview() {
        Camera active = camera;
        camera = null;
        if (active != null) active.release();
    }
}
