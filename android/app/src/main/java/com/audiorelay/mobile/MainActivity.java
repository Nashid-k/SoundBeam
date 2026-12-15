package com.audiorelay.mobile;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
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
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.util.Range;
import android.util.Size;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.view.animation.OvershootInterpolator;
import android.view.inputmethod.EditorInfo;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final String PREFERENCES = "soundbeam";
    private static final String LEGACY_PREFERENCES = "audio-relay";
    private static final String SERVER_KEY = "server";
    private static final String ANDROID_ONBOARDED_KEY = "android_onboarded_v1";
    private static final int REQ_NOTIFICATIONS = 401;
    private static final int REQ_CAMERA = 501;

    // iOS 27-inspired OLED dark & Apple system color tokens matching host.html & listen.html
    private static final int COLOR_BG = Color.rgb(6, 7, 10);
    private static final int COLOR_SURFACE = Color.rgb(18, 20, 26);
    private static final int COLOR_SURFACE_INSET = Color.rgb(13, 15, 20);
    private static final int COLOR_GLASS_SHEET = Color.argb(240, 22, 24, 32);
    private static final int COLOR_HAIRLINE = Color.argb(26, 255, 255, 255);
    private static final int COLOR_HAIRLINE_STRONG = Color.argb(54, 255, 255, 255);
    private static final int COLOR_BLUE = Color.rgb(10, 132, 255);
    private static final int COLOR_GREEN = Color.rgb(48, 209, 88);
    private static final int COLOR_AMBER = Color.rgb(255, 159, 10);
    private static final int COLOR_RED = Color.rgb(255, 69, 58);
    private static final int COLOR_LABEL = Color.rgb(245, 245, 247);
    private static final int COLOR_LABEL_SECONDARY = Color.argb(168, 235, 235, 245);

    private LinearLayout rootLayout;
    private FrameLayout stageContainer;
    private FrameLayout scannerStage;
    private TextureView previewView;
    private InlineOrbReticleView reticleView;
    private LinearLayout cameraPermissionCard;
    private LinearLayout pairingLockCard;
    private TextView pairingLockText;
    private TextView scannerHintText;
    private Button torchBtn;
    private Button manualEntryBtn;

    private TextView headerStateText;
    private Button headerHelpBtn;
    private Button headerActionBtn;

    private LinearLayout onboardingStage;
    private TextView onboardStepLabel;
    private TextView onboardTitleText;
    private TextView onboardBodyText;
    private Button onboardActionBtn;
    private Button onboardBackBtn;
    private Button onboardNextBtn;
    private int onboardStep = 1;
    private volatile boolean isOnboardingActive = false;

    private WebView listenerView;
    private LinearLayout serverSheet;
    private EditText serverInput;
    private TextView sheetStatusText;
    private Button batteryOptSheetBtn;
    private LinearLayout helpSheet;
    private Button helpBatteryBtn;

    private volatile boolean isWebSessionActive = false;
    private volatile boolean isConnecting = false;
    private volatile boolean scannerLocked = false;
    private boolean torchOn = false;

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
    private byte[] prevU;
    private byte[] prevV;
    private final float[] diffRoi = new float[OpticalOrbCodec.ROI_SIZE * OpticalOrbCodec.ROI_SIZE];
    private final List<float[]> temporalHistory = new ArrayList<>();

    private final ExecutorService updateExecutor = Executors.newSingleThreadExecutor();

    private final BroadcastReceiver disconnectReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            runOnUiThread(() -> disconnect("Disconnected from notification."));
        }
    };

    private final class SoundBeamJsBridge {
        @JavascriptInterface
        public void onStreamState(boolean connected, boolean streaming, String hostName) {
            runOnUiThread(() -> {
                if (!connected) {
                    stopKeepAliveService();
                    if (isWebSessionActive) {
                        setHeaderState("Reconnecting", COLOR_AMBER);
                    }
                    return;
                }
                startOrUpdateKeepAliveService(streaming, hostName);
                setHeaderState(streaming ? "Streaming" : "Linked", streaming ? COLOR_GREEN : COLOR_BLUE);
            });
        }

        @JavascriptInterface
        public void onUnpaired(String reason) {
            runOnUiThread(() -> disconnect(reason));
        }

        @JavascriptInterface
        public void triggerHaptic(String kind) {
            runOnUiThread(() -> performNativeHaptic(kind));
        }

        @JavascriptInterface
        public long getAppVersionCode() {
            try {
                PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
                return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            } catch (Exception ignored) {
                return 0;
            }
        }

        @JavascriptInterface
        public void installAppUpdate(String apkUrl, String sha256) {
            runOnUiThread(() -> beginAppUpdate(apkUrl, sha256));
        }

        @JavascriptInterface
        public void onUpdateProgress(int percent) {
            runOnUiThread(() -> listenerView.evaluateJavascript(
                    "window.soundbeamUpdateProgress && window.soundbeamUpdateProgress("
                            + Math.max(0, Math.min(100, percent)) + ")", null));
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        buildInterface();

        IntentFilter filter = new IntentFilter(AudioKeepAliveService.ACTION_DISCONNECT_REQUESTED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(disconnectReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(disconnectReceiver, filter);
        }

        SharedPreferences prefs = getSharedPreferences(PREFERENCES, MODE_PRIVATE);
        SharedPreferences legacyPrefs = getSharedPreferences(LEGACY_PREFERENCES, MODE_PRIVATE);
        String intentServer = serverFromIntent(getIntent());
        String savedServer = prefs.getString(SERVER_KEY, legacyPrefs.getString(SERVER_KEY, ""));
        String initialServer = intentServer != null ? intentServer : savedServer;
        serverInput.setText(initialServer);

        refreshBatteryOptimizationUi();

        boolean isOnboarded = prefs.getBoolean(ANDROID_ONBOARDED_KEY, false);
        if (intentServer != null && !intentServer.isEmpty()) {
            connect(intentServer, null);
        } else if (!savedServer.isEmpty()) {
            connect(savedServer, null);
        } else if (!isOnboarded) {
            showOnboardingStage(1);
        } else {
            showScannerStage(null);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (listenerView != null) {
            listenerView.resumeTimers();
            listenerView.evaluateJavascript("window.soundbeamUpdateFailed && window.soundbeamUpdateFailed()", null);
        }
        refreshBatteryOptimizationUi();
        refreshOnboardingStepUi();
        if (!isOnboardingActive && !isWebSessionActive && !isConnecting && !scannerLocked) {
            startBackgroundThread();
            ensureCameraOrPrompt(false);
        }
    }

    @Override
    protected void onPause() {
        closeCamera();
        stopBackgroundThread();
        super.onPause();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String server = serverFromIntent(intent);
        if (server == null) return;
        serverInput.setText(server);
        connect(server, null);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA) {
            refreshOnboardingStepUi();
            if (isOnboardingActive) return;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                cameraPermissionCard.setVisibility(View.GONE);
                scannerHintText.setText("Point at the host’s swirling Orb");
                startBackgroundThread();
                if (previewView.isAvailable()) {
                    openCamera(previewView.getWidth(), previewView.getHeight());
                } else {
                    previewView.setSurfaceTextureListener(surfaceListener);
                }
            } else {
                cameraPermissionCard.setVisibility(View.VISIBLE);
                scannerHintText.setText("Allow camera access or enter the host address below.");
            }
        } else if (requestCode == REQ_NOTIFICATIONS) {
            refreshOnboardingStepUi();
            refreshBatteryOptimizationUi();
        }
    }

    private void buildInterface() {
        if (Build.VERSION.SDK_INT < 35) {
            getWindow().setStatusBarColor(COLOR_BG);
            getWindow().setNavigationBarColor(COLOR_BG);
        }

        rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setBackgroundColor(COLOR_BG);
        rootLayout.setOnApplyWindowInsetsListener((v, insets) -> {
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
            v.setPadding(left, top, right, bottom);
            return insets;
        });

        // Clean Apple-style minimal header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(10), dp(16), dp(10));
        header.setBackgroundColor(COLOR_BG);

        TextView title = new TextView(this);
        title.setText("SoundBeam");
        title.setTextColor(COLOR_LABEL);
        title.setTextSize(19);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setOnLongClickListener(v -> {
            setServerSheetVisible(serverSheet.getVisibility() != View.VISIBLE, true);
            return true;
        });
        header.addView(title);

        headerStateText = new TextView(this);
        headerStateText.setTextSize(11);
        headerStateText.setTypeface(null, android.graphics.Typeface.BOLD);
        headerStateText.setPadding(dp(9), dp(3), dp(9), dp(3));
        headerStateText.setVisibility(View.GONE);
        LinearLayout.LayoutParams stateParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stateParams.setMargins(dp(10), 0, dp(8), 0);
        header.addView(headerStateText, stateParams);

        header.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        headerHelpBtn = pillButton("Help", COLOR_SURFACE, COLOR_HAIRLINE_STRONG);
        headerHelpBtn.setTextSize(12);
        LinearLayout.LayoutParams helpBtnParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(34));
        helpBtnParams.setMargins(0, 0, dp(6), 0);
        headerHelpBtn.setLayoutParams(helpBtnParams);
        headerHelpBtn.setOnClickListener(v ->
                setHelpSheetVisible(helpSheet.getVisibility() != View.VISIBLE, true));
        header.addView(headerHelpBtn);

        headerActionBtn = pillButton("Address", COLOR_SURFACE, COLOR_HAIRLINE_STRONG);
        headerActionBtn.setTextSize(12);
        headerActionBtn.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)));
        headerActionBtn.setOnClickListener(v ->
                setServerSheetVisible(serverSheet.getVisibility() != View.VISIBLE, true));
        header.addView(headerActionBtn);

        rootLayout.addView(header);

        View topHairline = new View(this);
        topHairline.setBackgroundColor(COLOR_HAIRLINE);
        rootLayout.addView(topHairline, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 1));

        stageContainer = new FrameLayout(this);
        stageContainer.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // 1. In-App Camera2 Optical Orb Scanner Stage (default unpaired view — zero pairing orb on mobile)
        scannerStage = buildScannerStage();
        stageContainer.addView(scannerStage, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        // 2. Live WebView Player (revealed only once paired)
        listenerView = new WebView(this);
        listenerView.setBackgroundColor(COLOR_BG);
        listenerView.getSettings().setJavaScriptEnabled(true);
        listenerView.getSettings().setDomStorageEnabled(true);
        listenerView.getSettings().setUseWideViewPort(true);
        listenerView.getSettings().setLoadWithOverviewMode(true);
        listenerView.getSettings().setSupportZoom(false);
        listenerView.getSettings().setMediaPlaybackRequiresUserGesture(false);
        listenerView.setHorizontalScrollBarEnabled(false);
        listenerView.addJavascriptInterface(new SoundBeamJsBridge(), "SoundBeamBridge");
        listenerView.setVisibility(View.GONE);
        listenerView.setWebChromeClient(new WebChromeClient());
        listenerView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                if ("about:blank".equals(url)) return;
                isConnecting = false;
                isWebSessionActive = true;
                isOnboardingActive = false;
                scannerLocked = false;
                closeCamera();
                onboardingStage.setVisibility(View.GONE);
                pairingLockCard.setVisibility(View.GONE);
                scannerStage.setVisibility(View.GONE);
                listenerView.setVisibility(View.VISIBLE);
                listenerView.setAlpha(0f);
                listenerView.animate().alpha(1f).setDuration(260).start();
                setHeaderState("Linked", COLOR_BLUE);
                headerHelpBtn.setVisibility(View.VISIBLE);
                headerActionBtn.setText("Settings");
                refreshBatteryOptimizationUi();
                sheetStatusText.setText("Connected to host.");
                setServerSheetVisible(false, true);
                setHelpSheetVisible(false, false);
            }

            @Override
            public void onReceivedError(
                    WebView view,
                    WebResourceRequest request,
                    WebResourceError error) {
                if (request.isForMainFrame()) {
                    disconnect("Could not reach host. Check Wi-Fi and scan the Orb again.");
                }
            }
        });
        stageContainer.addView(listenerView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        // 3. First-Run Native Android Onboarding Stage
        onboardingStage = buildOnboardingStage();
        onboardingStage.setVisibility(View.GONE);
        stageContainer.addView(onboardingStage, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        // 4. Liquid Glass Server & Background Audio Sheet
        serverSheet = buildServerSheet();
        serverSheet.setVisibility(View.GONE);
        FrameLayout.LayoutParams sheetParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        sheetParams.setMargins(dp(12), dp(12), dp(12), dp(12));
        stageContainer.addView(serverSheet, sheetParams);

        // 5. Liquid Glass Android-Specific Help Sheet
        helpSheet = buildHelpSheet();
        helpSheet.setVisibility(View.GONE);
        FrameLayout.LayoutParams helpParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        helpParams.setMargins(dp(12), dp(12), dp(12), dp(12));
        stageContainer.addView(helpSheet, helpParams);

        rootLayout.addView(stageContainer);
        setContentView(rootLayout);
        rootLayout.requestApplyInsets();
    }

    private FrameLayout buildScannerStage() {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(COLOR_BG);

        previewView = new TextureView(this);
        frame.addView(previewView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        reticleView = new InlineOrbReticleView(this);
        frame.addView(reticleView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        // Camera permission card shown only until CAMERA is granted
        cameraPermissionCard = new LinearLayout(this);
        cameraPermissionCard.setOrientation(LinearLayout.VERTICAL);
        cameraPermissionCard.setGravity(Gravity.CENTER_HORIZONTAL);
        cameraPermissionCard.setPadding(dp(24), dp(26), dp(24), dp(24));
        cameraPermissionCard.setBackground(roundedBox(COLOR_SURFACE, COLOR_HAIRLINE_STRONG, 26));
        cameraPermissionCard.setVisibility(View.GONE);

        TextView permTitle = new TextView(this);
        permTitle.setText("Scan Host Orb");
        permTitle.setTextColor(COLOR_LABEL);
        permTitle.setTextSize(21);
        permTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        permTitle.setGravity(Gravity.CENTER);
        cameraPermissionCard.addView(permTitle);

        TextView permBody = new TextView(this);
        permBody.setText("Allow camera access to scan the swirling Orb on your host computer and connect low-latency audio.");
        permBody.setTextColor(COLOR_LABEL_SECONDARY);
        permBody.setTextSize(14);
        permBody.setGravity(Gravity.CENTER);
        permBody.setLineSpacing(dp(4), 1f);
        permBody.setPadding(0, dp(10), 0, dp(20));
        cameraPermissionCard.addView(permBody);

        Button allowCamBtn = pillButton("Enable Camera", COLOR_BLUE, Color.TRANSPARENT);
        LinearLayout.LayoutParams allowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        allowParams.setMargins(0, 0, 0, dp(10));
        allowCamBtn.setLayoutParams(allowParams);
        allowCamBtn.setOnClickListener(v ->
                requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA));
        cameraPermissionCard.addView(allowCamBtn);

        Button fallbackBtn = pillButton("Enter Host Address", COLOR_SURFACE_INSET, COLOR_HAIRLINE_STRONG);
        fallbackBtn.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));
        fallbackBtn.setOnClickListener(v -> setServerSheetVisible(true, true));
        cameraPermissionCard.addView(fallbackBtn);

        FrameLayout.LayoutParams permCardParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        permCardParams.setMargins(dp(20), 0, dp(20), 0);
        frame.addView(cameraPermissionCard, permCardParams);

        // Pairing handshake card shown briefly when Orb locks on
        pairingLockCard = new LinearLayout(this);
        pairingLockCard.setOrientation(LinearLayout.VERTICAL);
        pairingLockCard.setGravity(Gravity.CENTER);
        pairingLockCard.setPadding(dp(22), dp(18), dp(22), dp(18));
        pairingLockCard.setBackground(roundedBox(Color.argb(232, 18, 20, 26), Color.argb(120, 48, 209, 88), 22));
        pairingLockCard.setVisibility(View.GONE);

        pairingLockText = new TextView(this);
        pairingLockText.setText("Orb verified · connecting to host…");
        pairingLockText.setTextColor(COLOR_LABEL);
        pairingLockText.setTextSize(15);
        pairingLockText.setTypeface(null, android.graphics.Typeface.BOLD);
        pairingLockText.setGravity(Gravity.CENTER);
        pairingLockCard.addView(pairingLockText);

        FrameLayout.LayoutParams lockParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        lockParams.setMargins(dp(24), 0, dp(24), 0);
        frame.addView(pairingLockCard, lockParams);

        // Bottom camera controls bar
        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setGravity(Gravity.CENTER_HORIZONTAL);
        bottomBar.setPadding(dp(18), dp(12), dp(18), dp(24));

        scannerHintText = new TextView(this);
        scannerHintText.setText("Point at the host’s swirling Orb");
        scannerHintText.setTextColor(COLOR_LABEL);
        scannerHintText.setTextSize(13);
        scannerHintText.setGravity(Gravity.CENTER);
        scannerHintText.setPadding(dp(16), dp(9), dp(16), dp(9));
        scannerHintText.setBackground(roundedBox(Color.argb(205, 18, 20, 26), COLOR_HAIRLINE_STRONG, 999));
        bottomBar.addView(scannerHintText);

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowParams.setMargins(0, dp(12), 0, 0);
        actionRow.setLayoutParams(rowParams);

        torchBtn = pillButton("Flashlight", COLOR_SURFACE, COLOR_HAIRLINE_STRONG);
        LinearLayout.LayoutParams torchParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(44));
        torchParams.setMargins(0, 0, dp(10), 0);
        torchBtn.setLayoutParams(torchParams);
        torchBtn.setOnClickListener(v -> toggleTorch());
        actionRow.addView(torchBtn);

        manualEntryBtn = pillButton("Enter Address", COLOR_SURFACE, COLOR_HAIRLINE_STRONG);
        manualEntryBtn.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)));
        manualEntryBtn.setOnClickListener(v -> setServerSheetVisible(true, true));
        actionRow.addView(manualEntryBtn);

        bottomBar.addView(actionRow);

        frame.addView(bottomBar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM));

        return frame;
    }

    private LinearLayout buildServerSheet() {
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(18), dp(16), dp(18), dp(16));
        sheet.setBackground(roundedBox(COLOR_GLASS_SHEET, COLOR_HAIRLINE_STRONG, 24));
        sheet.setElevation(dp(14));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView label = new TextView(this);
        label.setText("Host & Background Play");
        label.setTextColor(COLOR_LABEL);
        label.setTextSize(16);
        label.setTypeface(null, android.graphics.Typeface.BOLD);
        label.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        topRow.addView(label);

        Button closeBtn = pillButton("Done", COLOR_SURFACE_INSET, COLOR_HAIRLINE_STRONG);
        closeBtn.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)));
        closeBtn.setOnClickListener(v -> setServerSheetVisible(false, true));
        topRow.addView(closeBtn);
        sheet.addView(topRow);

        serverInput = new EditText(this);
        serverInput.setSingleLine(true);
        serverInput.setHint("http://192.168.1.10:3000");
        serverInput.setHintTextColor(Color.argb(120, 235, 235, 245));
        serverInput.setTextColor(COLOR_LABEL);
        serverInput.setPadding(dp(14), dp(10), dp(14), dp(10));
        serverInput.setBackground(roundedBox(COLOR_SURFACE_INSET, COLOR_HAIRLINE, 14));
        serverInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        serverInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        serverInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                connect(serverInput.getText().toString(), null);
                return true;
            }
            return false;
        });
        LinearLayout.LayoutParams inputParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46));
        inputParams.setMargins(0, dp(12), 0, dp(10));
        sheet.addView(serverInput, inputParams);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);

        Button connectButton = pillButton("Connect", COLOR_BLUE, Color.TRANSPARENT);
        LinearLayout.LayoutParams connectParams = new LinearLayout.LayoutParams(0, dp(44), 1f);
        connectParams.setMargins(0, 0, dp(8), 0);
        connectButton.setLayoutParams(connectParams);
        connectButton.setOnClickListener(view -> connect(serverInput.getText().toString(), null));
        actions.addView(connectButton);

        Button disconnectButton = pillButton(
                "Disconnect",
                Color.argb(34, 255, 69, 58),
                Color.argb(90, 255, 69, 58));
        disconnectButton.setTextColor(Color.rgb(255, 105, 97));
        disconnectButton.setLayoutParams(new LinearLayout.LayoutParams(0, dp(44), 1f));
        disconnectButton.setOnClickListener(view -> disconnect("Disconnected."));
        actions.addView(disconnectButton);
        sheet.addView(actions);

        batteryOptSheetBtn = pillButton("Allow Background Play (Screen Off)", COLOR_SURFACE_INSET, COLOR_AMBER);
        LinearLayout.LayoutParams batParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        batParams.setMargins(0, dp(10), 0, 0);
        batteryOptSheetBtn.setLayoutParams(batParams);
        batteryOptSheetBtn.setOnClickListener(v -> requestBackgroundPermission());
        sheet.addView(batteryOptSheetBtn);

        sheetStatusText = new TextView(this);
        sheetStatusText.setText("Enter the host LAN URL or point the camera at the host Orb.");
        sheetStatusText.setTextColor(COLOR_LABEL_SECONDARY);
        sheetStatusText.setTextSize(12);
        sheetStatusText.setPadding(0, dp(10), 0, 0);
        sheet.addView(sheetStatusText);

        return sheet;
    }

    private LinearLayout buildOnboardingStage() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setBackgroundColor(COLOR_BG);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout centerWrap = new LinearLayout(this);
        centerWrap.setOrientation(LinearLayout.VERTICAL);
        centerWrap.setGravity(Gravity.CENTER);
        centerWrap.setPadding(dp(20), dp(24), dp(20), dp(20));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(22), dp(24), dp(22), dp(22));
        card.setBackground(roundedBox(COLOR_SURFACE, COLOR_HAIRLINE_STRONG, 26));

        onboardStepLabel = new TextView(this);
        onboardStepLabel.setTextColor(COLOR_BLUE);
        onboardStepLabel.setTextSize(13);
        onboardStepLabel.setTypeface(null, android.graphics.Typeface.BOLD);
        card.addView(onboardStepLabel);

        onboardTitleText = new TextView(this);
        onboardTitleText.setTextColor(COLOR_LABEL);
        onboardTitleText.setTextSize(23);
        onboardTitleText.setTypeface(null, android.graphics.Typeface.BOLD);
        onboardTitleText.setPadding(0, dp(6), 0, 0);
        card.addView(onboardTitleText);

        onboardBodyText = new TextView(this);
        onboardBodyText.setTextColor(COLOR_LABEL_SECONDARY);
        onboardBodyText.setTextSize(15);
        onboardBodyText.setLineSpacing(dp(4), 1f);
        onboardBodyText.setPadding(0, dp(10), 0, dp(18));
        card.addView(onboardBodyText);

        onboardActionBtn = pillButton("Allow Camera Access", COLOR_SURFACE_INSET, COLOR_BLUE);
        LinearLayout.LayoutParams actParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46));
        actParams.setMargins(0, 0, 0, dp(4));
        onboardActionBtn.setLayoutParams(actParams);
        card.addView(onboardActionBtn);

        centerWrap.addView(card, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        scroll.addView(centerWrap);
        container.addView(scroll);

        LinearLayout navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.HORIZONTAL);
        navBar.setGravity(Gravity.CENTER_VERTICAL);
        navBar.setPadding(dp(20), dp(12), dp(20), dp(20));

        onboardBackBtn = pillButton("Skip", COLOR_SURFACE, COLOR_HAIRLINE_STRONG);
        onboardBackBtn.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(46)));
        onboardBackBtn.setOnClickListener(v -> {
            if (onboardStep <= 1) finishOnboarding();
            else {
                onboardStep -= 1;
                refreshOnboardingStepUi();
            }
        });
        navBar.addView(onboardBackBtn);

        navBar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        onboardNextBtn = pillButton("Continue", COLOR_BLUE, Color.TRANSPARENT);
        onboardNextBtn.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(46)));
        onboardNextBtn.setPadding(dp(22), dp(8), dp(22), dp(8));
        onboardNextBtn.setOnClickListener(v -> {
            if (onboardStep < 3) {
                onboardStep += 1;
                refreshOnboardingStepUi();
            } else {
                finishOnboarding();
            }
        });
        navBar.addView(onboardNextBtn);

        container.addView(navBar);
        return container;
    }

    private LinearLayout buildHelpSheet() {
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(18), dp(16), dp(18), dp(16));
        sheet.setBackground(roundedBox(COLOR_GLASS_SHEET, COLOR_HAIRLINE_STRONG, 24));
        sheet.setElevation(dp(14));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView label = new TextView(this);
        label.setText("Android Help");
        label.setTextColor(COLOR_LABEL);
        label.setTextSize(17);
        label.setTypeface(null, android.graphics.Typeface.BOLD);
        label.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        topRow.addView(label);

        Button closeBtn = pillButton("Done", COLOR_SURFACE_INSET, COLOR_HAIRLINE_STRONG);
        closeBtn.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)));
        closeBtn.setOnClickListener(v -> setHelpSheetVisible(false, true));
        topRow.addView(closeBtn);
        sheet.addView(topRow);

        ScrollView scroll = new ScrollView(this);
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        scrollParams.setMargins(0, dp(10), 0, dp(10));
        scroll.setLayoutParams(scrollParams);

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setBackground(roundedBox(COLOR_SURFACE_INSET, COLOR_HAIRLINE, 16));

        addHelpRow(list, "Optical Orb Camera Pairing",
                "Hold your phone steady 25–50 cm from the computer's Orb and minimize screen glare. If your phone runs at 30fps, toggle 30fps Camera Assist on the host Orb modal.",
                false);
        addHelpRow(list, "Screen-Off Audio Playback",
                "Allow unrestricted background battery use so Android keeps low-latency audio playing when your screen locks or when switching apps.",
                true);
        addHelpRow(list, "Wi-Fi & Manual Address",
                "Keep your phone and Linux or Windows host on the same Wi-Fi network without VPNs or guest isolation. Tap Address or Settings anytime to join via LAN URL.",
                true);

        scroll.addView(list);
        sheet.addView(scroll);

        helpBatteryBtn = pillButton("Allow Background Play (Screen Off)", COLOR_SURFACE_INSET, COLOR_AMBER);
        LinearLayout.LayoutParams batParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42));
        batParams.setMargins(0, 0, 0, dp(10));
        helpBatteryBtn.setLayoutParams(batParams);
        helpBatteryBtn.setOnClickListener(v -> requestBackgroundPermission());
        sheet.addView(helpBatteryBtn);

        Button replayBtn = pillButton("Replay Setup Walkthrough", COLOR_SURFACE, COLOR_HAIRLINE_STRONG);
        replayBtn.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        replayBtn.setOnClickListener(v -> {
            setHelpSheetVisible(false, false);
            showOnboardingStage(1);
        });
        sheet.addView(replayBtn);

        return sheet;
    }

    private void addHelpRow(LinearLayout parent, String title, String body, boolean dividerTop) {
        if (dividerTop) {
            View divider = new View(this);
            divider.setBackgroundColor(COLOR_HAIRLINE);
            parent.addView(divider, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1));
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(14), dp(11), dp(14), dp(11));

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(COLOR_LABEL);
        t.setTextSize(13.5f);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        row.addView(t);

        TextView b = new TextView(this);
        b.setText(body);
        b.setTextColor(COLOR_LABEL_SECONDARY);
        b.setTextSize(12.5f);
        b.setLineSpacing(dp(2), 1f);
        b.setPadding(0, dp(3), 0, 0);
        row.addView(b);

        parent.addView(row);
    }

    private void showOnboardingStage(int step) {
        isOnboardingActive = true;
        onboardStep = Math.max(1, Math.min(3, step));
        closeCamera();
        setServerSheetVisible(false, false);
        setHelpSheetVisible(false, false);
        scannerStage.setVisibility(View.GONE);
        listenerView.setVisibility(View.GONE);
        onboardingStage.setVisibility(View.VISIBLE);
        headerHelpBtn.setVisibility(View.GONE);
        refreshOnboardingStepUi();
    }

    private void refreshOnboardingStepUi() {
        if (onboardingStage == null || onboardingStage.getVisibility() != View.VISIBLE) return;
        onboardStepLabel.setText("Step " + onboardStep + " of 3");
        onboardBackBtn.setText(onboardStep <= 1 ? "Skip" : "Back");
        onboardNextBtn.setText(onboardStep >= 3 ? (isWebSessionActive ? "Back to Player" : "Start Scanning") : "Continue");

        if (onboardStep == 1) {
            onboardTitleText.setText("Pair via Host Orb");
            onboardBodyText.setText("Point your camera at the swirling Orb on your Linux or Windows computer—no typing local addresses or static QR codes.");
            boolean camGranted = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
            onboardActionBtn.setVisibility(View.VISIBLE);
            onboardActionBtn.setText(camGranted ? "Camera Permission: Ready ✓" : "Allow Camera Access");
            onboardActionBtn.setEnabled(!camGranted);
            onboardActionBtn.setBackground(roundedBox(
                    camGranted ? Color.argb(42, 48, 209, 88) : COLOR_SURFACE_INSET,
                    camGranted ? COLOR_GREEN : COLOR_BLUE,
                    999));
            onboardActionBtn.setOnClickListener(v ->
                    requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA));
        } else if (onboardStep == 2) {
            onboardTitleText.setText("Play With Screen Off");
            onboardBodyText.setText("Exempt SoundBeam from Android battery sleep so low-latency audio keeps playing uninterrupted when your screen locks.");
            boolean bgGranted = isBatteryOptimizationIgnored();
            onboardActionBtn.setVisibility(View.VISIBLE);
            onboardActionBtn.setText(bgGranted ? "Background Play: Active ✓" : "Allow Background Play");
            onboardActionBtn.setEnabled(true);
            onboardActionBtn.setBackground(roundedBox(
                    bgGranted ? Color.argb(42, 48, 209, 88) : Color.argb(42, 255, 159, 10),
                    bgGranted ? COLOR_GREEN : COLOR_AMBER,
                    999));
            onboardActionBtn.setOnClickListener(v -> requestBackgroundPermission());
        } else {
            onboardTitleText.setText("Personal Sound Tuning");
            onboardBodyText.setText("Once connected, adjust volume, ping your host, and pick Cinema IMAX, Crystal Voice, Deep Bass, or Night Mode independently on this phone.");
            onboardActionBtn.setVisibility(View.GONE);
        }
    }

    private void finishOnboarding() {
        getSharedPreferences(PREFERENCES, MODE_PRIVATE)
                .edit()
                .putBoolean(ANDROID_ONBOARDED_KEY, true)
                .apply();
        isOnboardingActive = false;
        onboardingStage.setVisibility(View.GONE);
        headerHelpBtn.setVisibility(View.VISIBLE);
        if (isWebSessionActive) {
            listenerView.setVisibility(View.VISIBLE);
        } else {
            showScannerStage(null);
        }
    }

    private void showScannerStage(String notice) {
        isOnboardingActive = false;
        isWebSessionActive = false;
        isConnecting = false;
        scannerLocked = false;
        onboardingStage.setVisibility(View.GONE);
        listenerView.setVisibility(View.GONE);
        pairingLockCard.setVisibility(View.GONE);
        scannerStage.setVisibility(View.VISIBLE);
        reticleView.reset();
        setHeaderState("", COLOR_LABEL_SECONDARY);
        headerHelpBtn.setVisibility(View.VISIBLE);
        headerActionBtn.setText("Address");
        refreshBatteryOptimizationUi();
        if (notice != null && !notice.trim().isEmpty()) {
            scannerHintText.setText(notice.trim());
        } else {
            scannerHintText.setText("Point at the host’s swirling Orb");
        }
        startBackgroundThread();
        ensureCameraOrPrompt(false);
    }

    private void ensureCameraOrPrompt(boolean requestIfMissing) {
        if (isOnboardingActive || isWebSessionActive || isConnecting || scannerLocked) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermissionCard.setVisibility(View.VISIBLE);
            torchBtn.setVisibility(View.GONE);
            if (requestIfMissing) {
                requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            }
            return;
        }
        cameraPermissionCard.setVisibility(View.GONE);
        torchBtn.setVisibility(View.VISIBLE);
        if (previewView.isAvailable()) {
            openCamera(previewView.getWidth(), previewView.getHeight());
        } else {
            previewView.setSurfaceTextureListener(surfaceListener);
        }
    }

    private void setHeaderState(String label, int color) {
        if (headerStateText == null) return;
        if (label == null || label.isEmpty()) {
            headerStateText.setVisibility(View.GONE);
            headerStateText.setText("");
            return;
        }
        int bg = Color.argb(36, Color.red(color), Color.green(color), Color.blue(color));
        int border = Color.argb(96, Color.red(color), Color.green(color), Color.blue(color));
        headerStateText.setVisibility(View.VISIBLE);
        headerStateText.setText(label);
        headerStateText.setTextColor(color);
        headerStateText.setBackground(roundedBox(bg, border, 999));
    }

    private void performNativeHaptic(String kind) {
        View target = rootLayout != null ? rootLayout : getWindow().getDecorView();
        if (target == null) return;
        if ("confirm".equals(kind)) {
            int code = Build.VERSION.SDK_INT >= 30
                    ? HapticFeedbackConstants.CONFIRM
                    : HapticFeedbackConstants.LONG_PRESS;
            target.performHapticFeedback(code);
        } else if ("ping".equals(kind)) {
            target.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        } else {
            target.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        }
    }

    private void setServerSheetVisible(boolean visible, boolean animate) {
        if (visible) {
            setHelpSheetVisible(false, false);
            refreshBatteryOptimizationUi();
            serverSheet.setVisibility(View.VISIBLE);
            if (animate) {
                serverSheet.setAlpha(0f);
                serverSheet.setTranslationY(dp(24));
                serverSheet.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(240)
                        .setInterpolator(new OvershootInterpolator(0.85f))
                        .start();
            }
        } else {
            if (animate && serverSheet.getVisibility() == View.VISIBLE) {
                serverSheet.animate()
                        .alpha(0f)
                        .translationY(dp(18))
                        .setDuration(150)
                    .withEndAction(() -> serverSheet.setVisibility(View.GONE))
                    .start();
            } else {
                serverSheet.setVisibility(View.GONE);
            }
        }
    }

    private void setHelpSheetVisible(boolean visible, boolean animate) {
        if (helpSheet == null) return;
        if (visible) {
            setServerSheetVisible(false, false);
            refreshBatteryOptimizationUi();
            helpSheet.setVisibility(View.VISIBLE);
            if (animate) {
                helpSheet.setAlpha(0f);
                helpSheet.setTranslationY(dp(24));
                helpSheet.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(240)
                        .setInterpolator(new OvershootInterpolator(0.85f))
                        .start();
            }
        } else {
            if (animate && helpSheet.getVisibility() == View.VISIBLE) {
                helpSheet.animate()
                        .alpha(0f)
                        .translationY(dp(18))
                        .setDuration(150)
                        .withEndAction(() -> helpSheet.setVisibility(View.GONE))
                        .start();
            } else {
                helpSheet.setVisibility(View.GONE);
            }
        }
    }

    private final TextureView.SurfaceTextureListener surfaceListener = new TextureView.SurfaceTextureListener() {
        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
            if (!isWebSessionActive && !isConnecting && !scannerLocked) {
                openCamera(width, height);
            }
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
        bgThread = new HandlerThread("OrbMainCameraBg");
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
        if (cameraManager == null) throw new CameraAccessException(CameraAccessException.CAMERA_ERROR);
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
            Size[] yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888);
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
        if (cameraDevice != null || isWebSessionActive || isConnecting || scannerLocked) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        try {
            selectCameraCharacteristics();
            configureTransform(viewW, viewH);

            imageReader = ImageReader.newInstance(
                    yuvSize.getWidth(), yuvSize.getHeight(),
                    ImageFormat.YUV_420_888, 3);
            imageReader.setOnImageAvailableListener(onImageAvailable, bgHandler);

            cameraManager.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    cameraDevice = camera;
                    if (isWebSessionActive || scannerLocked) {
                        closeCamera();
                        return;
                    }
                    startPreviewSession();
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    camera.close();
                    if (cameraDevice == camera) cameraDevice = null;
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    camera.close();
                    if (cameraDevice == camera) cameraDevice = null;
                    uiHandler.post(() -> {
                        if (!isWebSessionActive) {
                            scannerHintText.setText("Camera unavailable — enter host address below.");
                        }
                    });
                }
            }, bgHandler);
        } catch (CameraAccessException | SecurityException e) {
            scannerHintText.setText("Camera unavailable — enter host address below.");
        }
    }

    private void startPreviewSession() {
        try {
            SurfaceTexture texture = previewView.getSurfaceTexture();
            if (texture == null || cameraDevice == null || imageReader == null) return;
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
                            uiHandler.post(() -> scannerHintText.setText(
                                    "Could not start high-speed viewfinder — try Enter Address."));
                        }
                    }, bgHandler);
        } catch (CameraAccessException ignored) {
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
        torchBtn.setText(torchOn ? "Flashlight On" : "Flashlight");
        torchBtn.setBackground(roundedBox(
                torchOn ? Color.argb(65, 10, 132, 255) : COLOR_SURFACE,
                torchOn ? COLOR_BLUE : COLOR_HAIRLINE_STRONG,
                999));
        applyCaptureSettings();
    }

    private void closeCamera() {
        if (captureSession != null) {
            try { captureSession.close(); } catch (Exception ignored) {}
            captureSession = null;
        }
        if (cameraDevice != null) {
            try { cameraDevice.close(); } catch (Exception ignored) {}
            cameraDevice = null;
        }
        if (imageReader != null) {
            try { imageReader.close(); } catch (Exception ignored) {}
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
            if (scannerLocked || isWebSessionActive) return;
            processYuvFrame(image);
        } finally {
            image.close();
        }
    };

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
        if (scannerLocked) return;
        scannerLocked = true;
        uiHandler.post(() -> {
            torchOn = false;
            torchBtn.setText("Flashlight");
            closeCamera();
            reticleView.triggerLocked();
            performNativeHaptic("confirm");
            scannerHintText.setText("Orb verified · connecting…");
            pairingLockText.setText("Orb verified · connecting to host…");
            pairingLockCard.setVisibility(View.VISIBLE);
            pairingLockCard.setAlpha(0f);
            pairingLockCard.animate().alpha(1f).setDuration(180).start();
            uiHandler.postDelayed(() -> connect(decoded.serverUrl, decoded.oobToken), 260);
        });
    }

    private void ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
            }
        }
    }

    private boolean isBatteryOptimizationIgnored() {
        if (Build.VERSION.SDK_INT < 23) return true;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void requestBackgroundPermission() {
        ensureNotificationPermission();
        if (Build.VERSION.SDK_INT >= 23 && !isBatteryOptimizationIgnored()) {
            try {
                Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            }
        } else {
            Toast.makeText(this, "Background audio permission is already active.", Toast.LENGTH_SHORT).show();
        }
    }

    private void refreshBatteryOptimizationUi() {
        boolean ignored = isBatteryOptimizationIgnored();
        String label = ignored
                ? "Background Play: Active ✓"
                : "Allow Background Play (Screen Off)";
        int bg = ignored ? Color.argb(42, 48, 209, 88) : Color.argb(42, 255, 159, 10);
        int border = ignored ? COLOR_GREEN : COLOR_AMBER;
        if (batteryOptSheetBtn != null) {
            batteryOptSheetBtn.setText(label);
            batteryOptSheetBtn.setBackground(roundedBox(bg, border, 999));
        }
        if (helpBatteryBtn != null) {
            helpBatteryBtn.setText(label);
            helpBatteryBtn.setBackground(roundedBox(bg, border, 999));
        }
        if (headerActionBtn != null) {
            boolean warnSetting = isWebSessionActive && !ignored;
            headerActionBtn.setBackground(roundedBox(
                    COLOR_SURFACE,
                    warnSetting ? COLOR_AMBER : COLOR_HAIRLINE_STRONG,
                    999));
        }
    }

    private void startOrUpdateKeepAliveService(boolean streaming, String hostName) {
        Intent serviceIntent = new Intent(this, AudioKeepAliveService.class)
                .setAction(AudioKeepAliveService.ACTION_UPDATE)
                .putExtra(AudioKeepAliveService.EXTRA_STREAMING, streaming)
                .putExtra(AudioKeepAliveService.EXTRA_HOST_NAME, hostName);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(serviceIntent);
        } else {
            startService(serviceIntent);
        }
    }

    private void stopKeepAliveService() {
        stopService(new Intent(this, AudioKeepAliveService.class));
    }

    private void beginAppUpdate(String apkUrl, String expectedSha256) {
        Uri url = Uri.parse(apkUrl == null ? "" : apkUrl);
        String saved = getSharedPreferences(PREFERENCES, MODE_PRIVATE).getString(SERVER_KEY, "");
        Uri host = Uri.parse(saved);
        if (!("http".equals(url.getScheme()) || "https".equals(url.getScheme()))
                || url.getHost() == null || host.getHost() == null
                || !url.getHost().equalsIgnoreCase(host.getHost())
                || url.getPort() != host.getPort() || !"/download/android.apk".equals(url.getPath())
                || expectedSha256 == null || !expectedSha256.matches("(?i)[0-9a-f]{64}")) {
            Toast.makeText(this, "Update source could not be verified.", Toast.LENGTH_LONG).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(this, "Allow SoundBeam to install this update, then tap Update again.", Toast.LENGTH_LONG).show();
            listenerView.evaluateJavascript("window.soundbeamUpdateFailed && window.soundbeamUpdateFailed()", null);
            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName()));
            startActivity(settings);
            return;
        }
        Toast.makeText(this, "Downloading SoundBeam update…", Toast.LENGTH_SHORT).show();
        updateExecutor.execute(() -> downloadAndInstallUpdate(url, expectedSha256.toLowerCase(Locale.ROOT)));
    }

    private void downloadAndInstallUpdate(Uri apkUri, String expectedSha256) {
        int sessionId = -1;
        try {
            HttpURLConnection connection = (HttpURLConnection) new URL(apkUri.toString()).openConnection();
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(30000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/vnd.android.package-archive");
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) throw new IllegalStateException("Download failed (" + status + ")");
            long contentLength = connection.getContentLengthLong();
            PackageInstaller installer = getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(getPackageName());
            sessionId = installer.createSession(params);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (PackageInstaller.Session session = installer.openSession(sessionId);
                 InputStream input = connection.getInputStream();
                 OutputStream output = session.openWrite("soundbeam-update.apk", 0, contentLength)) {
                byte[] buffer = new byte[64 * 1024];
                long total = 0;
                int read;
                while ((read = input.read(buffer)) != -1) {
                    output.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    total += read;
                    if (contentLength > 0) {
                        int percent = (int) Math.min(99, (total * 100) / contentLength);
                        listenerView.post(() -> listenerView.evaluateJavascript(
                                "window.soundbeamUpdateProgress && window.soundbeamUpdateProgress(" + percent + ")", null));
                    }
                }
                session.fsync(output);
                StringBuilder hex = new StringBuilder(64);
                for (byte value : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", value));
                if (!expectedSha256.equals(hex.toString())) throw new SecurityException("APK checksum did not match.");
                listenerView.post(() -> listenerView.evaluateJavascript("window.soundbeamUpdateProgress && window.soundbeamUpdateProgress(100)", null));
                Intent callback = new Intent(this, UpdateInstallReceiver.class).setAction(UpdateInstallReceiver.ACTION_RESULT);
                PendingIntent resultIntent = PendingIntent.getBroadcast(this, 731, callback,
                        PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0));
                session.commit(resultIntent.getIntentSender());
            } finally {
                connection.disconnect();
            }
            runOnUiThread(() -> Toast.makeText(this, "Download verified. Confirm the Android install prompt.", Toast.LENGTH_LONG).show());
        } catch (Exception error) {
            if (sessionId >= 0) getPackageManager().getPackageInstaller().abandonSession(sessionId);
            runOnUiThread(() -> {
                Toast.makeText(this, "Update failed: " + error.getMessage(), Toast.LENGTH_LONG).show();
                if (listenerView != null) listenerView.evaluateJavascript(
                        "window.soundbeamUpdateFailed && window.soundbeamUpdateFailed()", null);
            });
        }
    }

    private void connect(String value, String oobToken) {
        String input = value == null ? "" : value.trim();
        if (input.isEmpty()) {
            Toast.makeText(this, "Enter the host server URL.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!input.contains("://")) input = "http://" + input;

        Uri parsed = Uri.parse(input);
        String scheme = parsed.getScheme();
        if (!("http".equals(scheme) || "https".equals(scheme)) || parsed.getHost() == null
                || parsed.getUserInfo() != null) {
            Toast.makeText(this, "Use a valid HTTP or HTTPS server URL.", Toast.LENGTH_SHORT).show();
            return;
        }

        ensureNotificationPermission();
        isConnecting = true;
        closeCamera();

        String origin = new Uri.Builder()
                .scheme(scheme)
                .encodedAuthority(parsed.getEncodedAuthority())
                .build()
                .toString();
        serverInput.setText(origin);
        getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit().putString(SERVER_KEY, origin).apply();

        Uri.Builder urlBuilder = Uri.parse(origin + "/join")
                .buildUpon()
                .appendQueryParameter("server", origin)
                .appendQueryParameter("autoJoin", "1")
                .appendQueryParameter("client", "android")
                .appendQueryParameter("device", deviceLabel());
        if (oobToken != null && !oobToken.trim().isEmpty()) {
            urlBuilder.appendQueryParameter("oobToken", oobToken.trim());
            urlBuilder.appendQueryParameter("pairing", "Orb Optical");
        }

        setHeaderState("Pairing…", COLOR_BLUE);
        sheetStatusText.setText("Connecting to " + origin + "…");
        setServerSheetVisible(false, true);
        listenerView.loadUrl(urlBuilder.build().toString());
    }

    private void disconnect(String reason) {
        stopKeepAliveService();
        getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit().remove(SERVER_KEY).apply();
        if (listenerView != null) {
            listenerView.stopLoading();
            listenerView.loadUrl("about:blank");
        }
        setServerSheetVisible(false, false);
        sheetStatusText.setText("Enter the host LAN URL or point the camera at the host Orb.");
        showScannerStage(reason);
    }

    private Button pillButton(String text, int bgColor, int strokeColor) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextColor(COLOR_LABEL);
        button.setAllCaps(false);
        button.setTextSize(13);
        button.setTypeface(null, android.graphics.Typeface.BOLD);
        button.setPadding(dp(14), dp(6), dp(14), dp(6));
        button.setBackground(roundedBox(bgColor, strokeColor, 999));
        button.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start();
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                v.animate().scaleX(1f).scaleY(1f).setDuration(200)
                        .setInterpolator(new OvershootInterpolator(1.1f)).start();
            }
            return false;
        });
        return button;
    }

    private GradientDrawable roundedBox(int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(dp(radiusDp));
        if (strokeColor != Color.TRANSPARENT) {
            gd.setStroke(dp(1), strokeColor);
        }
        return gd;
    }

    private String serverFromIntent(Intent intent) {
        Uri data = intent == null ? null : intent.getData();
        if (data == null) return null;
        String scheme = data.getScheme();
        if (!("soundbeam".equals(scheme) || "audiorelay".equals(scheme))
                || !"join".equals(data.getHost())) {
            return null;
        }
        return data.getQueryParameter("server");
    }

    private String deviceLabel() {
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        String manufacturer = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        if (model.isEmpty()) return "Android Phone";
        if (!manufacturer.isEmpty() && !model.toLowerCase(Locale.ROOT).startsWith(manufacturer.toLowerCase(Locale.ROOT))) {
            return manufacturer + " " + model;
        }
        return model;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    public void onBackPressed() {
        if (helpSheet != null && helpSheet.getVisibility() == View.VISIBLE) {
            setHelpSheetVisible(false, true);
            return;
        }
        if (serverSheet != null && serverSheet.getVisibility() == View.VISIBLE) {
            setServerSheetVisible(false, true);
            return;
        }
        if (onboardingStage != null && onboardingStage.getVisibility() == View.VISIBLE && onboardStep > 1) {
            onboardStep -= 1;
            refreshOnboardingStepUi();
            return;
        }
        if (listenerView != null && listenerView.getVisibility() == View.VISIBLE && listenerView.canGoBack()) {
            listenerView.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        try {
            unregisterReceiver(disconnectReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        closeCamera();
        stopBackgroundThread();
        stopKeepAliveService();
        updateExecutor.shutdownNow();
        if (listenerView != null) {
            listenerView.destroy();
        }
        super.onDestroy();
    }

    /**
     * Circular Apple-inspired viewfinder reticle with chrominance energy halo and
     * synchronized emerald lock-on confirmation wave.
     */
    private static final class InlineOrbReticleView extends View {
        private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint clearPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint wavePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        private long lastDrawMs = System.currentTimeMillis();
        private float phase = 0f;
        private volatile float opticalEnergy = 0f;
        private float smoothEnergy = 0f;
        private volatile boolean locked = false;
        private long lockedAtMs = 0L;

        InlineOrbReticleView(Context context) {
            super(context);
            setLayerType(LAYER_TYPE_SOFTWARE, null);
            maskPaint.setColor(Color.argb(182, 6, 7, 10));
            clearPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
            ringPaint.setStyle(Paint.Style.STROKE);
            glowPaint.setStyle(Paint.Style.STROKE);
            wavePaint.setStyle(Paint.Style.STROKE);
        }

        void setOpticalEnergy(float energy) {
            opticalEnergy = Math.max(0f, Math.min(1f, energy));
        }

        void triggerLocked() {
            locked = true;
            lockedAtMs = System.currentTimeMillis();
            opticalEnergy = 1f;
            postInvalidateOnAnimation();
        }

        void reset() {
            locked = false;
            lockedAtMs = 0L;
            opticalEnergy = 0f;
            smoothEnergy = 0f;
            postInvalidateOnAnimation();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            long now = System.currentTimeMillis();
            float dt = Math.min(0.05f, Math.max(0.001f, (now - lastDrawMs) / 1000f));
            lastDrawMs = now;
            phase += dt * (locked ? 5.2f : 2.1f);
            smoothEnergy += (opticalEnergy - smoothEnergy) * Math.min(1f, dt * 8f);

            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            float baseRadius = Math.min(w, h) * 0.34f;
            float breath = (float) Math.sin(phase) * (baseRadius * 0.022f);
            float radius = baseRadius + breath + (smoothEnergy * baseRadius * 0.03f);
            float cx = w * 0.5f;
            float cy = h * 0.45f;

            canvas.drawRect(0, 0, w, h, maskPaint);
            canvas.drawCircle(cx, cy, radius, clearPaint);

            float haloR = radius + baseRadius * (0.055f + smoothEnergy * 0.045f);
            int glowColor = locked
                    ? Color.argb(215, 48, 209, 88)
                    : Color.argb((int) (80 + smoothEnergy * 145), 10, 132, 255);
            glowPaint.setColor(glowColor);
            glowPaint.setStrokeWidth(5f + smoothEnergy * 7f);
            canvas.drawCircle(cx, cy, haloR, glowPaint);

            int[] colors = locked
                    ? new int[]{Color.rgb(48, 209, 88), Color.rgb(56, 204, 255), Color.rgb(48, 209, 88)}
                    : new int[]{Color.rgb(10, 132, 255), Color.rgb(56, 204, 255), Color.rgb(130, 150, 255), Color.rgb(10, 132, 255)};
            SweepGradient sweep = new SweepGradient(cx, cy, colors, null);
            Matrix m = new Matrix();
            m.setRotate((phase * 44f) % 360f, cx, cy);
            sweep.setLocalMatrix(m);
            ringPaint.setShader(sweep);
            ringPaint.setStrokeWidth(locked ? 9f : 5.5f + smoothEnergy * 3.5f);
            canvas.drawCircle(cx, cy, radius, ringPaint);

            if (locked && lockedAtMs > 0) {
                float wt = Math.min(1f, (now - lockedAtMs) / 720f);
                if (wt < 1f) {
                    float ease = 1f - (1f - wt) * (1f - wt) * (1f - wt);
                    float maxDist = (float) Math.hypot(w, h) * 0.72f;
                    float wr = radius + ease * (maxDist - radius);
                    wavePaint.setColor(Color.argb((int) ((1f - wt) * 190), 48, 209, 88));
                    wavePaint.setStrokeWidth(Math.max(2f, 8f * (1f - wt)));
                    canvas.drawCircle(cx, cy, wr, wavePaint);
                }
            }

            postInvalidateOnAnimation();
        }
    }
}
