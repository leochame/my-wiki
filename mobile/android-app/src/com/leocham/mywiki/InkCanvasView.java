package com.leocham.mywiki;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Hardware-accelerated, low-latency native stylus canvas optimized for
 * Huawei MatePad NearLink M-Pencil:
 * - High-frequency historical sampling (240Hz/360Hz NearLink)
 * - Pressure + tilt calligraphy, forward velocity prediction
 * - True palm rejection (only M-Pencil writes; finger pans/zooms, 2-finger tap undo, 3-finger tap redo)
 * - Lasso selection (circle strokes -> drag to reposition -> delete selection)
 * - Shape Assist (straight line / ellipse / rectangle auto-snap)
 * - Background image annotation layer & crisp PNG snapshot export
 * - Offscreen bitmap cache with clean recycling on detach (prevents OOM)
 */
public class InkCanvasView extends View {
    public interface Listener {
        void onDocumentModified();
        void onToolChanged(String tool);
        void onSelectionChanged(int count);
        void onHudMessage(String msg);
    }

    public static final String TOOL_FOUNTAIN = "fountain";
    public static final String TOOL_PEN = "pen";
    public static final String TOOL_HIGHLIGHTER = "highlighter";
    public static final String TOOL_ERASER = "eraser";
    public static final String TOOL_LASSO = "lasso";

    private HandwritingNoteStore.Page currentPage = new HandwritingNoteStore.Page();
    private File assetsDir = null;
    private String paperStyle = "grid";
    private boolean darkPaper = false;

    private String currentTool = TOOL_FOUNTAIN;
    private String lastInkTool = TOOL_FOUNTAIN;
    private int currentColor = 0xFF1C2029;
    private float baseWidth = 4.6f;
    private boolean stylusOnly = true;
    private boolean shapeAssist = false;

    // Viewport transform
    private float scale = 1f;
    private float offsetX = 0f;
    private float offsetY = 0f;
    private boolean viewportInitialized = false;

    // Offscreen page cache + optional background image bitmap
    private Bitmap cacheBitmap;
    private Canvas cacheCanvas;
    private boolean cacheDirty = true;
    private Bitmap bgBitmap;
    private String loadedBgName = "";

    // Active stroke state
    private HandwritingNoteStore.Stroke activeStroke = null;
    private long strokeStartMs = 0L;
    private int activePointerId = -1;
    private float predictedX = Float.NaN;
    private float predictedY = Float.NaN;

    // Eraser trail state
    private boolean erasing = false;
    private float eraserX = -1f;
    private float eraserY = -1f;
    private final List<HandwritingNoteStore.Stroke> erasedInGesture = new ArrayList<>();

    // Lasso selection state
    private final List<float[]> lassoPoly = new ArrayList<>();
    private final Set<HandwritingNoteStore.Stroke> selectedStrokes = new HashSet<>();
    private RectF selectionBounds = null;
    private boolean draggingSelection = false;
    private float lassoDragLastX = 0f;
    private float lassoDragLastY = 0f;
    private float lassoTotalDx = 0f;
    private float lassoTotalDy = 0f;

    // Finger pan/zoom & multi-tap state
    private boolean panning = false;
    private float lastPanX = 0f;
    private float lastPanY = 0f;
    private long multiFingerDownTime = 0L;
    private int multiFingerMaxCount = 0;
    private boolean multiFingerMoved = false;
    private final ScaleGestureDetector scaleDetector;

    // Undo / Redo actions
    private static final class Action {
        static final int TYPE_ADD = 1;
        static final int TYPE_DELETE = 2;
        static final int TYPE_MOVE = 3;

        final int type;
        final List<HandwritingNoteStore.Stroke> strokes;
        final float dx, dy;

        Action(int type, List<HandwritingNoteStore.Stroke> strokes, float dx, float dy) {
            this.type = type;
            this.strokes = strokes;
            this.dx = dx;
            this.dy = dy;
        }
    }

    private final Deque<Action> undoStack = new ArrayDeque<>();
    private final Deque<Action> redoStack = new ArrayDeque<>();

    // Reusable Paints
    private final Paint inkPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint templatePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint eraserRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint lassoPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint selectFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path tempPath = new Path();
    private final Matrix drawMatrix = new Matrix();

    private Listener listener;

    public InkCanvasView(Context context) {
        super(context);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setLayerType(LAYER_TYPE_HARDWARE, null);

        inkPaint.setStyle(Paint.Style.STROKE);
        inkPaint.setStrokeCap(Paint.Cap.ROUND);
        inkPaint.setStrokeJoin(Paint.Join.ROUND);

        shadowPaint.setColor(0x28000000);
        shadowPaint.setStyle(Paint.Style.FILL);

        eraserRingPaint.setStyle(Paint.Style.STROKE);
        eraserRingPaint.setStrokeWidth(3f);
        eraserRingPaint.setColor(0xCCEF4444);

        lassoPaint.setStyle(Paint.Style.STROKE);
        lassoPaint.setStrokeWidth(3f);
        lassoPaint.setColor(0xFF10B981);
        lassoPaint.setPathEffect(new DashPathEffect(new float[]{14f, 10f}, 0f));

        selectFillPaint.setStyle(Paint.Style.FILL);
        selectFillPaint.setColor(0x1810B981);

        scaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                multiFingerMoved = true;
                float factor = detector.getScaleFactor();
                float newScale = Math.max(0.35f, Math.min(4.0f, scale * factor));
                float actualFactor = newScale / scale;
                float fx = detector.getFocusX();
                float fy = detector.getFocusY();
                offsetX = fx - (fx - offsetX) * actualFactor;
                offsetY = fy - (fy - offsetY) * actualFactor;
                scale = newScale;
                invalidate();
                return true;
            }
        });
    }

    public void setAssetsDir(File dir) {
        this.assetsDir = dir;
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public void setPage(HandwritingNoteStore.Page page) {
        this.currentPage = (page != null) ? page : new HandwritingNoteStore.Page();
        this.undoStack.clear();
        this.redoStack.clear();
        this.activeStroke = null;
        this.erasing = false;
        clearSelectionInternal();
        reloadBackgroundBitmap();
        this.cacheDirty = true;
        this.viewportInitialized = false;
        fitPageToView();
        invalidate();
    }

    public void reloadBackgroundBitmap() {
        String name = (currentPage != null && currentPage.bgImage != null) ? currentPage.bgImage : "";
        if (name.equals(loadedBgName) && (name.isEmpty() || bgBitmap != null)) {
            cacheDirty = true;
            invalidate();
            return;
        }
        if (bgBitmap != null) {
            bgBitmap.recycle();
            bgBitmap = null;
        }
        loadedBgName = name;
        if (!name.isEmpty() && assetsDir != null) {
            File f = new File(assetsDir, name);
            if (f.exists()) {
                try {
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
                    int sample = 1;
                    while ((opts.outWidth / sample) > 1800 || (opts.outHeight / sample) > 2400) {
                        sample *= 2;
                    }
                    opts.inJustDecodeBounds = false;
                    opts.inSampleSize = sample;
                    bgBitmap = BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
                } catch (Throwable ignored) {
                    bgBitmap = null;
                }
            }
        }
        cacheDirty = true;
        invalidate();
    }

    public Bitmap renderSnapshotBitmap() {
        ensureCacheBitmap();
        return cacheBitmap != null ? cacheBitmap.copy(Bitmap.Config.ARGB_8888, false) : null;
    }

    public void setPaperStyle(String style, boolean dark) {
        this.paperStyle = style;
        this.darkPaper = dark;
        this.cacheDirty = true;
        invalidate();
    }

    public void setTool(String tool) {
        if (!TOOL_ERASER.equals(tool) && !TOOL_LASSO.equals(tool)) {
            this.lastInkTool = tool;
        }
        if (!TOOL_LASSO.equals(tool)) {
            clearSelectionInternal();
        }
        this.currentTool = tool;
        if (listener != null) listener.onToolChanged(tool);
        invalidate();
    }

    public String getTool() {
        return currentTool;
    }

    public void setShapeAssist(boolean enabled) {
        this.shapeAssist = enabled;
    }

    public boolean isShapeAssist() {
        return shapeAssist;
    }

    public boolean hasSelection() {
        return !selectedStrokes.isEmpty();
    }

    public void deleteSelectedStrokes() {
        if (selectedStrokes.isEmpty()) return;
        List<HandwritingNoteStore.Stroke> removed = new ArrayList<>(selectedStrokes);
        currentPage.strokes.removeAll(removed);
        undoStack.push(new Action(Action.TYPE_DELETE, removed, 0, 0));
        redoStack.clear();
        clearSelectionInternal();
        cacheDirty = true;
        if (listener != null) {
            listener.onDocumentModified();
            listener.onHudMessage("已删除选中的 " + removed.size() + " 条笔画");
        }
        invalidate();
    }

    private void clearSelectionInternal() {
        selectedStrokes.clear();
        lassoPoly.clear();
        selectionBounds = null;
        draggingSelection = false;
        if (listener != null) listener.onSelectionChanged(0);
    }

    public void toggleEraserByStylusDoubleTap() {
        if (TOOL_ERASER.equals(currentTool)) {
            setTool(lastInkTool);
            if (listener != null) listener.onHudMessage("M-Pencil 双击：切换为 " + toolDisplayName(lastInkTool));
        } else {
            setTool(TOOL_ERASER);
            if (listener != null) listener.onHudMessage("M-Pencil 双击：切换为 橡皮擦");
        }
    }

    private String toolDisplayName(String t) {
        if (TOOL_PEN.equals(t)) return "圆珠笔";
        if (TOOL_HIGHLIGHTER.equals(t)) return "荧光笔";
        if (TOOL_ERASER.equals(t)) return "橡皮擦";
        if (TOOL_LASSO.equals(t)) return "套索";
        return "压感钢笔";
    }

    public void setInkColor(int color) {
        this.currentColor = color;
        if (TOOL_ERASER.equals(currentTool) || TOOL_LASSO.equals(currentTool)) {
            setTool(lastInkTool);
        }
    }

    public int getInkColor() {
        return currentColor;
    }

    public void setBaseWidth(float width) {
        this.baseWidth = width;
    }

    public float getBaseWidth() {
        return baseWidth;
    }

    public void setStylusOnly(boolean only) {
        this.stylusOnly = only;
    }

    public boolean isStylusOnly() {
        return stylusOnly;
    }

    public void undo() {
        if (undoStack.isEmpty()) return;
        Action a = undoStack.pop();
        if (a.type == Action.TYPE_ADD) {
            currentPage.strokes.removeAll(a.strokes);
        } else if (a.type == Action.TYPE_DELETE) {
            currentPage.strokes.addAll(a.strokes);
        } else if (a.type == Action.TYPE_MOVE) {
            translateStrokes(a.strokes, -a.dx, -a.dy);
        }
        redoStack.push(a);
        clearSelectionInternal();
        cacheDirty = true;
        if (listener != null) listener.onDocumentModified();
        invalidate();
    }

    public void redo() {
        if (redoStack.isEmpty()) return;
        Action a = redoStack.pop();
        if (a.type == Action.TYPE_ADD) {
            currentPage.strokes.addAll(a.strokes);
        } else if (a.type == Action.TYPE_DELETE) {
            currentPage.strokes.removeAll(a.strokes);
        } else if (a.type == Action.TYPE_MOVE) {
            translateStrokes(a.strokes, a.dx, a.dy);
        }
        undoStack.push(a);
        clearSelectionInternal();
        cacheDirty = true;
        if (listener != null) listener.onDocumentModified();
        invalidate();
    }

    public void clearCurrentPage() {
        if (currentPage.strokes.isEmpty()) return;
        List<HandwritingNoteStore.Stroke> snapshot = new ArrayList<>(currentPage.strokes);
        currentPage.strokes.clear();
        undoStack.push(new Action(Action.TYPE_DELETE, snapshot, 0, 0));
        redoStack.clear();
        clearSelectionInternal();
        cacheDirty = true;
        if (listener != null) listener.onDocumentModified();
        invalidate();
    }

    public void resetZoom() {
        viewportInitialized = false;
        fitPageToView();
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && h > 0 && !viewportInitialized) {
            fitPageToView();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (cacheBitmap != null) {
            cacheBitmap.recycle();
            cacheBitmap = null;
            cacheCanvas = null;
        }
        if (bgBitmap != null) {
            bgBitmap.recycle();
            bgBitmap = null;
            loadedBgName = "";
        }
    }

    private void fitPageToView() {
        int vw = getWidth();
        int vh = getHeight();
        if (vw <= 0 || vh <= 0) return;
        float pad = 28f * getResources().getDisplayMetrics().density;
        float sx = (vw - pad * 2f) / currentPage.width;
        float sy = (vh - pad * 2f) / currentPage.height;
        scale = (vw > vh) ? Math.min(sx, sy * 1.15f) : sx;
        scale = Math.max(0.35f, scale);
        offsetX = (vw - currentPage.width * scale) * 0.5f;
        offsetY = (currentPage.height * scale > vh)
                ? pad * 0.5f
                : Math.max(pad * 0.5f, (vh - currentPage.height * scale) * 0.5f);
        viewportInitialized = true;
    }

    private void ensureCacheBitmap() {
        int bw = Math.round(currentPage.width);
        int bh = Math.round(currentPage.height);
        if (cacheBitmap == null || cacheBitmap.isRecycled()
                || cacheBitmap.getWidth() != bw || cacheBitmap.getHeight() != bh) {
            if (cacheBitmap != null && !cacheBitmap.isRecycled()) cacheBitmap.recycle();
            cacheBitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            cacheCanvas = new Canvas(cacheBitmap);
            cacheDirty = true;
        }
        if (cacheDirty) {
            redrawFullCache();
            cacheDirty = false;
        }
    }

    private void redrawFullCache() {
        if (cacheCanvas == null) return;
        bgPaint.setColor(darkPaper ? 0xFF14171D : 0xFFFCFBF7);
        cacheCanvas.drawRect(0, 0, currentPage.width, currentPage.height, bgPaint);
        if (bgBitmap != null && !bgBitmap.isRecycled()) {
            float s = Math.min(currentPage.width / bgBitmap.getWidth(), currentPage.height / bgBitmap.getHeight());
            float dw = bgBitmap.getWidth() * s;
            float dh = bgBitmap.getHeight() * s;
            float left = (currentPage.width - dw) * 0.5f;
            float top = (currentPage.height - dh) * 0.5f;
            cacheCanvas.drawBitmap(bgBitmap, new Rect(0, 0, bgBitmap.getWidth(), bgBitmap.getHeight()),
                    new RectF(left, top, left + dw, top + dh), null);
        }
        drawPaperTemplate(cacheCanvas);
        for (HandwritingNoteStore.Stroke s : currentPage.strokes) {
            drawStrokeToCanvas(cacheCanvas, s, false);
        }
    }

    private void drawPaperTemplate(Canvas c) {
        templatePaint.setColor(darkPaper ? 0xFF232833 : 0xFFE6E2D8);
        int w = Math.round(currentPage.width);
        int h = Math.round(currentPage.height);
        int step = 64;

        if ("grid".equals(paperStyle)) {
            templatePaint.setStyle(Paint.Style.STROKE);
            templatePaint.setStrokeWidth(1.4f);
            for (int x = step; x < w; x += step) c.drawLine(x, 0, x, h, templatePaint);
            for (int y = step; y < h; y += step) c.drawLine(0, y, w, y, templatePaint);
        } else if ("lined".equals(paperStyle)) {
            templatePaint.setStyle(Paint.Style.STROKE);
            templatePaint.setStrokeWidth(1.6f);
            for (int y = step * 2; y < h; y += step) c.drawLine(80, y, w - 80, y, templatePaint);
        } else if ("dot".equals(paperStyle)) {
            templatePaint.setStyle(Paint.Style.FILL);
            for (int y = step; y < h; y += step) {
                for (int x = step; x < w; x += step) {
                    c.drawCircle(x, y, 2.2f, templatePaint);
                }
            }
        }
    }

    private void drawStrokeToCanvas(Canvas c, HandwritingNoteStore.Stroke s, boolean includePrediction) {
        if (s.points.isEmpty()) return;
        boolean isHighlighter = TOOL_HIGHLIGHTER.equals(s.tool);
        inkPaint.setColor(s.color);
        inkPaint.setAlpha(isHighlighter ? 86 : Color.alpha(s.color));
        inkPaint.setStrokeCap(isHighlighter ? Paint.Cap.BUTT : Paint.Cap.ROUND);
        inkPaint.setStrokeJoin(Paint.Join.ROUND);

        int count = s.points.size();
        if (count == 1) {
            HandwritingNoteStore.InkPoint pt = s.points.get(0);
            inkPaint.setStyle(Paint.Style.FILL);
            c.drawCircle(pt.x, pt.y, Math.max(1.2f, HandwritingNoteStore.computeStrokeWidth(s, pt) * 0.5f), inkPaint);
            inkPaint.setStyle(Paint.Style.STROKE);
            return;
        }

        if (isHighlighter || TOOL_PEN.equals(s.tool)) {
            float avgP = 0f;
            for (int i = 0; i < count; i++) avgP += s.points.get(i).p;
            avgP /= count;
            inkPaint.setStrokeWidth(isHighlighter ? s.baseWidth * 3.8f : s.baseWidth * (0.78f + 0.44f * Math.min(1f, avgP)));
            tempPath.reset();
            HandwritingNoteStore.InkPoint p0 = s.points.get(0);
            tempPath.moveTo(p0.x, p0.y);
            for (int i = 1; i < count; i++) {
                HandwritingNoteStore.InkPoint prev = s.points.get(i - 1);
                HandwritingNoteStore.InkPoint cur = s.points.get(i);
                tempPath.quadTo(prev.x, prev.y, (prev.x + cur.x) * 0.5f, (prev.y + cur.y) * 0.5f);
            }
            HandwritingNoteStore.InkPoint last = s.points.get(count - 1);
            tempPath.lineTo(last.x, last.y);
            if (includePrediction && !Float.isNaN(predictedX) && !Float.isNaN(predictedY)) {
                tempPath.lineTo(predictedX, predictedY);
            }
            c.drawPath(tempPath, inkPaint);
        } else {
            for (int i = 1; i < count; i++) {
                HandwritingNoteStore.InkPoint a = s.points.get(i - 1);
                HandwritingNoteStore.InkPoint b = s.points.get(i);
                float sw = (HandwritingNoteStore.computeStrokeWidth(s, a)
                        + HandwritingNoteStore.computeStrokeWidth(s, b)) * 0.5f;
                inkPaint.setStrokeWidth(sw);
                c.drawLine(a.x, a.y, b.x, b.y, inkPaint);
            }
            if (includePrediction && !Float.isNaN(predictedX) && !Float.isNaN(predictedY)) {
                HandwritingNoteStore.InkPoint last = s.points.get(count - 1);
                inkPaint.setStrokeWidth(HandwritingNoteStore.computeStrokeWidth(s, last));
                c.drawLine(last.x, last.y, predictedX, predictedY, inkPaint);
            }
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(darkPaper ? 0xFF0A0C10 : 0xFFE5E7EC);

        ensureCacheBitmap();

        canvas.save();
        drawMatrix.reset();
        drawMatrix.postScale(scale, scale);
        drawMatrix.postTranslate(offsetX, offsetY);
        canvas.concat(drawMatrix);

        canvas.drawRoundRect(new RectF(6, 10, currentPage.width + 6, currentPage.height + 10), 12, 12, shadowPaint);

        if (cacheBitmap != null && !cacheBitmap.isRecycled()) {
            canvas.drawBitmap(cacheBitmap, 0, 0, null);
        }

        if (activeStroke != null) {
            drawStrokeToCanvas(canvas, activeStroke, true);
        }

        // Draw active lasso polygon
        if (lassoPoly.size() >= 2) {
            tempPath.reset();
            tempPath.moveTo(lassoPoly.get(0)[0], lassoPoly.get(0)[1]);
            for (int i = 1; i < lassoPoly.size(); i++) {
                tempPath.lineTo(lassoPoly.get(i)[0], lassoPoly.get(i)[1]);
            }
            canvas.drawPath(tempPath, lassoPaint);
        }

        // Draw selection bounding box
        if (selectionBounds != null && !selectedStrokes.isEmpty()) {
            canvas.drawRoundRect(selectionBounds, 10, 10, selectFillPaint);
            canvas.drawRoundRect(selectionBounds, 10, 10, lassoPaint);
        }

        // Draw eraser ring
        if (erasing && eraserX >= 0 && eraserY >= 0) {
            canvas.drawCircle(eraserX, eraserY, 24f / Math.max(0.5f, scale), eraserRingPaint);
        }

        canvas.restore();
    }

    private float toPageX(float vx) {
        return (vx - offsetX) / scale;
    }

    private float toPageY(float vy) {
        return (vy - offsetY) / scale;
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if ((event.getButtonState() & (MotionEvent.BUTTON_STYLUS_PRIMARY | MotionEvent.BUTTON_STYLUS_SECONDARY)) != 0
                && event.getActionMasked() == MotionEvent.ACTION_BUTTON_PRESS) {
            toggleEraserByStylusDoubleTap();
            return true;
        }
        return super.onGenericMotionEvent(event);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        try {
            int action = event.getActionMasked();
            int idx = event.getActionIndex();
            int toolType = event.getToolType(idx);
            boolean isStylus = (toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER);

            if (action == MotionEvent.ACTION_DOWN && isStylus
                    && (event.getButtonState() & (MotionEvent.BUTTON_STYLUS_PRIMARY | MotionEvent.BUTTON_STYLUS_SECONDARY)) != 0) {
                toggleEraserByStylusDoubleTap();
            }

            if (activeStroke != null && !isStylus && stylusOnly) {
                return true;
            }

            if (!isStylus && (stylusOnly || event.getPointerCount() >= 2)) {
                return handleFingerNavigation(event);
            }

            if (toolType == MotionEvent.TOOL_TYPE_ERASER || TOOL_ERASER.equals(currentTool)) {
                return handleEraserTouch(event);
            }
            if (TOOL_LASSO.equals(currentTool)) {
                return handleLassoTouch(event);
            }
            return handleInkTouch(event);
        } catch (Throwable ignored) {
            return true;
        }
    }

    private boolean handleFingerNavigation(MotionEvent event) {
        scaleDetector.onTouchEvent(event);
        int action = event.getActionMasked();

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                panning = true;
                lastPanX = event.getX();
                lastPanY = event.getY();
                multiFingerMoved = false;
                multiFingerMaxCount = 1;
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                int pc = event.getPointerCount();
                if (pc > multiFingerMaxCount) multiFingerMaxCount = pc;
                if (pc == 2) {
                    multiFingerDownTime = System.currentTimeMillis();
                    multiFingerMoved = false;
                }
                panning = true;
                lastPanX = centroidX(event);
                lastPanY = centroidY(event);
                break;
            case MotionEvent.ACTION_MOVE:
                if (panning && !scaleDetector.isInProgress()) {
                    float cx = centroidX(event);
                    float cy = centroidY(event);
                    float dx = cx - lastPanX;
                    float dy = cy - lastPanY;
                    if (Math.hypot(dx, dy) > 8f) multiFingerMoved = true;
                    offsetX += dx;
                    offsetY += dy;
                    lastPanX = cx;
                    lastPanY = cy;
                    invalidate();
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (!multiFingerMoved && (System.currentTimeMillis() - multiFingerDownTime) < 300) {
                    if (multiFingerMaxCount == 2) {
                        undo();
                        if (listener != null) listener.onHudMessage("双指轻点：已撤销");
                    } else if (multiFingerMaxCount >= 3) {
                        redo();
                        if (listener != null) listener.onHudMessage("三指轻点：已重做");
                    }
                }
                multiFingerMaxCount = 0;
                panning = false;
                break;
        }
        return true;
    }

    private float centroidX(MotionEvent ev) {
        float sum = 0f;
        int n = ev.getPointerCount();
        for (int i = 0; i < n; i++) sum += ev.getX(i);
        return sum / Math.max(1, n);
    }

    private float centroidY(MotionEvent ev) {
        float sum = 0f;
        int n = ev.getPointerCount();
        for (int i = 0; i < n; i++) sum += ev.getY(i);
        return sum / Math.max(1, n);
    }

    private boolean handleLassoTouch(MotionEvent event) {
        int action = event.getActionMasked();
        float px = toPageX(event.getX());
        float py = toPageY(event.getY());

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                if (selectionBounds != null && !selectedStrokes.isEmpty() && selectionBounds.contains(px, py)) {
                    draggingSelection = true;
                    lassoDragLastX = px;
                    lassoDragLastY = py;
                    lassoTotalDx = 0f;
                    lassoTotalDy = 0f;
                } else {
                    clearSelectionInternal();
                    lassoPoly.add(new float[]{px, py});
                }
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (draggingSelection) {
                    float dx = px - lassoDragLastX;
                    float dy = py - lassoDragLastY;
                    lassoDragLastX = px;
                    lassoDragLastY = py;
                    lassoTotalDx += dx;
                    lassoTotalDy += dy;
                    translateStrokes(selectedStrokes, dx, dy);
                    if (selectionBounds != null) selectionBounds.offset(dx, dy);
                    cacheDirty = true;
                } else {
                    lassoPoly.add(new float[]{px, py});
                }
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (draggingSelection) {
                    draggingSelection = false;
                    if (Math.hypot(lassoTotalDx, lassoTotalDy) > 1f) {
                        undoStack.push(new Action(Action.TYPE_MOVE, new ArrayList<>(selectedStrokes), lassoTotalDx, lassoTotalDy));
                        redoStack.clear();
                        if (listener != null) listener.onDocumentModified();
                    }
                } else if (lassoPoly.size() >= 3) {
                    selectStrokesInsideLasso();
                    lassoPoly.clear();
                } else {
                    lassoPoly.clear();
                }
                invalidate();
                return true;
        }
        return true;
    }

    private void selectStrokesInsideLasso() {
        selectedStrokes.clear();
        RectF bounds = new RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE);
        for (HandwritingNoteStore.Stroke s : currentPage.strokes) {
            int inside = 0;
            for (HandwritingNoteStore.InkPoint pt : s.points) {
                if (pointInPolygon(pt.x, pt.y, lassoPoly)) inside++;
            }
            if (!s.points.isEmpty() && inside * 2 >= s.points.size()) {
                selectedStrokes.add(s);
                for (HandwritingNoteStore.InkPoint pt : s.points) {
                    if (pt.x < bounds.left) bounds.left = pt.x;
                    if (pt.y < bounds.top) bounds.top = pt.y;
                    if (pt.x > bounds.right) bounds.right = pt.x;
                    if (pt.y > bounds.bottom) bounds.bottom = pt.y;
                }
            }
        }
        if (!selectedStrokes.isEmpty()) {
            bounds.inset(-18f, -18f);
            selectionBounds = bounds;
            if (listener != null) {
                listener.onSelectionChanged(selectedStrokes.size());
                listener.onHudMessage("已选中 " + selectedStrokes.size() + " 条笔画（拖动可移动）");
            }
        } else {
            selectionBounds = null;
            if (listener != null) listener.onSelectionChanged(0);
        }
    }

    private boolean pointInPolygon(float x, float y, List<float[]> poly) {
        boolean inside = false;
        int n = poly.size();
        for (int i = 0, j = n - 1; i < n; j = i++) {
            float xi = poly.get(i)[0], yi = poly.get(i)[1];
            float xj = poly.get(j)[0], yj = poly.get(j)[1];
            boolean intersect = ((yi > y) != (yj > y))
                    && (x < (xj - xi) * (y - yi) / ((yj - yi) == 0 ? 0.0001f : (yj - yi)) + xi);
            if (intersect) inside = !inside;
        }
        return inside;
    }

    private void translateStrokes(Iterable<HandwritingNoteStore.Stroke> list, float dx, float dy) {
        for (HandwritingNoteStore.Stroke s : list) {
            for (int i = 0; i < s.points.size(); i++) {
                HandwritingNoteStore.InkPoint p = s.points.get(i);
                s.points.set(i, new HandwritingNoteStore.InkPoint(p.x + dx, p.y + dy, p.p, p.tilt, p.t));
            }
        }
    }

    private boolean handleInkTouch(MotionEvent event) {
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                activePointerId = event.getPointerId(0);
                strokeStartMs = event.getEventTime();
                activeStroke = new HandwritingNoteStore.Stroke(currentTool, currentColor, baseWidth);
                activeStroke.points.add(new HandwritingNoteStore.InkPoint(
                        toPageX(event.getX()), toPageY(event.getY()),
                        event.getPressure(), event.getAxisValue(MotionEvent.AXIS_TILT), 0));
                predictedX = Float.NaN;
                predictedY = Float.NaN;
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (activeStroke == null) return true;
                int ptrIdx = event.findPointerIndex(activePointerId);
                if (ptrIdx < 0) return true;

                int historySize = event.getHistorySize();
                for (int h = 0; h < historySize; h++) {
                    appendFilteredPoint(
                            toPageX(event.getHistoricalX(ptrIdx, h)),
                            toPageY(event.getHistoricalY(ptrIdx, h)),
                            event.getHistoricalPressure(ptrIdx, h),
                            event.getHistoricalAxisValue(MotionEvent.AXIS_TILT, ptrIdx, h),
                            event.getHistoricalEventTime(h) - strokeStartMs
                    );
                }
                appendFilteredPoint(
                        toPageX(event.getX(ptrIdx)),
                        toPageY(event.getY(ptrIdx)),
                        event.getPressure(ptrIdx),
                        event.getAxisValue(MotionEvent.AXIS_TILT, ptrIdx),
                        event.getEventTime() - strokeStartMs
                );

                int sz = activeStroke.points.size();
                if (sz >= 2) {
                    HandwritingNoteStore.InkPoint p1 = activeStroke.points.get(sz - 2);
                    HandwritingNoteStore.InkPoint p2 = activeStroke.points.get(sz - 1);
                    float vx = p2.x - p1.x;
                    float vy = p2.y - p1.y;
                    float dist = (float) Math.hypot(vx, vy);
                    if (dist > 0.8f && dist < 45f) {
                        predictedX = p2.x + vx * 0.45f;
                        predictedY = p2.y + vy * 0.45f;
                    } else {
                        predictedX = Float.NaN;
                        predictedY = Float.NaN;
                    }
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (activeStroke != null && !activeStroke.points.isEmpty()) {
                    if (shapeAssist) {
                        trySnapShape(activeStroke);
                    }
                    currentPage.strokes.add(activeStroke);
                    List<HandwritingNoteStore.Stroke> added = new ArrayList<>(1);
                    added.add(activeStroke);
                    undoStack.push(new Action(Action.TYPE_ADD, added, 0, 0));
                    redoStack.clear();

                    ensureCacheBitmap();
                    if (cacheCanvas != null) {
                        drawStrokeToCanvas(cacheCanvas, activeStroke, false);
                    }
                    if (listener != null) listener.onDocumentModified();
                }
                activeStroke = null;
                activePointerId = -1;
                predictedX = Float.NaN;
                predictedY = Float.NaN;
                invalidate();
                return true;
            }
        }
        return true;
    }

    /**
     * Lightweight geometric shape recognizer ("一笔成形"):
     * - Snaps near-straight strokes to clean straight lines
     * - Snaps closed loops to clean ellipses/circles or rectangles
     */
    private void trySnapShape(HandwritingNoteStore.Stroke s) {
        int n = s.points.size();
        if (n < 6) return;
        HandwritingNoteStore.InkPoint first = s.points.get(0);
        HandwritingNoteStore.InkPoint last = s.points.get(n - 1);

        float totalLen = 0f;
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            HandwritingNoteStore.InkPoint p = s.points.get(i);
            if (p.x < minX) minX = p.x;
            if (p.y < minY) minY = p.y;
            if (p.x > maxX) maxX = p.x;
            if (p.y > maxY) maxY = p.y;
            if (i > 0) {
                HandwritingNoteStore.InkPoint prev = s.points.get(i - 1);
                totalLen += (float) Math.hypot(p.x - prev.x, p.y - prev.y);
            }
        }
        float endDist = (float) Math.hypot(last.x - first.x, last.y - first.y);

        // 1. Straight line check
        if (totalLen > 40f && endDist / totalLen > 0.92f) {
            float avgP = 0.65f;
            s.points.clear();
            int steps = 12;
            for (int i = 0; i <= steps; i++) {
                float t = i / (float) steps;
                s.points.add(new HandwritingNoteStore.InkPoint(
                        first.x + (last.x - first.x) * t,
                        first.y + (last.y - first.y) * t, avgP, 0f, i * 4L));
            }
            if (listener != null) listener.onHudMessage("一笔成形：直线");
            return;
        }

        // 2. Closed shape check (ellipse / circle vs rectangle)
        float bw = maxX - minX;
        float bh = maxY - minY;
        float diag = (float) Math.hypot(bw, bh);
        if (diag > 60f && endDist < Math.max(48f, diag * 0.22f)) {
            float cx = (minX + maxX) * 0.5f;
            float cy = (minY + maxY) * 0.5f;
            float rx = Math.max(10f, bw * 0.5f);
            float ry = Math.max(10f, bh * 0.5f);

            // Check ellipse fit vs rectangle fit
            float ellipseErr = 0f;
            float rectErr = 0f;
            for (HandwritingNoteStore.InkPoint p : s.points) {
                float nx = (p.x - cx) / rx;
                float ny = (p.y - cy) / ry;
                ellipseErr += Math.abs((float) Math.hypot(nx, ny) - 1f);
                float dxEdge = Math.min(Math.abs(p.x - minX), Math.abs(p.x - maxX)) / rx;
                float dyEdge = Math.min(Math.abs(p.y - minY), Math.abs(p.y - maxY)) / ry;
                rectErr += Math.min(dxEdge, dyEdge);
            }
            ellipseErr /= n;
            rectErr /= n;

            if (ellipseErr < 0.22f && ellipseErr <= rectErr) {
                // Snap to circle if aspect ratio is near 1
                if (Math.abs(rx - ry) / Math.max(rx, ry) < 0.16f) {
                    float r = (rx + ry) * 0.5f;
                    rx = r;
                    ry = r;
                }
                s.points.clear();
                int segs = 48;
                for (int i = 0; i <= segs; i++) {
                    double ang = (2.0 * Math.PI * i) / segs;
                    s.points.add(new HandwritingNoteStore.InkPoint(
                            cx + (float) (rx * Math.cos(ang)),
                            cy + (float) (ry * Math.sin(ang)), 0.65f, 0f, i * 2L));
                }
                if (listener != null) listener.onHudMessage("一笔成形：圆/椭圆");
            } else if (rectErr < 0.22f) {
                s.points.clear();
                float[][] corners = {{minX, minY}, {maxX, minY}, {maxX, maxY}, {minX, maxY}, {minX, minY}};
                for (int c = 0; c < 4; c++) {
                    for (int k = 0; k < 8; k++) {
                        float t = k / 8f;
                        s.points.add(new HandwritingNoteStore.InkPoint(
                                corners[c][0] + (corners[c + 1][0] - corners[c][0]) * t,
                                corners[c][1] + (corners[c + 1][1] - corners[c][1]) * t, 0.65f, 0f, (c * 8 + k) * 2L));
                    }
                }
                s.points.add(new HandwritingNoteStore.InkPoint(minX, minY, 0.65f, 0f, 70L));
                if (listener != null) listener.onHudMessage("一笔成形：矩形");
            }
        }
    }

    private void appendFilteredPoint(float x, float y, float p, float tilt, long t) {
        if (activeStroke == null) return;
        int sz = activeStroke.points.size();
        if (sz > 0) {
            HandwritingNoteStore.InkPoint prev = activeStroke.points.get(sz - 1);
            if (Math.hypot(x - prev.x, y - prev.y) < 1.2f) return;
        }
        activeStroke.points.add(new HandwritingNoteStore.InkPoint(x, y, p, tilt, Math.max(0, t)));
    }

    private boolean handleEraserTouch(MotionEvent event) {
        int action = event.getActionMasked();
        float px = toPageX(event.getX());
        float py = toPageY(event.getY());
        float radius = 24f / Math.max(0.5f, scale);

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                erasing = true;
                erasedInGesture.clear();
                eraserX = px;
                eraserY = py;
                eraseAt(px, py, radius);
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                eraserX = px;
                eraserY = py;
                int hist = event.getHistorySize();
                for (int h = 0; h < hist; h++) {
                    eraseAt(toPageX(event.getHistoricalX(0, h)), toPageY(event.getHistoricalY(0, h)), radius);
                }
                eraseAt(px, py, radius);
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                erasing = false;
                if (!erasedInGesture.isEmpty()) {
                    undoStack.push(new Action(Action.TYPE_DELETE, new ArrayList<>(erasedInGesture), 0, 0));
                    redoStack.clear();
                    erasedInGesture.clear();
                    if (listener != null) listener.onDocumentModified();
                }
                invalidate();
                return true;
        }
        return true;
    }

    private void eraseAt(float x, float y, float radius) {
        float r2 = radius * radius;
        boolean hitAny = false;
        for (int i = currentPage.strokes.size() - 1; i >= 0; i--) {
            HandwritingNoteStore.Stroke s = currentPage.strokes.get(i);
            boolean hit = false;
            for (int j = 0; j < s.points.size(); j++) {
                HandwritingNoteStore.InkPoint pt = s.points.get(j);
                float dx = pt.x - x;
                float dy = pt.y - y;
                if (dx * dx + dy * dy <= r2) {
                    hit = true;
                    break;
                }
            }
            if (hit) {
                currentPage.strokes.remove(i);
                erasedInGesture.add(s);
                hitAny = true;
            }
        }
        if (hitAny) {
            cacheDirty = true;
        }
    }
}
