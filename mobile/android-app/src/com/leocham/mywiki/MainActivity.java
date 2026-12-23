package com.leocham.mywiki;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.ConsoleMessage;
import android.webkit.JsResult;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final String PREFS = "mywiki_prefs";
    private static final String KEY_BASE_URL = "base_url";
    private static final String KEY_LAN_URL = "lan_url";
    private static final String KEY_TEXT_ZOOM = "text_zoom";
    private static final String KEY_LINK_MODE = "link_mode";
    private static final String KEY_THEME = "theme_preset";

    private static final String DEFAULT_LOCAL_URL = "http://127.0.0.1:8790";
    private static final String EMBEDDED_URL = "http://127.0.0.1:" + LocalWikiServer.DEFAULT_PORT;
    private static final String DEFAULT_LAN_URL = "http://192.168.1.37:8791";
    private static final String DEFAULT_NORTHSTAR_URL = "http://127.0.0.1:8787";
    private static final int FILE_CHOOSER_REQ = 1001;
    private static final int HANDWRITING_REQ = 1002;

    private static final class ThemePalette {
        final String id;
        final boolean dark;
        final String bg;
        final String card;
        final String surface2;
        final String accentBg;
        final String border;
        final String text;
        final String muted;
        final String primaryBg;
        final String primaryFg;
        final String accent;
        final String danger;

        ThemePalette(String id, boolean dark, String bg, String card, String surface2,
                     String accentBg, String border, String text, String muted,
                     String primaryBg, String primaryFg, String accent, String danger) {
            this.id = id;
            this.dark = dark;
            this.bg = bg;
            this.card = card;
            this.surface2 = surface2;
            this.accentBg = accentBg;
            this.border = border;
            this.text = text;
            this.muted = muted;
            this.primaryBg = primaryBg;
            this.primaryFg = primaryFg;
            this.accent = accent;
            this.danger = danger;
        }

        static ThemePalette of(String preset) {
            if ("amber".equals(preset)) {
                return new ThemePalette("amber", true,
                        "#12100E", "#1A1714", "#231F1A", "#2D261D", "#2E2822",
                        "#F2ECE4", "#A3998C", "#E8A845", "#1A150E", "#E8A845", "#F87171");
            }
            if ("clay".equals(preset)) {
                return new ThemePalette("clay", false,
                        "#F7F5EF", "#FFFFFF", "#EFECE4", "#E6ECE6", "#E3DFD5",
                        "#1F1E1B", "#6E6A60", "#263B30", "#FAF9F5", "#2F6F52", "#DC2626");
            }
            if ("nordic".equals(preset)) {
                return new ThemePalette("nordic", false,
                        "#F5F7FA", "#FFFFFF", "#EEF2F7", "#E6EEF9", "#DFE4EC",
                        "#1C222D", "#667085", "#2E63C9", "#FFFFFF", "#2E63C9", "#DC2626");
            }
            return new ThemePalette("obsidian", true,
                    "#0E1014", "#16181E", "#1E2128", "#252932", "#282B33",
                    "#F2F4F8", "#9499A6", "#E7F0EC", "#0E1014", "#34D399", "#F87171");
        }
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private LocalWikiServer embeddedServer;

    private static final class CanvasWebView extends WebView {
        volatile boolean suppressKeyboard = false;

        CanvasWebView(Context context) {
            super(context);
        }

        @Override
        public android.view.inputmethod.InputConnection onCreateInputConnection(
                android.view.inputmethod.EditorInfo outAttrs) {
            if (suppressKeyboard) {
                return null;
            }
            return super.onCreateInputConnection(outAttrs);
        }
    }

    private LinearLayout rootLayout;
    private FrameLayout contentFrame;
    private CanvasWebView webView;
    private FrameLayout splashOverlay;
    private boolean splashDismissed = false;
    private boolean canvasModeActive = false;
    private boolean keyboardLockedState = false;
    private ProgressBar progressBar;
    private ScrollView hubPanel;
    private LinearLayout bottomBarWrap;
    private View bottomDivider;
    private LinearLayout bottomBarInner;

    private TextView statusTitle;
    private TextView statusDetail;
    private TextView zoomLabel;
    private TextView linkModeLabel;
    private EditText urlInput;
    private EditText lanInput;

    private LinearLayout[] navItems;
    private ImageView[] navIcons;
    private TextView[] navLabels;
    private Button[] zoomBtns;
    private Button[] linkModeBtns;
    private Button[] themeBtns;

    private ValueCallback<Uri[]> filePathCallback;
    private String currentBaseUrl;
    private String savedLanUrl;
    private static final String[] ROUTES = {"#today", "#wiki", "#feeds", "#invest", "#acp", null};
    private String currentHash = "#today";
    private int currentZoom = 100;
    private String linkMode = "external";
    private String currentThemeId = "obsidian";
    private ThemePalette palette = ThemePalette.of("obsidian");
    private int activeNavIdx = 0;
    private boolean hubVisible = false;
    private String lastStatusText = "正在检测服务状态...";
    private boolean lastStatusOnline = true;
    private String lastStatusDetail = "";
    private long lastBackPressMs = 0L;

    private void installCrashLogger() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                java.io.File logFile = new java.io.File("/sdcard/Documents/my-wiki/mobile/cache/crash.log");
                if (logFile.getParentFile() != null) logFile.getParentFile().mkdirs();
                java.io.StringWriter sw = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(sw));
                String entry = "\n=== CRASH " + HandwritingNoteStore.nowIso() + " (" + t.getName() + ") ===\n" + sw;
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(logFile, true)) {
                    fos.write(entry.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            } catch (Throwable ignored) {
            }
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        installCrashLogger();

        WebView.setWebContentsDebuggingEnabled(true);
        embeddedServer = new LocalWikiServer(LocalWikiServer.DEFAULT_PORT, getAssets());
        embeddedServer.start();

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        currentBaseUrl = prefs.getString(KEY_BASE_URL, DEFAULT_LOCAL_URL);
        savedLanUrl = prefs.getString(KEY_LAN_URL, DEFAULT_LAN_URL);
        currentZoom = prefs.getInt(KEY_TEXT_ZOOM, 100);
        linkMode = prefs.getString(KEY_LINK_MODE, "external");
        currentThemeId = prefs.getString(KEY_THEME, "obsidian");
        palette = ThemePalette.of(currentThemeId);
        lastStatusDetail = currentBaseUrl;

        rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setBackgroundColor(Color.parseColor(palette.bg));

        rootLayout.setOnApplyWindowInsetsListener((v, insets) -> {
            int top;
            int bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets sys = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                top = sys.top;
                bottom = sys.bottom;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(0, top, 0, bottom);
            return insets;
        });

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setVisibility(View.GONE);
        rootLayout.addView(progressBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(2)));

        contentFrame = new FrameLayout(this);
        rootLayout.addView(contentFrame, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        webView = new CanvasWebView(this);
        webView.setBackgroundColor(Color.parseColor(palette.bg));
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(false);
        ws.setTextZoom(currentZoom);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setSupportMultipleWindows(true);
        ws.setJavaScriptCanOpenWindowsAutomatically(true);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        ws.setUserAgentString(ws.getUserAgentString() + " MyWikiAndroid/2.2");
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        if (Build.VERSION.SDK_INT >= 26) {
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        }
        webView.addJavascriptInterface(new Object() {
            @android.webkit.JavascriptInterface
            public void startLocalDaemon() {
                mainHandler.post(() -> {
                    currentBaseUrl = DEFAULT_LOCAL_URL;
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_BASE_URL, DEFAULT_LOCAL_URL).apply();
                    if (urlInput != null) urlInput.setText(DEFAULT_LOCAL_URL);
                    triggerTermuxLocalDaemon(false);
                });
            }

            @android.webkit.JavascriptInterface
            public void syncTheme(String preset) {
                if (preset == null || preset.equals(currentThemeId)) return;
                mainHandler.post(() -> applyThemePreset(preset, false));
            }

            @android.webkit.JavascriptInterface
            public boolean supportsHandwriting() {
                return true;
            }

            @android.webkit.JavascriptInterface
            public void openHandwriting(String pathOrSlug, String title) {
                mainHandler.post(() -> launchHandwritingStudio(pathOrSlug, title));
            }

            @android.webkit.JavascriptInterface
            public void setFullscreenChrome(boolean hidden) {
                mainHandler.post(() -> {
                    if (bottomBarWrap != null) {
                        bottomBarWrap.setVisibility(hidden ? View.GONE : View.VISIBLE);
                    }
                });
            }

            @android.webkit.JavascriptInterface
            public void setCanvasMode(boolean active) {
                mainHandler.post(() -> applyNativeCanvasMode(active));
            }

            @android.webkit.JavascriptInterface
            public void setKeyboardLocked(boolean locked) {
                mainHandler.post(() -> applyKeyboardLock(locked));
            }

            @android.webkit.JavascriptInterface
            public void hideKeyboard() {
                mainHandler.post(() -> dismissSoftKeyboard());
            }

            @android.webkit.JavascriptInterface
            public void pushFileToGitHub(String relPath) {
                if (relPath == null || relPath.trim().isEmpty()) return;
                mainHandler.post(() -> pushSingleFileToGitHub(relPath.trim()));
            }

            @android.webkit.JavascriptInterface
            public void setKLineWallpaper(String mode, boolean includeLockscreen) {
                mainHandler.post(() -> applyKLineWallpaper(mode, includeLockscreen, true));
            }
        }, "MyWikiBridge");

        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            try {
                DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
                req.setMimeType(mimeType);
                req.addRequestHeader("User-Agent", userAgent);
                String fileName = URLUtil.guessFileName(url, contentDisposition, mimeType);
                req.setTitle(fileName);
                req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);
                DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                if (dm != null) {
                    dm.enqueue(req);
                    Toast.makeText(this, "开始下载: " + fileName, Toast.LENGTH_SHORT).show();
                }
            } catch (Exception e) {
                Toast.makeText(this, "下载失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (newProgress >= 100) {
                    progressBar.setVisibility(View.GONE);
                } else {
                    progressBar.setVisibility(View.VISIBLE);
                    progressBar.setProgress(newProgress);
                }
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                Toast.makeText(MainActivity.this, message, Toast.LENGTH_SHORT).show();
                result.confirm();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton("确定", (d, w) -> result.confirm())
                        .setNegativeButton("取消", (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = callback;
                try {
                    startActivityForResult(params.createIntent(), FILE_CHOOSER_REQ);
                    return true;
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                WebView temp = new WebView(MainActivity.this);
                temp.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                        handleExternalOrInternalUri(request.getUrl());
                        v.destroy();
                        return true;
                    }
                });
                WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
                transport.setWebView(temp);
                resultMsg.sendToTarget();
                return true;
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
                return true;
            }
        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleExternalOrInternalUri(request.getUrl());
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean reload) {
                super.doUpdateVisitedHistory(view, url, reload);
                syncRoute(url);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                syncRoute(url);
                dismissSplashOverlay();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                dismissSplashOverlay();
                if (request.isForMainFrame()) {
                    showOfflineFallback(currentBaseUrl, String.valueOf(error.getDescription()));
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                // Prevent Huawei WebView sandbox OOM/crash from terminating MyWiki
                mainHandler.post(() -> {
                    try {
                        if (contentFrame != null && view != null) {
                            contentFrame.removeView(view);
                            view.destroy();
                        }
                        webView = new CanvasWebView(MainActivity.this);
                        webView.suppressKeyboard = canvasModeActive;
                        configureWebViewInstance(webView);
                        contentFrame.addView(webView, 0, new FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                        Toast.makeText(MainActivity.this, "WebView 渲染进程已自动恢复", Toast.LENGTH_SHORT).show();
                        webView.loadUrl(currentBaseUrl + "/" + currentHash);
                    } catch (Throwable ignored) {
                    }
                });
                return true;
            }
        });

        contentFrame.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        hubPanel = buildHubPanel(savedLanUrl);
        hubPanel.setVisibility(View.GONE);
        contentFrame.addView(hubPanel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        splashOverlay = buildSplashOverlay();
        contentFrame.addView(splashOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mainHandler.postDelayed(this::dismissSplashOverlay, 2400);

        bottomBarWrap = buildBottomBar();
        rootLayout.addView(bottomBarWrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(rootLayout);
        applyHighRefreshRate();
        applySystemBarTheme();
        selectNav(0);
        autoConnectAndLoad("#today");
        handleLaunchIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLaunchIntent(intent);
    }

    private void handleLaunchIntent(Intent intent) {
        if (intent != null && "com.leocham.mywiki.ACTION_APPLY_KLINE_WALLPAPER".equals(intent.getAction())) {
            String mode = intent.getStringExtra("mode");
            boolean lock = intent.getBooleanExtra("lockscreen", true);
            boolean refresh = intent.getBooleanExtra("refresh", false);
            applyKLineWallpaper(mode != null ? mode : "landscape", lock, refresh);
        }
    }

    private FrameLayout buildSplashOverlay() {
        FrameLayout overlay = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{Color.parseColor("#05080F"), Color.parseColor("#0B111C"), Color.parseColor("#070C14")}
        );
        overlay.setBackground(bg);

        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);
        center.setPadding(dp(24), dp(24), dp(24), dp(24));

        TextView pill = new TextView(this);
        pill.setText("MYWIKI STUDIO · TABLET OS");
        pill.setTextColor(Color.parseColor("#34D399"));
        pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        pill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        pill.setPadding(dp(14), dp(5), dp(14), dp(5));
        pill.setBackground(borderedBg("#0F241D", "#1E4D3B", 99));
        center.addView(pill);

        TextView title = new TextView(this);
        title.setText("MyWiki");
        title.setTextColor(Color.parseColor("#F8FAFC"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(0, dp(16), 0, dp(4));
        center.addView(title);

        TextView sub = new TextView(this);
        sub.setText("IXIC · SPX · BRK.B · Local Linux Workspace");
        sub.setTextColor(Color.parseColor("#64748B"));
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sub.setTypeface(Typeface.MONOSPACE);
        sub.setPadding(0, 0, 0, dp(22));
        center.addView(sub);

        ProgressBar spinner = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        spinner.setIndeterminate(true);
        center.addView(spinner);

        overlay.addView(center, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        return overlay;
    }

    private void dismissSplashOverlay() {
        if (splashDismissed || splashOverlay == null) return;
        splashDismissed = true;
        mainHandler.post(() -> {
            if (splashOverlay == null) return;
            splashOverlay.animate()
                    .alpha(0f)
                    .setDuration(260)
                    .withEndAction(() -> {
                        if (splashOverlay != null) splashOverlay.setVisibility(View.GONE);
                    })
                    .start();
        });
    }

    private void applyKLineWallpaper(String mode, boolean includeLockscreen, boolean refreshFirst) {
        final String m = "portrait".equalsIgnoreCase(mode) ? "portrait" : "landscape";
        Toast.makeText(this, refreshFirst ? "正在拉取长桥最新 K 线并设置壁纸..." : "正在应用纳指/标普/伯克希尔 K 线壁纸...", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            try {
                if (refreshFirst) {
                    try {
                        HttpURLConnection conn = (HttpURLConnection) new URL(currentBaseUrl + "/api/wallpaper/kline").openConnection();
                        conn.setRequestMethod("POST");
                        conn.setConnectTimeout(4000);
                        conn.setReadTimeout(25000);
                        conn.getResponseCode();
                    } catch (Throwable ignored) {
                    }
                }
                java.io.File localFile = new java.io.File("/sdcard/Documents/my-wiki/mobile/cache/wallpapers/kline-wallpaper-" + m + ".png");
                android.graphics.Bitmap bmp = null;
                if (localFile.exists() && localFile.length() > 1024) {
                    bmp = android.graphics.BitmapFactory.decodeFile(localFile.getAbsolutePath());
                }
                if (bmp == null) {
                    HttpURLConnection conn = (HttpURLConnection) new URL(currentBaseUrl + "/api/wallpaper/kline.png?mode=" + m).openConnection();
                    conn.setConnectTimeout(5000);
                    conn.setReadTimeout(10000);
                    if (conn.getResponseCode() == 200) {
                        bmp = android.graphics.BitmapFactory.decodeStream(conn.getInputStream());
                    }
                }
                if (bmp == null) {
                    throw new Exception("找不到 K 线壁纸文件: " + localFile.getName());
                }
                android.app.WallpaperManager wm = android.app.WallpaperManager.getInstance(this);
                if (Build.VERSION.SDK_INT >= 24) {
                    int flags = android.app.WallpaperManager.FLAG_SYSTEM
                            | (includeLockscreen ? android.app.WallpaperManager.FLAG_LOCK : 0);
                    wm.setBitmap(bmp, null, true, flags);
                } else {
                    wm.setBitmap(bmp);
                }
                bmp.recycle();
                mainHandler.post(() -> Toast.makeText(
                        this,
                        "已应用纳指 · 标普 · 伯克希尔 K 线壁纸（" + ("portrait".equals(m) ? "竖屏" : "横屏") + (includeLockscreen ? " · 桌面+锁屏" : " · 桌面") + "）",
                        Toast.LENGTH_LONG
                ).show());
            } catch (Exception e) {
                mainHandler.post(() -> Toast.makeText(this, "设置壁纸失败: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    private void dismissSoftKeyboard() {
        if (webView != null) {
            try {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.hideSoftInputFromWindow(webView.getWindowToken(), 0);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void applyKeyboardLock(boolean locked) {
        if (webView != null) {
            webView.suppressKeyboard = locked;
        }
        if (keyboardLockedState == locked) {
            if (locked) dismissSoftKeyboard();
            return;
        }
        keyboardLockedState = locked;
        if (locked) {
            dismissSoftKeyboard();
            getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                    | android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
            applyHighRefreshRate();
        } else {
            getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
    }

    private void applyNativeCanvasMode(boolean active) {
        canvasModeActive = active;
        applyKeyboardLock(active);
        if (bottomBarWrap != null) {
            bottomBarWrap.setVisibility(active ? View.GONE : View.VISIBLE);
        }
    }

    private void applyHighRefreshRate() {
        try {
            android.view.Display display = (Build.VERSION.SDK_INT >= 30)
                    ? getDisplay()
                    : getWindowManager().getDefaultDisplay();
            if (display == null) return;
            android.view.Display.Mode cur = display.getMode();
            android.view.Display.Mode best = cur;
            for (android.view.Display.Mode m : display.getSupportedModes()) {
                if (m.getPhysicalWidth() == cur.getPhysicalWidth()
                        && m.getPhysicalHeight() == cur.getPhysicalHeight()
                        && m.getRefreshRate() > best.getRefreshRate()) {
                    best = m;
                }
            }
            android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredDisplayModeId = best.getModeId();
            lp.preferredRefreshRate = best.getRefreshRate();
            getWindow().setAttributes(lp);
            if (Build.VERSION.SDK_INT >= 26 && webView != null) {
                webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyHighRefreshRate();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyHighRefreshRate();
        }
    }

    private void applySystemBarTheme() {
        try {
            getWindow().setStatusBarColor(Color.parseColor(palette.bg));
            getWindow().setNavigationBarColor(Color.parseColor(palette.card));
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController ctrl = getWindow().getInsetsController();
                if (ctrl != null) {
                    int flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    ctrl.setSystemBarsAppearance(palette.dark ? 0 : flags, flags);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void applyThemePreset(String preset, boolean pushToWeb) {
        ThemePalette next = ThemePalette.of(preset);
        currentThemeId = next.id;
        palette = next;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_THEME, next.id).apply();

        applySystemBarTheme();
        if (rootLayout != null) rootLayout.setBackgroundColor(Color.parseColor(palette.bg));
        if (webView != null) webView.setBackgroundColor(Color.parseColor(palette.bg));
        if (bottomDivider != null) bottomDivider.setBackgroundColor(Color.parseColor(palette.border));
        if (bottomBarInner != null) bottomBarInner.setBackgroundColor(Color.parseColor(palette.card));
        selectNav(activeNavIdx);

        if (contentFrame != null && hubPanel != null) {
            boolean wasVisible = hubVisible;
            if (urlInput != null) currentBaseUrl = urlInput.getText().toString().trim();
            if (lanInput != null) savedLanUrl = lanInput.getText().toString().trim();
            contentFrame.removeView(hubPanel);
            hubPanel = buildHubPanel(savedLanUrl);
            hubPanel.setVisibility(wasVisible ? View.VISIBLE : View.GONE);
            contentFrame.addView(hubPanel, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            restoreStatusView();
        }

        if (pushToWeb && webView != null) {
            String js = "try{localStorage.setItem('mywiki.preset','" + next.id + "');"
                    + "document.documentElement.dataset.preset='" + next.id + "';"
                    + "document.documentElement.classList.toggle('dark'," + (next.dark ? "true" : "false") + ");}catch(e){}";
            webView.evaluateJavascript(js, null);
        }
    }

    private void restoreStatusView() {
        if (statusTitle != null) {
            statusTitle.setText(lastStatusText);
            statusTitle.setTextColor(Color.parseColor(lastStatusOnline ? palette.accent : palette.danger));
        }
        if (statusDetail != null) {
            statusDetail.setText(lastStatusDetail);
        }
    }

    private boolean handleExternalOrInternalUri(Uri uri) {
        if (uri == null) return false;
        String urlStr = uri.toString();
        String scheme = uri.getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            safeStartIntent(new Intent(Intent.ACTION_VIEW, uri));
            return true;
        }
        if (urlStr.startsWith(currentBaseUrl) || urlStr.startsWith(DEFAULT_LOCAL_URL)
                || urlStr.startsWith(EMBEDDED_URL) || urlStr.startsWith(DEFAULT_NORTHSTAR_URL)) {
            return false;
        }
        if ("inapp".equals(linkMode)) {
            webView.loadUrl(urlStr);
            return true;
        }
        if ("ask".equals(linkMode)) {
            new AlertDialog.Builder(this)
                    .setTitle("打开外部链接")
                    .setMessage(urlStr)
                    .setPositiveButton("用系统浏览器打开", (d, w) -> safeStartIntent(new Intent(Intent.ACTION_VIEW, uri)))
                    .setNeutralButton("在应用内打开", (d, w) -> webView.loadUrl(urlStr))
                    .setNegativeButton("复制链接", (d, w) -> copyToClipboard(urlStr))
                    .show();
            return true;
        }
        safeStartIntent(new Intent(Intent.ACTION_VIEW, uri));
        return true;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == FILE_CHOOSER_REQ && filePathCallback != null) {
            Uri[] results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
            return;
        }
        if (requestCode == HANDWRITING_REQ && resultCode == RESULT_OK && data != null) {
            String mdPath = data.getStringExtra(HandwritingActivity.EXTRA_SAVED_MD_PATH);
            if (mdPath != null && !mdPath.isEmpty()) {
                toggleHub(false);
                selectNav(1);
                loadTab("#wiki");
                String safeJsPath = mdPath.replace("\\", "\\\\").replace("'", "\\'");
                mainHandler.postDelayed(() -> webView.evaluateJavascript(
                        "window.dispatchEvent(new CustomEvent('mywiki:handwriting-saved',{detail:{path:'" + safeJsPath + "'}}));",
                        null), 350);
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private void launchHandwritingStudio(String pathOrSlug, String title) {
        Intent i = new Intent(this, HandwritingActivity.class);
        if (pathOrSlug != null && !pathOrSlug.trim().isEmpty()) {
            i.putExtra(HandwritingActivity.EXTRA_NOTE_SLUG, pathOrSlug.trim());
        }
        if (title != null && !title.trim().isEmpty()) {
            i.putExtra(HandwritingActivity.EXTRA_NOTE_TITLE, title.trim());
        }
        startActivityForResult(i, HANDWRITING_REQ);
    }

    private void triggerTermuxLocalDaemon(boolean silent) {
        try {
            Intent intent = new Intent("com.termux.RUN_COMMAND");
            intent.setClassName("com.termux", "com.termux.app.RunCommandService");
            intent.putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/home/bin/mywiki-daemon-start");
            intent.putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home");
            intent.putExtra("com.termux.RUN_COMMAND_BACKGROUND", true);
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
            if (!silent) {
                Toast.makeText(this, "已向 Termux 发送本机服务启动指令，2 秒后刷新...", Toast.LENGTH_SHORT).show();
                mainHandler.postDelayed(() -> {
                    currentBaseUrl = DEFAULT_LOCAL_URL;
                    if (urlInput != null) urlInput.setText(currentBaseUrl);
                    checkHealth();
                    toggleHub(false);
                    selectNav(0);
                    webView.loadUrl(currentBaseUrl + "/" + currentHash);
                }, 2200);
            }
        } catch (Exception e) {
            if (!silent) {
                Toast.makeText(this, "无法后台唤醒 Termux，请打开 Termux 运行 mywiki-daemon-start", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void autoConnectAndLoad(final String hash) {
        final String primary = currentBaseUrl;
        final String fallbackLan = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_LAN_URL, DEFAULT_LAN_URL);
        executor.execute(() -> {
            // If primary is not the embedded fallback and is healthy, use it directly
            if (!EMBEDDED_URL.equals(primary) && isHealthy(primary)) {
                mainHandler.post(() -> {
                    loadTab(hash);
                    checkHealth();
                });
                return;
            }
            // Prefer Termux / USB local server (:8790) whenever available (auto-upgrades from :8792)
            if (isHealthy(DEFAULT_LOCAL_URL)) {
                mainHandler.post(() -> {
                    currentBaseUrl = DEFAULT_LOCAL_URL;
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_BASE_URL, DEFAULT_LOCAL_URL).apply();
                    if (urlInput != null) urlInput.setText(currentBaseUrl);
                    loadTab(hash);
                    checkHealth();
                });
                return;
            }
            if (!primary.equals(fallbackLan) && isHealthy(fallbackLan)) {
                mainHandler.post(() -> {
                    currentBaseUrl = fallbackLan;
                    if (urlInput != null) urlInput.setText(currentBaseUrl);
                    loadTab(hash);
                    checkHealth();
                });
                return;
            }
            mainHandler.post(() -> {
                currentBaseUrl = EMBEDDED_URL;
                if (urlInput != null) urlInput.setText(currentBaseUrl);
                Toast.makeText(MainActivity.this, "已启用手机内置离线引擎（脱离电脑直接可用）", Toast.LENGTH_SHORT).show();
                loadTab(hash);
                checkHealth();
            });
        });
    }

    private boolean isHealthy(String base) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(base + "/api/health").openConnection();
            conn.setConnectTimeout(1500);
            conn.setReadTimeout(1500);
            return conn.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private LinearLayout buildBottomBar() {
        LinearLayout barWrap = new LinearLayout(this);
        barWrap.setOrientation(LinearLayout.VERTICAL);

        bottomDivider = new View(this);
        bottomDivider.setBackgroundColor(Color.parseColor(palette.border));
        barWrap.addView(bottomDivider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        bottomBarInner = new LinearLayout(this);
        bottomBarInner.setOrientation(LinearLayout.HORIZONTAL);
        bottomBarInner.setBackgroundColor(Color.parseColor(palette.card));
        bottomBarInner.setPadding(dp(6), dp(5), dp(6), dp(5));

        String[] labels = {"今日", "文档", "资讯", "投研", "助理", "控制台"};
        int[] icons = {
                R.drawable.ic_tab_today,
                R.drawable.ic_tab_wiki,
                R.drawable.ic_tab_feeds,
                R.drawable.ic_tab_invest,
                R.drawable.ic_tab_ai,
                R.drawable.ic_tab_hub
        };

        navItems = new LinearLayout[labels.length];
        navIcons = new ImageView[labels.length];
        navLabels = new TextView[labels.length];

        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            final String hash = ROUTES[i];

            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setPadding(dp(2), dp(5), dp(2), dp(5));

            ImageView iv = new ImageView(this);
            iv.setImageResource(icons[i]);
            item.addView(iv, new LinearLayout.LayoutParams(dp(20), dp(20)));

            TextView tv = new TextView(this);
            tv.setText(labels[i]);
            tv.setGravity(Gravity.CENTER);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setPadding(0, dp(3), 0, 0);
            item.addView(tv);

            item.setOnClickListener(v -> {
                if (hash == null) {
                    toggleHub(!hubVisible);
                } else {
                    toggleHub(false);
                    selectNav(idx);
                    loadTab(hash);
                }
            });

            item.setMinimumHeight(dp(48));
            item.setContentDescription(labels[i]);
            item.setFocusable(true);
            navItems[i] = item;
            navIcons[i] = iv;
            navLabels[i] = tv;
            bottomBarInner.addView(item, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }

        barWrap.addView(bottomBarInner, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return barWrap;
    }

    private void selectNav(int activeIdx) {
        activeNavIdx = activeIdx;
        int activeIconColor = Color.parseColor(palette.text);
        int inactiveColor = Color.parseColor(palette.muted);
        for (int i = 0; i < navItems.length; i++) {
            boolean active = (i == activeIdx);
            navItems[i].setSelected(active);
            navIcons[i].setColorFilter(active ? activeIconColor : inactiveColor, PorterDuff.Mode.SRC_IN);
            navLabels[i].setTextColor(active ? activeIconColor : inactiveColor);
            navItems[i].setBackground(active ? borderedBg(palette.accentBg, palette.border, 8) : null);
        }
    }

    private void syncRoute(String url) {
        if (url == null || navItems == null || !url.startsWith(currentBaseUrl + "/")) return;
        String fragment = Uri.parse(url).getFragment();
        String route = fragment == null ? "#today" : "#" + fragment;
        for (int i = 0; i < ROUTES.length; i++) {
            if (route.equals(ROUTES[i])) {
                currentHash = route;
                if (!hubVisible) selectNav(i);
                return;
            }
        }
    }

    private void toggleHub(boolean show) {
        hubVisible = show;
        hubPanel.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            selectNav(navItems.length - 1);
            checkHealth();
        } else {
            syncRoute(currentBaseUrl + "/" + currentHash);
        }
    }

    private ScrollView buildHubPanel(String lanUrl) {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.parseColor(palette.bg));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(14), dp(14), dp(24));
        sv.addView(box);

        box.addView(makeHeading("MyWiki Studio · 控制台"));

        LinearLayout.LayoutParams fullLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fullLp.setMargins(0, dp(8), 0, 0);
        LinearLayout.LayoutParams halfLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        halfLp.setMargins(0, 0, dp(6), 0);

        // 1. Live Health Status Card
        LinearLayout statusCard = makeCard();
        statusTitle = makeLabel(lastStatusText, lastStatusOnline ? palette.accent : palette.danger, 15, true);
        statusDetail = makeLabel(lastStatusDetail, palette.muted, 12, false);
        statusCard.addView(statusTitle);
        statusCard.addView(statusDetail);

        LinearLayout statusBtns = new LinearLayout(this);
        statusBtns.setOrientation(LinearLayout.HORIZONTAL);
        statusBtns.setPadding(0, dp(10), 0, 0);
        Button refreshBtn = makePrimaryBtn("检测并刷新");
        refreshBtn.setOnClickListener(v -> {
            checkHealth();
            toggleHub(false);
            webView.reload();
        });
        Button feedsBtn = makeSecondaryBtn("打开资讯中心");
        feedsBtn.setOnClickListener(v -> {
            toggleHub(false);
            loadTab("#feeds");
        });
        statusBtns.addView(refreshBtn, halfLp);
        statusBtns.addView(feedsBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        statusCard.addView(statusBtns);

        Button startPhoneDaemonBtn = makeSecondaryBtn("启动 / 重启手机本机独立服务（Termux · :8790）");
        startPhoneDaemonBtn.setOnClickListener(v -> triggerTermuxLocalDaemon(false));
        statusCard.addView(startPhoneDaemonBtn, fullLp);
        box.addView(statusCard);

        // 1.5 GitHub Sync Card (unified for all Markdown docs & embedded canvases)
        LinearLayout hwCard = makeCard();
        hwCard.addView(makeLabel("Vault 文档 GitHub 远程同步", palette.text, 14, true));
        GitHubSyncClient.Config ghCfg = GitHubSyncClient.loadConfig(this);
        String ghStatus = ghCfg.owner + "/" + ghCfg.repo + "@" + ghCfg.branch
                + (ghCfg.isReady() ? " · Token 已配置" : " · Token 待配置");
        hwCard.addView(makeLabel(ghStatus, palette.muted, 12, false));

        LinearLayout hwRow1 = new LinearLayout(this);
        hwRow1.setOrientation(LinearLayout.HORIZONTAL);
        hwRow1.setPadding(0, dp(6), 0, 0);
        Button openDocsBtn = makePrimaryBtn("打开文档工作台");
        openDocsBtn.setOnClickListener(v -> {
            toggleHub(false);
            selectNav(1);
            loadTab("#wiki");
        });
        Button ghCfgBtn = makeSecondaryBtn("配置 GitHub 同步");
        ghCfgBtn.setOnClickListener(v -> showHubGitHubDialog());
        hwRow1.addView(openDocsBtn, halfLp);
        hwRow1.addView(ghCfgBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hwCard.addView(hwRow1);

        LinearLayout hwRow2 = new LinearLayout(this);
        hwRow2.setOrientation(LinearLayout.HORIZONTAL);
        hwRow2.setPadding(0, dp(6), 0, 0);
        Button pullGhBtn = makeSecondaryBtn("从 GitHub 拉取手写笔记");
        pullGhBtn.setOnClickListener(v -> syncPullAllFromHub());
        Button pushGhBtn = makeSecondaryBtn("推送全部手写到 GitHub");
        pushGhBtn.setOnClickListener(v -> syncPushAllFromHub());
        hwRow2.addView(pullGhBtn, halfLp);
        hwRow2.addView(pushGhBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hwCard.addView(hwRow2);
        box.addView(hwCard);

        // 1.8 Live Market K-Line Desktop & Lockscreen Wallpaper Card
        LinearLayout wpCard = makeCard();
        wpCard.addView(makeLabel("平板桌面 & 锁屏美化 · 实时 K 线壁纸", palette.text, 14, true));
        wpCard.addView(makeLabel("长桥实时数据渲染：纳斯达克 (.IXIC) · 标普 500 (.SPX) · 伯克希尔 (BRK.B)", palette.muted, 12, false));
        LinearLayout wpRow = new LinearLayout(this);
        wpRow.setOrientation(LinearLayout.HORIZONTAL);
        wpRow.setPadding(0, dp(8), 0, 0);
        Button wpLandBtn = makePrimaryBtn("刷新并设为横屏桌面+锁屏");
        wpLandBtn.setOnClickListener(v -> applyKLineWallpaper("landscape", true, true));
        Button wpPortBtn = makeSecondaryBtn("设为竖屏壁纸");
        wpPortBtn.setOnClickListener(v -> applyKLineWallpaper("portrait", true, false));
        wpRow.addView(wpLandBtn, halfLp);
        wpRow.addView(wpPortBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        wpCard.addView(wpRow);
        box.addView(wpCard);

        // 2. Global Theme & Display Controls
        LinearLayout displayCard = makeCard();
        displayCard.addView(makeLabel("全局外观主题（Web 与原生壳同步）", palette.text, 14, true));
        LinearLayout themeRow = new LinearLayout(this);
        themeRow.setOrientation(LinearLayout.HORIZONTAL);
        themeRow.setPadding(0, dp(6), 0, dp(10));
        String[][] themes = {
                {"obsidian", "曜石"},
                {"amber", "琥珀"},
                {"clay", "暖纸"},
                {"nordic", "冰白"}
        };
        themeBtns = new Button[themes.length];
        for (int i = 0; i < themes.length; i++) {
            final String tid = themes[i][0];
            final String tlabel = themes[i][1];
            Button tb = tid.equals(currentThemeId) ? makePrimaryBtn(tlabel) : makeSecondaryBtn(tlabel);
            tb.setOnClickListener(v -> {
                applyThemePreset(tid, true);
                Toast.makeText(this, "全局主题已切换：" + tlabel, Toast.LENGTH_SHORT).show();
            });
            themeBtns[i] = tb;
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < themes.length - 1) tlp.setMargins(0, 0, dp(5), 0);
            themeRow.addView(tb, tlp);
        }
        displayCard.addView(themeRow);

        zoomLabel = makeLabel("字体与显示比例（当前 " + currentZoom + "%）", palette.text, 14, true);
        displayCard.addView(zoomLabel);

        LinearLayout zoomRow = new LinearLayout(this);
        zoomRow.setOrientation(LinearLayout.HORIZONTAL);
        zoomRow.setPadding(0, dp(6), 0, dp(10));
        int[] zooms = {85, 95, 100, 110, 120};
        zoomBtns = new Button[zooms.length];
        for (int i = 0; i < zooms.length; i++) {
            final int z = zooms[i];
            Button zb = (z == currentZoom) ? makePrimaryBtn(z + "%") : makeSecondaryBtn(z + "%");
            zb.setOnClickListener(v -> {
                currentZoom = z;
                webView.getSettings().setTextZoom(z);
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt(KEY_TEXT_ZOOM, z).apply();
                zoomLabel.setText("字体与显示比例（当前 " + z + "%）");
                for (int j = 0; j < zooms.length; j++) {
                    styleSegmentBtn(zoomBtns[j], zooms[j] == z);
                }
                Toast.makeText(this, "显示比例已设为 " + z + "%", Toast.LENGTH_SHORT).show();
            });
            zoomBtns[i] = zb;
            LinearLayout.LayoutParams zlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < zooms.length - 1) zlp.setMargins(0, 0, dp(5), 0);
            zoomRow.addView(zb, zlp);
        }
        displayCard.addView(zoomRow);

        linkModeLabel = makeLabel("外链打开策略（当前：" + linkModeDisplay(linkMode) + "）", palette.text, 14, true);
        displayCard.addView(linkModeLabel);

        LinearLayout linkRow = new LinearLayout(this);
        linkRow.setOrientation(LinearLayout.HORIZONTAL);
        linkRow.setPadding(0, dp(6), 0, 0);
        String[][] modes = {{"external", "Chrome"}, {"inapp", "应用内"}, {"ask", "每次询问"}};
        linkModeBtns = new Button[modes.length];
        for (int i = 0; i < modes.length; i++) {
            final String mKey = modes[i][0];
            final String mLabel = modes[i][1];
            Button mb = mKey.equals(linkMode) ? makePrimaryBtn(mLabel) : makeSecondaryBtn(mLabel);
            mb.setOnClickListener(v -> {
                linkMode = mKey;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_LINK_MODE, mKey).apply();
                linkModeLabel.setText("外链打开策略（当前：" + linkModeDisplay(mKey) + "）");
                for (int j = 0; j < modes.length; j++) {
                    styleSegmentBtn(linkModeBtns[j], modes[j][0].equals(mKey));
                }
                Toast.makeText(this, "外链打开策略：" + mLabel, Toast.LENGTH_SHORT).show();
            });
            linkModeBtns[i] = mb;
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < modes.length - 1) mlp.setMargins(0, 0, dp(6), 0);
            linkRow.addView(mb, mlp);
        }
        displayCard.addView(linkRow);

        LinearLayout utilRow = new LinearLayout(this);
        utilRow.setOrientation(LinearLayout.HORIZONTAL);
        utilRow.setPadding(0, dp(8), 0, 0);
        Button openChromeBtn = makeSecondaryBtn("Chrome 打开当前页");
        openChromeBtn.setOnClickListener(v -> {
            String cur = webView.getUrl();
            if (cur != null && cur.startsWith("http")) {
                safeStartIntent(new Intent(Intent.ACTION_VIEW, Uri.parse(cur)));
            }
        });
        Button clearCacheBtn = makeSecondaryBtn("清缓存重载");
        clearCacheBtn.setOnClickListener(v -> {
            webView.clearCache(true);
            toggleHub(false);
            webView.reload();
            Toast.makeText(this, "已清理缓存并刷新", Toast.LENGTH_SHORT).show();
        });
        utilRow.addView(openChromeBtn, halfLp);
        utilRow.addView(clearCacheBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        displayCard.addView(utilRow);
        box.addView(displayCard);

        // 3. Connection Mode Card
        LinearLayout connCard = makeCard();
        connCard.addView(makeLabel("连接通道（本机常驻 / USB / Wi-Fi / 蓝牙 PAN）", palette.text, 14, true));

        urlInput = makeInput(currentBaseUrl, "当前生效地址，如 http://127.0.0.1:8790");
        connCard.addView(urlInput);

        lanInput = makeInput(lanUrl, "Mac 局域网 / 蓝牙 PAN 地址，如 http://192.168.1.37:8791");
        connCard.addView(lanInput);

        LinearLayout presetRow = new LinearLayout(this);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        presetRow.setPadding(0, dp(8), 0, 0);

        Button bLocal = makePrimaryBtn("本机 / USB");
        bLocal.setOnClickListener(v -> applyBaseUrl(DEFAULT_LOCAL_URL));

        Button bLan = makeSecondaryBtn("Wi-Fi / 蓝牙");
        bLan.setOnClickListener(v -> {
            String lan = lanInput.getText().toString().trim();
            if (!lan.isEmpty()) {
                savedLanUrl = lan;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_LAN_URL, lan).apply();
                applyBaseUrl(lan);
            }
        });

        Button bApply = makeSecondaryBtn("应用地址");
        bApply.setOnClickListener(v -> applyBaseUrl(urlInput.getText().toString().trim()));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(0, 0, dp(6), 0);
        presetRow.addView(bLocal, lp);
        presetRow.addView(bLan, lp);
        presetRow.addView(bApply, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        connCard.addView(presetRow);

        Button bEmbedded = makeSecondaryBtn("切换到手机内置零依赖引擎 (:8792)");
        bEmbedded.setOnClickListener(v -> applyBaseUrl(EMBEDDED_URL));
        connCard.addView(bEmbedded, fullLp);
        box.addView(connCard);

        // 4. Ecosystem Launcher Card
        LinearLayout appCard = makeCard();
        appCard.addView(makeLabel("手机内置 Linux / Wiki / 互联与常驻工具", palette.text, 14, true));
        appCard.addView(makeAppButton("打开 Termux（小 Linux · Claude DeepSeek / Gemini CLI）", "com.termux", null));
        appCard.addView(makeAppButton("打开 Obsidian（MyWiki 离线双链库）", "md.obsidian", "market://details?id=md.obsidian"));
        appCard.addView(makeAppButton("打开 Syncthing（Wi-Fi / 蓝牙 PAN 双向同步）", "com.github.catfriend1.syncthingfork", null));
        String clashPkg = getPackageManager().getLaunchIntentForPackage("com.github.metacubex.clash.meta") != null
                ? "com.github.metacubex.clash.meta" : "com.github.kr328.clash";
        appCard.addView(makeAppButton("打开 Clash（VPN / TUN 常驻管理）", clashPkg, null));

        Button btBtn = makeSecondaryBtn("系统蓝牙设置（开启蓝牙网络共享 / PAN）");
        btBtn.setOnClickListener(v -> safeStartIntent(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
        appCard.addView(btBtn, fullLp);

        Button vpnBtn = makeSecondaryBtn("系统 VPN 设置（开启 Clash「始终开启的 VPN」）");
        vpnBtn.setOnClickListener(v -> safeStartIntent(new Intent(Settings.ACTION_VPN_SETTINGS)));
        appCard.addView(vpnBtn, fullLp);

        box.addView(appCard);
        return sv;
    }

    private void showHubGitHubDialog() {
        GitHubSyncClient.Config cfg = GitHubSyncClient.loadConfig(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(18), dp(10), dp(18), dp(4));

        EditText etOwner = makeInput(cfg.owner, "GitHub Owner（如 leochame）");
        EditText etRepo = makeInput(cfg.repo, "Repository（如 my-wiki）");
        EditText etBranch = makeInput(cfg.branch, "Branch（如 codex/ai-infra-glossary）");
        EditText etToken = makeInput(cfg.token, "GitHub Personal Access Token");
        etToken.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        form.addView(makeLabel("Owner / 用户名", palette.text, 12, false));
        form.addView(etOwner);
        form.addView(makeLabel("Repository / 仓库名", palette.text, 12, false));
        form.addView(etRepo);
        form.addView(makeLabel("Branch / 目标分支", palette.text, 12, false));
        form.addView(etBranch);
        form.addView(makeLabel("Token（仅存本机私有配置，绝不写入仓库）", palette.text, 12, false));
        form.addView(etToken);

        new AlertDialog.Builder(this)
                .setTitle("GitHub 远程同步配置")
                .setView(form)
                .setPositiveButton("保存并测试", (d, w) -> {
                    GitHubSyncClient.saveConfig(this,
                            etOwner.getText().toString(),
                            etRepo.getText().toString(),
                            etBranch.getText().toString(),
                            etToken.getText().toString());
                    GitHubSyncClient.Config next = GitHubSyncClient.loadConfig(this);
                    executor.execute(() -> {
                        try {
                            String info = GitHubSyncClient.testConnection(next);
                            mainHandler.post(() -> {
                                Toast.makeText(this, "GitHub 连接成功: " + info, Toast.LENGTH_SHORT).show();
                                applyThemePreset(currentThemeId, false);
                            });
                        } catch (Exception e) {
                            mainHandler.post(() -> Toast.makeText(this, "连接失败: " + e.getMessage(), Toast.LENGTH_LONG).show());
                        }
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void syncPullAllFromHub() {
        GitHubSyncClient.Config cfg = GitHubSyncClient.loadConfig(this);
        if (!cfg.isReady()) {
            showHubGitHubDialog();
            return;
        }
        Toast.makeText(this, "正在从 GitHub 拉取手写笔记...", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            try {
                HandwritingNoteStore store = new HandwritingNoteStore(this);
                int n = GitHubSyncClient.pullHandwritingNotes(cfg, store);
                mainHandler.post(() -> Toast.makeText(this, "已拉取 " + n + " 个文件到本地 Vault", Toast.LENGTH_SHORT).show());
            } catch (Exception e) {
                mainHandler.post(() -> Toast.makeText(this, "拉取失败: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    private void pushSingleFileToGitHub(String relPath) {
        GitHubSyncClient.Config cfg = GitHubSyncClient.loadConfig(this);
        if (!cfg.isReady()) {
            showHubGitHubDialog();
            return;
        }
        Toast.makeText(this, "正在推送 " + relPath + " 到 GitHub...", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            try {
                HandwritingNoteStore store = new HandwritingNoteStore(this);
                java.util.List<String> files = java.util.Collections.singletonList(relPath);
                String sha = GitHubSyncClient.pushFilesAtomic(cfg, store, files, "note: update " + relPath);
                mainHandler.post(() -> Toast.makeText(this, "已推送 GitHub · Commit " + sha, Toast.LENGTH_SHORT).show());
            } catch (Exception e) {
                mainHandler.post(() -> Toast.makeText(this, "GitHub 推送失败: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        int code = event.getKeyCode();
        // Forward Huawei MatePad M-Pencil double-tap (KeyEvent 131 / stylus button) directly into WebView inline ink blocks!
        if (code == 131 || code == 308 || code == 309) {
            if (event.getAction() == android.view.KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && webView != null) {
                webView.evaluateJavascript("window.dispatchEvent(new CustomEvent('mywiki:stylus-double-tap'));", null);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void syncPushAllFromHub() {
        GitHubSyncClient.Config cfg = GitHubSyncClient.loadConfig(this);
        if (!cfg.isReady()) {
            showHubGitHubDialog();
            return;
        }
        Toast.makeText(this, "正在打包推送全部手写笔记到 GitHub...", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            try {
                HandwritingNoteStore store = new HandwritingNoteStore(this);
                java.util.List<String> rels = new java.util.ArrayList<>();
                java.io.File hwDir = store.getHandwritingDir();
                java.io.File[] mds = hwDir.listFiles();
                if (mds != null) {
                    for (java.io.File f : mds) {
                        if (f.isFile() && f.getName().endsWith(".md")) {
                            rels.add(HandwritingNoteStore.HANDWRITING_REL_DIR + "/" + f.getName());
                        }
                    }
                }
                java.io.File assetsDir = store.getAssetsDir();
                java.io.File[] assets = assetsDir.listFiles();
                if (assets != null) {
                    for (java.io.File f : assets) {
                        if (f.isFile() && (f.getName().endsWith(".svg") || f.getName().endsWith(".ink.json"))) {
                            rels.add(HandwritingNoteStore.ASSETS_REL_DIR + "/" + f.getName());
                        }
                    }
                }
                String sha = GitHubSyncClient.pushFilesAtomic(cfg, store, rels,
                        "handwriting: sync all tablet notes (" + rels.size() + " files)");
                mainHandler.post(() -> Toast.makeText(this, "已推送 " + rels.size() + " 个文件 · Commit " + sha, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                mainHandler.post(() -> Toast.makeText(this, "推送失败: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    private String linkModeDisplay(String m) {
        if ("inapp".equals(m)) return "应用内打开";
        if ("ask".equals(m)) return "每次询问";
        return "系统浏览器";
    }

    private void copyToClipboard(String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("MyWiki URL", text));
            Toast.makeText(this, "已复制链接", Toast.LENGTH_SHORT).show();
        }
    }

    private Button makeAppButton(String label, String pkg, String fallbackUri) {
        Button btn = makeSecondaryBtn(label);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(8), 0, 0);
        btn.setLayoutParams(lp);
        btn.setOnClickListener(v -> {
            Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
            if (launch != null) {
                startActivity(launch);
            } else if (fallbackUri != null) {
                safeStartIntent(new Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUri)));
            } else {
                Toast.makeText(this, "未安装: " + pkg + "（安装包已在 Download/MyWiki-Setup）", Toast.LENGTH_LONG).show();
            }
        });
        return btn;
    }

    private void safeStartIntent(Intent intent) {
        try {
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开目标页面: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void applyBaseUrl(String raw) {
        if (raw == null || raw.isEmpty()) return;
        String normalized = raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
        if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
            normalized = "http://" + normalized;
        }
        currentBaseUrl = normalized;
        if (urlInput != null) urlInput.setText(currentBaseUrl);
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_BASE_URL, currentBaseUrl).apply();
        checkHealth();
        toggleHub(false);
        selectNav(0);
        webView.loadUrl(currentBaseUrl + "/" + currentHash);
    }

    private void loadTab(String hash) {
        currentHash = hash;
        String loadedUrl = webView.getUrl();
        if (loadedUrl != null && loadedUrl.startsWith(currentBaseUrl)) {
            webView.evaluateJavascript("window.location.hash = '" + hash + "';", null);
        } else {
            webView.loadUrl(currentBaseUrl + "/" + hash);
        }
    }

    private void showOfflineFallback(String url, String err) {
        String html = "<!doctype html><html><head><meta charset='utf-8'/>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1,maximum-scale=1'/>"
                + "</head><body style='margin:0;background:" + palette.bg + ";color:" + palette.text + ";font-family:sans-serif;padding:20px;font-size:15px;line-height:1.6;'>"
                + "<h2 style='color:" + palette.text + ";margin:0 0 10px;font-size:20px;'>MyWiki 正在等待本机服务</h2>"
                + "<p style='color:" + palette.muted + ";word-break:break-all;font-size:13px;'>目标地址：" + url + "<br/>原因：" + err + "</p>"
                + "<button onclick='MyWikiBridge.startLocalDaemon()' style='width:100%;padding:12px;margin:10px 0 14px;border:none;border-radius:10px;background:" + palette.primaryBg + ";color:" + palette.primaryFg + ";font-size:15px;font-weight:700;'>一键拉起手机本机独立服务（脱离电脑）</button>"
                + "<div style='background:" + palette.card + ";border:1px solid " + palette.border + ";border-radius:10px;padding:14px;font-size:14px;line-height:1.8;'>"
                + "<b>其他方式：</b><br/>"
                + "1. 点右下角「控制台」切换本机 / Wi-Fi / 蓝牙通道<br/>"
                + "2. 或切换到内置零依赖引擎 (:8792)"
                + "</div></body></html>";
        webView.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
    }

    private void checkHealth() {
        final String checkUrl = currentBaseUrl + "/api/health";
        executor.execute(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(checkUrl).openConnection();
                conn.setConnectTimeout(2500);
                conn.setReadTimeout(2500);
                int code = conn.getResponseCode();
                if (code == 200) {
                    BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream()));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                    br.close();
                    JSONObject obj = new JSONObject(sb.toString());
                    String app = obj.optString("app", "MyWiki");
                    int files = obj.optInt("indexed_files", 0);
                    boolean northstar = obj.optBoolean("northstar_online", false);
                    StringBuilder prov = new StringBuilder();
                    JSONArray arr = obj.optJSONArray("providers");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject p = arr.getJSONObject(i);
                            if (p.optBoolean("available", false)) {
                                if (prov.length() > 0) prov.append(" · ");
                                prov.append(p.optString("label", p.optString("id")));
                            }
                        }
                    }
                    String detail = "地址: " + currentBaseUrl
                            + "\n索引文档: " + files
                            + " | 投研: " + (northstar ? "在线" : "离线")
                            + "\nCLI: " + (prov.length() > 0 ? prov.toString() : "待配置");
                    lastStatusOnline = true;
                    lastStatusText = "● 已连接 · " + app;
                    lastStatusDetail = detail;
                    mainHandler.post(this::restoreStatusView);
                    return;
                }
                throw new Exception("HTTP " + code);
            } catch (Exception e) {
                lastStatusOnline = false;
                lastStatusText = "○ 未连接到后端";
                lastStatusDetail = "目标: " + currentBaseUrl + "\n" + e.getMessage();
                mainHandler.post(this::restoreStatusView);
            }
        });
    }

    private TextView makeHeading(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor(palette.text));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, 0, 0, dp(12));
        return tv;
    }

    private TextView makeLabel(String text, String hexColor, int sp, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor(hexColor));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(2), 0, dp(4));
        return tv;
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(borderedBg(palette.card, palette.border, 10));
        card.setPadding(dp(14), dp(12), dp(14), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(10));
        card.setLayoutParams(lp);
        return card;
    }

    private EditText makeInput(String value, String hint) {
        EditText et = new EditText(this);
        et.setText(value);
        et.setHint(hint);
        et.setHintTextColor(Color.parseColor(palette.muted));
        et.setTextColor(Color.parseColor(palette.text));
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        et.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        et.setBackground(borderedBg(palette.bg, palette.border, 8));
        et.setPadding(dp(10), dp(9), dp(10), dp(9));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(6), 0, 0);
        et.setLayoutParams(lp);
        return et;
    }

    private Button makePrimaryBtn(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(dp(8), dp(8), dp(8), dp(8));
        styleSegmentBtn(b, true);
        return b;
    }

    private Button makeSecondaryBtn(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setTypeface(Typeface.DEFAULT);
        b.setPadding(dp(8), dp(8), dp(8), dp(8));
        styleSegmentBtn(b, false);
        return b;
    }

    private void styleSegmentBtn(Button b, boolean active) {
        if (active) {
            b.setTextColor(Color.parseColor(palette.primaryFg));
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setBackground(borderedBg(palette.primaryBg, palette.primaryBg, 8));
        } else {
            b.setTextColor(Color.parseColor(palette.text));
            b.setTypeface(Typeface.DEFAULT);
            b.setBackground(borderedBg(palette.surface2, palette.border, 8));
        }
    }

    private GradientDrawable borderedBg(String fillHex, String strokeHex, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(fillHex));
        gd.setStroke(dp(1), Color.parseColor(strokeHex));
        gd.setCornerRadius(dp(radiusDp));
        return gd;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configureWebViewInstance(WebView wv) {
        wv.setBackgroundColor(Color.parseColor(palette.bg));
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(false);
        ws.setTextZoom(currentZoom);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setSupportMultipleWindows(true);
        ws.setJavaScriptCanOpenWindowsAutomatically(true);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        ws.setUserAgentString(ws.getUserAgentString() + " MyWikiAndroid/2.2");
        wv.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        if (Build.VERSION.SDK_INT >= 26) {
            wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        }
        wv.addJavascriptInterface(new Object() {
            @android.webkit.JavascriptInterface
            public void startLocalDaemon() {
                mainHandler.post(() -> {
                    currentBaseUrl = DEFAULT_LOCAL_URL;
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_BASE_URL, DEFAULT_LOCAL_URL).apply();
                    if (urlInput != null) urlInput.setText(DEFAULT_LOCAL_URL);
                    triggerTermuxLocalDaemon(false);
                });
            }

            @android.webkit.JavascriptInterface
            public void syncTheme(String preset) {
                if (preset == null || preset.equals(currentThemeId)) return;
                mainHandler.post(() -> applyThemePreset(preset, false));
            }

            @android.webkit.JavascriptInterface
            public boolean supportsHandwriting() {
                return true;
            }

            @android.webkit.JavascriptInterface
            public void openHandwriting(String pathOrSlug, String title) {
                mainHandler.post(() -> launchHandwritingStudio(pathOrSlug, title));
            }

            @android.webkit.JavascriptInterface
            public void setFullscreenChrome(boolean hidden) {
                mainHandler.post(() -> {
                    if (bottomBarWrap != null) {
                        bottomBarWrap.setVisibility(hidden ? View.GONE : View.VISIBLE);
                    }
                });
            }

            @android.webkit.JavascriptInterface
            public void setCanvasMode(boolean active) {
                mainHandler.post(() -> applyNativeCanvasMode(active));
            }

            @android.webkit.JavascriptInterface
            public void setKeyboardLocked(boolean locked) {
                mainHandler.post(() -> applyKeyboardLock(locked));
            }

            @android.webkit.JavascriptInterface
            public void hideKeyboard() {
                mainHandler.post(() -> dismissSoftKeyboard());
            }

            @android.webkit.JavascriptInterface
            public void pushFileToGitHub(String relPath) {
                if (relPath == null || relPath.trim().isEmpty()) return;
                mainHandler.post(() -> pushSingleFileToGitHub(relPath.trim()));
            }

            @android.webkit.JavascriptInterface
            public void setKLineWallpaper(String mode, boolean includeLockscreen) {
                mainHandler.post(() -> applyKLineWallpaper(mode, includeLockscreen, true));
            }
        }, "MyWikiBridge");
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleExternalOrInternalUri(request.getUrl());
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean reload) {
                super.doUpdateVisitedHistory(view, url, reload);
                syncRoute(url);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                syncRoute(url);
                dismissSplashOverlay();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                dismissSplashOverlay();
                if (request.isForMainFrame()) {
                    showOfflineFallback(currentBaseUrl, String.valueOf(error.getDescription()));
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                mainHandler.post(() -> {
                    try {
                        contentFrame.removeView(view);
                        view.destroy();
                        webView = new CanvasWebView(MainActivity.this);
                        webView.suppressKeyboard = canvasModeActive;
                        configureWebViewInstance(webView);
                        contentFrame.addView(webView, 0, new FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                        webView.loadUrl(currentBaseUrl + "/" + currentHash);
                    } catch (Throwable ignored) {
                    }
                });
                return true;
            }
        });
    }

    @Override
    public void onBackPressed() {
        if (canvasModeActive && webView != null) {
            webView.evaluateJavascript("window.dispatchEvent(new CustomEvent('mywiki:exit-canvas-mode'));", null);
            return;
        }
        if (hubVisible) {
            toggleHub(false);
        } else if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            long now = System.currentTimeMillis();
            if (now - lastBackPressMs < 2000) {
                // Move to background instead of destroying process & embedded server
                moveTaskToBack(true);
            } else {
                lastBackPressMs = now;
                Toast.makeText(this, "再按一次返回将 MyWiki 切到后台（保持服务常驻）", Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override
    protected void onDestroy() {
        if (embeddedServer != null) embeddedServer.stop();
        executor.shutdownNow();
        super.onDestroy();
    }
}
