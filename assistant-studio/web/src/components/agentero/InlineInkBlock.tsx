import { useCallback, useEffect, useRef, useState, type ReactNode } from "react";
import { createPortal } from "react-dom";
import {
  ChevronDown,
  ChevronUp,
  CloudUpload,
  Eraser,
  GripHorizontal,
  Hand,
  Highlighter,
  Lasso,
  Maximize2,
  Minimize2,
  Minus,
  MoreHorizontal,
  Pen,
  PenTool,
  Plus,
  Redo2,
  Scan,
  Shapes,
  Sparkles,
  Trash2,
  Undo2,
  X,
} from "lucide-react";

type InkTool = "fountain" | "pen" | "highlighter" | "eraser" | "lasso";
type PaperStyle = "grid" | "lined" | "dot" | "blank";

interface InkStroke {
  t: "fountain" | "pen" | "highlighter";
  c: string;
  w: number;
  // Compact tuple: [x, y, pressure, tilt]
  p: [number, number, number, number][];
}

export interface InkCamera {
  x: number;
  y: number;
  z: number;
}

export interface InkDocData {
  v: 1;
  h: number;
  paper: PaperStyle;
  dark: boolean;
  strokes: InkStroke[];
  cam?: InkCamera;
}

const DEFAULT_COLORS = [
  { hex: "#1C2029", label: "曜石黑" },
  { hex: "#1D4ED8", label: "经典蓝" },
  { hex: "#DC2626", label: "朱砂红" },
  { hex: "#15803D", label: "森林绿" },
  { hex: "#D97706", label: "琥珀金" },
  { hex: "#F3F4F6", label: "粉笔白" },
];

const WIDTH_PRESETS = [
  { label: "细", val: 2.2 },
  { label: "中", val: 3.8 },
  { label: "粗", val: 6.4 },
];

const LOGICAL_WIDTH = 1200;
const MIN_ZOOM = 0.4;
const MAX_ZOOM = 3.0;

export function createEmptyInkJson(dark = false, height = 620): string {
  const data: InkDocData = {
    v: 1,
    h: height,
    paper: "grid",
    dark,
    strokes: [],
  };
  return JSON.stringify(data);
}

function parseInkJson(raw: string): InkDocData {
  try {
    const obj = JSON.parse(raw.trim());
    if (obj && typeof obj === "object" && Array.isArray(obj.strokes)) {
      const cam =
        obj.cam &&
        typeof obj.cam.x === "number" &&
        typeof obj.cam.y === "number" &&
        typeof obj.cam.z === "number"
          ? {
              x: obj.cam.x,
              y: obj.cam.y,
              z: Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, obj.cam.z)),
            }
          : undefined;
      return {
        v: 1,
        h: Math.max(280, Math.min(4000, Number(obj.h) || 620)),
        paper: (["grid", "lined", "dot", "blank"].includes(obj.paper) ? obj.paper : "grid") as PaperStyle,
        dark: Boolean(obj.dark),
        strokes: obj.strokes,
        cam,
      };
    }
  } catch {
    // fallback empty
  }
  return { v: 1, h: 620, paper: "grid", dark: false, strokes: [] };
}

function strokeWidthAt(s: InkStroke, p: number, tilt: number, speed = 0): number {
  if (s.t === "highlighter") return s.w * 4.2;
  if (s.t === "pen") return s.w * (0.82 + 0.36 * Math.min(1, p));
  const clampedP = Math.max(0.08, Math.min(1.15, p));
  const pf = 0.36 + 1.28 * clampedP;
  const tb = 1 + 0.22 * Math.min(1, tilt / 1.1);
  const speedTaper = 1 - Math.min(0.24, speed * 0.008);
  return Math.max(1.1, s.w * pf * tb * speedTaper);
}

function drawStrokePath(
  ctx: CanvasRenderingContext2D,
  s: InkStroke,
  pred: [number, number] | null,
): void {
  const pts = s.p;
  const len = pts.length;
  if (len === 0) return;

  const isHi = s.t === "highlighter";
  ctx.save();
  ctx.strokeStyle = s.c;
  ctx.fillStyle = s.c;
  ctx.globalAlpha = isHi ? 0.34 : 1;
  ctx.lineCap = isHi ? "butt" : "round";
  ctx.lineJoin = "round";

  if (len === 1) {
    const [x, y, pr, tl] = pts[0];
    ctx.beginPath();
    ctx.arc(x, y, strokeWidthAt(s, pr, tl) * 0.5, 0, Math.PI * 2);
    ctx.fill();
    ctx.restore();
    return;
  }

  if (isHi || s.t === "pen") {
    let avgP = 0;
    for (let i = 0; i < len; i++) avgP += pts[i][2];
    avgP /= len;
    ctx.lineWidth = strokeWidthAt(s, avgP, 0);
    ctx.beginPath();
    ctx.moveTo(pts[0][0], pts[0][1]);
    for (let i = 1; i < len - 1; i++) {
      const mx = (pts[i][0] + pts[i + 1][0]) * 0.5;
      const my = (pts[i][1] + pts[i + 1][1]) * 0.5;
      ctx.quadraticCurveTo(pts[i][0], pts[i][1], mx, my);
    }
    const last = pts[len - 1];
    ctx.lineTo(last[0], last[1]);
    if (pred) ctx.lineTo(pred[0], pred[1]);
    ctx.stroke();
    ctx.restore();
    return;
  }

  let prevMidX = pts[0][0];
  let prevMidY = pts[0][1];
  for (let i = 1; i < len; i++) {
    const prev = pts[i - 1];
    const cur = pts[i];
    const midX = i === len - 1 ? cur[0] : (prev[0] + cur[0]) * 0.5;
    const midY = i === len - 1 ? cur[1] : (prev[1] + cur[1]) * 0.5;
    const dist = Math.hypot(cur[0] - prev[0], cur[1] - prev[1]);
    const w = (strokeWidthAt(s, prev[2], prev[3], dist) + strokeWidthAt(s, cur[2], cur[3], dist)) * 0.5;
    ctx.lineWidth = w;
    ctx.beginPath();
    ctx.moveTo(prevMidX, prevMidY);
    ctx.quadraticCurveTo(prev[0], prev[1], midX, midY);
    ctx.stroke();
    prevMidX = midX;
    prevMidY = midY;
  }
  if (pred) {
    const last = pts[len - 1];
    ctx.lineWidth = strokeWidthAt(s, last[2], last[3]);
    ctx.beginPath();
    ctx.moveTo(last[0], last[1]);
    ctx.lineTo(pred[0], pred[1]);
    ctx.stroke();
  }
  ctx.restore();
}

function pointInPoly(x: number, y: number, poly: [number, number][]): boolean {
  let inside = false;
  for (let i = 0, j = poly.length - 1; i < poly.length; j = i++) {
    const [xi, yi] = poly[i];
    const [xj, yj] = poly[j];
    const hit = yi > y !== yj > y && x < ((xj - xi) * (y - yi)) / (yj - yi || 0.0001) + xi;
    if (hit) inside = !inside;
  }
  return inside;
}

function trySnapShape(stroke: InkStroke): string | null {
  const pts = stroke.p;
  if (pts.length < 6) return null;
  const first = pts[0];
  const last = pts[pts.length - 1];
  let totalLen = 0;
  let minX = Infinity,
    minY = Infinity,
    maxX = -Infinity,
    maxY = -Infinity;
  for (let i = 0; i < pts.length; i++) {
    const [x, y] = pts[i];
    if (x < minX) minX = x;
    if (y < minY) minY = y;
    if (x > maxX) maxX = x;
    if (y > maxY) maxY = y;
    if (i > 0) totalLen += Math.hypot(x - pts[i - 1][0], y - pts[i - 1][1]);
  }
  const endDist = Math.hypot(last[0] - first[0], last[1] - first[1]);

  if (totalLen > 35 && endDist / totalLen > 0.92) {
    const out: [number, number, number, number][] = [];
    for (let i = 0; i <= 12; i++) {
      const t = i / 12;
      out.push([
        Math.round((first[0] + (last[0] - first[0]) * t) * 10) / 10,
        Math.round((first[1] + (last[1] - first[1]) * t) * 10) / 10,
        0.65,
        0,
      ]);
    }
    stroke.p = out;
    return "直线";
  }

  const bw = maxX - minX;
  const bh = maxY - minY;
  const diag = Math.hypot(bw, bh);
  if (diag > 55 && endDist < Math.max(44, diag * 0.22)) {
    const cx = (minX + maxX) / 2;
    const cy = (minY + maxY) / 2;
    let rx = Math.max(10, bw / 2);
    let ry = Math.max(10, bh / 2);
    let ellipseErr = 0;
    let rectErr = 0;
    for (const [x, y] of pts) {
      ellipseErr += Math.abs(Math.hypot((x - cx) / rx, (y - cy) / ry) - 1);
      const dx = Math.min(Math.abs(x - minX), Math.abs(x - maxX)) / rx;
      const dy = Math.min(Math.abs(y - minY), Math.abs(y - maxY)) / ry;
      rectErr += Math.min(dx, dy);
    }
    ellipseErr /= pts.length;
    rectErr /= pts.length;
    if (ellipseErr < 0.22 && ellipseErr <= rectErr) {
      if (Math.abs(rx - ry) / Math.max(rx, ry) < 0.16) {
        const r = (rx + ry) / 2;
        rx = r;
        ry = r;
      }
      const out: [number, number, number, number][] = [];
      for (let i = 0; i <= 48; i++) {
        const a = (Math.PI * 2 * i) / 48;
        out.push([
          Math.round((cx + rx * Math.cos(a)) * 10) / 10,
          Math.round((cy + ry * Math.sin(a)) * 10) / 10,
          0.65,
          0,
        ]);
      }
      stroke.p = out;
      return "圆 / 椭圆";
    }
    if (rectErr < 0.22) {
      const corners = [
        [minX, minY],
        [maxX, minY],
        [maxX, maxY],
        [minX, maxY],
        [minX, minY],
      ];
      const out: [number, number, number, number][] = [];
      for (let c = 0; c < 4; c++) {
        for (let k = 0; k < 8; k++) {
          const t = k / 8;
          out.push([
            Math.round((corners[c][0] + (corners[c + 1][0] - corners[c][0]) * t) * 10) / 10,
            Math.round((corners[c][1] + (corners[c + 1][1] - corners[c][1]) * t) * 10) / 10,
            0.65,
            0,
          ]);
        }
      }
      out.push([Math.round(minX * 10) / 10, Math.round(minY * 10) / 10, 0.65, 0]);
      stroke.p = out;
      return "矩形";
    }
  }
  return null;
}

let activeInkBlockId: string | null = null;

function setGlobalInkDrawing(active: boolean) {
  if (typeof window !== "undefined") {
    (window as unknown as { __mywikiInkDrawing?: boolean }).__mywikiInkDrawing = active;
  }
}

function dismissSoftKeyboardSilently() {
  try {
    const active = document.activeElement as HTMLElement | null;
    if (active && active !== document.body && active.tagName !== "CANVAS") {
      active.blur?.();
      window.getSelection?.()?.removeAllRanges?.();
    }
  } catch {
    // ignore
  }
  const bridge = (
    window as unknown as {
      MyWikiBridge?: { hideKeyboard?: () => void };
    }
  ).MyWikiBridge;
  bridge?.hideKeyboard?.();
}

interface InlineInkBlockProps {
  rawJson: string;
  readOnly?: boolean;
  onSaveJson: (nextJson: string) => void;
  onDeleteBlock?: () => void;
}

/**
 * Feishu-Doc-style Fixed Embedded Canvas Block — lives strictly inside Markdown documents.
 *
 * - Always aligned edge-to-edge inside the document (docs & handwriting are ONE unified surface).
 * - Fixed infinite canvas inside the block: 2-finger pinch-to-zoom (40%-300%) + 2D pan + Fit All,
 *   1-finger pan inside canvas (when zoomed/panned) or smooth document scroll, and 0ms M-Pencil 120Hz O(1) drawing.
 * - Never triggers soft keyboard popup when touching/writing inside the canvas.
 */
export function InlineInkBlock({
  rawJson,
  readOnly = false,
  onSaveJson,
  onDeleteBlock,
}: InlineInkBlockProps): ReactNode {
  const blockIdRef = useRef(`ink-${Math.random().toString(36).slice(2, 9)}`);
  const initialParsed = parseInkJson(rawJson);
  const [docMeta, setDocMeta] = useState<{ h: number; paper: PaperStyle; dark: boolean; count: number }>(() => ({
    h: initialParsed.h,
    paper: initialParsed.paper,
    dark: initialParsed.dark,
    count: initialParsed.strokes.length,
  }));
  const docRef = useRef<InkDocData>(initialParsed);
  const lastSavedRef = useRef(rawJson);
  const saveTimerRef = useRef<number | null>(null);
  const pendingFlushRef = useRef(false);
  const onSaveJsonRef = useRef(onSaveJson);
  onSaveJsonRef.current = onSaveJson;

  // Embedded Feishu-board camera (pan X/Y + zoom Z right inside the document canvas, shared seamlessly with Fullscreen!)
  const camRef = useRef<InkCamera>(initialParsed.cam ?? { x: 0, y: 0, z: 1 });
  const [zoomPct, setZoomPct] = useState<number>(() => Math.round((initialParsed.cam?.z ?? 1) * 100));
  const [fullscreen, setFullscreen] = useState(false);
  const fullscreenRef = useRef(false);
  fullscreenRef.current = fullscreen;
  const [saveBadge, setSaveBadge] = useState<"saved" | "pending">("saved");
  const [viewportSize, setViewportSize] = useState<{ w: number; h: number }>(() => ({
    w: typeof window !== "undefined" ? window.innerWidth : 900,
    h: typeof window !== "undefined" ? window.innerHeight : 1200,
  }));

  // Lock native Android keyboard & hide bottom bar while this document canvas is expanded fullscreen
  useEffect(() => {
    const bridge = (
      window as unknown as {
        MyWikiBridge?: {
          setCanvasMode?: (active: boolean) => void;
          setFullscreenChrome?: (hidden: boolean) => void;
        };
      }
    ).MyWikiBridge;

    if (fullscreen) {
      activeInkBlockId = blockIdRef.current;
      dismissSoftKeyboardSilently();
      bridge?.setCanvasMode?.(true);
      bridge?.setFullscreenChrome?.(true);
      window.dispatchEvent(new CustomEvent("mywiki:focus-mode", { detail: { active: true } }));
      const onResize = () => setViewportSize({ w: window.innerWidth, h: window.innerHeight });
      onResize();
      window.addEventListener("resize", onResize);
      return () => {
        window.removeEventListener("resize", onResize);
        bridge?.setCanvasMode?.(false);
        bridge?.setFullscreenChrome?.(false);
        window.dispatchEvent(new CustomEvent("mywiki:focus-mode", { detail: { active: false } }));
      };
    } else {
      bridge?.setCanvasMode?.(false);
    }
  }, [fullscreen]);

  useEffect(() => {
    if (rawJson.trim() !== lastSavedRef.current.trim()) {
      // Never clobber local strokes/camera while pen is active or a local flush is queued
      if (activePtrIdRef.current !== null || activeStrokeRef.current !== null || pendingFlushRef.current) {
        return;
      }
      lastSavedRef.current = rawJson;
      const parsed = parseInkJson(rawJson);
      docRef.current = parsed;
      if (parsed.cam) {
        camRef.current = parsed.cam;
        setZoomPct(Math.round(parsed.cam.z * 100));
      }
      setDocMeta({ h: parsed.h, paper: parsed.paper, dark: parsed.dark, count: parsed.strokes.length });
      requestAnimationFrame(() => renderBaseLayer());
    }
  }, [rawJson]);

  const flushPersistNow = useCallback((force = false) => {
    if (saveTimerRef.current) {
      window.clearTimeout(saveTimerRef.current);
      saveTimerRef.current = null;
    }
    if (!pendingFlushRef.current) return;
    // Defer timer-driven serialization while the pen is actively touching the screen
    if (!force && (activePtrIdRef.current !== null || activeStrokeRef.current !== null || erasingRef.current)) {
      saveTimerRef.current = window.setTimeout(() => flushPersistNow(false), 900);
      return;
    }
    pendingFlushRef.current = false;
    const serialized = JSON.stringify(docRef.current);
    if (serialized !== lastSavedRef.current) {
      lastSavedRef.current = serialized;
      onSaveJsonRef.current(serialized);
    }
    setSaveBadge("saved");
  }, []);

  const schedulePersist = useCallback(
    (immediate = false) => {
      pendingFlushRef.current = true;
      setSaveBadge("pending");
      if (saveTimerRef.current) window.clearTimeout(saveTimerRef.current);
      if (immediate) {
        flushPersistNow(true);
      } else {
        saveTimerRef.current = window.setTimeout(() => flushPersistNow(false), 1800);
      }
    },
    [flushPersistNow],
  );

  useEffect(() => {
    const onFlush = () => {
      if (activePtrIdRef.current === null && activeStrokeRef.current === null && !erasingRef.current) {
        flushPersistNow(false);
      }
    };
    const onExitCanvas = () => {
      if (fullscreenRef.current) {
        flushPersistNow(true);
        setFullscreen(false);
      }
    };
    window.addEventListener("mywiki:flush-ink", onFlush);
    window.addEventListener("mywiki:exit-canvas-mode", onExitCanvas);
    return () => {
      window.removeEventListener("mywiki:flush-ink", onFlush);
      window.removeEventListener("mywiki:exit-canvas-mode", onExitCanvas);
      setGlobalInkDrawing(false);
      flushPersistNow(true);
    };
  }, [flushPersistNow]);

  const [tool, setTool] = useState<InkTool>("fountain");
  const toolRef = useRef<InkTool>(tool);
  toolRef.current = tool;
  const lastInkToolRef = useRef<InkTool>("fountain");

  const [color, setColor] = useState<string>(() => (docRef.current.dark ? "#F3F4F6" : "#1C2029"));
  const colorRef = useRef(color);
  colorRef.current = color;

  const [width, setWidth] = useState<number>(3.8);
  const widthRef = useRef(width);
  widthRef.current = width;

  const [stylusOnly, setStylusOnly] = useState<boolean>(() => {
    if (typeof window === "undefined") return false;
    return /Android|MyWikiAndroid/i.test(navigator.userAgent);
  });
  const stylusOnlyRef = useRef(stylusOnly);
  stylusOnlyRef.current = stylusOnly;

  const [shapeAssist, setShapeAssist] = useState(false);
  const shapeAssistRef = useRef(shapeAssist);
  shapeAssistRef.current = shapeAssist;

  const [toolbarCollapsed, setToolbarCollapsed] = useState(false);
  const [moreOpen, setMoreOpen] = useState(false);
  const [blockCollapsed, setBlockCollapsed] = useState(false);
  const [hud, setHud] = useState<string | null>(null);
  const hudTimerRef = useRef<number | null>(null);
  const toolbarElRef = useRef<HTMLDivElement | null>(null);

  // Selection state (Lasso)
  const [selectedCount, setSelectedCount] = useState(0);
  const selectedRef = useRef<number[]>([]);
  const selBoundsRef = useRef<{ minX: number; minY: number; maxX: number; maxY: number } | null>(null);
  const lassoPolyRef = useRef<[number, number][]>([]);
  const draggingSelRef = useRef<{ active: boolean; lastX: number; lastY: number }>({
    active: false,
    lastX: 0,
    lastY: 0,
  });

  // Undo / Redo stacks
  const undoStackRef = useRef<InkStroke[][]>([]);
  const redoStackRef = useRef<InkStroke[][]>([]);

  // Dual canvases
  const containerRef = useRef<HTMLDivElement | null>(null);
  const baseCanvasRef = useRef<HTMLCanvasElement | null>(null);
  const liveCanvasRef = useRef<HTMLCanvasElement | null>(null);
  const [canvasCssWidth, setCanvasCssWidth] = useState<number>(800);
  const cssWidthRef = useRef(800);
  cssWidthRef.current = fullscreen ? viewportSize.w : canvasCssWidth;
  const cssHeightRef = useRef(620);
  cssHeightRef.current = fullscreen ? viewportSize.h : docMeta.h;

  // Live drawing state (pure refs -> ZERO React re-renders during writing!)
  const activeStrokeRef = useRef<InkStroke | null>(null);
  const liveDrawnIdxRef = useRef<number>(0);
  const predictedPtRef = useRef<[number, number] | null>(null);
  const activePtrIdRef = useRef<number | null>(null);
  const smoothPosRef = useRef<{ x: number; y: number; p: number; tilt: number } | null>(null);
  const rafIdRef = useRef<number | null>(null);
  const camRafRef = useRef<number | null>(null);
  const eraserPtRef = useRef<[number, number] | null>(null);
  const erasingRef = useRef(false);
  const erasedAnyRef = useRef(false);

  // Finger pan / pinch-zoom / 2-3 finger tap tracking
  const fingerPtrsRef = useRef<Map<number, { x: number; y: number }>>(new Map());
  const fingerGestureRef = useRef<{
    maxCount: number;
    downTime: number;
    moved: boolean;
    lastX: number;
    lastY: number;
    velX: number;
    velY: number;
    lastT: number;
    pinchDist: number;
    pinchMidX: number;
    pinchMidY: number;
    inertiaRaf: number | null;
  }>({
    maxCount: 0,
    downTime: 0,
    moved: false,
    lastX: 0,
    lastY: 0,
    velX: 0,
    velY: 0,
    lastT: 0,
    pinchDist: 0,
    pinchMidX: 0,
    pinchMidY: 0,
    inertiaRaf: null,
  });

  const showHud = useCallback((msg: string) => {
    setHud(msg);
    if (hudTimerRef.current) window.clearTimeout(hudTimerRef.current);
    hudTimerRef.current = window.setTimeout(() => setHud(null), 1600);
  }, []);

  const syncMeta = useCallback(() => {
    const d = docRef.current;
    setDocMeta({ h: d.h, paper: d.paper, dark: d.dark, count: d.strokes.length });
  }, []);

  const pushUndoSnapshot = useCallback((strokes: InkStroke[]) => {
    undoStackRef.current.push(
      strokes.map((s) => ({
        ...s,
        p: s.p.map((pt) => [...pt] as [number, number, number, number]),
      })),
    );
    if (undoStackRef.current.length > 50) undoStackRef.current.shift();
    redoStackRef.current = [];
  }, []);

  const ensureCanvasSize = (canvas: HTMLCanvasElement, cssW: number, cssH: number) => {
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const tw = Math.round(cssW * dpr);
    const th = Math.round(cssH * dpr);
    if (canvas.width !== tw || canvas.height !== th) {
      canvas.width = tw;
      canvas.height = th;
      return { dpr, resized: true };
    }
    return { dpr, resized: false };
  };

  const getTransform = () => {
    const cssW = Math.max(240, cssWidthRef.current);
    const baseScale = cssW / LOGICAL_WIDTH;
    const cam = camRef.current;
    return { scale: baseScale * cam.z, tx: cam.x, ty: cam.y, zoom: cam.z };
  };

  // Full paint of static baseCanvas (infinite camera-aligned paper + committed strokes)
  const renderBaseLayer = useCallback(() => {
    const canvas = baseCanvasRef.current;
    if (!canvas) return;
    const d = docRef.current;
    const cssW = Math.max(240, cssWidthRef.current);
    const cssH = Math.max(240, cssHeightRef.current);
    const { dpr } = ensureCanvasSize(canvas, cssW, cssH);
    const ctx = canvas.getContext("2d", { alpha: false });
    if (!ctx) return;

    const { scale, tx, ty, zoom } = getTransform();
    ctx.save();
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);

    // Paper background
    ctx.fillStyle = d.dark ? "#14171D" : "#FCFBF7";
    ctx.fillRect(0, 0, cssW, cssH);

    // Infinite camera-aligned paper template (Feishu Board feel inside Markdown!)
    const lineCol = d.dark ? "#222733" : "#E8E4DA";
    let step = 32 * zoom;
    while (step < 16) step *= 2;
    while (step > 96) step /= 2;
    const offX = ((tx % step) + step) % step;
    const offY = ((ty % step) + step) % step;

    if (d.paper === "grid") {
      ctx.strokeStyle = lineCol;
      ctx.lineWidth = 0.8;
      ctx.beginPath();
      for (let x = offX; x < cssW; x += step) {
        ctx.moveTo(x, 0);
        ctx.lineTo(x, cssH);
      }
      for (let y = offY; y < cssH; y += step) {
        ctx.moveTo(0, y);
        ctx.lineTo(cssW, y);
      }
      ctx.stroke();
    } else if (d.paper === "lined") {
      ctx.strokeStyle = lineCol;
      ctx.lineWidth = 0.9;
      ctx.beginPath();
      for (let y = offY; y < cssH; y += step) {
        ctx.moveTo(0, y);
        ctx.lineTo(cssW, y);
      }
      ctx.stroke();
    } else if (d.paper === "dot") {
      ctx.fillStyle = lineCol;
      const r = Math.max(1.0, Math.min(2.0, 1.2 * Math.sqrt(zoom)));
      for (let y = offY; y < cssH; y += step) {
        for (let x = offX; x < cssW; x += step) {
          ctx.beginPath();
          ctx.arc(x, y, r, 0, Math.PI * 2);
          ctx.fill();
        }
      }
    }

    // Committed strokes
    ctx.setTransform(dpr * scale, 0, 0, dpr * scale, dpr * tx, dpr * ty);
    for (const s of d.strokes) {
      drawStrokePath(ctx, s, null);
    }
    ctx.restore();
  }, []);

  // O(1) incremental bake of 1 newly completed stroke onto baseCanvas
  const bakeStrokeToBase = useCallback(
    (stroke: InkStroke) => {
      const canvas = baseCanvasRef.current;
      if (!canvas) return;
      const cssW = Math.max(240, cssWidthRef.current);
      const cssH = Math.max(240, cssHeightRef.current);
      const { dpr, resized } = ensureCanvasSize(canvas, cssW, cssH);
      if (resized) {
        renderBaseLayer();
        return;
      }
      const ctx = canvas.getContext("2d", { alpha: false });
      if (!ctx) return;
      const { scale, tx, ty } = getTransform();
      ctx.save();
      ctx.setTransform(dpr * scale, 0, 0, dpr * scale, dpr * tx, dpr * ty);
      drawStrokePath(ctx, stroke, null);
      ctx.restore();
    },
    [renderBaseLayer],
  );

  // Ultra-fast desynchronized liveCanvas paint (O(1) incremental for fountain/pen)
  const renderLiveLayer = useCallback((forceFull = false) => {
    rafIdRef.current = null;
    const canvas = liveCanvasRef.current;
    if (!canvas) return;
    const cssW = Math.max(240, cssWidthRef.current);
    const cssH = Math.max(240, cssHeightRef.current);
    const { dpr, resized } = ensureCanvasSize(canvas, cssW, cssH);
    const ctx = canvas.getContext("2d", { desynchronized: true, alpha: true });
    if (!ctx) return;

    const { scale, tx, ty } = getTransform();
    const active = activeStrokeRef.current;
    const canIncremental =
      !forceFull &&
      !resized &&
      active !== null &&
      active.t !== "highlighter" &&
      lassoPolyRef.current.length === 0 &&
      !erasingRef.current &&
      selectedRef.current.length === 0;

    if (canIncremental && active) {
      const pts = active.p;
      const len = pts.length;
      const drawn = liveDrawnIdxRef.current;
      if (len <= drawn) return;

      ctx.save();
      ctx.setTransform(dpr * scale, 0, 0, dpr * scale, dpr * tx, dpr * ty);
      ctx.strokeStyle = active.c;
      ctx.fillStyle = active.c;
      ctx.globalAlpha = 1;
      ctx.lineCap = "round";
      ctx.lineJoin = "round";

      if (drawn === 0) {
        ctx.save();
        ctx.setTransform(1, 0, 0, 1, 0, 0);
        ctx.clearRect(0, 0, canvas.width, canvas.height);
        ctx.restore();
        if (len === 1) {
          const [x, y, pr, tl] = pts[0];
          ctx.beginPath();
          ctx.arc(x, y, strokeWidthAt(active, pr, tl) * 0.5, 0, Math.PI * 2);
          ctx.fill();
          liveDrawnIdxRef.current = 1;
          ctx.restore();
          return;
        }
      }

      const startIdx = Math.max(1, drawn);
      for (let i = startIdx; i < len; i++) {
        const prev = pts[i - 1];
        const cur = pts[i];
        const pPrev = i >= 2 ? pts[i - 2] : prev;
        const fromX = i === 1 ? prev[0] : (pPrev[0] + prev[0]) * 0.5;
        const fromY = i === 1 ? prev[1] : (pPrev[1] + prev[1]) * 0.5;
        const toX = (prev[0] + cur[0]) * 0.5;
        const toY = (prev[1] + cur[1]) * 0.5;
        const dist = Math.hypot(cur[0] - prev[0], cur[1] - prev[1]);
        ctx.lineWidth =
          active.t === "pen"
            ? strokeWidthAt(active, cur[2], 0)
            : (strokeWidthAt(active, prev[2], prev[3], dist) +
                strokeWidthAt(active, cur[2], cur[3], dist)) *
              0.5;
        ctx.beginPath();
        ctx.moveTo(fromX, fromY);
        ctx.quadraticCurveTo(prev[0], prev[1], toX, toY);
        ctx.stroke();
      }
      liveDrawnIdxRef.current = len;
      ctx.restore();
      return;
    }

    liveDrawnIdxRef.current = 0;
    ctx.save();
    ctx.setTransform(1, 0, 0, 1, 0, 0);
    ctx.clearRect(0, 0, canvas.width, canvas.height);
    ctx.setTransform(dpr * scale, 0, 0, dpr * scale, dpr * tx, dpr * ty);

    if (active) {
      drawStrokePath(ctx, active, predictedPtRef.current);
    }

    if (lassoPolyRef.current.length >= 2) {
      ctx.save();
      ctx.strokeStyle = "#10B981";
      ctx.lineWidth = 2 / scale;
      ctx.setLineDash([8 / scale, 6 / scale]);
      ctx.beginPath();
      ctx.moveTo(lassoPolyRef.current[0][0], lassoPolyRef.current[0][1]);
      for (let i = 1; i < lassoPolyRef.current.length; i++) {
        ctx.lineTo(lassoPolyRef.current[i][0], lassoPolyRef.current[i][1]);
      }
      ctx.stroke();
      ctx.restore();
    }

    if (selBoundsRef.current && selectedRef.current.length > 0) {
      const b = selBoundsRef.current;
      ctx.save();
      ctx.fillStyle = "rgba(16, 185, 129, 0.10)";
      ctx.strokeStyle = "#10B981";
      ctx.lineWidth = 2 / scale;
      ctx.setLineDash([8 / scale, 6 / scale]);
      ctx.fillRect(b.minX, b.minY, b.maxX - b.minX, b.maxY - b.minY);
      ctx.strokeRect(b.minX, b.minY, b.maxX - b.minX, b.maxY - b.minY);
      ctx.restore();
    }

    if (erasingRef.current && eraserPtRef.current) {
      ctx.save();
      ctx.strokeStyle = "rgba(239,68,68,0.85)";
      ctx.lineWidth = 2 / scale;
      ctx.beginPath();
      ctx.arc(eraserPtRef.current[0], eraserPtRef.current[1], 18 / scale, 0, Math.PI * 2);
      ctx.stroke();
      ctx.restore();
    }

    ctx.restore();
  }, []);

  const scheduleLiveFrame = useCallback(() => {
    if (rafIdRef.current === null) {
      rafIdRef.current = requestAnimationFrame(() => renderLiveLayer(false));
    }
  }, [renderLiveLayer]);

  const scheduleCameraRender = useCallback(() => {
    if (camRafRef.current === null) {
      camRafRef.current = requestAnimationFrame(() => {
        camRafRef.current = null;
        renderBaseLayer();
        renderLiveLayer(true);
      });
    }
  }, [renderBaseLayer, renderLiveLayer]);

  const updateCamera = useCallback(
    (next: InkCamera, persist = false) => {
      const clamped: InkCamera = {
        x: Math.round(next.x * 10) / 10,
        y: Math.round(next.y * 10) / 10,
        z: Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, next.z)),
      };
      camRef.current = clamped;
      setZoomPct(Math.round(clamped.z * 100));
      scheduleCameraRender();
      if (persist) {
        docRef.current = { ...docRef.current, cam: clamped };
        schedulePersist(false);
      }
    },
    [scheduleCameraRender, schedulePersist],
  );

  const zoomAroundPoint = useCallback(
    (factor: number, sx: number, sy: number) => {
      const cur = camRef.current;
      const nextZ = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, cur.z * factor));
      const ratio = nextZ / cur.z;
      updateCamera(
        {
          x: sx - (sx - cur.x) * ratio,
          y: sy - (sy - cur.y) * ratio,
          z: nextZ,
        },
        true,
      );
    },
    [updateCamera],
  );

  const resetCamera = useCallback(() => {
    updateCamera({ x: 0, y: 0, z: 1 }, true);
    showHud("画布视角已重置为 100%");
  }, [updateCamera, showHud]);

  const fitContentToView = useCallback(() => {
    const strokes = docRef.current.strokes;
    if (strokes.length === 0) {
      updateCamera({ x: 0, y: 0, z: 1 }, true);
      showHud("画布为空，已重置视角");
      return;
    }
    let minX = Infinity,
      minY = Infinity,
      maxX = -Infinity,
      maxY = -Infinity;
    for (const s of strokes) {
      for (const [x, y] of s.p) {
        if (x < minX) minX = x;
        if (y < minY) minY = y;
        if (x > maxX) maxX = x;
        if (y > maxY) maxY = y;
      }
    }
    const cssW = Math.max(240, cssWidthRef.current);
    const cssH = Math.max(240, cssHeightRef.current);
    const baseScale = cssW / LOGICAL_WIDTH;
    const bw = Math.max(120, maxX - minX + 100);
    const bh = Math.max(120, maxY - minY + 120);
    const fitZ = Math.max(
      MIN_ZOOM,
      Math.min(1.6, Math.min((cssW * 0.86) / (bw * baseScale), (cssH * 0.78) / (bh * baseScale))),
    );
    const scale = baseScale * fitZ;
    const cx = (minX + maxX) * 0.5;
    const cy = (minY + maxY) * 0.5;
    updateCamera(
      {
        x: cssW * 0.5 - cx * scale,
        y: cssH * 0.5 - cy * scale,
        z: fitZ,
      },
      true,
    );
    showHud(`已适应全图 (${Math.round(fitZ * 100)}%)`);
  }, [updateCamera, showHud]);

  const handleUndo = useCallback(() => {
    const prev = undoStackRef.current.pop();
    if (!prev) return;
    redoStackRef.current.push(docRef.current.strokes);
    docRef.current = { ...docRef.current, strokes: prev };
    selectedRef.current = [];
    setSelectedCount(0);
    selBoundsRef.current = null;
    renderBaseLayer();
    renderLiveLayer(true);
    syncMeta();
    schedulePersist(false);
    showHud("已撤销");
  }, [renderBaseLayer, renderLiveLayer, syncMeta, schedulePersist, showHud]);

  const handleRedo = useCallback(() => {
    const next = redoStackRef.current.pop();
    if (!next) return;
    undoStackRef.current.push(docRef.current.strokes);
    docRef.current = { ...docRef.current, strokes: next };
    selectedRef.current = [];
    setSelectedCount(0);
    selBoundsRef.current = null;
    renderBaseLayer();
    renderLiveLayer(true);
    syncMeta();
    schedulePersist(false);
    showHud("已重做");
  }, [renderBaseLayer, renderLiveLayer, syncMeta, schedulePersist, showHud]);

  const selectTool = useCallback(
    (t: InkTool) => {
      if (t !== "eraser" && t !== "lasso") {
        lastInkToolRef.current = t;
      }
      if (t !== "lasso") {
        selectedRef.current = [];
        setSelectedCount(0);
        selBoundsRef.current = null;
        renderLiveLayer(true);
      }
      setTool(t);
    },
    [renderLiveLayer],
  );

  // M-Pencil double-tap listener (KeyEvent 131 bridged from MainActivity.java)
  useEffect(() => {
    if (!activeInkBlockId) activeInkBlockId = blockIdRef.current;
    const onDoubleTap = () => {
      if (activeInkBlockId && activeInkBlockId !== blockIdRef.current) return;
      setTool((cur) => {
        if (cur === "eraser") {
          const back = lastInkToolRef.current;
          showHud(`M-Pencil 双击：切回 ${back === "pen" ? "圆珠笔" : back === "highlighter" ? "荧光笔" : "压感钢笔"}`);
          return back;
        }
        showHud("M-Pencil 双击：切换为 橡皮擦");
        return "eraser";
      });
    };
    window.addEventListener("mywiki:stylus-double-tap", onDoubleTap);
    return () => window.removeEventListener("mywiki:stylus-double-tap", onDoubleTap);
  }, [showHud]);

  // Keep canvas width pixel-aligned with Markdown document column (ignore 1px scrollbar jitter)
  useEffect(() => {
    if (fullscreen || blockCollapsed) return;
    const el = containerRef.current;
    if (!el || typeof ResizeObserver === "undefined") return;
    const ro = new ResizeObserver((entries) => {
      const w = entries[0]?.contentRect.width;
      if (w && w > 100) {
        const rounded = Math.round(w);
        if (Math.abs(rounded - cssWidthRef.current) >= 2) {
          cssWidthRef.current = rounded;
          setCanvasCssWidth(rounded);
        }
      }
    });
    ro.observe(el);
    return () => ro.disconnect();
  }, [fullscreen, blockCollapsed]);

  useEffect(() => {
    if (!blockCollapsed) {
      requestAnimationFrame(() => {
        renderBaseLayer();
        renderLiveLayer(true);
      });
    }
  }, [
    fullscreen,
    viewportSize.w,
    viewportSize.h,
    canvasCssWidth,
    docMeta.h,
    docMeta.paper,
    docMeta.dark,
    blockCollapsed,
    renderBaseLayer,
    renderLiveLayer,
  ]);

  const setToolbarDim = (dim: boolean) => {
    const el = toolbarElRef.current;
    if (!el) return;
    el.style.opacity = dim ? "0.18" : "1";
    el.style.pointerEvents = dim ? "none" : "auto";
  };

  const toLogical = (clientX: number, clientY: number): [number, number] => {
    const canvas = liveCanvasRef.current!;
    const rect = canvas.getBoundingClientRect();
    const { scale, tx, ty } = getTransform();
    return [
      Math.round(((clientX - rect.left - tx) / scale) * 10) / 10,
      Math.round(((clientY - rect.top - ty) / scale) * 10) / 10,
    ];
  };

  const scrollParentBy = (deltaY: number) => {
    const scroller = containerRef.current?.closest('[data-testid="wiki-unified-scroll"]') as HTMLElement | null;
    if (scroller) scroller.scrollTop += deltaY;
  };

  const eraseAt = (lx: number, ly: number) => {
    const { scale } = getTransform();
    const r = 18 / scale;
    const r2 = r * r;
    const strokes = docRef.current.strokes;
    let changed = false;
    const kept: InkStroke[] = [];
    for (const s of strokes) {
      let hit = false;
      for (const [px, py] of s.p) {
        const dx = px - lx;
        const dy = py - ly;
        if (dx * dx + dy * dy <= r2) {
          hit = true;
          break;
        }
      }
      if (hit) changed = true;
      else kept.push(s);
    }
    if (changed) {
      if (!erasedAnyRef.current) {
        pushUndoSnapshot(strokes);
        erasedAnyRef.current = true;
      }
      docRef.current = { ...docRef.current, strokes: kept };
      renderBaseLayer();
    }
  };

  const onPointerDown = (e: React.PointerEvent<HTMLCanvasElement>) => {
    if (readOnly) return;
    activeInkBlockId = blockIdRef.current;
    // Never let touching the embedded canvas pop up the soft keyboard!
    dismissSoftKeyboardSilently();

    const isPen = e.pointerType === "pen";
    const isMouse = e.pointerType === "mouse";
    const isTouch = !isPen && !isMouse;

    // 2+ fingers ALWAYS pan & pinch-zoom inside the fixed canvas; 1 finger (when palm rejection ON) pans/scrolls smoothly!
    // CRITICAL: If stylus is currently drawing, IGNORE palm/touch contacts so resting hand never cancels a pen stroke!
    if (isTouch && (stylusOnlyRef.current || fingerPtrsRef.current.size >= 1)) {
      e.preventDefault();
      e.stopPropagation();
      if (activeStrokeRef.current || activePtrIdRef.current !== null) {
        return;
      }
      const fg = fingerGestureRef.current;
      if (fg.inertiaRaf) {
        cancelAnimationFrame(fg.inertiaRaf);
        fg.inertiaRaf = null;
      }
      fingerPtrsRef.current.set(e.pointerId, { x: e.clientX, y: e.clientY });
      const count = fingerPtrsRef.current.size;
      if (count === 1) {
        fg.downTime = performance.now();
        fg.moved = false;
        fg.maxCount = 1;
        fg.lastX = e.clientX;
        fg.lastY = e.clientY;
        fg.velX = 0;
        fg.velY = 0;
        fg.lastT = fg.downTime;
      } else {
        if (count > fg.maxCount) fg.maxCount = count;
        if (count === 2) {
          const pts = Array.from(fingerPtrsRef.current.values());
          fg.pinchDist = Math.hypot(pts[1].x - pts[0].x, pts[1].y - pts[0].y);
          fg.pinchMidX = (pts[0].x + pts[1].x) * 0.5;
          fg.pinchMidY = (pts[0].y + pts[1].y) * 0.5;
        }
      }
      try {
        e.currentTarget.setPointerCapture(e.pointerId);
      } catch {
        // ignore
      }
      return;
    }

    // Cancel any pending save timer immediately so main thread stays 100% dedicated to 120Hz ink
    if (saveTimerRef.current) {
      window.clearTimeout(saveTimerRef.current);
      saveTimerRef.current = null;
    }
    setGlobalInkDrawing(true);
    if (isPen) {
      window.dispatchEvent(new CustomEvent("mywiki:ink-active"));
    }

    // Stylus barrel button toggles eraser
    if (isPen && (e.button === 5 || e.button === 2 || (e.buttons & 32) !== 0)) {
      selectTool(toolRef.current === "eraser" ? lastInkToolRef.current : "eraser");
    }

    e.preventDefault();
    e.stopPropagation();
    if (moreOpen) setMoreOpen(false);
    try {
      e.currentTarget.setPointerCapture(e.pointerId);
    } catch {
      // ignore
    }
    activePtrIdRef.current = e.pointerId;
    setToolbarDim(true);

    const [lx, ly] = toLogical(e.clientX, e.clientY);
    const curTool = toolRef.current;
    const useEraser = curTool === "eraser" || e.button === 5;

    if (useEraser) {
      erasingRef.current = true;
      erasedAnyRef.current = false;
      eraserPtRef.current = [lx, ly];
      eraseAt(lx, ly);
      scheduleLiveFrame();
      return;
    }

    if (curTool === "lasso") {
      const b = selBoundsRef.current;
      if (b && selectedRef.current.length > 0 && lx >= b.minX && lx <= b.maxX && ly >= b.minY && ly <= b.maxY) {
        pushUndoSnapshot(docRef.current.strokes);
        draggingSelRef.current = { active: true, lastX: lx, lastY: ly };
      } else {
        selectedRef.current = [];
        setSelectedCount(0);
        selBoundsRef.current = null;
        lassoPolyRef.current = [[lx, ly]];
      }
      scheduleLiveFrame();
      return;
    }

    const rawP = isPen && e.pressure > 0 ? e.pressure : 0.55;
    const rawTilt = isPen ? Math.hypot(e.tiltX || 0, e.tiltY || 0) * (Math.PI / 180) : 0;
    smoothPosRef.current = { x: lx, y: ly, p: rawP, tilt: rawTilt };
    liveDrawnIdxRef.current = 0;
    activeStrokeRef.current = {
      t: curTool,
      c: colorRef.current,
      w: widthRef.current,
      p: [[lx, ly, Math.round(rawP * 100) / 100, Math.round(rawTilt * 100) / 100]],
    };
    predictedPtRef.current = null;
    renderLiveLayer(false);
  };

  const onPointerMove = (e: React.PointerEvent<HTMLCanvasElement>) => {
    if (fingerPtrsRef.current.has(e.pointerId)) {
      e.preventDefault();
      if (activeStrokeRef.current) return;
      const fg = fingerGestureRef.current;
      const prev = fingerPtrsRef.current.get(e.pointerId)!;
      const dx = e.clientX - prev.x;
      const dy = e.clientY - prev.y;
      fingerPtrsRef.current.set(e.pointerId, { x: e.clientX, y: e.clientY });
      if (Math.hypot(dx, dy) > 6) fg.moved = true;

      // 2-finger pinch-zoom + 2D pan inside the embedded fixed canvas!
      if (fingerPtrsRef.current.size === 2) {
        const pts = Array.from(fingerPtrsRef.current.values());
        const dist = Math.hypot(pts[1].x - pts[0].x, pts[1].y - pts[0].y);
        const midX = (pts[0].x + pts[1].x) * 0.5;
        const midY = (pts[0].y + pts[1].y) * 0.5;
        const rect = liveCanvasRef.current?.getBoundingClientRect();
        const localMidX = midX - (rect?.left ?? 0);
        const localMidY = midY - (rect?.top ?? 0);
        const panDx = midX - fg.pinchMidX;
        const panDy = midY - fg.pinchMidY;
        const cur = camRef.current;
        const factor = fg.pinchDist > 12 ? dist / fg.pinchDist : 1;
        const nextZ = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, cur.z * factor));
        const ratio = nextZ / cur.z;
        fg.pinchDist = dist;
        fg.pinchMidX = midX;
        fg.pinchMidY = midY;
        updateCamera(
          {
            x: localMidX - (localMidX - (cur.x + panDx)) * ratio,
            y: localMidY - (localMidY - (cur.y + panDy)) * ratio,
            z: nextZ,
          },
          false,
        );
        return;
      }

      if (fingerPtrsRef.current.size === 1) {
        const now = performance.now();
        const dt = Math.max(1, now - fg.lastT);
        fg.velX = (dx / dt) * 16;
        fg.velY = (dy / dt) * 16;
        fg.lastT = now;
        fg.lastX = e.clientX;
        fg.lastY = e.clientY;
        const cur = camRef.current;
        // In Fullscreen: 1 finger ALWAYS pans 2D infinitely; in Inline: pans when zoomed, else scrolls document smoothly!
        const isZoomed =
          fullscreenRef.current ||
          Math.abs(cur.z - 1) > 0.03 ||
          Math.abs(cur.x) > 5 ||
          Math.abs(cur.y) > 5;
        if (isZoomed) {
          updateCamera({ x: cur.x + dx, y: cur.y + dy, z: cur.z }, false);
        } else {
          scrollParentBy(-dy);
        }
      }
      return;
    }

    if (activePtrIdRef.current !== e.pointerId) return;
    e.preventDefault();
    const nativeEv = e.nativeEvent;
    const coalesced: PointerEvent[] =
      typeof nativeEv.getCoalescedEvents === "function" && nativeEv.getCoalescedEvents().length > 0
        ? nativeEv.getCoalescedEvents()
        : [nativeEv];

    if (erasingRef.current) {
      for (const ce of coalesced) {
        const [lx, ly] = toLogical(ce.clientX, ce.clientY);
        eraserPtRef.current = [lx, ly];
        eraseAt(lx, ly);
      }
      scheduleLiveFrame();
      return;
    }

    if (toolRef.current === "lasso") {
      const [lx, ly] = toLogical(e.clientX, e.clientY);
      if (draggingSelRef.current.active) {
        const dx = lx - draggingSelRef.current.lastX;
        const dy = ly - draggingSelRef.current.lastY;
        draggingSelRef.current.lastX = lx;
        draggingSelRef.current.lastY = ly;
        const selSet = new Set(selectedRef.current);
        docRef.current = {
          ...docRef.current,
          strokes: docRef.current.strokes.map((s, idx) =>
            selSet.has(idx)
              ? {
                  ...s,
                  p: s.p.map(
                    ([px, py, pr, tl]) =>
                      [Math.round((px + dx) * 10) / 10, Math.round((py + dy) * 10) / 10, pr, tl] as [
                        number,
                        number,
                        number,
                        number,
                      ],
                  ),
                }
              : s,
          ),
        };
        if (selBoundsRef.current) {
          selBoundsRef.current = {
            minX: selBoundsRef.current.minX + dx,
            minY: selBoundsRef.current.minY + dy,
            maxX: selBoundsRef.current.maxX + dx,
            maxY: selBoundsRef.current.maxY + dy,
          };
        }
        renderBaseLayer();
      } else {
        lassoPolyRef.current.push([lx, ly]);
      }
      scheduleLiveFrame();
      return;
    }

    const active = activeStrokeRef.current;
    if (!active) return;
    const isPen = e.pointerType === "pen";
    let sm = smoothPosRef.current;

    for (const ce of coalesced) {
      const [rawX, rawY] = toLogical(ce.clientX, ce.clientY);
      const rawP = isPen && ce.pressure > 0 ? ce.pressure : 0.55;
      const rawTilt = isPen ? Math.hypot(ce.tiltX || 0, ce.tiltY || 0) * (Math.PI / 180) : 0;

      if (!sm) {
        sm = { x: rawX, y: rawY, p: rawP, tilt: rawTilt };
      } else {
        const dist = Math.hypot(rawX - sm.x, rawY - sm.y);
        if (dist < 1.1) continue;
        const alpha = dist > 14 ? 0.85 : dist > 5 ? 0.72 : 0.56;
        sm = {
          x: sm.x + (rawX - sm.x) * alpha,
          y: sm.y + (rawY - sm.y) * alpha,
          p: sm.p * 0.62 + rawP * 0.38,
          tilt: sm.tilt * 0.7 + rawTilt * 0.3,
        };
      }
      smoothPosRef.current = sm;
      active.p.push([
        Math.round(sm.x * 10) / 10,
        Math.round(sm.y * 10) / 10,
        Math.round(sm.p * 100) / 100,
        Math.round(sm.tilt * 100) / 100,
      ]);
    }

    const predEvs =
      typeof nativeEv.getPredictedEvents === "function" ? nativeEv.getPredictedEvents() : [];
    if (predEvs.length > 0) {
      predictedPtRef.current = toLogical(predEvs[0].clientX, predEvs[0].clientY);
    } else if (active.p.length >= 2) {
      const a = active.p[active.p.length - 2];
      const b = active.p[active.p.length - 1];
      const dist = Math.hypot(b[0] - a[0], b[1] - a[1]);
      predictedPtRef.current =
        dist > 0.9 && dist < 42 ? [b[0] + (b[0] - a[0]) * 0.45, b[1] + (b[1] - a[1]) * 0.45] : null;
    }

    scheduleLiveFrame();
  };

  const finishPointer = (e: React.PointerEvent<HTMLCanvasElement>) => {
    if (fingerPtrsRef.current.has(e.pointerId)) {
      fingerPtrsRef.current.delete(e.pointerId);
      const fg = fingerGestureRef.current;
      if (fingerPtrsRef.current.size === 0) {
        const elapsed = performance.now() - fg.downTime;
        const cur = camRef.current;
        const isZoomed =
          fullscreenRef.current ||
          Math.abs(cur.z - 1) > 0.03 ||
          Math.abs(cur.x) > 5 ||
          Math.abs(cur.y) > 5;
        if (!fg.moved && elapsed < 290) {
          if (fg.maxCount === 2) handleUndo();
          else if (fg.maxCount >= 3) handleRedo();
        } else if (fg.maxCount === 2 && fg.moved) {
          docRef.current = { ...docRef.current, cam: camRef.current };
          schedulePersist(false);
        } else if (isZoomed && fg.maxCount === 1 && Math.hypot(fg.velX, fg.velY) > 1.5) {
          let vx = fg.velX;
          let vy = fg.velY;
          const stepPan = () => {
            const c = camRef.current;
            updateCamera({ x: c.x + vx, y: c.y + vy, z: c.z }, false);
            vx *= 0.91;
            vy *= 0.91;
            if (Math.hypot(vx, vy) > 0.4) {
              fg.inertiaRaf = requestAnimationFrame(stepPan);
            } else {
              fg.inertiaRaf = null;
              docRef.current = { ...docRef.current, cam: camRef.current };
              schedulePersist(false);
            }
          };
          fg.inertiaRaf = requestAnimationFrame(stepPan);
        } else if (!isZoomed && fg.maxCount === 1 && Math.abs(fg.velY) > 1.5) {
          let v = fg.velY;
          const stepScroll = () => {
            scrollParentBy(-v);
            v *= 0.92;
            if (Math.abs(v) > 0.4) {
              fg.inertiaRaf = requestAnimationFrame(stepScroll);
            } else {
              fg.inertiaRaf = null;
            }
          };
          fg.inertiaRaf = requestAnimationFrame(stepScroll);
        }
        fg.maxCount = 0;
      }
      return;
    }

    if (activePtrIdRef.current !== e.pointerId) return;
    activePtrIdRef.current = null;
    smoothPosRef.current = null;
    setGlobalInkDrawing(false);
    setToolbarDim(false);

    if (erasingRef.current) {
      erasingRef.current = false;
      eraserPtRef.current = null;
      if (erasedAnyRef.current) {
        syncMeta();
        schedulePersist(false);
      }
      renderLiveLayer(true);
      return;
    }

    if (toolRef.current === "lasso") {
      if (draggingSelRef.current.active) {
        draggingSelRef.current.active = false;
        schedulePersist(false);
      } else if (lassoPolyRef.current.length >= 3) {
        const poly = lassoPolyRef.current;
        const hits: number[] = [];
        let minX = Infinity,
          minY = Infinity,
          maxX = -Infinity,
          maxY = -Infinity;
        docRef.current.strokes.forEach((s, idx) => {
          let inside = 0;
          for (const [px, py] of s.p) {
            if (pointInPoly(px, py, poly)) inside++;
          }
          if (s.p.length > 0 && inside * 2 >= s.p.length) {
            hits.push(idx);
            for (const [px, py] of s.p) {
              if (px < minX) minX = px;
              if (py < minY) minY = py;
              if (px > maxX) maxX = px;
              if (py > maxY) maxY = py;
            }
          }
        });
        lassoPolyRef.current = [];
        if (hits.length > 0) {
          selBoundsRef.current = { minX: minX - 14, minY: minY - 14, maxX: maxX + 14, maxY: maxY + 14 };
          selectedRef.current = hits;
          setSelectedCount(hits.length);
          showHud(`已选中 ${hits.length} 条笔画（拖动移位）`);
        } else {
          selBoundsRef.current = null;
          selectedRef.current = [];
          setSelectedCount(0);
        }
      } else {
        lassoPolyRef.current = [];
      }
      renderLiveLayer(true);
      return;
    }

    const finished = activeStrokeRef.current;
    activeStrokeRef.current = null;
    liveDrawnIdxRef.current = 0;
    predictedPtRef.current = null;
    if (finished && finished.p.length > 0) {
      if (shapeAssistRef.current) {
        const shapeName = trySnapShape(finished);
        if (shapeName) showHud(`一笔成形：${shapeName}`);
      }
      pushUndoSnapshot(docRef.current.strokes);
      const nextStrokes = [...docRef.current.strokes, finished];

      // Auto-expand inline canvas height when writing near the bottom edge at 100% zoom
      const curCam = camRef.current;
      if (!fullscreenRef.current && Math.abs(curCam.z - 1) < 0.05 && Math.abs(curCam.y) < 10) {
        const scaleX = Math.max(240, cssWidthRef.current) / LOGICAL_WIDTH;
        let maxStrokeY = 0;
        for (const pt of finished.p) {
          if (pt[1] > maxStrokeY) maxStrokeY = pt[1];
        }
        if (maxStrokeY * scaleX > docRef.current.h - 70 && docRef.current.h < 3600) {
          docRef.current = {
            ...docRef.current,
            h: Math.min(4000, docRef.current.h + 280),
            strokes: nextStrokes,
          };
          syncMeta();
          showHud("已自动向下延展画布空间");
          renderLiveLayer(true);
          schedulePersist(false);
          return;
        }
      }

      docRef.current = { ...docRef.current, strokes: nextStrokes };
      bakeStrokeToBase(finished);
      renderLiveLayer(true);
      schedulePersist(false);
    } else {
      renderLiveLayer(true);
    }
  };

  const onCanvasWheel = (e: React.WheelEvent<HTMLCanvasElement>) => {
    if (!e.ctrlKey && !e.metaKey) return;
    e.preventDefault();
    const rect = liveCanvasRef.current?.getBoundingClientRect();
    const sx = e.clientX - (rect?.left ?? 0);
    const sy = e.clientY - (rect?.top ?? 0);
    zoomAroundPoint(e.deltaY < 0 ? 1.08 : 0.92, sx, sy);
  };

  const deleteSelection = () => {
    if (selectedRef.current.length === 0) return;
    pushUndoSnapshot(docRef.current.strokes);
    const selSet = new Set(selectedRef.current);
    docRef.current = {
      ...docRef.current,
      strokes: docRef.current.strokes.filter((_, idx) => !selSet.has(idx)),
    };
    selectedRef.current = [];
    setSelectedCount(0);
    selBoundsRef.current = null;
    renderBaseLayer();
    renderLiveLayer(true);
    syncMeta();
    schedulePersist(false);
    showHud("已删除选中笔画");
  };

  const handleResizeDrag = (e: React.PointerEvent<HTMLDivElement>) => {
    e.preventDefault();
    e.stopPropagation();
    dismissSoftKeyboardSilently();
    const startY = e.clientY;
    const startH = docRef.current.h;
    const onMove = (me: PointerEvent) => {
      const nextH = Math.max(280, Math.min(4000, Math.round(startH + (me.clientY - startY))));
      docRef.current = { ...docRef.current, h: nextH };
      syncMeta();
    };
    const onUp = () => {
      window.removeEventListener("pointermove", onMove);
      window.removeEventListener("pointerup", onUp);
      schedulePersist(true);
    };
    window.addEventListener("pointermove", onMove);
    window.addEventListener("pointerup", onUp);
  };

  const cyclePaper = () => {
    const order: PaperStyle[] = ["grid", "lined", "dot", "blank"];
    const next = order[(order.indexOf(docRef.current.paper) + 1) % order.length];
    docRef.current = { ...docRef.current, paper: next };
    syncMeta();
    schedulePersist(true);
  };

  const toggleDarkPaper = () => {
    const nextDark = !docRef.current.dark;
    if (nextDark && colorRef.current === "#1C2029") setColor("#F3F4F6");
    if (!nextDark && colorRef.current === "#F3F4F6") setColor("#1C2029");
    docRef.current = { ...docRef.current, dark: nextDark };
    syncMeta();
    schedulePersist(true);
  };

  const paperLabel =
    docMeta.paper === "grid" ? "方格" : docMeta.paper === "lined" ? "横线" : docMeta.paper === "dot" ? "点阵" : "空白";

  if (blockCollapsed) {
    return (
      <div
        contentEditable={false}
        onPointerDown={(e) => {
          e.stopPropagation();
          dismissSoftKeyboardSilently();
        }}
        className="my-3 flex w-full items-center justify-between rounded-xl border border-border/80 bg-card/70 px-3.5 py-2 text-xs shadow-xs"
      >
        <button
          type="button"
          onClick={() => setBlockCollapsed(false)}
          className="flex items-center gap-2 text-foreground hover:text-primary cursor-pointer"
        >
          <PenTool size={13} className="text-primary" />
          <span className="font-medium">文档手写画布</span>
          <span className="text-muted-foreground">
            ({docRef.current.strokes.length} 笔 · {paperLabel}纸 · 高度 {docMeta.h}px)
          </span>
        </button>
        <button
          type="button"
          onClick={() => setBlockCollapsed(false)}
          className="inline-flex h-6 items-center gap-1 rounded-md border border-border px-2 text-[11px] text-foreground hover:bg-accent cursor-pointer"
        >
          <ChevronDown size={12} /> 展开画布
        </button>
      </div>
    );
  }

  // Wrap in Fullscreen Portal when user expands this document's canvas to fullscreen (zero keyboard!)
  const renderCanvasSurface = (isFs: boolean) => (
    <div
      ref={isFs ? undefined : containerRef}
      data-testid={isFs ? "fullscreen-doc-canvas" : "inline-feishu-canvas"}
      contentEditable={false}
      onPointerDown={(e) => {
        activeInkBlockId = blockIdRef.current;
        e.stopPropagation();
        dismissSoftKeyboardSilently();
      }}
      className={
        isFs
          ? "fixed inset-0 z-[60] overflow-hidden select-none"
          : "group/ink relative my-3 w-full overflow-hidden rounded-xl border border-border/90 shadow-sm select-none"
      }
      style={{
        background: docMeta.dark ? "#14171D" : "#FCFBF7",
        ...(isFs ? { touchAction: "none" } : {}),
      }}
    >
      {/* Fullscreen Top-Left Exit / Auto-save / GitHub Pill */}
      {isFs && (
        <div className="pointer-events-auto absolute top-3 left-3 z-30 flex items-center gap-1.5 rounded-full border border-border/80 bg-background/88 px-2.5 py-1 text-xs shadow-md backdrop-blur-md">
          <button
            type="button"
            onClick={() => {
              flushPersistNow(true);
              setFullscreen(false);
            }}
            title="退出全屏，回到当前文档正文位置"
            className="inline-flex h-7 items-center gap-1.5 rounded-full bg-accent px-2.5 font-medium text-foreground hover:opacity-90 cursor-pointer"
          >
            <Minimize2 size={12} className="text-primary" />
            <span>退出全屏</span>
          </button>
          <span
            className={`px-1.5 text-[11px] font-medium ${
              saveBadge === "saved" ? "text-up" : "text-muted-foreground"
            }`}
          >
            {saveBadge === "saved" ? "✓ 已自动保存" : "● 保存中"}
          </span>
          <button
            type="button"
            onClick={() => {
              flushPersistNow(true);
              window.dispatchEvent(new CustomEvent("mywiki:push-current-github"));
            }}
            title="保存并将当前 Markdown 文档推送到 GitHub"
            className="inline-flex h-7 items-center gap-1 rounded-full px-2 text-[11px] text-muted-foreground hover:bg-muted hover:text-foreground cursor-pointer"
          >
            <CloudUpload size={12} />
            <span>GitHub</span>
          </button>
        </div>
      )}

      {/* Floating GoodNotes / Feishu Collapsible Pen Pill Toolbar */}
      {!readOnly && (
        <div
          ref={toolbarElRef}
          className={`pointer-events-auto absolute z-30 transition-opacity duration-150 ${
            isFs
              ? toolbarCollapsed
                ? "bottom-4 right-4"
                : "bottom-4 left-1/2 -translate-x-1/2"
              : toolbarCollapsed
                ? "top-2.5 right-2.5"
                : "top-2.5 left-1/2 -translate-x-1/2"
          }`}
        >
          {toolbarCollapsed ? (
            <button
              type="button"
              onClick={() => setToolbarCollapsed(false)}
              title="展开手写工具胶囊"
              className="inline-flex h-8 items-center gap-1.5 rounded-full border border-border/80 bg-background/90 px-3 text-xs font-medium text-foreground shadow-md backdrop-blur-md hover:bg-accent cursor-pointer"
            >
              <PenTool size={13} className="text-primary" />
              <span>笔盒</span>
            </button>
          ) : (
            <div className="relative flex max-w-[94vw] items-center gap-1 overflow-x-auto rounded-full border border-border/80 bg-background/92 px-2 py-1 shadow-md backdrop-blur-md">
              <PillToolBtn active={tool === "fountain"} title="压感钢笔" onClick={() => selectTool("fountain")}>
                <PenTool size={13} />
              </PillToolBtn>
              <PillToolBtn active={tool === "pen"} title="圆珠笔" onClick={() => selectTool("pen")}>
                <Pen size={13} />
              </PillToolBtn>
              <PillToolBtn active={tool === "highlighter"} title="荧光笔" onClick={() => selectTool("highlighter")}>
                <Highlighter size={13} />
              </PillToolBtn>
              <PillToolBtn active={tool === "eraser"} title="笔画橡皮（M-Pencil 双击切换）" onClick={() => selectTool("eraser")}>
                <Eraser size={13} />
              </PillToolBtn>
              <PillToolBtn active={tool === "lasso"} title="套索选区（圈选移动/删除）" onClick={() => selectTool("lasso")}>
                <Lasso size={13} />
              </PillToolBtn>

              {selectedCount > 0 && (
                <button
                  type="button"
                  onClick={deleteSelection}
                  className="inline-flex h-6 items-center gap-1 rounded-full bg-destructive px-2 text-[11px] font-medium text-destructive-foreground cursor-pointer"
                >
                  <Trash2 size={11} /> 删选区
                </button>
              )}

              <span className="mx-0.5 h-4 w-px shrink-0 bg-border" />

              {DEFAULT_COLORS.map((c) => {
                const active = color === c.hex && tool !== "eraser" && tool !== "lasso";
                return (
                  <button
                    key={c.hex}
                    type="button"
                    title={c.label}
                    onClick={() => {
                      setColor(c.hex);
                      if (tool === "eraser" || tool === "lasso") selectTool(lastInkToolRef.current);
                    }}
                    className={`shrink-0 rounded-full border transition-transform cursor-pointer ${
                      active ? "scale-110 ring-2 ring-primary ring-offset-1 ring-offset-background" : "border-border/80"
                    }`}
                    style={{
                      width: "20px",
                      height: "20px",
                      minWidth: "20px",
                      minHeight: "20px",
                      padding: 0,
                      backgroundColor: c.hex,
                    }}
                  />
                );
              })}

              <span className="mx-0.5 h-4 w-px shrink-0 bg-border" />

              <PillToolBtn active={false} title="撤销（双指轻点）" onClick={handleUndo}>
                <Undo2 size={13} />
              </PillToolBtn>
              <PillToolBtn active={false} title="重做（三指轻点）" onClick={handleRedo}>
                <Redo2 size={13} />
              </PillToolBtn>

              <PillToolBtn
                active={stylusOnly}
                title={
                  stylusOnly
                    ? fullscreen
                      ? "仅笔写防误触已开（单指自由平移 · 双指缩放画布）"
                      : "仅笔写防误触已开（双指可缩放画布 · 单指滚动文档）"
                    : "当前允许手指与手写笔同时书写"
                }
                onClick={() => {
                  const next = !stylusOnly;
                  setStylusOnly(next);
                  showHud(
                    next
                      ? fullscreen
                        ? "防误触已开：M-Pencil 写，单指拖画布、双指缩放"
                        : "防手掌误触已开：M-Pencil 写，双指缩放画布"
                      : "已允许手指与 M-Pencil 同时书写",
                  );
                }}
              >
                <Hand size={13} />
              </PillToolBtn>

              <PillToolBtn
                active={fullscreen}
                title={fullscreen ? "退出画布全屏，返回当前文档" : "全屏展开当前文档画布（无键盘沉浸书写）"}
                onClick={() => {
                  setMoreOpen(false);
                  if (fullscreen) {
                    flushPersistNow(true);
                    setFullscreen(false);
                  } else {
                    setFullscreen(true);
                    showHud("已全屏展开画布（单指平移 · 双指缩放 · 不弹键盘）");
                  }
                }}
              >
                {fullscreen ? <Minimize2 size={13} /> : <Maximize2 size={13} />}
              </PillToolBtn>

              <PillToolBtn active={moreOpen} title="更多设置（笔粗/纸纹/一笔成形/AI 整理）" onClick={() => setMoreOpen((v) => !v)}>
                <MoreHorizontal size={13} />
              </PillToolBtn>

              <PillToolBtn
                active={false}
                title="收起笔盒为悬浮球"
                onClick={() => {
                  setMoreOpen(false);
                  setToolbarCollapsed(true);
                }}
              >
                <ChevronUp size={13} />
              </PillToolBtn>
            </div>
          )}

          {!toolbarCollapsed && moreOpen && (
            <div className="mt-1.5 flex flex-wrap items-center justify-center gap-1.5 rounded-xl border border-border/80 bg-background/95 px-2.5 py-2 text-[11px] shadow-lg backdrop-blur-md">
              <div className="flex items-center gap-1">
                {WIDTH_PRESETS.map((wp) => (
                  <button
                    key={wp.label}
                    type="button"
                    onClick={() => setWidth(wp.val)}
                    className={`rounded-md px-2 py-0.5 cursor-pointer ${
                      width === wp.val ? "bg-primary text-primary-foreground font-medium" : "bg-muted text-foreground"
                    }`}
                  >
                    {wp.label}
                  </button>
                ))}
              </div>
              <span className="h-3.5 w-px bg-border" />
              <button
                type="button"
                onClick={cyclePaper}
                className="rounded-md bg-muted px-2 py-0.5 text-foreground hover:bg-accent cursor-pointer"
              >
                纸纹: {paperLabel}
              </button>
              <button
                type="button"
                onClick={toggleDarkPaper}
                className="rounded-md bg-muted px-2 py-0.5 text-foreground hover:bg-accent cursor-pointer"
              >
                {docMeta.dark ? "切浅色纸" : "切深色纸"}
              </button>
              <button
                type="button"
                onClick={() => {
                  const next = !shapeAssist;
                  setShapeAssist(next);
                  showHud(next ? "一笔成形已开启（自动规整直线/圆/矩形）" : "一笔成形已关闭");
                }}
                className={`inline-flex items-center gap-1 rounded-md px-2 py-0.5 cursor-pointer ${
                  shapeAssist ? "bg-primary text-primary-foreground font-medium" : "bg-muted text-foreground"
                }`}
              >
                <Shapes size={11} /> 成形
              </button>
              <button
                type="button"
                onClick={() => {
                  docRef.current = { ...docRef.current, h: Math.min(4000, docRef.current.h + 360) };
                  syncMeta();
                  schedulePersist(true);
                  showHud("画布高度已向下延展");
                }}
                className="inline-flex items-center gap-0.5 rounded-md bg-muted px-2 py-0.5 text-foreground hover:bg-accent cursor-pointer"
              >
                <Plus size={11} /> 加高
              </button>
              <button
                type="button"
                onClick={() => {
                  if (docRef.current.strokes.length === 0) return;
                  pushUndoSnapshot(docRef.current.strokes);
                  docRef.current = { ...docRef.current, strokes: [] };
                  renderBaseLayer();
                  renderLiveLayer(true);
                  syncMeta();
                  schedulePersist(true);
                  showHud("已清空画布（可撤销）");
                }}
                className="rounded-md bg-muted px-2 py-0.5 text-foreground hover:bg-accent cursor-pointer"
              >
                清空
              </button>
              <button
                type="button"
                onClick={() => {
                  setMoreOpen(false);
                  flushPersistNow(true);
                  window.dispatchEvent(new CustomEvent("mywiki:ask-agent-ink"));
                }}
                className="inline-flex items-center gap-0.5 rounded-md bg-primary/15 px-2 py-0.5 font-medium text-primary hover:bg-primary/25 cursor-pointer"
              >
                <Sparkles size={11} /> AI 整理
              </button>
              <button
                type="button"
                onClick={() => {
                  setMoreOpen(false);
                  flushPersistNow(true);
                  setBlockCollapsed(true);
                }}
                className="rounded-md bg-muted px-2 py-0.5 text-foreground hover:bg-accent cursor-pointer"
              >
                折叠块
              </button>
              {onDeleteBlock && (
                <button
                  type="button"
                  onClick={onDeleteBlock}
                  className="inline-flex items-center gap-0.5 rounded-md bg-destructive/15 px-2 py-0.5 text-destructive hover:bg-destructive/25 cursor-pointer"
                >
                  <X size={11} /> 删块
                </button>
              )}
            </div>
          )}
        </div>
      )}

      {/* Zoom & Fit Pill (Top-right in Fullscreen, Bottom-right in Inline) */}
      {!readOnly && (
        <div
          className={`pointer-events-auto absolute z-30 flex items-center gap-0.5 rounded-full border border-border/80 bg-background/88 px-1.5 py-0.5 text-[10.5px] shadow-sm backdrop-blur-md ${
            isFs ? "top-3 right-3 py-1 text-[11px] shadow-md" : "bottom-7 right-2.5"
          }`}
        >
          <button
            type="button"
            onClick={() => zoomAroundPoint(0.85, cssWidthRef.current * 0.5, cssHeightRef.current * 0.5)}
            title="缩小画布"
            className="inline-flex h-6 w-6 items-center justify-center rounded-full text-muted-foreground hover:bg-muted hover:text-foreground cursor-pointer"
          >
            <Minus size={11} />
          </button>
          <button
            type="button"
            onClick={resetCamera}
            title="重置为 100% 原始视角"
            className="min-w-[38px] rounded-full px-1 text-center font-mono text-[10.5px] text-foreground hover:bg-muted cursor-pointer"
          >
            {zoomPct}%
          </button>
          <button
            type="button"
            onClick={() => zoomAroundPoint(1.18, cssWidthRef.current * 0.5, cssHeightRef.current * 0.5)}
            title="放大画布"
            className="inline-flex h-6 w-6 items-center justify-center rounded-full text-muted-foreground hover:bg-muted hover:text-foreground cursor-pointer"
          >
            <Plus size={11} />
          </button>
          <span className="mx-0.5 h-3 w-px bg-border" />
          <button
            type="button"
            onClick={fitContentToView}
            title="适应全图（将画布内全部笔画居中显示）"
            className="inline-flex h-6 items-center gap-0.5 rounded-full px-1.5 text-muted-foreground hover:bg-muted hover:text-foreground cursor-pointer"
          >
            <Scan size={11} /> 适应
          </button>
        </div>
      )}

      {hud && (
        <div
          className={`pointer-events-none absolute left-1/2 z-30 -translate-x-1/2 rounded-full bg-zinc-900/85 px-3 py-1 text-[11px] font-medium text-white shadow-md backdrop-blur-sm ${
            isFs ? "top-16" : "bottom-9"
          }`}
        >
          {hud}
        </div>
      )}

      {/* Dual-Layer Zero-Lag Fixed Canvas Stack */}
      <div className="relative w-full" style={{ height: isFs ? "100%" : `${docMeta.h}px` }}>
        <canvas
          ref={baseCanvasRef}
          style={{
            position: "absolute",
            inset: 0,
            width: "100%",
            height: "100%",
            display: "block",
            pointerEvents: "none",
          }}
        />
        <canvas
          ref={liveCanvasRef}
          onPointerDown={onPointerDown}
          onPointerMove={onPointerMove}
          onPointerUp={finishPointer}
          onPointerCancel={finishPointer}
          onWheel={onCanvasWheel}
          style={{
            position: "absolute",
            inset: 0,
            width: "100%",
            height: "100%",
            display: "block",
            touchAction: "none",
            cursor: tool === "eraser" ? "cell" : "crosshair",
          }}
        />
      </div>

      {!readOnly && !isFs && (
        <div
          onPointerDown={handleResizeDrag}
          title="上下拖拽调整画布高度"
          className="flex h-5 w-full cursor-ns-resize items-center justify-center border-t border-border/40 bg-muted/20 text-muted-foreground/70 hover:bg-muted/50 hover:text-foreground"
        >
          <GripHorizontal size={14} />
        </div>
      )}
    </div>
  );

  if (fullscreen && typeof document !== "undefined") {
    return (
      <>
        <div
          contentEditable={false}
          className="my-3 flex w-full items-center justify-between rounded-xl border border-primary/40 bg-card/60 px-3.5 py-2.5 text-xs"
        >
          <span className="flex items-center gap-2 text-foreground">
            <PenTool size={13} className="text-primary" />
            <span className="font-medium">当前文档画布正在全屏书写</span>
            <span className="text-muted-foreground">({docRef.current.strokes.length} 笔)</span>
          </span>
          <button
            type="button"
            onClick={() => {
              flushPersistNow(true);
              setFullscreen(false);
            }}
            className="rounded-md bg-primary px-2.5 py-1 text-[11px] font-medium text-primary-foreground cursor-pointer"
          >
            退出全屏
          </button>
        </div>
        {createPortal(renderCanvasSurface(true), document.body)}
      </>
    );
  }

  return renderCanvasSurface(false);
}

function PillToolBtn({
  active,
  title,
  onClick,
  children,
}: {
  active: boolean;
  title: string;
  onClick: () => void;
  children: ReactNode;
}): ReactNode {
  return (
    <button
      type="button"
      title={title}
      aria-label={title}
      onClick={onClick}
      className={`inline-flex h-7 w-7 shrink-0 items-center justify-center rounded-full transition-colors cursor-pointer ${
        active
          ? "bg-primary text-primary-foreground shadow-xs"
          : "text-muted-foreground hover:bg-muted hover:text-foreground"
      }`}
    >
      {children}
    </button>
  );
}
