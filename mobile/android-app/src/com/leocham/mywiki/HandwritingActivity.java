package com.leocham.mywiki;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Tablet-first native M-Pencil Handwriting Studio for MyWiki.
 * Supports:
 * - Huawei NearLink M-Pencil pressure, tilt, double-tap (KeyEvent 131 / stylus button) Pen<->Eraser toggle
 * - True palm rejection (stylus writes, finger pans/zooms, 2-finger tap undoes)
 * - Adaptive dual-pane layout (Parallel Vision / Multi-Window / Floating Window / Dock resize safe)
 * - Multi-page notes persisted to Vault (.md + .ink.json + .svg) + 1-click atomic GitHub push/pull
 */
public class HandwritingActivity extends Activity {
    public static final String EXTRA_NOTE_SLUG = "note_slug";
    public static final String EXTRA_NOTE_TITLE = "note_title";
    public static final String EXTRA_SAVED_MD_PATH = "saved_md_path";
    private static final int PICK_BG_IMAGE_REQ = 2001;

    // Huawei MatePad M-Pencil double-tap keycode (verified on MatePad 11.5"S HarmonyOS 4.2)
    private static final int HUAWEI_STYLUS_DOUBLE_TAP_KEYCODE = 131;
    private static final int ANDROID_STYLUS_BUTTON_PRIMARY = 308;
    private static final int ANDROID_STYLUS_BUTTON_SECONDARY = 309;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private HandwritingNoteStore store;
    private HandwritingNoteStore.NoteDoc currentDoc;
    private int currentPageIdx = 0;
    private boolean dirty = false;
    private String lastSavedMdPath = null;
    private boolean sidebarOpen = true;

    private LinearLayout rootLayout;
    private LinearLayout sidebarPane;
    private LinearLayout sidebarListBox;
    private EditText titleInput;
    private InkCanvasView canvasView;
    private TextView pageIndicator;
    private TextView hudPill;
    private TextView saveStatusText;

    private Button btnFountain, btnPen, btnHighlighter, btnEraser, btnLasso, btnDeleteSel;
    private Button btnWidthThin, btnWidthMed, btnWidthThick;
    private Button btnPaperStyle, btnDarkPaper, btnPalmReject, btnShapeAssist;
    private View[] colorSwatches;
    private final int[] paletteColors = {
            0xFF1C2029, // Ink Black
            0xFF1D4ED8, // Cobalt Blue
            0xFFDC2626, // Crimson Red
            0xFF15803D, // Forest Green
            0xFFD97706, // Amber Gold
            0xFFF3F4F6  // Chalk White (for dark paper)
    };

    private final Runnable hideHudRunnable = () -> {
        if (hudPill != null) hudPill.setVisibility(View.GONE);
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new HandwritingNoteStore(this);

        sidebarOpen = isWideScreen();

        buildUi();
        setContentView(rootLayout);
        applySystemBars();

        String reqSlug = getIntent().getStringExtra(EXTRA_NOTE_SLUG);
        String reqTitle = getIntent().getStringExtra(EXTRA_NOTE_TITLE);
        if (reqSlug != null && !reqSlug.trim().isEmpty()) {
            openNote(store.loadOrCreate(reqSlug, reqTitle));
        } else {
            List<HandwritingNoteStore.NoteSummary> existing = store.listNotes();
            if (!existing.isEmpty()) {
                openNote(store.loadOrCreate(existing.get(0).slug, existing.get(0).title));
            } else {
                openNote(new HandwritingNoteStore.NoteDoc(
                        HandwritingNoteStore.defaultSlug(),
                        HandwritingNoteStore.defaultTitle()));
            }
        }
        refreshSidebarList();
    }

    private boolean isWideScreen() {
        Configuration cfg = getResources().getConfiguration();
        return cfg.screenWidthDp >= 720;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // Seamlessly adapt to HarmonyOS Multi-Window / Split-Screen / Floating Window / Dock resize
        boolean wide = newConfig.screenWidthDp >= 720;
        if (!wide && sidebarOpen) {
            setSidebarVisible(false);
        } else if (wide && !sidebarOpen) {
            setSidebarVisible(true);
        }
        if (canvasView != null) {
            canvasView.post(canvasView::resetZoom);
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code == HUAWEI_STYLUS_DOUBLE_TAP_KEYCODE
                || code == ANDROID_STYLUS_BUTTON_PRIMARY
                || code == ANDROID_STYLUS_BUTTON_SECONDARY) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                if (canvasView != null) {
                    canvasView.toggleEraserByStylusDoubleTap();
                }
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void applySystemBars() {
        try {
            getWindow().setStatusBarColor(Color.parseColor("#11141B"));
            getWindow().setNavigationBarColor(Color.parseColor("#11141B"));
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController ctrl = getWindow().getInsetsController();
                if (ctrl != null) {
                    ctrl.setSystemBarsAppearance(0,
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void buildUi() {
        rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setBackgroundColor(Color.parseColor("#11141B"));
        rootLayout.setOnApplyWindowInsetsListener((v, insets) -> {
            int top, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
                top = sys.top;
                bottom = sys.bottom;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(0, top, 0, bottom);
            return insets;
        });

        // 1. Top Header Bar
        rootLayout.addView(buildHeaderBar(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 2. Ink Tool Strip (horizontally scrollable for narrow split-screen windows)
        rootLayout.addView(buildToolBar(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 3. Main Adaptive Split Body (Left Sidebar + Right Canvas)
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        rootLayout.addView(body, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Left Sidebar ("平行视界" style note explorer)
        sidebarPane = buildSidebar();
        sidebarPane.setVisibility(sidebarOpen ? View.VISIBLE : View.GONE);
        body.addView(sidebarPane, new LinearLayout.LayoutParams(dp(236), ViewGroup.LayoutParams.MATCH_PARENT));

        // Right Canvas Container with floating HUD pill
        FrameLayout canvasWrap = new FrameLayout(this);
        body.addView(canvasWrap, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        canvasView = new InkCanvasView(this);
        canvasView.setAssetsDir(store.getAssetsDir());
        canvasView.setListener(new InkCanvasView.Listener() {
            @Override
            public void onDocumentModified() {
                dirty = true;
                updateSaveBadge();
            }

            @Override
            public void onToolChanged(String tool) {
                refreshToolHighlights();
            }

            @Override
            public void onSelectionChanged(int count) {
                if (btnDeleteSel != null) {
                    btnDeleteSel.setVisibility(count > 0 ? View.VISIBLE : View.GONE);
                }
            }

            @Override
            public void onHudMessage(String msg) {
                showHud(msg);
            }
        });
        canvasWrap.addView(canvasView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        hudPill = new TextView(this);
        hudPill.setTextColor(Color.WHITE);
        hudPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hudPill.setTypeface(Typeface.DEFAULT_BOLD);
        hudPill.setPadding(dp(14), dp(7), dp(14), dp(7));
        hudPill.setBackground(pillBg("#DD1E2430", "#4B5563", 18));
        hudPill.setVisibility(View.GONE);
        FrameLayout.LayoutParams hudLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hudLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        hudLp.topMargin = dp(12);
        canvasWrap.addView(hudPill, hudLp);

        refreshToolHighlights();
        refreshColorSwatches();
        refreshWidthButtons();
    }

    private View buildHeaderBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.parseColor("#161A23"));
        bar.setPadding(dp(8), dp(6), dp(8), dp(6));

        Button backBtn = chipBtn("← 返回", false);
        backBtn.setOnClickListener(v -> finishWithSave());
        bar.addView(backBtn, marginEnd(dp(6)));

        Button toggleListBtn = chipBtn("≡ 笔记", false);
        toggleListBtn.setOnClickListener(v -> setSidebarVisible(!sidebarOpen));
        bar.addView(toggleListBtn, marginEnd(dp(8)));

        // Native EditText supports Huawei hiwrite (stylus-to-text) natively!
        titleInput = new EditText(this);
        titleInput.setSingleLine(true);
        titleInput.setTextColor(Color.parseColor("#F3F4F6"));
        titleInput.setHintTextColor(Color.parseColor("#9CA3AF"));
        titleInput.setHint("输入笔记标题（支持提笔手写）...");
        titleInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        titleInput.setTypeface(Typeface.DEFAULT_BOLD);
        titleInput.setBackground(pillBg("#0F1218", "#2B3240", 8));
        titleInput.setPadding(dp(10), dp(6), dp(10), dp(6));
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMargins(0, 0, dp(8), 0);
        bar.addView(titleInput, titleLp);

        saveStatusText = new TextView(this);
        saveStatusText.setTextColor(Color.parseColor("#34D399"));
        saveStatusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        saveStatusText.setPadding(0, 0, dp(8), 0);
        bar.addView(saveStatusText);

        Button mdNoteBtn = chipBtn("文字备注", false);
        mdNoteBtn.setOnClickListener(v -> showTextNoteDialog());
        bar.addView(mdNoteBtn, marginEnd(dp(6)));

        Button saveBtn = chipBtn("保存", false);
        saveBtn.setOnClickListener(v -> saveCurrentNoteAsync(false, null));
        bar.addView(saveBtn, marginEnd(dp(6)));

        Button pushBtn = chipBtn("同步 GitHub", true);
        pushBtn.setOnClickListener(v -> saveAndPushToGitHub());
        bar.addView(pushBtn);

        return bar;
    }

    private View buildToolBar() {
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setBackgroundColor(Color.parseColor("#1B202B"));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(6), dp(8), dp(6));
        hsv.addView(row);

        // Tools
        btnFountain = chipBtn("压感钢笔", true);
        btnFountain.setOnClickListener(v -> canvasView.setTool(InkCanvasView.TOOL_FOUNTAIN));
        btnPen = chipBtn("圆珠笔", false);
        btnPen.setOnClickListener(v -> canvasView.setTool(InkCanvasView.TOOL_PEN));
        btnHighlighter = chipBtn("荧光笔", false);
        btnHighlighter.setOnClickListener(v -> canvasView.setTool(InkCanvasView.TOOL_HIGHLIGHTER));
        btnEraser = chipBtn("橡皮擦", false);
        btnEraser.setOnClickListener(v -> canvasView.setTool(InkCanvasView.TOOL_ERASER));
        btnLasso = chipBtn("套索", false);
        btnLasso.setOnClickListener(v -> canvasView.setTool(InkCanvasView.TOOL_LASSO));
        btnDeleteSel = chipBtn("删除选区", true);
        btnDeleteSel.setVisibility(View.GONE);
        btnDeleteSel.setOnClickListener(v -> canvasView.deleteSelectedStrokes());

        row.addView(btnFountain, marginEnd(dp(5)));
        row.addView(btnPen, marginEnd(dp(5)));
        row.addView(btnHighlighter, marginEnd(dp(5)));
        row.addView(btnEraser, marginEnd(dp(5)));
        row.addView(btnLasso, marginEnd(dp(5)));
        row.addView(btnDeleteSel, marginEnd(dp(8)));

        // Color swatches
        colorSwatches = new View[paletteColors.length];
        for (int i = 0; i < paletteColors.length; i++) {
            final int col = paletteColors[i];
            View dot = new View(this);
            dot.setOnClickListener(v -> {
                canvasView.setInkColor(col);
                refreshColorSwatches();
            });
            colorSwatches[i] = dot;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(24), dp(24));
            lp.setMargins(0, 0, dp(6), 0);
            row.addView(dot, lp);
        }
        row.addView(vDivider());

        // Widths
        btnWidthThin = chipBtn("细", false);
        btnWidthThin.setOnClickListener(v -> { canvasView.setBaseWidth(2.8f); refreshWidthButtons(); });
        btnWidthMed = chipBtn("中", true);
        btnWidthMed.setOnClickListener(v -> { canvasView.setBaseWidth(4.6f); refreshWidthButtons(); });
        btnWidthThick = chipBtn("粗", false);
        btnWidthThick.setOnClickListener(v -> { canvasView.setBaseWidth(8.2f); refreshWidthButtons(); });
        row.addView(btnWidthThin, marginEnd(dp(4)));
        row.addView(btnWidthMed, marginEnd(dp(4)));
        row.addView(btnWidthThick, marginEnd(dp(8)));
        row.addView(vDivider());

        // Paper & Palm Rejection
        btnPaperStyle = chipBtn("纸:方格", false);
        btnPaperStyle.setOnClickListener(v -> cyclePaperStyle());
        btnDarkPaper = chipBtn("浅色纸", false);
        btnDarkPaper.setOnClickListener(v -> toggleDarkPaper());
        btnPalmReject = chipBtn("仅笔写:开", true);
        btnPalmReject.setOnClickListener(v -> {
            boolean next = !canvasView.isStylusOnly();
            canvasView.setStylusOnly(next);
            btnPalmReject.setText(next ? "仅笔写:开" : "笔+手写");
            styleChip(btnPalmReject, next);
            showHud(next ? "已开启防手掌误触（仅 M-Pencil 落笔，手指平移/缩放）" : "已允许手指与手写笔同时书写");
        });
        row.addView(btnPaperStyle, marginEnd(dp(5)));
        row.addView(btnDarkPaper, marginEnd(dp(5)));
        row.addView(btnPalmReject, marginEnd(dp(5)));

        btnShapeAssist = chipBtn("一笔成形:关", false);
        btnShapeAssist.setOnClickListener(v -> {
            boolean next = !canvasView.isShapeAssist();
            canvasView.setShapeAssist(next);
            btnShapeAssist.setText(next ? "一笔成形:开" : "一笔成形:关");
            styleChip(btnShapeAssist, next);
            showHud(next ? "已开启一笔成形（自动规整直线/圆/矩形）" : "已关闭一笔成形");
        });
        row.addView(btnShapeAssist, marginEnd(dp(5)));

        Button bgImgBtn = chipBtn("底图", false);
        bgImgBtn.setOnClickListener(v -> pickBackgroundImage());
        row.addView(bgImgBtn, marginEnd(dp(5)));

        Button pngBtn = chipBtn("导PNG", false);
        pngBtn.setOnClickListener(v -> exportCurrentPagePng());
        row.addView(pngBtn, marginEnd(dp(8)));
        row.addView(vDivider());

        // Undo / Redo / Zoom / Clear
        Button undoBtn = chipBtn("撤销", false);
        undoBtn.setOnClickListener(v -> canvasView.undo());
        Button redoBtn = chipBtn("重做", false);
        redoBtn.setOnClickListener(v -> canvasView.redo());
        Button fitBtn = chipBtn("适配", false);
        fitBtn.setOnClickListener(v -> canvasView.resetZoom());
        Button clearBtn = chipBtn("清页", false);
        clearBtn.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("清空当前页")
                .setMessage("清空后可通过「撤销」找回，确定清空第 " + (currentPageIdx + 1) + " 页吗？")
                .setPositiveButton("清空", (d, w) -> canvasView.clearCurrentPage())
                .setNegativeButton("取消", null)
                .show());
        row.addView(undoBtn, marginEnd(dp(4)));
        row.addView(redoBtn, marginEnd(dp(4)));
        row.addView(fitBtn, marginEnd(dp(4)));
        row.addView(clearBtn, marginEnd(dp(8)));
        row.addView(vDivider());

        // Multi-Page navigation
        Button prevPageBtn = chipBtn("‹", false);
        prevPageBtn.setOnClickListener(v -> switchPage(currentPageIdx - 1));
        pageIndicator = new TextView(this);
        pageIndicator.setTextColor(Color.parseColor("#E5E7EB"));
        pageIndicator.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        pageIndicator.setPadding(dp(6), 0, dp(6), 0);
        Button nextPageBtn = chipBtn("›", false);
        nextPageBtn.setOnClickListener(v -> switchPage(currentPageIdx + 1));
        Button addPageBtn = chipBtn("+ 新页", false);
        addPageBtn.setOnClickListener(v -> addNewPage());
        Button delPageBtn = chipBtn("删页", false);
        delPageBtn.setOnClickListener(v -> deleteCurrentPage());

        row.addView(prevPageBtn, marginEnd(dp(2)));
        row.addView(pageIndicator);
        row.addView(nextPageBtn, marginEnd(dp(4)));
        row.addView(addPageBtn, marginEnd(dp(4)));
        row.addView(delPageBtn);

        return hsv;
    }

    private LinearLayout buildSidebar() {
        LinearLayout side = new LinearLayout(this);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setBackgroundColor(Color.parseColor("#141821"));
        side.setPadding(dp(10), dp(10), dp(10), dp(10));

        TextView head = new TextView(this);
        head.setText("手写笔记库");
        head.setTextColor(Color.parseColor("#F3F4F6"));
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setPadding(dp(2), 0, 0, dp(8));
        side.addView(head);

        Button newBtn = chipBtn("+ 新建手写笔记", true);
        newBtn.setOnClickListener(v -> {
            if (dirty) saveCurrentNoteAsync(true, this::createFreshNote);
            else createFreshNote();
        });
        side.addView(newBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout ghRow = new LinearLayout(this);
        ghRow.setOrientation(LinearLayout.HORIZONTAL);
        ghRow.setPadding(0, dp(6), 0, dp(8));
        Button pullBtn = chipBtn("拉取 GitHub", false);
        pullBtn.setOnClickListener(v -> pullFromGitHub());
        Button cfgBtn = chipBtn("GitHub 设置", false);
        cfgBtn.setOnClickListener(v -> showGitHubConfigDialog(null));
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        half.setMargins(0, 0, dp(5), 0);
        ghRow.addView(pullBtn, half);
        ghRow.addView(cfgBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        side.addView(ghRow);

        ScrollView sv = new ScrollView(this);
        sidebarListBox = new LinearLayout(this);
        sidebarListBox.setOrientation(LinearLayout.VERTICAL);
        sv.addView(sidebarListBox);
        side.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView hint = new TextView(this);
        hint.setText("M-Pencil 双击切橡皮\n双指轻点撤销 · 双指缩放\n文件位置: notes/handwriting/");
        hint.setTextColor(Color.parseColor("#6B7280"));
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        hint.setPadding(dp(2), dp(8), dp(2), 0);
        side.addView(hint);

        return side;
    }

    private void setSidebarVisible(boolean visible) {
        sidebarOpen = visible;
        if (sidebarPane != null) {
            sidebarPane.setVisibility(visible ? View.VISIBLE : View.GONE);
        }
    }

    private void createFreshNote() {
        openNote(new HandwritingNoteStore.NoteDoc(
                HandwritingNoteStore.defaultSlug(),
                HandwritingNoteStore.defaultTitle()));
        refreshSidebarList();
        showHud("已新建空白手写笔记");
    }

    private void openNote(HandwritingNoteStore.NoteDoc doc) {
        this.currentDoc = doc;
        this.currentPageIdx = 0;
        this.dirty = false;
        titleInput.setText(doc.title);
        canvasView.setPaperStyle(doc.paperStyle, doc.darkPaper);
        canvasView.setPage(doc.pages.get(0));
        updatePaperButtons();
        updatePageIndicator();
        updateSaveBadge();
        refreshSidebarList();
    }

    private void switchPage(int targetIdx) {
        if (currentDoc == null || targetIdx < 0 || targetIdx >= currentDoc.pages.size()) return;
        currentPageIdx = targetIdx;
        canvasView.setPage(currentDoc.pages.get(currentPageIdx));
        updatePageIndicator();
    }

    private void addNewPage() {
        if (currentDoc == null) return;
        currentDoc.pages.add(new HandwritingNoteStore.Page());
        currentPageIdx = currentDoc.pages.size() - 1;
        canvasView.setPage(currentDoc.pages.get(currentPageIdx));
        dirty = true;
        updatePageIndicator();
        updateSaveBadge();
        showHud("已新增第 " + (currentPageIdx + 1) + " 页");
    }

    private void deleteCurrentPage() {
        if (currentDoc == null || currentDoc.pages.size() <= 1) {
            showHud("至少保留 1 页");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("删除当前页")
                .setMessage("确定删除第 " + (currentPageIdx + 1) + " 页吗？")
                .setPositiveButton("删除", (d, w) -> {
                    currentDoc.pages.remove(currentPageIdx);
                    if (currentPageIdx >= currentDoc.pages.size()) {
                        currentPageIdx = currentDoc.pages.size() - 1;
                    }
                    canvasView.setPage(currentDoc.pages.get(currentPageIdx));
                    dirty = true;
                    updatePageIndicator();
                    updateSaveBadge();
                    showHud("已删除页面");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void pickBackgroundImage() {
        HandwritingNoteStore.Page cur = currentDoc.pages.get(currentPageIdx);
        if (cur.bgImage != null && !cur.bgImage.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("底图批注")
                    .setItems(new String[]{"更换底图（从相册/文件选择）", "清除当前页底图"}, (d, which) -> {
                        if (which == 0) launchImagePicker();
                        else {
                            cur.bgImage = "";
                            canvasView.reloadBackgroundBitmap();
                            dirty = true;
                            updateSaveBadge();
                            showHud("已清除当前页底图");
                        }
                    })
                    .show();
        } else {
            launchImagePicker();
        }
    }

    private void launchImagePicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("image/*");
            startActivityForResult(intent, PICK_BG_IMAGE_REQ);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开图片选择器: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == PICK_BG_IMAGE_REQ && resultCode == RESULT_OK && data != null && data.getData() != null) {
            final android.net.Uri uri = data.getData();
            executor.execute(() -> {
                try (java.io.InputStream is = getContentResolver().openInputStream(uri)) {
                    if (is == null) return;
                    java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
                    String name = currentDoc.slug + "-bg-" + System.currentTimeMillis() + ".jpg";
                    HandwritingNoteStore.writeBytes(new java.io.File(store.getAssetsDir(), name), baos.toByteArray());
                    mainHandler.post(() -> {
                        currentDoc.pages.get(currentPageIdx).bgImage = name;
                        canvasView.reloadBackgroundBitmap();
                        dirty = true;
                        updateSaveBadge();
                        showHud("已导入底图，可直接用 M-Pencil 批注");
                    });
                } catch (Exception e) {
                    mainHandler.post(() -> Toast.makeText(this, "导入底图失败: " + e.getMessage(), Toast.LENGTH_LONG).show());
                }
            });
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private void exportCurrentPagePng() {
        android.graphics.Bitmap snap = canvasView.renderSnapshotBitmap();
        if (snap == null) return;
        executor.execute(() -> {
            try {
                String rel = store.savePngExport(currentDoc, currentPageIdx, snap);
                snap.recycle();
                mainHandler.post(() -> showHud("已导出高清 PNG: " + rel));
            } catch (Exception e) {
                snap.recycle();
                mainHandler.post(() -> Toast.makeText(this, "导出 PNG 失败: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    private void cyclePaperStyle() {
        String cur = currentDoc.paperStyle;
        String next = "grid".equals(cur) ? "lined" : "lined".equals(cur) ? "dot" : "dot".equals(cur) ? "blank" : "grid";
        currentDoc.paperStyle = next;
        canvasView.setPaperStyle(next, currentDoc.darkPaper);
        dirty = true;
        updatePaperButtons();
        updateSaveBadge();
    }

    private void toggleDarkPaper() {
        currentDoc.darkPaper = !currentDoc.darkPaper;
        canvasView.setPaperStyle(currentDoc.paperStyle, currentDoc.darkPaper);
        // Smart ink contrast flip when switching paper tone
        if (currentDoc.darkPaper && canvasView.getInkColor() == 0xFF1C2029) {
            canvasView.setInkColor(0xFFF3F4F6);
            refreshColorSwatches();
        } else if (!currentDoc.darkPaper && canvasView.getInkColor() == 0xFFF3F4F6) {
            canvasView.setInkColor(0xFF1C2029);
            refreshColorSwatches();
        }
        dirty = true;
        updatePaperButtons();
        updateSaveBadge();
    }

    private void updatePaperButtons() {
        String label = "grid".equals(currentDoc.paperStyle) ? "纸:方格"
                : "lined".equals(currentDoc.paperStyle) ? "纸:横线"
                : "dot".equals(currentDoc.paperStyle) ? "纸:点阵" : "纸:空白";
        btnPaperStyle.setText(label);
        btnDarkPaper.setText(currentDoc.darkPaper ? "深色纸" : "浅色纸");
        styleChip(btnDarkPaper, currentDoc.darkPaper);
    }

    private void updatePageIndicator() {
        int total = (currentDoc == null) ? 1 : currentDoc.pages.size();
        pageIndicator.setText((currentPageIdx + 1) + " / " + total);
    }

    private void updateSaveBadge() {
        if (saveStatusText == null) return;
        if (dirty) {
            saveStatusText.setText("● 未保存");
            saveStatusText.setTextColor(Color.parseColor("#F59E0B"));
        } else {
            saveStatusText.setText("✓ 已落盘");
            saveStatusText.setTextColor(Color.parseColor("#34D399"));
        }
    }

    private void refreshToolHighlights() {
        if (canvasView == null) return;
        String t = canvasView.getTool();
        styleChip(btnFountain, InkCanvasView.TOOL_FOUNTAIN.equals(t));
        styleChip(btnPen, InkCanvasView.TOOL_PEN.equals(t));
        styleChip(btnHighlighter, InkCanvasView.TOOL_HIGHLIGHTER.equals(t));
        styleChip(btnEraser, InkCanvasView.TOOL_ERASER.equals(t));
        styleChip(btnLasso, InkCanvasView.TOOL_LASSO.equals(t));
    }

    private void refreshWidthButtons() {
        float w = canvasView.getBaseWidth();
        styleChip(btnWidthThin, w < 3.5f);
        styleChip(btnWidthMed, w >= 3.5f && w < 6.5f);
        styleChip(btnWidthThick, w >= 6.5f);
    }

    private void refreshColorSwatches() {
        int cur = canvasView.getInkColor();
        for (int i = 0; i < paletteColors.length; i++) {
            GradientDrawable gd = new GradientDrawable();
            gd.setShape(GradientDrawable.OVAL);
            gd.setColor(paletteColors[i]);
            boolean active = (paletteColors[i] == cur);
            gd.setStroke(dp(active ? 3 : 1), active ? Color.parseColor("#34D399") : Color.parseColor("#4B5563"));
            colorSwatches[i].setBackground(gd);
        }
    }

    private void refreshSidebarList() {
        if (sidebarListBox == null) return;
        sidebarListBox.removeAllViews();
        List<HandwritingNoteStore.NoteSummary> notes = store.listNotes();
        SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm", Locale.US);
        if (notes.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("暂无已保存的手写笔记\n提笔写完点「保存」即可生成 .md + .svg + .ink.json");
            empty.setTextColor(Color.parseColor("#6B7280"));
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            empty.setPadding(dp(4), dp(12), dp(4), dp(8));
            sidebarListBox.addView(empty);
            return;
        }
        for (HandwritingNoteStore.NoteSummary n : notes) {
            boolean active = currentDoc != null && n.slug.equals(currentDoc.slug);
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(9), dp(8), dp(9), dp(8));
            card.setBackground(pillBg(active ? "#242C3D" : "#1A1F2B", active ? "#34D399" : "#262D3B", 8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, 0, dp(6));

            TextView tvTitle = new TextView(this);
            tvTitle.setText(n.title);
            tvTitle.setTextColor(Color.parseColor(active ? "#FFFFFF" : "#D1D5DB"));
            tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            tvTitle.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            tvTitle.setSingleLine(true);

            TextView tvMeta = new TextView(this);
            tvMeta.setText(n.pageCount + " 页 · " + fmt.format(new Date(n.lastModified)));
            tvMeta.setTextColor(Color.parseColor("#9CA3AF"));
            tvMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);

            card.addView(tvTitle);
            card.addView(tvMeta);
            card.setOnClickListener(v -> {
                if (active) return;
                Runnable loadNext = () -> {
                    openNote(store.loadOrCreate(n.slug, n.title));
                    if (!isWideScreen()) setSidebarVisible(false);
                };
                if (dirty) saveCurrentNoteAsync(true, loadNext);
                else loadNext.run();
            });
            card.setOnLongClickListener(v -> {
                new AlertDialog.Builder(this)
                        .setTitle("删除本地手写笔记")
                        .setMessage("确定删除「" + n.title + "」的本地文件（.md / .svg / .ink.json）吗？")
                        .setPositiveButton("删除", (d, w) -> {
                            store.deleteNote(n.slug);
                            refreshSidebarList();
                            Toast.makeText(this, "已删除: " + n.title, Toast.LENGTH_SHORT).show();
                        })
                        .setNegativeButton("取消", null)
                        .show();
                return true;
            });
            sidebarListBox.addView(card, lp);
        }
    }

    private void showTextNoteDialog() {
        EditText et = new EditText(this);
        et.setText(currentDoc.textNote == null ? "" : currentDoc.textNote);
        et.setHint("这里输入的文字会写入 .md 正文，支持 [[wikilinks]] 和华为提笔手写转文字...");
        et.setMinLines(5);
        et.setGravity(Gravity.TOP | Gravity.START);
        et.setPadding(dp(14), dp(12), dp(14), dp(12));
        new AlertDialog.Builder(this)
                .setTitle("Markdown 文字备注")
                .setView(et)
                .setPositiveButton("确定", (d, w) -> {
                    currentDoc.textNote = et.getText().toString();
                    dirty = true;
                    updateSaveBadge();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void saveCurrentNoteAsync(boolean silent, Runnable onSaved) {
        if (currentDoc == null) return;
        String t = titleInput.getText().toString().trim();
        if (!t.isEmpty()) currentDoc.title = t;
        final HandwritingNoteStore.NoteDoc docRef = currentDoc;
        executor.execute(() -> {
            try {
                HandwritingNoteStore.SavedFiles saved = store.save(docRef);
                lastSavedMdPath = saved.mdRelPath;
                dirty = false;
                mainHandler.post(() -> {
                    updateSaveBadge();
                    refreshSidebarList();
                    if (!silent) showHud("已保存到 " + saved.mdRelPath);
                    if (onSaved != null) onSaved.run();
                });
            } catch (Exception e) {
                mainHandler.post(() -> Toast.makeText(this, "保存失败: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    private void saveAndPushToGitHub() {
        GitHubSyncClient.Config cfg = GitHubSyncClient.loadConfig(this);
        if (!cfg.isReady()) {
            showGitHubConfigDialog(this::saveAndPushToGitHub);
            return;
        }
        String t = titleInput.getText().toString().trim();
        if (!t.isEmpty()) currentDoc.title = t;
        showHud("正在保存并推送到 GitHub...");
        final HandwritingNoteStore.NoteDoc docRef = currentDoc;
        executor.execute(() -> {
            try {
                HandwritingNoteStore.SavedFiles saved = store.save(docRef);
                lastSavedMdPath = saved.mdRelPath;
                dirty = false;
                String sha = GitHubSyncClient.pushFilesAtomic(
                        cfg, store, saved.allRelPaths,
                        "handwriting: " + docRef.title + " (" + docRef.pages.size() + "p)");
                mainHandler.post(() -> {
                    updateSaveBadge();
                    refreshSidebarList();
                    showHud("已推送 GitHub @" + sha + " (" + saved.allRelPaths.size() + " 文件)");
                    Toast.makeText(this, "GitHub 同步成功 · Commit " + sha, Toast.LENGTH_SHORT).show();
                });
            } catch (Exception e) {
                mainHandler.post(() -> new AlertDialog.Builder(this)
                        .setTitle("GitHub 推送失败")
                        .setMessage(e.getMessage())
                        .setPositiveButton("检查 GitHub 设置", (d, w) -> showGitHubConfigDialog(null))
                        .setNegativeButton("关闭", null)
                        .show());
            }
        });
    }

    private void pullFromGitHub() {
        GitHubSyncClient.Config cfg = GitHubSyncClient.loadConfig(this);
        if (!cfg.isReady()) {
            showGitHubConfigDialog(this::pullFromGitHub);
            return;
        }
        showHud("正在从 GitHub 拉取手写笔记...");
        executor.execute(() -> {
            try {
                int count = GitHubSyncClient.pullHandwritingNotes(cfg, store);
                mainHandler.post(() -> {
                    refreshSidebarList();
                    showHud("已从 GitHub 拉取 " + count + " 个文件");
                    Toast.makeText(this, "GitHub 拉取完成（" + count + " 个文件）", Toast.LENGTH_SHORT).show();
                });
            } catch (Exception e) {
                mainHandler.post(() -> Toast.makeText(this, "拉取失败: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    private void showGitHubConfigDialog(Runnable onConfigured) {
        GitHubSyncClient.Config cfg = GitHubSyncClient.loadConfig(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(18), dp(10), dp(18), dp(4));

        EditText etOwner = dialogInput(cfg.owner, "GitHub 用户名（如 leochame）", false);
        EditText etRepo = dialogInput(cfg.repo, "仓库名（如 my-wiki）", false);
        EditText etBranch = dialogInput(cfg.branch, "分支名（如 codex/ai-infra-glossary 或 main）", false);
        EditText etToken = dialogInput(cfg.token, "GitHub Personal Access Token (ghp_ / github_pat_)", true);

        form.addView(dialogLabel("Owner / 用户名"));
        form.addView(etOwner);
        form.addView(dialogLabel("Repository / 仓库名"));
        form.addView(etRepo);
        form.addView(dialogLabel("Branch / 目标分支"));
        form.addView(etBranch);
        form.addView(dialogLabel("Token（仅存本机私有配置，绝不写入仓库）"));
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
                                Toast.makeText(this, "连接成功: " + info, Toast.LENGTH_SHORT).show();
                                if (onConfigured != null) onConfigured.run();
                            });
                        } catch (Exception e) {
                            mainHandler.post(() -> Toast.makeText(this, "连接失败: " + e.getMessage(), Toast.LENGTH_LONG).show());
                        }
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private TextView dialogLabel(String txt) {
        TextView tv = new TextView(this);
        tv.setText(txt);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setPadding(0, dp(8), 0, dp(2));
        return tv;
    }

    private EditText dialogInput(String val, String hint, boolean secret) {
        EditText et = new EditText(this);
        et.setText(val);
        et.setHint(hint);
        et.setSingleLine(true);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        if (secret) {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        return et;
    }

    private void showHud(String msg) {
        if (hudPill == null) return;
        mainHandler.removeCallbacks(hideHudRunnable);
        hudPill.setText(msg);
        hudPill.setVisibility(View.VISIBLE);
        mainHandler.postDelayed(hideHudRunnable, 2200);
    }

    private void finishWithSave() {
        if (dirty) {
            saveCurrentNoteAsync(true, this::deliverResultAndFinish);
        } else {
            deliverResultAndFinish();
        }
    }

    private void deliverResultAndFinish() {
        if (lastSavedMdPath != null) {
            Intent res = new Intent();
            res.putExtra(EXTRA_SAVED_MD_PATH, lastSavedMdPath);
            setResult(RESULT_OK, res);
        }
        finish();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (dirty) saveCurrentNoteAsync(true, null);
    }

    @Override
    public void onBackPressed() {
        finishWithSave();
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        super.onDestroy();
    }

    private Button chipBtn(String text, boolean active) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(10), dp(6), dp(10), dp(6));
        styleChip(b, active);
        return b;
    }

    private void styleChip(Button b, boolean active) {
        if (b == null) return;
        if (active) {
            b.setTextColor(Color.parseColor("#0B1117"));
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setBackground(pillBg("#34D399", "#34D399", 8));
        } else {
            b.setTextColor(Color.parseColor("#E5E7EB"));
            b.setTypeface(Typeface.DEFAULT);
            b.setBackground(pillBg("#232936", "#323A4A", 8));
        }
    }

    private View vDivider() {
        View v = new View(this);
        v.setBackgroundColor(Color.parseColor("#323A4A"));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(1), dp(20));
        lp.setMargins(dp(2), 0, dp(8), 0);
        v.setLayoutParams(lp);
        return v;
    }

    private LinearLayout.LayoutParams marginEnd(int px) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, px, 0);
        return lp;
    }

    private GradientDrawable pillBg(String fill, String stroke, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(fill));
        gd.setStroke(dp(1), Color.parseColor(stroke));
        gd.setCornerRadius(dp(radiusDp));
        return gd;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
