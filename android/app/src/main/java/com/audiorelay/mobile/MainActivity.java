package com.audiorelay.mobile;

import android.Manifest;
import android.animation.ObjectAnimator;
import android.animation.PropertyValuesHolder;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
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
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final String PREFERENCES = "soundbeam";
    private static final String LEGACY_PREFERENCES = "audio-relay";
    private static final String SERVER_KEY = "server";
    private static final String ONBOARDED_KEY = "onboarded_v5";
    private static final int REQ_NOTIFICATIONS = 401;
    private static final int REQ_ORB_SCAN = 601;

    private static final int COLOR_BG = Color.rgb(4, 6, 13);
    private static final int COLOR_GLASS = Color.argb(210, 18, 25, 45);
    private static final int COLOR_GLASS_ELEVATED = Color.argb(225, 28, 38, 66);
    private static final int COLOR_GLASS_DOCK = Color.argb(230, 14, 19, 36);
    private static final int COLOR_GLASS_STROKE = Color.argb(56, 255, 255, 255);
    private static final int COLOR_ACCENT = Color.rgb(124, 92, 255);
    private static final int COLOR_CYAN = Color.rgb(56, 189, 248);
    private static final int COLOR_LIVE = Color.rgb(34, 197, 94);
    private static final int COLOR_WARN = Color.rgb(245, 158, 11);
    private static final int COLOR_MUTED = Color.argb(180, 226, 232, 240);

    private FrameLayout rootContainer;
    private LinearLayout mainScreen;
    private ScrollView onboardingScreen;

    private FrameLayout stageContainer;
    private ScrollView emptyStateCard;
    private LinearLayout serverSheet;
    private EditText serverInput;
    private TextView statusText;
    private TextView emptyStatusText;
    private View statusDot;
    private TextView statusBadge;
    private WebView listenerView;
    private ObjectAnimator dotPulseAnimator;

    private Button batteryOptSheetBtn;
    private Button navScanBtn;
    private Button navServerBtn;
    private Button navGuideBtn;

    private TextView onboardStepPill;
    private TextView onboardTitle;
    private TextView onboardBody;
    private TextView onboardTipCard;
    private View[] stepPips = new View[3];
    private Button onboardBackBtn;
    private Button onboardBgBtn;
    private Button onboardScanBtn;
    private Button onboardNextBtn;
    private int onboardStep = 0;
    private final ExecutorService updateExecutor = Executors.newSingleThreadExecutor();

    private final BroadcastReceiver disconnectReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            runOnUiThread(() -> disconnect());
        }
    };

    private final class SoundBeamJsBridge {
        @JavascriptInterface
        public void onStreamState(boolean connected, boolean streaming, String hostName) {
            runOnUiThread(() -> {
                if (!connected) {
                    stopKeepAliveService();
                    setConnectionVisual("idle", "Idle");
                    return;
                }
                startOrUpdateKeepAliveService(streaming, hostName);
                setConnectionVisual("connected", streaming ? "Streaming" : "Linked");
            });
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
                    "window.soundbeamUpdateProgress && window.soundbeamUpdateProgress(" + Math.max(0, Math.min(100, percent)) + ")", null));
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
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

        if (intentServer != null && !intentServer.isEmpty()) {
            prefs.edit().putBoolean(ONBOARDED_KEY, true).apply();
            showMainScreen(false);
            connect(intentServer, null);
        } else {
            prefs.edit().putBoolean(ONBOARDED_KEY, true).apply();
            showMainScreen(false);
            if (!savedServer.isEmpty()) connect(savedServer, null);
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
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String server = serverFromIntent(intent);
        if (server == null) return;
        getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit().putBoolean(ONBOARDED_KEY, true).apply();
        serverInput.setText(server);
        showMainScreen(false);
        connect(server, null);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_ORB_SCAN) {
            if (resultCode != RESULT_OK || data == null) {
                return;
            }
            String serverUrl = data.getStringExtra(OrbScannerActivity.EXTRA_SERVER_URL);
            String oobToken = data.getStringExtra(OrbScannerActivity.EXTRA_OOB_TOKEN);
            if (serverUrl == null || serverUrl.trim().isEmpty()) {
                Toast.makeText(this, "Could not decode host orb.", Toast.LENGTH_LONG).show();
                return;
            }
            getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit().putBoolean(ONBOARDED_KEY, true).apply();
            serverInput.setText(serverUrl.trim());
            showMainScreen(true);
            connect(serverUrl.trim(), oobToken);
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private void startOrbScanner() {
        Intent intent = new Intent(this, OrbScannerActivity.class);
        startActivityForResult(intent, REQ_ORB_SCAN);
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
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
                ? "Background Audio: Unrestricted ✓"
                : "Allow Background Play (Screen Off)";
        int bg = ignored ? Color.argb(48, 34, 197, 94) : Color.argb(48, 245, 158, 11);
        int border = ignored ? COLOR_LIVE : COLOR_WARN;
        if (batteryOptSheetBtn != null) {
            batteryOptSheetBtn.setText(label);
            batteryOptSheetBtn.setBackground(roundedBox(bg, border, 999));
        }
        if (onboardBgBtn != null) {
            onboardBgBtn.setText(label);
            onboardBgBtn.setBackground(roundedBox(bg, border, 999));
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
                || url.getHost() == null || !url.getHost().equalsIgnoreCase(host.getHost())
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
            Toast.makeText(this, "Download verified. Confirm the Android install prompt.", Toast.LENGTH_LONG).show();
        } catch (Exception error) {
            if (sessionId >= 0) getPackageManager().getPackageInstaller().abandonSession(sessionId);
            runOnUiThread(() -> {
                Toast.makeText(this, "Update failed: " + error.getMessage(), Toast.LENGTH_LONG).show();
                if (listenerView != null) listenerView.evaluateJavascript(
                        "window.soundbeamUpdateFailed && window.soundbeamUpdateFailed()", null);
            });
        }
    }

    private void buildInterface() {
        rootContainer = new FrameLayout(this);
        rootContainer.setBackgroundColor(COLOR_BG);

        mainScreen = buildMainScreen();
        onboardingScreen = buildOnboardingScreen();
        onboardingScreen.setVisibility(View.GONE);

        rootContainer.addView(mainScreen, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        rootContainer.addView(onboardingScreen, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        setContentView(rootContainer);
    }

    private LinearLayout buildMainScreen() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BG);

        // Clean Liquid Glass top bar (title + status pill only)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(12), dp(16), dp(10));

        TextView title = new TextView(this);
        title.setText("SoundBeam");
        title.setTextColor(Color.WHITE);
        title.setTextSize(21);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        title.setOnLongClickListener(v -> {
            setServerSheetVisible(serverSheet.getVisibility() != View.VISIBLE, true);
            return true;
        });
        header.addView(title);

        LinearLayout statusPill = new LinearLayout(this);
        statusPill.setOrientation(LinearLayout.HORIZONTAL);
        statusPill.setGravity(Gravity.CENTER_VERTICAL);
        statusPill.setPadding(dp(12), dp(6), dp(12), dp(6));
        statusPill.setBackground(roundedBox(COLOR_GLASS, COLOR_GLASS_STROKE, 999));

        statusDot = new View(this);
        statusDot.setBackground(circleDrawable(COLOR_MUTED));
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotParams.setMargins(0, 0, dp(7), 0);
        statusPill.addView(statusDot, dotParams);

        statusBadge = new TextView(this);
        statusBadge.setText("Idle");
        statusBadge.setTextColor(COLOR_MUTED);
        statusBadge.setTextSize(12);
        statusBadge.setTypeface(null, android.graphics.Typeface.BOLD);
        statusPill.addView(statusBadge);
        header.addView(statusPill);
        root.addView(header);

        // Center stage
        stageContainer = new FrameLayout(this);
        stageContainer.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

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
                setConnectionVisual("connected", "Linked");
                statusText.setText("Connected to laptop.");
                emptyStateCard.setVisibility(View.GONE);
                listenerView.setVisibility(View.VISIBLE);
                listenerView.setAlpha(0f);
                listenerView.animate().alpha(1f).setDuration(240).start();
                setServerSheetVisible(false, true);
            }

            @Override
            public void onReceivedError(
                    WebView view,
                    WebResourceRequest request,
                    WebResourceError error) {
                if (request.isForMainFrame()) {
                    stopKeepAliveService();
                    setConnectionVisual("error", "Unreachable");
                    statusText.setText("Cannot reach the saved host. Check that both devices are on Wi-Fi, then scan a new Orb.");
                    if (emptyStatusText != null) {
                        emptyStatusText.setText("Could not reach the desktop. Check the Wi-Fi connection and scan a new Orb.");
                        emptyStatusText.setVisibility(View.VISIBLE);
                    }
                    listenerView.setVisibility(View.GONE);
                    emptyStateCard.setVisibility(View.VISIBLE);
                    setServerSheetVisible(false, true);
                }
            }
        });
        stageContainer.addView(listenerView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        emptyStateCard = buildEmptyStateCard();
        stageContainer.addView(emptyStateCard, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        serverSheet = buildServerSheet();
        serverSheet.setVisibility(View.GONE);
        FrameLayout.LayoutParams sheetParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        sheetParams.setMargins(dp(12), dp(12), dp(12), dp(12));
        stageContainer.addView(serverSheet, sheetParams);

        root.addView(stageContainer);

        // Keep the disconnected action simple. Advanced server recovery is available from a long-press on the title.
        LinearLayout dockWrap = new LinearLayout(this);
        dockWrap.setOrientation(LinearLayout.HORIZONTAL);
        dockWrap.setGravity(Gravity.CENTER_VERTICAL);
        dockWrap.setPadding(dp(10), dp(8), dp(10), dp(10));
        dockWrap.setBackground(roundedBox(COLOR_GLASS_DOCK, COLOR_GLASS_STROKE, 26));
        LinearLayout.LayoutParams dockParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dockParams.setMargins(dp(12), dp(4), dp(12), dp(12));
        dockWrap.setLayoutParams(dockParams);

        navScanBtn = pillButton("Scan Orb", COLOR_ACCENT, Color.argb(90, 255, 255, 255));
        LinearLayout.LayoutParams scanParams = new LinearLayout.LayoutParams(0, dp(44), 1.25f);
        scanParams.setMargins(0, 0, dp(8), 0);
        navScanBtn.setLayoutParams(scanParams);
        navScanBtn.setOnClickListener(v -> startOrbScanner());
        dockWrap.addView(navScanBtn);

        root.addView(dockWrap);
        return root;
    }

    private ScrollView buildEmptyStateCard() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setGravity(Gravity.CENTER);
        container.setPadding(dp(18), dp(16), dp(18), dp(16));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(22), dp(24), dp(22), dp(22));
        card.setBackground(roundedBox(COLOR_GLASS, COLOR_GLASS_STROKE, 28));

        TextView heading = new TextView(this);
        heading.setText("Connect your phone");
        heading.setTextColor(Color.WHITE);
        heading.setTextSize(22);
        heading.setGravity(Gravity.CENTER);
        heading.setTypeface(null, android.graphics.Typeface.BOLD);
        card.addView(heading);

        TextView body = new TextView(this);
        body.setText("Scan the temporary Orb displayed in SoundBeam on your desktop.");
        body.setTextColor(COLOR_MUTED);
        body.setTextSize(14);
        body.setGravity(Gravity.CENTER);
        body.setLineSpacing(dp(4), 1f);
        body.setPadding(0, dp(8), 0, dp(10));
        card.addView(body);

        TextView wifiNote = new TextView(this);
        wifiNote.setText("Your phone and desktop need to be on the same Wi-Fi network.");
        wifiNote.setTextColor(COLOR_MUTED);
        wifiNote.setTextSize(12);
        wifiNote.setGravity(Gravity.CENTER);
        wifiNote.setPadding(0, 0, 0, dp(18));
        card.addView(wifiNote);

        emptyStatusText = new TextView(this);
        emptyStatusText.setText("");
        emptyStatusText.setTextColor(Color.rgb(253, 186, 116));
        emptyStatusText.setTextSize(12);
        emptyStatusText.setGravity(Gravity.CENTER);
        emptyStatusText.setPadding(0, 0, 0, dp(12));
        emptyStatusText.setVisibility(View.GONE);
        card.addView(emptyStatusText);

        Button scanCta = pillButton("Open Particle Orb Scanner", COLOR_ACCENT, Color.argb(95, 255, 255, 255));
        LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        p1.setMargins(0, 0, 0, dp(10));
        scanCta.setLayoutParams(p1);
        scanCta.setOnClickListener(v -> startOrbScanner());
        card.addView(scanCta);

        container.addView(card, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        scroll.addView(container);
        return scroll;
    }

    private LinearLayout buildServerSheet() {
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(18), dp(16), dp(18), dp(16));
        sheet.setBackground(roundedBox(COLOR_GLASS_DOCK, Color.argb(140, 56, 189, 248), 24));
        sheet.setElevation(dp(14));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView label = new TextView(this);
        label.setText("Server & Background Audio");
        label.setTextColor(Color.WHITE);
        label.setTextSize(15);
        label.setTypeface(null, android.graphics.Typeface.BOLD);
        label.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        topRow.addView(label);

        Button closeBtn = pillButton("Close", Color.TRANSPARENT, COLOR_GLASS_STROKE);
        closeBtn.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)));
        closeBtn.setOnClickListener(v -> setServerSheetVisible(false, true));
        topRow.addView(closeBtn);
        sheet.addView(topRow);

        serverInput = new EditText(this);
        serverInput.setSingleLine(true);
        serverInput.setHint("http://192.168.1.10:3000");
        serverInput.setHintTextColor(Color.rgb(100, 116, 139));
        serverInput.setTextColor(Color.WHITE);
        serverInput.setPadding(dp(14), dp(10), dp(14), dp(10));
        serverInput.setBackground(roundedBox(COLOR_BG, COLOR_GLASS_STROKE, 14));
        serverInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_URI);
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
        inputParams.setMargins(0, dp(10), 0, dp(10));
        sheet.addView(serverInput, inputParams);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);

        Button connectButton = pillButton("Connect", COLOR_ACCENT, Color.argb(90, 255, 255, 255));
        LinearLayout.LayoutParams connectParams = new LinearLayout.LayoutParams(0, dp(44), 1f);
        connectParams.setMargins(0, 0, dp(8), 0);
        connectButton.setLayoutParams(connectParams);
        connectButton.setOnClickListener(view -> connect(serverInput.getText().toString(), null));
        actions.addView(connectButton);

        Button disconnectButton = pillButton("Disconnect", COLOR_GLASS_ELEVATED, COLOR_GLASS_STROKE);
        disconnectButton.setLayoutParams(new LinearLayout.LayoutParams(0, dp(44), 1f));
        disconnectButton.setOnClickListener(view -> disconnect());
        actions.addView(disconnectButton);
        sheet.addView(actions);

        batteryOptSheetBtn = pillButton("Allow Background Play (Screen Off)", COLOR_GLASS_ELEVATED, COLOR_WARN);
        LinearLayout.LayoutParams batParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42));
        batParams.setMargins(0, dp(10), 0, 0);
        batteryOptSheetBtn.setLayoutParams(batParams);
        batteryOptSheetBtn.setOnClickListener(v -> requestBackgroundPermission());
        sheet.addView(batteryOptSheetBtn);

        statusText = new TextView(this);
        statusText.setText("Enter the host LAN URL or use Scan Orb.");
        statusText.setTextColor(Color.rgb(186, 230, 253));
        statusText.setTextSize(12);
        statusText.setPadding(0, dp(8), 0, 0);
        sheet.addView(statusText);

        return sheet;
    }

    private void setServerSheetVisible(boolean visible, boolean animate) {
        if (visible) {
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
            navServerBtn.setBackground(roundedBox(COLOR_GLASS, COLOR_CYAN, 999));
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
            navServerBtn.setBackground(roundedBox(COLOR_GLASS_ELEVATED, COLOR_GLASS_STROKE, 999));
        }
    }

    private ScrollView buildOnboardingScreen() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(COLOR_BG);

        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setGravity(Gravity.CENTER_VERTICAL);
        wrapper.setPadding(dp(18), dp(20), dp(18), dp(20));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(22), dp(22), dp(22), dp(22));
        card.setBackground(roundedBox(COLOR_GLASS, COLOR_GLASS_STROKE, 28));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        onboardStepPill = new TextView(this);
        onboardStepPill.setTextColor(Color.rgb(221, 214, 254));
        onboardStepPill.setTextSize(12);
        onboardStepPill.setTypeface(null, android.graphics.Typeface.BOLD);
        onboardStepPill.setPadding(dp(12), dp(5), dp(12), dp(5));
        onboardStepPill.setBackground(roundedBox(Color.argb(56, 124, 92, 255), COLOR_ACCENT, 999));
        topRow.addView(onboardStepPill);

        topRow.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        Button skipBtn = pillButton("Skip", Color.TRANSPARENT, COLOR_GLASS_STROKE);
        skipBtn.setTextColor(COLOR_MUTED);
        skipBtn.setOnClickListener(v -> finishOnboarding());
        topRow.addView(skipBtn);
        card.addView(topRow);

        LinearLayout pipsRow = new LinearLayout(this);
        pipsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams pipsParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(5));
        pipsParams.setMargins(0, dp(16), 0, dp(18));
        pipsRow.setLayoutParams(pipsParams);

        for (int i = 0; i < 3; i++) {
            View pip = new View(this);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
            if (i < 2) p.setMargins(0, 0, dp(8), 0);
            pip.setLayoutParams(p);
            stepPips[i] = pip;
            pipsRow.addView(pip);
        }
        card.addView(pipsRow);

        BreathingOrbView onboardOrb = new BreathingOrbView(this);
        LinearLayout.LayoutParams orbParams = new LinearLayout.LayoutParams(dp(96), dp(96));
        orbParams.gravity = Gravity.CENTER_HORIZONTAL;
        orbParams.setMargins(0, 0, 0, dp(12));
        card.addView(onboardOrb, orbParams);

        onboardTitle = new TextView(this);
        onboardTitle.setTextColor(Color.WHITE);
        onboardTitle.setTextSize(22);
        onboardTitle.setGravity(Gravity.CENTER);
        onboardTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        card.addView(onboardTitle);

        onboardBody = new TextView(this);
        onboardBody.setTextColor(COLOR_MUTED);
        onboardBody.setTextSize(14);
        onboardBody.setGravity(Gravity.CENTER);
        onboardBody.setLineSpacing(dp(4), 1f);
        onboardBody.setPadding(0, dp(8), 0, dp(14));
        card.addView(onboardBody);

        onboardTipCard = new TextView(this);
        onboardTipCard.setTextColor(Color.rgb(226, 232, 240));
        onboardTipCard.setTextSize(13);
        onboardTipCard.setLineSpacing(dp(4), 1f);
        onboardTipCard.setPadding(dp(14), dp(14), dp(14), dp(14));
        onboardTipCard.setBackground(roundedBox(Color.argb(130, 4, 6, 13), COLOR_GLASS_STROKE, 18));
        card.addView(onboardTipCard);

        onboardBgBtn = pillButton("Allow Background Play (Screen Off)", COLOR_GLASS_ELEVATED, COLOR_WARN);
        LinearLayout.LayoutParams bgParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46));
        bgParams.setMargins(0, dp(14), 0, 0);
        onboardBgBtn.setLayoutParams(bgParams);
        onboardBgBtn.setOnClickListener(v -> requestBackgroundPermission());
        card.addView(onboardBgBtn);

        onboardScanBtn = pillButton("Open Particle Orb Scanner", COLOR_LIVE, Color.argb(120, 255, 255, 255));
        onboardScanBtn.setTextColor(Color.rgb(5, 34, 16));
        LinearLayout.LayoutParams scanOnboardParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        scanOnboardParams.setMargins(0, dp(10), 0, 0);
        onboardScanBtn.setLayoutParams(scanOnboardParams);
        onboardScanBtn.setOnClickListener(v -> startOrbScanner());
        card.addView(onboardScanBtn);

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams footerParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        footerParams.setMargins(0, dp(18), 0, 0);
        footer.setLayoutParams(footerParams);

        onboardBackBtn = pillButton("← Back", COLOR_GLASS_ELEVATED, COLOR_GLASS_STROKE);
        onboardBackBtn.setOnClickListener(v -> {
            if (onboardStep > 0) showOnboardingScreen(onboardStep - 1, true);
        });
        footer.addView(onboardBackBtn);

        footer.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        onboardNextBtn = pillButton("Continue →", COLOR_ACCENT, Color.argb(90, 255, 255, 255));
        onboardNextBtn.setOnClickListener(v -> {
            if (onboardStep < 2) showOnboardingScreen(onboardStep + 1, true);
            else finishOnboarding();
        });
        footer.addView(onboardNextBtn);
        card.addView(footer);

        wrapper.addView(card, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        scroll.addView(wrapper);
        return scroll;
    }

    private void showOnboardingScreen(int step, boolean animate) {
        onboardStep = step;
        onboardingScreen.setVisibility(View.VISIBLE);
        mainScreen.setVisibility(View.GONE);
        refreshBatteryOptimizationUi();

        onboardStepPill.setText("Step " + (step + 1) + " of 3");
        for (int i = 0; i < 3; i++) {
            stepPips[i].setBackground(roundedBox(
                    i <= step ? COLOR_CYAN : Color.argb(48, 148, 163, 184),
                    Color.TRANSPARENT, 999));
        }

        if (step == 0) {
            onboardTitle.setText("Welcome to SoundBeam");
            onboardBody.setText("Apple-inspired liquid glass audio streaming with synchronized breathing orbs.");
            onboardTipCard.setText("• Two-way pairing & ping animations between laptop and phone\n• Personal Sound Tuning (Cinema IMAX, Crystal Voice, Deep Bass, Night Mode + Wide Stereo)\n• Multiple phones can use different tunings for the same movie");
            onboardBgBtn.setVisibility(View.GONE);
            onboardScanBtn.setVisibility(View.GONE);
            onboardBackBtn.setVisibility(View.INVISIBLE);
            onboardNextBtn.setText("Continue →");
        } else if (step == 1) {
            onboardTitle.setText("Keep Playing Screen-Off");
            onboardBody.setText("Grant unrestricted background audio so movies never cut out when your screen locks.");
            onboardTipCard.setText("Tap below to allow background battery & notification permissions. You can manage this anytime from the Server tab.");
            onboardBgBtn.setVisibility(View.VISIBLE);
            onboardScanBtn.setVisibility(View.GONE);
            onboardBackBtn.setVisibility(View.VISIBLE);
            onboardNextBtn.setText("Continue →");
        } else {
            onboardTitle.setText("Pair with Particle Orb Scan");
            onboardBody.setText("Open SoundBeam on your Windows or Linux host on the same Wi-Fi and point the orb scanner at the swirling cloud.");
            onboardTipCard.setText("1. Tap Open Particle Orb Scanner below (or Scan Orb in the bottom dock).\n2. The Camera2 YUV pipeline decodes the hidden OOB pairing payload.\n3. Switch to Sound Tuning anytime for bass, clarity, or Night Mode!");
            onboardBgBtn.setVisibility(View.GONE);
            onboardScanBtn.setVisibility(View.VISIBLE);
            onboardBackBtn.setVisibility(View.VISIBLE);
            onboardNextBtn.setText("Get Started →");
        }

        if (animate) {
            onboardTitle.setAlpha(0f);
            onboardTitle.setTranslationX(dp(18));
            onboardBody.setAlpha(0f);
            onboardBody.setTranslationX(dp(18));
            onboardTipCard.setAlpha(0f);
            onboardTipCard.setTranslationX(dp(18));

            DecelerateInterpolator interp = new DecelerateInterpolator();
            onboardTitle.animate().alpha(1f).translationX(0f).setDuration(220).setInterpolator(interp).start();
            onboardBody.animate().alpha(1f).translationX(0f).setDuration(250).setInterpolator(interp).start();
            onboardTipCard.animate().alpha(1f).translationX(0f).setDuration(280).setInterpolator(interp).start();
        }
    }

    private void finishOnboarding() {
        getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit().putBoolean(ONBOARDED_KEY, true).apply();
        showMainScreen(true);
    }

    private void showMainScreen(boolean animate) {
        onboardingScreen.setVisibility(View.GONE);
        mainScreen.setVisibility(View.VISIBLE);
        if (animate) {
            mainScreen.setAlpha(0f);
            mainScreen.setTranslationY(dp(12));
            mainScreen.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(280)
                    .setInterpolator(new DecelerateInterpolator())
                    .start();
        }
    }

    private void setConnectionVisual(String state, String label) {
        statusBadge.setText(label);
        if (dotPulseAnimator != null) {
            dotPulseAnimator.cancel();
            dotPulseAnimator = null;
        }
        statusDot.setScaleX(1f);
        statusDot.setScaleY(1f);
        statusDot.setAlpha(1f);

        int dotColor = COLOR_MUTED;
        if (navScanBtn != null) {
            boolean connected = "connected".equals(state);
            navScanBtn.setVisibility(connected ? View.GONE : View.VISIBLE);
            if (navScanBtn.getParent() instanceof View) {
                ((View) navScanBtn.getParent()).setVisibility(connected ? View.GONE : View.VISIBLE);
            }
        }
        if ("connected".equals(state)) {
            dotColor = COLOR_LIVE;
            statusBadge.setTextColor(Color.rgb(187, 247, 208));
        } else if ("connecting".equals(state)) {
            dotColor = COLOR_CYAN;
            statusBadge.setTextColor(Color.rgb(186, 230, 253));
        } else if ("error".equals(state)) {
            dotColor = COLOR_WARN;
            statusBadge.setTextColor(Color.rgb(253, 230, 138));
        } else {
            statusBadge.setTextColor(COLOR_MUTED);
        }
        statusDot.setBackground(circleDrawable(dotColor));

        if ("connected".equals(state) || "connecting".equals(state)) {
            dotPulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
                    statusDot,
                    PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.45f, 1f),
                    PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.45f, 1f),
                    PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0.55f, 1f));
            dotPulseAnimator.setDuration(1400);
            dotPulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
            dotPulseAnimator.start();
        }
    }

    private Button pillButton(String text, int bgColor, int strokeColor) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextColor(Color.WHITE);
        button.setAllCaps(false);
        button.setTextSize(13);
        button.setTypeface(null, android.graphics.Typeface.BOLD);
        button.setPadding(dp(12), dp(6), dp(12), dp(6));
        button.setBackground(roundedBox(bgColor, strokeColor, 999));
        button.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == android.view.MotionEvent.ACTION_DOWN) {
                v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(90).start();
            } else if (action == android.view.MotionEvent.ACTION_UP
                    || action == android.view.MotionEvent.ACTION_CANCEL) {
                v.animate().scaleX(1f).scaleY(1f).setDuration(200)
                        .setInterpolator(new OvershootInterpolator(1.2f)).start();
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

    private GradientDrawable circleDrawable(int color) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(color);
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
        if (!manufacturer.isEmpty() && !model.toLowerCase().startsWith(manufacturer.toLowerCase())) {
            return manufacturer + " " + model;
        }
        return model;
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
        if (emptyStatusText != null) {
            emptyStatusText.setText("");
            emptyStatusText.setVisibility(View.GONE);
        }

        String origin = new Uri.Builder()
                .scheme(scheme)
                .encodedAuthority(parsed.getEncodedAuthority())
                .build()
                .toString();
        serverInput.setText(origin);
        SharedPreferences preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE);
        preferences.edit().putString(SERVER_KEY, origin).apply();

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
        String listenerUrl = urlBuilder.build().toString();
        setConnectionVisual("connecting", "Pairing…");
        statusText.setText("Connecting to laptop at " + origin + "…");
        emptyStateCard.setVisibility(View.GONE);
        listenerView.setVisibility(View.VISIBLE);
        listenerView.loadUrl(listenerUrl);
    }

    private void disconnect() {
        stopKeepAliveService();
        listenerView.stopLoading();
        listenerView.loadUrl("about:blank");
        listenerView.setVisibility(View.GONE);
        emptyStateCard.setVisibility(View.VISIBLE);
        setConnectionVisual("idle", "Disconnected");
        statusText.setText("Disconnected.");
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    public void onBackPressed() {
        if (serverSheet != null && serverSheet.getVisibility() == View.VISIBLE) {
            setServerSheetVisible(false, true);
            return;
        }
        if (onboardingScreen != null && onboardingScreen.getVisibility() == View.VISIBLE) {
            if (onboardStep > 0) {
                showOnboardingScreen(onboardStep - 1, true);
                return;
            }
        }
        if (listenerView != null && listenerView.canGoBack()) {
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
        stopKeepAliveService();
        updateExecutor.shutdownNow();
        if (dotPulseAnimator != null) {
            dotPulseAnimator.cancel();
        }
        if (listenerView != null) {
            listenerView.destroy();
        }
        super.onDestroy();
    }

    /**
     * Native 60fps Liquid Glass breathing particle orb for empty-state & onboarding.
     */
    private static final class BreathingOrbView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float phase = 0f;
        private long lastMs = System.currentTimeMillis();

        BreathingOrbView(Context context) {
            super(context);
            ringPaint.setStyle(Paint.Style.STROKE);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            long now = System.currentTimeMillis();
            float dt = Math.min(0.05f, Math.max(0.001f, (now - lastMs) / 1000f));
            lastMs = now;
            phase += dt * 1.9f;

            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float baseR = Math.min(getWidth(), getHeight()) * 0.34f;
            float breath = (float) Math.sin(phase) * (baseR * 0.08f);
            float r = baseR + breath;

            paint.setShader(new RadialGradient(
                    cx - r * 0.25f, cy - r * 0.25f, r * 1.6f,
                    new int[]{Color.argb(200, 56, 189, 248), Color.argb(145, 124, 92, 255), Color.TRANSPARENT},
                    new float[]{0f, 0.55f, 1f},
                    Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, r * 1.45f, paint);
            paint.setShader(null);

            ringPaint.setColor(Color.argb(115, 255, 255, 255));
            ringPaint.setStrokeWidth(2.4f);
            canvas.drawCircle(cx, cy, r, ringPaint);

            // Orbiting particle cloud points
            int count = 36;
            for (int i = 0; i < count; i++) {
                double ang = phase * 0.5 + (i * Math.PI * 2.0 / count);
                double wobble = 0.68 + 0.22 * Math.sin(phase * 1.3 + i * 1.7);
                float px = cx + (float) (Math.cos(ang) * r * wobble);
                float py = cy + (float) (Math.sin(ang * 1.15) * r * wobble);
                paint.setColor(i % 2 == 0
                        ? Color.argb(205, 56, 189, 248)
                        : Color.argb(190, 167, 139, 250));
                canvas.drawCircle(px, py, 3.2f + (i % 3), paint);
            }

            postInvalidateOnAnimation();
        }
    }
}
