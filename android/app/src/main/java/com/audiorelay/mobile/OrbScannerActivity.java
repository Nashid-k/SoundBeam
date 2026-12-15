package com.audiorelay.mobile;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.SweepGradient;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Range;
import android.util.Size;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * OrbScannerActivity — High-speed Camera2 YUV_420_888 optical scanner that decodes
 * SoundBeam's Temporal Chrominance Modulated particle-cloud orb without QR codes.
 */
public final class OrbScannerActivity extends Activity {
    public static final String EXTRA_SERVER_URL = "orb_server_url";
    public static final String EXTRA_OOB_TOKEN = "orb_oob_token";
    private static final int REQ_CAMERA = 501;

    private TextureView previewView;
    private OrbReticleView reticleView;
    private TextView hintText;
    private TextView fpsBadge;
    private Button torchBtn;

    private CameraManager cameraManager;
    private String cameraId;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    private CaptureRequest.Builder previewRequestBuilder;
    private Size previewSize = new Size(1280, 720);
    private Size yuvSize = new Size(640, 480);
    private Range<Integer> chosenFpsRange;
    private int exposureCompValue = 0;

    private HandlerThread bgThread;
    private Handler bgHandler;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private boolean torchOn = false;
    private volatile boolean locked = false;

    private byte[] prevU;
    private byte[] prevV;
    private final float[] diffRoi = new float[OpticalOrbCodec.ROI_SIZE * OpticalOrbCodec.ROI_SIZE];
    private final List<float[]> temporalHistory = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(6, 7, 10));

        previewView = new TextureView(this);
        root.addView(previewView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        reticleView = new OrbReticleView(this);
        root.addView(reticleView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        // Top Liquid Glass bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(16), dp(22), dp(16), dp(12));

        TextView titlePill = new TextView(this);
        titlePill.setText("Scan Host Orb");
        titlePill.setTextColor(Color.rgb(245, 245, 247));
        titlePill.setTextSize(15);
        titlePill.setTypeface(null, android.graphics.Typeface.BOLD);
        titlePill.setPadding(dp(14), dp(8), dp(14), dp(8));
        titlePill.setBackground(glassPill(Color.argb(210, 18, 20, 26), Color.argb(46, 255, 255, 255)));
        topBar.addView(titlePill);

        fpsBadge = new TextView(this);
        fpsBadge.setText("60 FPS");
        fpsBadge.setTextColor(Color.rgb(100, 181, 255));
        fpsBadge.setTextSize(12);
        fpsBadge.setTypeface(null, android.graphics.Typeface.BOLD);
        fpsBadge.setPadding(dp(10), dp(6), dp(10), dp(6));
        fpsBadge.setBackground(glassPill(Color.argb(200, 13, 15, 20), Color.argb(90, 10, 132, 255)));
        LinearLayout.LayoutParams fpsParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        fpsParams.setMargins(dp(8), 0, 0, 0);
        topBar.addView(fpsBadge, fpsParams);

        topBar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        Button closeBtn = new Button(this);
        closeBtn.setText("Close");
        closeBtn.setTextColor(Color.rgb(245, 245, 247));
        closeBtn.setAllCaps(false);
        closeBtn.setTextSize(14);
        closeBtn.setPadding(dp(16), dp(6), dp(16), dp(6));
        closeBtn.setBackground(glassPill(Color.argb(210, 18, 20, 26), Color.argb(46, 255, 255, 255)));
        closeBtn.setOnClickListener(v -> finish());
        topBar.addView(closeBtn);

        root.addView(topBar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP));

        // Bottom Liquid Glass bar
        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setGravity(Gravity.CENTER_HORIZONTAL);
        bottomBar.setPadding(dp(20), dp(12), dp(20), dp(28));

        hintText = new TextView(this);
        hintText.setText("Center the host’s Orb inside the ring");
        hintText.setTextColor(Color.rgb(245, 245, 247));
        hintText.setTextSize(13);
        hintText.setPadding(dp(16), dp(9), dp(16), dp(9));
        hintText.setBackground(glassPill(Color.argb(210, 18, 20, 26), Color.argb(42, 255, 255, 255)));
        bottomBar.addView(hintText);

        torchBtn = new Button(this);
        torchBtn.setText("Flashlight Off");
        torchBtn.setTextColor(Color.rgb(245, 245, 247));
        torchBtn.setAllCaps(false);
        torchBtn.setTextSize(13);
        torchBtn.setPadding(dp(18), dp(8), dp(18), dp(8));
        torchBtn.setBackground(glassPill(Color.argb(210, 18, 20, 26), Color.argb(90, 10, 132, 255)));
        LinearLayout.LayoutParams torchParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(44));
        torchParams.setMargins(0, dp(10), 0, 0);
        torchBtn.setLayoutParams(torchParams);
        torchBtn.setOnClickListener(v -> toggleTorch());
        bottomBar.addView(torchBtn);

        root.addView(bottomBar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int left = 0;
            int top = 0;
            int right = 0;
            int bottom = 0;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                left = bars.left;
                top = bars.top;
                right = bars.right;
                bottom = bars.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft();
                top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight();
                bottom = insets.getSystemWindowInsetBottom();
            }
            topBar.setPadding(dp(16) + left, dp(14) + top, dp(16) + right, dp(12));
            bottomBar.setPadding(dp(20) + left, dp(12), dp(20) + right, dp(24) + bottom);
            return insets;
        });

        setContentView(root);
        root.requestApplyInsets();
    }

    @Override
    protected void onResume() {
        super.onResume();
        startBackgroundThread();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            return;
        }
        if (previewView.isAvailable()) {
            openCamera(previewView.getWidth(), previewView.getHeight());
        } else {
            previewView.setSurfaceTextureListener(surfaceListener);
        }
    }

    @Override
    protected void onPause() {
        closeCamera();
        stopBackgroundThread();
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (previewView.isAvailable()) {
                    openCamera(previewView.getWidth(), previewView.getHeight());
                } else {
                    previewView.setSurfaceTextureListener(surfaceListener);
                }
            } else {
                Toast.makeText(this, "Camera permission is required to scan the particle orb.", Toast.LENGTH_LONG).show();
                finish();
            }
        }
    }

    private final TextureView.SurfaceTextureListener surfaceListener = new TextureView.SurfaceTextureListener() {
        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
            openCamera(width, height);
        }

        @Override
        public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
            configureTransform(width, height);
        }

        @Override
        public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
            return true;
        }

        @Override
        public void onSurfaceTextureUpdated(SurfaceTexture surface) {
        }
    };

    private void startBackgroundThread() {
        if (bgThread != null) return;
        bgThread = new HandlerThread("OrbCameraBg");
        bgThread.start();
        bgHandler = new Handler(bgThread.getLooper());
    }

    private void stopBackgroundThread() {
        if (bgThread == null) return;
        bgThread.quitSafely();
        try {
            bgThread.join();
        } catch (InterruptedException ignored) {
        }
        bgThread = null;
        bgHandler = null;
    }

    private void selectCameraCharacteristics() throws CameraAccessException {
        String[] ids = cameraManager.getCameraIdList();
        if (ids.length == 0) throw new CameraAccessException(CameraAccessException.CAMERA_ERROR);

        cameraId = ids[0];
        for (String id : ids) {
            CameraCharacteristics chars = cameraManager.getCameraCharacteristics(id);
            Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                cameraId = id;
                break;
            }
        }

        CameraCharacteristics chars = cameraManager.getCameraCharacteristics(cameraId);
        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map != null) {
            Size[] yuvSizes = map.getOutputSizes(android.graphics.ImageFormat.YUV_420_888);
            if (yuvSizes != null && yuvSizes.length > 0) {
                yuvSize = pickTargetSize(yuvSizes, 640, 480);
            }
            Size[] texSizes = map.getOutputSizes(SurfaceTexture.class);
            if (texSizes != null && texSizes.length > 0) {
                previewSize = pickTargetSize(texSizes, 1280, 720);
            }
        }

        Range<Integer>[] fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        chosenFpsRange = null;
        if (fpsRanges != null) {
            for (Range<Integer> r : fpsRanges) {
                if (r.getLower() >= 60 && r.getUpper() >= 60) {
                    chosenFpsRange = r;
                    break;
                }
            }
            if (chosenFpsRange == null) {
                for (Range<Integer> r : fpsRanges) {
                    if (r.getUpper() >= 60) {
                        if (chosenFpsRange == null || r.getLower() > chosenFpsRange.getLower()) {
                            chosenFpsRange = r;
                        }
                    }
                }
            }
            if (chosenFpsRange == null && fpsRanges.length > 0) {
                chosenFpsRange = fpsRanges[fpsRanges.length - 1];
            }
        }

        Range<Integer> aeCompRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        exposureCompValue = 0;
        if (aeCompRange != null && aeCompRange.getLower() < 0) {
            exposureCompValue = Math.max(aeCompRange.getLower(), -2);
        }

        final String fpsLabel = chosenFpsRange != null
                ? chosenFpsRange.getUpper() + " FPS YUV"
                : "YUV Stream";
        uiHandler.post(() -> fpsBadge.setText(fpsLabel));
    }

    private Size pickTargetSize(Size[] choices, int targetW, int targetH) {
        Size best = choices[0];
        int bestDiff = Integer.MAX_VALUE;
        for (Size s : choices) {
            if (s.getWidth() < 320 || s.getHeight() < 240) continue;
            int diff = Math.abs(s.getWidth() - targetW) + Math.abs(s.getHeight() - targetH);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best;
    }

    private void openCamera(int viewW, int viewH) {
        try {
            selectCameraCharacteristics();
            configureTransform(viewW, viewH);

            imageReader = ImageReader.newInstance(
                    yuvSize.getWidth(), yuvSize.getHeight(),
                    android.graphics.ImageFormat.YUV_420_888, 3);
            imageReader.setOnImageAvailableListener(onImageAvailable, bgHandler);

            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
            cameraManager.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    cameraDevice = camera;
                    startPreviewSession();
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    camera.close();
                    cameraDevice = null;
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    camera.close();
                    cameraDevice = null;
                    uiHandler.post(() -> Toast.makeText(
                            OrbScannerActivity.this,
                            "Camera error (" + error + ")",
                            Toast.LENGTH_LONG).show());
                }
            }, bgHandler);
        } catch (CameraAccessException | SecurityException e) {
            Toast.makeText(this, "Cannot open camera: " + e.getMessage(), Toast.LENGTH_LONG).show();
            finish();
        }
    }

    private void startPreviewSession() {
        try {
            SurfaceTexture texture = previewView.getSurfaceTexture();
            if (texture == null || cameraDevice == null) return;
            texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            Surface previewSurface = new Surface(texture);
            Surface readerSurface = imageReader.getSurface();

            previewRequestBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            previewRequestBuilder.addTarget(previewSurface);
            previewRequestBuilder.addTarget(readerSurface);

            cameraDevice.createCaptureSession(
                    Arrays.asList(previewSurface, readerSurface),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession session) {
                            if (cameraDevice == null) return;
                            captureSession = session;
                            applyCaptureSettings();
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            uiHandler.post(() -> Toast.makeText(
                                    OrbScannerActivity.this,
                                    "Failed to configure high-speed camera stream.",
                                    Toast.LENGTH_LONG).show());
                        }
                    }, bgHandler);
        } catch (CameraAccessException e) {
            e.printStackTrace();
        }
    }

    private void applyCaptureSettings() {
        if (captureSession == null || previewRequestBuilder == null) return;
        try {
            previewRequestBuilder.set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
            previewRequestBuilder.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_OFF);
            if (chosenFpsRange != null) {
                previewRequestBuilder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, chosenFpsRange);
            }
            if (exposureCompValue != 0) {
                previewRequestBuilder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, exposureCompValue);
            }
            previewRequestBuilder.set(CaptureRequest.FLASH_MODE,
                    torchOn ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
            captureSession.setRepeatingRequest(previewRequestBuilder.build(), null, bgHandler);
        } catch (CameraAccessException ignored) {
        }
    }

    private void toggleTorch() {
        torchOn = !torchOn;
        torchBtn.setText(torchOn ? "Flashlight On" : "Flashlight Off");
        applyCaptureSettings();
    }

    private void closeCamera() {
        if (captureSession != null) {
            captureSession.close();
            captureSession = null;
        }
        if (cameraDevice != null) {
            cameraDevice.close();
            cameraDevice = null;
        }
        if (imageReader != null) {
            imageReader.close();
            imageReader = null;
        }
        prevU = null;
        prevV = null;
        temporalHistory.clear();
    }

    private void configureTransform(int viewW, int viewH) {
        if (previewView == null || previewSize == null || viewW == 0 || viewH == 0) return;
        Matrix matrix = new Matrix();
        RectF viewRect = new RectF(0, 0, viewW, viewH);
        RectF bufferRect = new RectF(0, 0, previewSize.getHeight(), previewSize.getWidth());
        float cx = viewRect.centerX();
        float cy = viewRect.centerY();
        bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY());
        matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL);
        float scale = Math.max(
                (float) viewH / previewSize.getHeight(),
                (float) viewW / previewSize.getWidth());
        matrix.postScale(scale, scale, cx, cy);
        previewView.setTransform(matrix);
    }

    private final ImageReader.OnImageAvailableListener onImageAvailable = reader -> {
        Image image = reader.acquireLatestImage();
        if (image == null) return;
        try {
            if (locked) return;
            processYuvFrame(image);
        } finally {
            image.close();
        }
    };

    /**
     * Extract ROI U/V chrominance planes from YUV_420_888, perform temporal frame differencing
     * (Frame_t - Frame_{t-1}), and run OpticalOrbCodec RS(16,11) decoding.
     */
    private void processYuvFrame(Image image) {
        Image.Plane[] planes = image.getPlanes();
        if (planes.length < 3) return;

        int uvW = image.getWidth() / 2;
        int uvH = image.getHeight() / 2;
        int roi = OpticalOrbCodec.ROI_SIZE;
        int crop = Math.min(uvW, uvH);
        int startX = (uvW - crop) / 2;
        int startY = (uvH - crop) / 2;

        Image.Plane uPlane = planes[1];
        Image.Plane vPlane = planes[2];
        ByteBuffer uBuf = uPlane.getBuffer();
        ByteBuffer vBuf = vPlane.getBuffer();
        int uRowStride = uPlane.getRowStride();
        int uPixStride = uPlane.getPixelStride();
        int vRowStride = vPlane.getRowStride();
        int vPixStride = vPlane.getPixelStride();

        int len = roi * roi;
        byte[] currU = new byte[len];
        byte[] currV = new byte[len];

        for (int ry = 0; ry < roi; ry++) {
            int sy = startY + ((ry * crop) / roi);
            int uRowOff = sy * uRowStride;
            int vRowOff = sy * vRowStride;
            int dstRow = ry * roi;
            for (int rx = 0; rx < roi; rx++) {
                int sx = startX + ((rx * crop) / roi);
                currU[dstRow + rx] = uBuf.get(uRowOff + sx * uPixStride);
                currV[dstRow + rx] = vBuf.get(vRowOff + sx * vPixStride);
            }
        }

        if (prevU != null && prevV != null) {
            for (int i = 0; i < len; i++) {
                int du = (currU[i] & 0xFF) - (prevU[i] & 0xFF);
                int dv = (currV[i] & 0xFF) - (prevV[i] & 0xFF);
                // Matched chrominance filter for host isoluminant delta (+50, -34, +42)
                diffRoi[i] = 2.0f * dv + 1.2f * du;
            }

            OpticalOrbCodec.DiffDecodeResult res = OpticalOrbCodec.decodeFromDiffRoi(diffRoi, roi);
            reticleView.setOpticalEnergy(res.energy);

            if (res.decoded != null) {
                onOrbDecoded(res.decoded);
                return;
            }

            if (res.samples != null && res.energy > 0.22f) {
                temporalHistory.add(res.samples);
                if (temporalHistory.size() > 5) temporalHistory.remove(0);
                if (temporalHistory.size() >= 3) {
                    float[] acc = new float[res.samples.length];
                    float[] ref = temporalHistory.get(0);
                    for (float[] s : temporalHistory) {
                        float dot = 0f;
                        for (int k = 0; k < acc.length; k++) dot += ref[k] * s[k];
                        float sign = dot >= 0f ? 1f : -1f;
                        for (int k = 0; k < acc.length; k++) acc[k] += s[k] * sign;
                    }
                    OpticalOrbCodec.DecodedOrb accDecoded = OpticalOrbCodec.decodeFromSampledMatrix(acc);
                    if (accDecoded != null) {
                        onOrbDecoded(accDecoded);
                        return;
                    }
                }
            }
        }

        prevU = currU;
        prevV = currV;
    }

    private void onOrbDecoded(OpticalOrbCodec.DecodedOrb decoded) {
        if (locked) return;
        locked = true;
        uiHandler.post(() -> {
            reticleView.triggerLocked();
            int haptic = Build.VERSION.SDK_INT >= 30
                    ? HapticFeedbackConstants.CONFIRM
                    : HapticFeedbackConstants.LONG_PRESS;
            reticleView.performHapticFeedback(haptic);
            hintText.setText("Orb verified — pairing…");
            uiHandler.postDelayed(() -> {
                Intent out = new Intent()
                        .putExtra(EXTRA_SERVER_URL, decoded.serverUrl)
                        .putExtra(EXTRA_OOB_TOKEN, decoded.oobToken);
                setResult(RESULT_OK, out);
                finish();
            }, 220);
        });
    }

    private GradientDrawable glassPill(int fill, int stroke) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(dp(999));
        gd.setStroke(dp(1), stroke);
        return gd;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /**
     * Circular Apple Watch-inspired Liquid Glass viewfinder reticle that pulses
     * dynamically with detected Temporal Chrominance Modulation energy.
     */
    private static final class OrbReticleView extends View {
        private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint clearPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private long lastDrawMs = System.currentTimeMillis();
        private float phase = 0f;
        private volatile float opticalEnergy = 0f;
        private float smoothEnergy = 0f;
        private volatile boolean locked = false;

        OrbReticleView(Context context) {
            super(context);
            setLayerType(LAYER_TYPE_SOFTWARE, null);
            maskPaint.setColor(Color.argb(175, 6, 7, 10));
            clearPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
            ringPaint.setStyle(Paint.Style.STROKE);
            glowPaint.setStyle(Paint.Style.STROKE);
        }

        void setOpticalEnergy(float energy) {
            opticalEnergy = Math.max(0f, Math.min(1f, energy));
        }

        void triggerLocked() {
            locked = true;
            opticalEnergy = 1f;
            postInvalidateOnAnimation();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            long now = System.currentTimeMillis();
            float dt = Math.min(0.05f, Math.max(0.001f, (now - lastDrawMs) / 1000f));
            lastDrawMs = now;
            phase += dt * (locked ? 5.2f : 2.3f);
            smoothEnergy += (opticalEnergy - smoothEnergy) * Math.min(1f, dt * 8f);

            int w = getWidth();
            int h = getHeight();
            float baseRadius = Math.min(w, h) * 0.34f;
            float breath = (float) Math.sin(phase) * (baseRadius * 0.025f);
            float radius = baseRadius + breath + (smoothEnergy * baseRadius * 0.03f);
            float cx = w * 0.5f;
            float cy = h * 0.48f;

            canvas.drawRect(0, 0, w, h, maskPaint);
            canvas.drawCircle(cx, cy, radius, clearPaint);

            float haloR = radius + baseRadius * (0.055f + smoothEnergy * 0.045f);
            int glowColor = locked
                    ? Color.argb(215, 48, 209, 88)
                    : Color.argb((int) (85 + smoothEnergy * 145), 10, 132, 255);
            glowPaint.setColor(glowColor);
            glowPaint.setStrokeWidth(6f + smoothEnergy * 8f);
            canvas.drawCircle(cx, cy, haloR, glowPaint);

            int[] colors = locked
                    ? new int[]{Color.rgb(48, 209, 88), Color.rgb(56, 204, 255), Color.rgb(48, 209, 88)}
                    : new int[]{Color.rgb(10, 132, 255), Color.rgb(56, 204, 255), Color.rgb(130, 150, 255), Color.rgb(10, 132, 255)};
            SweepGradient sweep = new SweepGradient(cx, cy, colors, null);
            Matrix m = new Matrix();
            m.setRotate((phase * 48f) % 360f, cx, cy);
            sweep.setLocalMatrix(m);
            ringPaint.setShader(sweep);
            ringPaint.setStrokeWidth(locked ? 10f : 6.5f + smoothEnergy * 3.5f);
            canvas.drawCircle(cx, cy, radius, ringPaint);

            postInvalidateOnAnimation();
        }
    }
}
