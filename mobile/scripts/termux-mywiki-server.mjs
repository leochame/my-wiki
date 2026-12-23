#!/usr/bin/env node
// Full standalone MyWiki Studio backend for Xiaomi 14 Termux (zero external npm deps).
// Serves the real responsive React frontend (assistant-studio/web/dist) on http://127.0.0.1:8790
// and provides local Vault Markdown, Tasks, Milestones, Scripts, RSS Feeds, Invest quotes/portfolio,
// and real RFC-6455 WebSocket streaming for Claude Code CLI & Gemini CLI directly on Android.

import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { spawn, execFileSync } from "node:child_process";

const PORT = Number(process.env.MYWIKI_PORT || 8790);
const HOST = process.env.MYWIKI_HOST || "127.0.0.1";
const VAULT = path.resolve(process.env.MYWIKI_VAULT_ROOT || "/sdcard/Documents/my-wiki");
const STATIC_DIR = path.resolve(
  process.env.MYWIKI_STATIC_DIR || path.join(VAULT, "assistant-studio/web/dist")
);
const DATA_DIR = path.resolve(
  process.env.MYWIKI_DATA_DIR || path.join(process.env.HOME || "/tmp", ".local/share/mywiki-phone")
);
const SNAPSHOT_FILE = path.join(VAULT, "mobile/cache/snapshot.json");
const SESSIONS_FILE = path.join(DATA_DIR, "acp_sessions.json");
const RUNS_FILE = path.join(DATA_DIR, "script_runs.json");
const PORTFOLIO_FILE = path.join(DATA_DIR, "portfolio_override.json");
const HIGHLIGHTS_FILE = path.join(DATA_DIR, "reader_highlights.json");
const SCRIPT_SETTINGS_FILE = path.join(DATA_DIR, "script_settings.json");
const WALLPAPER_DIR = path.join(VAULT, "mobile/cache/wallpapers");
const MAC_UPSTREAM = process.env.MYWIKI_MAC_UPSTREAM || "";

fs.mkdirSync(DATA_DIR, { recursive: true });

const SKIP_DIRS = new Set([
  ".git", "node_modules", "target", ".venv", "venv", ".obsidian", ".idea", "build",
  "trading-platform", "assistant-studio", "rust-remote-office", "mobile", ".agentero",
  ".agents", ".claude", ".cursor", ".github", "__pycache__"
]);

const MIME = {
  ".html": "text/html; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".jpg": "image/jpeg",
  ".webp": "image/webp",
  ".woff": "font/woff",
  ".woff2": "font/woff2",
  ".ttf": "font/ttf",
  ".ico": "image/x-icon",
};

const SCRIPTS = [
  { key: "today", label: "Today 全量简报", description: "扫描任务 / Gmail / WHV / AI 博客 / 金融简报（平板本地 Python + Claude）", script_rel: "task/script/generate_today.py" },
  { key: "finance_brief", label: "金融资讯 AI 简报", description: "调用本机 Claude/DeepSeek 总结当前订阅资讯", script_rel: "builtin:finance_brief" },
  { key: "gmail", label: "Gmail 未读邮件", description: "通过 ~/.config/mywiki-studio/mail.env 读取最新未读邮件", script_rel: "task/script/fetch_gmail.py" },
  { key: "jobs", label: "目标公司职位", description: "抓取最新职位监控并写入 job-search/", script_rel: "task/script/fetch_job_watch.py" },
  { key: "whv", label: "WHV 窗口检查", description: "检查新西兰 WHV 与澳大利亚 462 开放状态", script_rel: "task/script/fetch_whv_status.py" },
  { key: "calendar_sync", label: "日历双向同步", description: "本地任务 ↔ Google 日历 & Tasks 同步", script_rel: "task/script/sync_calendars.py" },
  { key: "blogs", label: "AI 工程博客", description: "抓取 Anthropic / OpenAI / LangChain 新文章", script_rel: "task/script/fetch_blogs.py" },
];

const runningScripts = new Set();

function readJson(file, fallback) {
  try {
    return JSON.parse(fs.readFileSync(file, "utf8"));
  } catch {
    return fallback;
  }
}

function writeJson(file, obj) {
  try {
    fs.writeFileSync(file, JSON.stringify(obj, null, 2), "utf8");
  } catch {}
}

function whichBin(name) {
  const dirs = [
    ...(process.env.PATH || "").split(":").filter(Boolean),
    "/data/data/com.termux/files/usr/bin",
    path.join(process.env.HOME || "", "bin"),
    path.join(process.env.HOME || "", ".local/bin"),
    "/opt/homebrew/bin",
    "/usr/local/bin",
    "/usr/bin",
  ];
  for (const dir of dirs) {
    const full = path.join(dir, name);
    try {
      fs.accessSync(full, fs.constants.X_OK);
      if (fs.statSync(full).isFile()) return full;
    } catch {}
  }
  return null;
}

function todayIso() {
  const d = new Date();
  const y = d.getFullYear();
  const m = String(d.getMonth() + 1).padStart(2, "0");
  const day = String(d.getDate()).padStart(2, "0");
  return `${y}-${m}-${day}`;
}

function safeResolve(relPath) {
  const clean = String(relPath || "").replace(/^\/+/, "");
  const full = path.resolve(VAULT, clean);
  if (!full.startsWith(VAULT + path.sep) && full !== VAULT) {
    throw new Error("Path outside vault");
  }
  return full;
}

function scanVaultFiles(dir = VAULT, rel = "", out = []) {
  let entries = [];
  try {
    entries = fs.readdirSync(dir, { withFileTypes: true });
  } catch {
    return out;
  }
  for (const e of entries) {
    if (SKIP_DIRS.has(e.name) || e.name.startsWith("._")) continue;
    const full = path.join(dir, e.name);
    const nextRel = rel ? `${rel}/${e.name}` : e.name;
    if (e.isDirectory()) {
      if (out.length < 1200) scanVaultFiles(full, nextRel, out);
    } else if (e.name.endsWith(".md")) {
      let stat;
      try { stat = fs.statSync(full); } catch { continue; }
      const area = nextRel.includes("/") ? nextRel.split("/")[0] : "root";
      const title = e.name.replace(/\.md$/i, "");
      out.push({
        path: nextRel,
        title,
        area,
        tags: [],
        mtime: stat.mtime.toISOString(),
        word_count: Math.round(stat.size / 3),
        size: stat.size,
      });
    }
  }
  return out;
}

function parseFrontmatter(text) {
  const meta = {};
  const m = text.match(/^---\r?\n([\s\S]*?)\r?\n---/);
  if (!m) return meta;
  for (const line of m[1].split(/\r?\n/)) {
    const idx = line.indexOf(":");
    if (idx > 0) {
      const k = line.slice(0, idx).trim();
      const v = line.slice(idx + 1).trim().replace(/^["']|["']$/g, "");
      meta[k] = v;
    }
  }
  return meta;
}

function loadTasks() {
  const tasks = [];
  const byTaskDir = path.join(VAULT, "task/by-task");
  try {
    for (const f of fs.readdirSync(byTaskDir).sort()) {
      if (!f.endsWith(".md")) continue;
      const rel = `task/by-task/${f}`;
      const raw = fs.readFileSync(path.join(byTaskDir, f), "utf8");
      const fm = parseFrontmatter(raw);
      const h1 = (raw.match(/^#\s+(.+)$/m) || [])[1] || f.replace(/\.md$/, "");
      const idMatch = f.match(/^(T-\d+)/i);
      tasks.push({
        id: fm.id || (idMatch ? idMatch[1].toUpperCase() : f.replace(/\.md$/, "")),
        title: fm.title || h1.replace(/^T-\d+\s*[·:-]\s*/i, ""),
        status: fm.status || "todo",
        priority: fm.priority || "medium",
        due: fm.due || null,
        category: fm.category || "personal",
        source: "by_task",
        file_path: rel,
        notes: "",
      });
    }
  } catch {}

  const todoPath = path.join(VAULT, "task/TODO.md");
  try {
    const raw = fs.readFileSync(todoPath, "utf8");
    let idx = 1;
    for (const line of raw.split(/\r?\n/)) {
      const m = line.match(/^\s*-\s*\[( |x|X)\]\s*(.+)$/);
      if (!m) continue;
      const done = m[1].toLowerCase() === "x";
      const text = m[2].trim();
      const idM = text.match(/\b(NT-\d+)\b/i);
      tasks.push({
        id: idM ? idM[1].toUpperCase() : `NT-${String(idx++).padStart(3, "0")}`,
        title: text.replace(/\*\*NT-\d+\*\*\s*[·:-]?\s*/i, "").trim(),
        status: done ? "done" : "todo",
        priority: "medium",
        due: null,
        category: "todo",
        source: "todo",
        file_path: "task/TODO.md",
        notes: "",
      });
    }
  } catch {}
  return tasks;
}

function loadMilestones() {
  const p = path.join(VAULT, "task/milestones.md");
  const out = [];
  const today = new Date(`${todayIso()}T00:00:00Z`).getTime();
  try {
    const raw = fs.readFileSync(p, "utf8");
    let idx = 1;
    for (const line of raw.split(/\r?\n/)) {
      const t = line.trim();
      if (t.startsWith("|")) {
        const cols = t.split("|").map((c) => c.trim()).filter((_, i, a) => i > 0 && i < a.length - 1);
        if (cols.length >= 2 && /^\d{4}-\d{2}-\d{2}$/.test(cols[0])) {
          const date = cols[0];
          const dt = new Date(`${date}T00:00:00Z`).getTime();
          out.push({
            id: `M-${idx++}`,
            date,
            title: cols[1],
            kind: cols[2] || "event",
            tag: cols[3] || "",
            notes: cols[4] || "",
            days_until: Math.round((dt - today) / 86400000),
            file_path: "task/milestones.md",
          });
        }
      }
    }
  } catch {}
  return out.sort((a, b) => a.date.localeCompare(b.date));
}

function loadTodayBrief() {
  const p = path.join(VAULT, "task/today.md");
  try {
    const raw = fs.readFileSync(p, "utf8");
    const whvLines = [];
    let inWhv = false;
    for (const line of raw.split(/\r?\n/)) {
      if (/^##\s+WHV/i.test(line)) { inWhv = true; continue; }
      if (inWhv && /^##\s+/.test(line)) break;
      if (inWhv && /^\s*-\s+/.test(line)) whvLines.push(line.trim());
    }
    return {
      exists: true,
      date_heading: (raw.match(/^#\s+(.+)$/m) || [])[1] || null,
      whv_lines: whvLines.slice(0, 4),
      whv_alert: whvLines.some((l) => /已开放|开放中/.test(l) && !/未开放/.test(l)),
      blog_links: [],
      raw_markdown: raw,
    };
  } catch {
    return { exists: false, date_heading: null, whv_lines: [], whv_alert: false, blog_links: [], raw_markdown: "" };
  }
}

function loadSnapshot() {
  return readJson(SNAPSHOT_FILE, {
    feeds: { sources: [], items: [] },
    account: null,
    watchlist: ["AAPL.US", "MSFT.US", "GOOG.US", "NVDA.US", "TSLA.US"],
    watchlist_snapshots: [],
    portfolio_history: [],
    gmail_digest: null,
    finance_summary: null,
  });
}

function parseEnvFile(filePath) {
  const out = {};
  try {
    if (!fs.existsSync(filePath)) return out;
    for (const raw of fs.readFileSync(filePath, "utf8").split(/\r?\n/)) {
      const t = raw.trim();
      if (!t || t.startsWith("#") || !t.includes("=")) continue;
      const idx = t.indexOf("=");
      const k = t.slice(0, idx).trim();
      const v = t.slice(idx + 1).trim().replace(/^["']|["']$/g, "");
      if (k && v) out[k] = v;
    }
  } catch {}
  return out;
}

const LB_REGION = process.env.LONGBRIDGE_REGION || "global";
const LB_BRIDGE_URL = process.env.LB_BRIDGE_URL || "http://127.0.0.1:8791";
const lbCache = new Map();

async function fetchLbBridge(endpoint, timeoutMs = 10000) {
  const res = await fetch(`${LB_BRIDGE_URL}${endpoint}`, { signal: AbortSignal.timeout(timeoutMs) });
  if (!res.ok) throw new Error(`LB Bridge HTTP ${res.status}`);
  return await res.json();
}

function getLbCached(key, ttlMs) {
  const hit = lbCache.get(key);
  if (hit && Date.now() - hit.at < ttlMs) return hit.val;
  return null;
}

function setLbCached(key, val) {
  lbCache.set(key, { at: Date.now(), val });
  return val;
}

function runLongbridgeJson(args, timeoutMs = 15000) {
  return new Promise((resolve, reject) => {
    const lbBin = whichBin("longbridge");
    if (!lbBin) return reject(new Error("longbridge CLI not found"));
    const runtimeEnv = parseEnvFile(path.join(process.env.HOME || "", ".config/northstar/runtime.env"));
    const env = {
      ...process.env,
      ...runtimeEnv,
      LONGBRIDGE_REGION: LB_REGION,
      NO_COLOR: "1",
    };
    const child = spawn(lbBin, args, { env, stdio: ["ignore", "pipe", "pipe"] });
    let stdout = "";
    let stderr = "";
    child.stdout.on("data", (d) => (stdout += d.toString()));
    child.stderr.on("data", (d) => (stderr += d.toString()));
    const timer = setTimeout(() => {
      try { child.kill(); } catch {}
      reject(new Error(`longbridge timeout: ${args[0]}`));
    }, timeoutMs);
    child.on("error", (err) => {
      clearTimeout(timer);
      reject(err);
    });
    child.on("close", (code) => {
      clearTimeout(timer);
      const cleanOut = stdout.trim();
      if (code !== 0) {
        return reject(new Error(stderr.trim() || cleanOut || `longbridge exit ${code}`));
      }
      try {
        resolve(JSON.parse(cleanOut));
      } catch (e) {
        reject(new Error(`Invalid Longbridge JSON: ${e.message}`));
      }
    });
  });
}

async function fetchLongbridgeAuthStatus() {
  const cached = getLbCached("auth_status", 60000);
  if (cached) return cached;
  try {
    const h = await fetchLbBridge("/health", 3500);
    if (h?.ok && h?.ready) {
      return setLbCached("auth_status", {
        cli_available: true,
        authenticated: true,
        status: "valid",
        dc_region: String(h.region || LB_REGION).toUpperCase(),
        logged_in_at: Math.floor(Date.now() / 1000),
        packages_count: 3,
        sdk: h.sdk || "longbridge-5.5.0",
        transport: "openapi-bridge",
      });
    }
  } catch {}
  const lbBin = whichBin("longbridge");
  if (!lbBin) {
    return setLbCached("auth_status", { cli_available: false, authenticated: false, status: "missing", packages_count: 0, dc_region: null });
  }
  try {
    const val = await runLongbridgeJson(["auth", "status", "--format", "json"], 12000);
    const status = String(val?.token?.status || "unknown");
    const pkgs = Array.isArray(val?.account?.activated_packages) ? val.account.activated_packages : [];
    return setLbCached("auth_status", {
      cli_available: true,
      authenticated: status.toLowerCase() === "valid",
      status,
      dc_region: val?.token?.dc_region ? String(val.token.dc_region).toUpperCase() : LB_REGION.toUpperCase(),
      logged_in_at: val?.token?.logged_in_at ?? null,
      member_id: val?.account?.member_id ?? null,
      packages_count: pkgs.length,
      transport: "longbridge-cli",
    });
  } catch (e) {
    return setLbCached("auth_status", {
      cli_available: true,
      authenticated: false,
      status: "error",
      dc_region: LB_REGION.toUpperCase(),
      packages_count: 0,
      detail: e.message,
    });
  }
}

async function fetchLongbridgeQuotesBatch(symbols) {
  const clean = Array.from(new Set(symbols.map((s) => String(s || "").trim().toUpperCase()).filter(Boolean)));
  if (!clean.length) return new Map();
  const key = `quotes:${clean.join(",")}`;
  const cached = getLbCached(key, 12000);
  if (cached) return cached;
  try {
    const arr = await fetchLbBridge(`/quotes?symbols=${encodeURIComponent(clean.join(","))}`, 10000);
    const bySym = new Map();
    if (Array.isArray(arr) && arr.length > 0) {
      for (const item of arr) {
        if (item?.symbol) bySym.set(String(item.symbol).toUpperCase(), item);
      }
      return setLbCached(key, bySym);
    }
  } catch {}
  const arr = await runLongbridgeJson(["quote", ...clean, "--format", "json"], 15000);
  const bySym = new Map();
  if (Array.isArray(arr)) {
    for (const item of arr) {
      if (item?.symbol) bySym.set(String(item.symbol).toUpperCase(), item);
    }
  }
  return setLbCached(key, bySym);
}

async function fetchLongbridgeStaticInfo(symbol) {
  const sym = String(symbol || "").trim().toUpperCase();
  const key = `static:${sym}`;
  const cached = getLbCached(key, 3600000);
  if (cached) return cached;
  try {
    const arr = await runLongbridgeJson(["static-info", sym, "--format", "json"], 10000);
    const info = Array.isArray(arr) ? arr[0] : arr;
    if (info) return setLbCached(key, info);
  } catch {}
  return null;
}

async function fetchLongbridgeCandles(symbol, period = "day", count = 96) {
  const sym = String(symbol || "").trim().toUpperCase();
  const pMap = {
    "1m": "1m", "5m": "5m", "15m": "15m", "30m": "30m",
    "60m": "60m", "1h": "60m", "day": "day", "1d": "day",
    "week": "week", "1w": "week", "month": "month", "1mo": "month",
  };
  const lbPeriod = pMap[String(period || "day").toLowerCase()] || "day";
  const safeCount = Math.max(1, Math.min(Number(count) || 96, 500));
  const key = `kline:${sym}:${lbPeriod}:${safeCount}`;
  const cached = getLbCached(key, 20000);
  if (cached) return cached;
  try {
    const arr = await fetchLbBridge(`/kline?symbol=${encodeURIComponent(sym)}&period=${encodeURIComponent(lbPeriod)}&count=${safeCount}`, 10000);
    if (Array.isArray(arr) && arr.length > 0) return setLbCached(key, arr);
  } catch {}
  const arr = await runLongbridgeJson(["kline", sym, "--period", lbPeriod, "--count", String(safeCount), "--format", "json"], 15000);
  if (!Array.isArray(arr) || !arr.length) throw new Error("Empty Longbridge kline");
  const mapped = arr.map((c) => ({
    timestamp: c.time || c.timestamp,
    open: String(c.open),
    high: String(c.high),
    low: String(c.low),
    close: String(c.close),
    volume: Number(c.volume || 0),
  }));
  return setLbCached(key, mapped);
}

async function checkLongbridgeEnv() {
  const envPath = path.join(process.env.HOME || "", ".config/northstar/runtime.env");
  const required = ["LONGBRIDGE_APP_KEY", "LONGBRIDGE_APP_SECRET", "LONGBRIDGE_ACCESS_TOKEN"];
  const parsed = parseEnvFile(envPath);
  const loaded = fs.existsSync(envPath);
  const missing = required.filter((k) => !parsed[k]);
  const cliAuth = await fetchLongbridgeAuthStatus();
  return {
    longbridge_ready: missing.length === 0 || cliAuth.authenticated,
    longbridge_missing: missing,
    env_file_loaded: loaded,
    env_file_path: loaded ? envPath : "Longbridge CLI OAuth",
    cli_available: cliAuth.cli_available,
    cli_authenticated: cliAuth.authenticated,
    cli_status: cliAuth.status,
    cli_region: LB_REGION,
    activated_packages: cliAuth.packages_count || 0,
  };
}

function loadClaudeDeepSeekEnv() {
  const merged = { ...process.env };
  const home = process.env.HOME || "";
  try {
    const cfgPath = path.join(home, ".claude/settings.json");
    if (fs.existsSync(cfgPath)) {
      const cfg = JSON.parse(fs.readFileSync(cfgPath, "utf8"));
      if (cfg?.env && typeof cfg.env === "object") {
        for (const [k, v] of Object.entries(cfg.env)) {
          if (v !== null && v !== undefined) merged[k] = String(v);
        }
      }
    }
  } catch {}
  const geminiEnv = parseEnvFile(path.join(home, ".config/mywiki-studio/gemini.env"));
  for (const [k, v] of Object.entries(geminiEnv)) {
    if (!merged[k]) merged[k] = v;
  }
  const lbEnv = parseEnvFile(path.join(home, ".config/northstar/runtime.env"));
  for (const [k, v] of Object.entries(lbEnv)) {
    if (!merged[k]) merged[k] = v;
  }
  if (!merged.LONGBRIDGE_REGION) merged.LONGBRIDGE_REGION = LB_REGION;
  return merged;
}

function buildClaudeSpawn(binPath, args) {
  let spawnCmd = binPath;
  let spawnArgs = args;
  try {
    const head = fs.readFileSync(binPath, "utf8").slice(0, 80);
    if (head.startsWith("#!") && head.includes("node")) {
      spawnCmd = process.execPath;
      spawnArgs = [binPath, ...args];
    }
  } catch {}
  return { spawnCmd, spawnArgs };
}

function runClaudeCli(prompt, { allowWrites = false, timeoutMs = 95000 } = {}) {
  return new Promise((resolve) => {
    const claudeBin = whichBin("claude");
    if (!claudeBin) {
      return resolve({ ok: false, code: 127, stdout: "", stderr: "未找到本机 claude CLI" });
    }
    const cliArgs = ["-p", prompt, "--output-format", "text"];
    if (allowWrites) {
      cliArgs.push("--permission-mode", "acceptEdits");
    } else {
      cliArgs.push("--tools", "");
    }
    const { spawnCmd, spawnArgs } = buildClaudeSpawn(claudeBin, cliArgs);
    const child = spawn(spawnCmd, spawnArgs, {
      cwd: VAULT,
      env: loadClaudeDeepSeekEnv(),
      stdio: ["ignore", "pipe", "pipe"],
    });
    let stdout = "";
    let stderr = "";
    child.stdout.on("data", (d) => (stdout += d.toString()));
    child.stderr.on("data", (d) => (stderr += d.toString()));
    const timer = setTimeout(() => {
      try { child.kill(); } catch {}
    }, timeoutMs);
    child.on("close", (code) => {
      clearTimeout(timer);
      resolve({ ok: code === 0 && Boolean(stdout.trim()), code: code ?? -1, stdout: stdout.trim(), stderr: stderr.trim() });
    });
  });
}

function detectGeminiAuth() {
  const home = process.env.HOME || "";
  const env = loadClaudeDeepSeekEnv();
  if (env.GEMINI_API_KEY) return { ready: true, mode: "api-key" };
  if (fs.existsSync(path.join(home, ".gemini/oauth_creds.json"))) return { ready: true, mode: "oauth-personal" };
  try {
    const s = JSON.parse(fs.readFileSync(path.join(home, ".gemini/settings.json"), "utf8"));
    const authType = s?.security?.auth?.selectedType || s?.selectedAuthType || "";
    if (authType) return { ready: false, mode: authType, configured: true };
  } catch {}
  return { ready: false, mode: "none", configured: false };
}

function detectProviders() {
  const claudeBin = whichBin("claude");
  const geminiBin = whichBin("gemini");
  const codexBin = whichBin("codex");
  const geminiAuth = detectGeminiAuth();
  let claudeDs = false;
  try {
    const cfg = JSON.parse(fs.readFileSync(path.join(process.env.HOME || "", ".claude/settings.json"), "utf8"));
    claudeDs = Boolean(cfg?.env?.ANTHROPIC_BASE_URL && cfg?.env?.ANTHROPIC_AUTH_TOKEN);
  } catch {}
  return [
    {
      id: "claude",
      label: claudeDs ? "Claude Code (DeepSeek · 本机 Linux)" : "Claude Code (平板本机 Linux)",
      protocol: "claude-stream",
      available: Boolean(claudeBin),
      is_default: true,
      default_model: claudeDs ? "deepseek-flash[1m]" : "claude-code",
      binary: claudeBin,
      detail: claudeBin
        ? (claudeDs ? "平板 Termux Linux 本地 Claude Code · DeepSeek API 已配置" : "平板 Termux Linux 本地 Claude Code CLI")
        : "在 Termux 运行 termux-setup.sh 安装",
      install_cmd: "npm i -g @anthropic-ai/claude-code",
      capabilities: claudeDs ? ["DeepSeek 已配置", "脱离电脑独立运行", "Vault 读写"] : ["平板独立可用", "流式输出", "Vault 读写"],
    },
    {
      id: "gemini-acp",
      label: geminiAuth.ready ? `Gemini CLI (${geminiAuth.mode} · 本机 Linux)` : "Gemini CLI (平板本机 Linux)",
      protocol: "acp-stdio",
      available: Boolean(geminiBin),
      is_default: false,
      default_model: "gemini-cli",
      binary: geminiBin,
      detail: geminiBin
        ? (geminiAuth.ready ? `平板 Termux Linux 本地 Gemini CLI · ${geminiAuth.mode} 已授权` : "平板 Termux Linux 本地 Gemini CLI（运行 gemini 完成一次性登录或在 ~/.config/mywiki-studio/gemini.env 配置 GEMINI_API_KEY）")
        : "在 Termux 运行 termux-setup.sh 安装",
      install_cmd: "npm i -g @google/gemini-cli",
      capabilities: geminiAuth.ready ? ["平板本地运行", `${geminiAuth.mode} 已就绪`, "Vault 读写"] : ["平板本地运行", "待完成 Google/API 授权"],
    },
    ...(codexBin ? [{
      id: "codex",
      label: "Codex CLI",
      protocol: "codex-exec",
      available: true,
      is_default: false,
      binary: codexBin,
      detail: "本机 Codex CLI",
      capabilities: ["流式输出"],
    }] : []),
  ];
}

// Fetch live quote/candles from Yahoo Finance directly on phone when away from Mac
function toYahooSymbol(sym) {
  const s = sym.trim().toUpperCase();
  if (s.startsWith(".")) return "^" + s.slice(1).replace(/\.US$/, "");
  if (s.endsWith(".US")) return s.slice(0, -3).replace(".", "-");
  if (s.endsWith(".HK")) return s.slice(0, -3).padStart(4, "0") + ".HK";
  return s;
}

async function fetchYahooChart(symbol, period = "day", count = 60) {
  const ysym = toYahooSymbol(symbol);
  const map = {
    "1m": ["1m", "1d"], "5m": ["5m", "5d"], "15m": ["15m", "5d"],
    "30m": ["30m", "1mo"], "60m": ["60m", "1mo"],
    "day": ["1d", "6mo"], "week": ["1wk", "2y"], "month": ["1mo", "5y"],
  };
  const [interval, range] = map[period] || ["1d", "6mo"];
  const url = `https://query1.finance.yahoo.com/v8/finance/chart/${encodeURIComponent(ysym)}?interval=${interval}&range=${range}`;
  const res = await fetch(url, { headers: { "User-Agent": "Mozilla/5.0" }, signal: AbortSignal.timeout(8000) });
  if (!res.ok) throw new Error(`Yahoo HTTP ${res.status}`);
  const data = await res.json();
  const r = data?.chart?.result?.[0];
  if (!r) throw new Error("No chart data");
  const meta = r.meta || {};
  const ts = r.timestamp || [];
  const q = r.indicators?.quote?.[0] || {};
  const candles = [];
  for (let i = 0; i < ts.length; i++) {
    if (q.close?.[i] == null) continue;
    candles.push({
      time: ts[i],
      open: Number(q.open?.[i] ?? q.close[i]),
      high: Number(q.high?.[i] ?? q.close[i]),
      low: Number(q.low?.[i] ?? q.close[i]),
      close: Number(q.close[i]),
      volume: Number(q.volume?.[i] ?? 0),
    });
  }
  return { meta, candles: candles.slice(-count) };
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    let data = "";
    req.on("data", (c) => {
      data += c;
      if (data.length > 4 * 1024 * 1024) reject(new Error("Body too large"));
    });
    req.on("end", () => resolve(data));
    req.on("error", reject);
  });
}

function sendJson(res, status, obj) {
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Access-Control-Allow-Origin": "*",
    "Access-Control-Allow-Methods": "GET,POST,PUT,PATCH,DELETE,OPTIONS",
    "Access-Control-Allow-Headers": "Content-Type",
  });
  res.end(JSON.stringify(obj));
}

function serveStatic(res, pathname) {
  let clean = pathname === "/" ? "/index.html" : pathname;
  const relClean = clean.replace(/^\/+/, "");
  let full = path.resolve(STATIC_DIR, relClean);
  if ((!full.startsWith(STATIC_DIR) || !fs.existsSync(full) || fs.statSync(full).isDirectory()) && relClean.startsWith("assets/")) {
    const assetName = relClean.slice("assets/".length);
    const hwAsset = path.resolve(VAULT, "notes/handwriting/assets", assetName);
    const notesAsset = path.resolve(VAULT, "notes/assets", assetName);
    if (hwAsset.startsWith(VAULT) && fs.existsSync(hwAsset) && fs.statSync(hwAsset).isFile()) {
      full = hwAsset;
    } else if (notesAsset.startsWith(VAULT) && fs.existsSync(notesAsset) && fs.statSync(notesAsset).isFile()) {
      full = notesAsset;
    }
  }
  if (!fs.existsSync(full) || fs.statSync(full).isDirectory()) {
    full = path.join(STATIC_DIR, "index.html");
  }
  if (!fs.existsSync(full)) {
    res.writeHead(200, { "Content-Type": "text/html; charset=utf-8" });
    return res.end("<h1>MyWiki Linux Server Running</h1><p>Static dist missing at " + STATIC_DIR + "</p>");
  }
  const ext = path.extname(full).toLowerCase();
  res.writeHead(200, { "Content-Type": MIME[ext] || "application/octet-stream" });
  fs.createReadStream(full).pipe(res);
}

// Minimal RFC 6455 WebSocket helpers (zero npm deps)
function wsSendFrame(socket, text) {
  const payload = Buffer.from(text, "utf8");
  const len = payload.length;
  let header;
  if (len < 126) {
    header = Buffer.from([0x81, len]);
  } else if (len < 65536) {
    header = Buffer.alloc(4);
    header[0] = 0x81; header[1] = 126; header.writeUInt16BE(len, 2);
  } else {
    header = Buffer.alloc(10);
    header[0] = 0x81; header[1] = 127; header.writeBigUInt64BE(BigInt(len), 2);
  }
  try { socket.write(Buffer.concat([header, payload])); } catch {}
}

function parseWsFrames(buf) {
  const msgs = [];
  let offset = 0;
  while (offset + 2 <= buf.length) {
    const opcode = buf[offset] & 0x0f;
    const masked = (buf[offset + 1] & 0x80) !== 0;
    let len = buf[offset + 1] & 0x7f;
    let pos = offset + 2;
    if (len === 126) {
      if (pos + 2 > buf.length) break;
      len = buf.readUInt16BE(pos); pos += 2;
    } else if (len === 127) {
      if (pos + 8 > buf.length) break;
      len = Number(buf.readBigUInt64BE(pos)); pos += 8;
    }
    const maskLen = masked ? 4 : 0;
    if (pos + maskLen + len > buf.length) break;
    const data = Buffer.alloc(len);
    if (masked) {
      const mask = buf.subarray(pos, pos + 4);
      pos += 4;
      for (let i = 0; i < len; i++) data[i] = buf[pos + i] ^ mask[i % 4];
    } else {
      buf.copy(data, 0, pos, pos + len);
    }
    offset = pos + len;
    if (opcode === 0x8) msgs.push({ close: true });
    else if (opcode === 0x1) msgs.push({ text: data.toString("utf8") });
  }
  return { msgs, rest: buf.subarray(offset) };
}

function loadSessions() {
  return readJson(SESSIONS_FILE, { sessions: [], events: {} });
}

function saveSessions(store) {
  writeJson(SESSIONS_FILE, store);
}

function defaultScriptSettings() {
  const home = process.env.HOME || "";
  const mailEnv = parseEnvFile(path.join(home, ".config/mywiki-studio/mail.env"));
  return {
    email: { to_addresses: mailEnv.MYWIKI_GMAIL_USER || "liulch.cn@gmail.com", max_unread: 15, auto_send_brief: false },
    jobs: { companies: ["booking", "amazon", "nvidia", "coupang", "airbnb", "ebay", "intel"], keyword: "", location: "China", limit: 6 },
    calendar: { mode: "status", google_enabled: true, google_calendar_name: "MyWiki 任务", google_tasklist_name: "MyWiki 待办", apple_enabled: false, apple_calendar_name: "", include_completed: false },
  };
}

function loadScriptSettings() {
  const def = defaultScriptSettings();
  const saved = readJson(SCRIPT_SETTINGS_FILE, {});
  return {
    email: { ...def.email, ...(saved.email || {}) },
    jobs: { ...def.jobs, ...(saved.jobs || {}) },
    calendar: { ...def.calendar, ...(saved.calendar || {}) },
  };
}

function slugifyName(text) {
  return String(text || "item")
    .trim()
    .toLowerCase()
    .replace(/[^\w\u4e00-\u9fff-]+/g, "-")
    .replace(/^-+|-+$/g, "")
    .slice(0, 48) || "item";
}

function nextByTaskId() {
  let maxNum = 0;
  for (const t of loadTasks()) {
    const m = String(t.id || "").match(/^T-(\d+)$/i);
    if (m) maxNum = Math.max(maxNum, Number(m[1]));
  }
  return `T-${String(maxNum + 1).padStart(3, "0")}`;
}

function extractWikilinksAndTags(content) {
  const outgoing = Array.from(new Set(
    Array.from(String(content || "").matchAll(/\[\[([^\]|#]+)(?:#[^\]|]+)?(?:\|[^\]]+)?\]\]/g)).map((m) => m[1].trim())
  )).filter(Boolean);
  const tags = Array.from(new Set(
    Array.from(String(content || "").matchAll(/(?:^|\s)#([A-Za-z0-9_\u4e00-\u9fff/-]+)/g)).map((m) => m[1])
  )).slice(0, 24);
  return { outgoing, tags };
}

function findBacklinksFor(relPath) {
  const baseName = path.basename(relPath, ".md").toLowerCase();
  const noExt = relPath.replace(/\.md$/i, "").toLowerCase();
  const hits = [];
  for (const f of scanVaultFiles()) {
    if (f.path === relPath || f.size > 400000) continue;
    try {
      const txt = fs.readFileSync(safeResolve(f.path), "utf8");
      const low = txt.toLowerCase();
      if (low.includes(`[[${baseName}`) || low.includes(`[[${noExt}`)) {
        hits.push(f.path);
        if (hits.length >= 25) break;
      }
    } catch {}
  }
  return hits;
}

function decodeXmlEntities(s) {
  return String(s || "")
    .replace(/<!\[CDATA\[([\s\S]*?)\]\]>/g, "$1")
    .replace(/&amp;/g, "&")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"')
    .replace(/&#39;|&apos;/g, "'")
    .replace(/<[^>]+>/g, " ")
    .replace(/\s+/g, " ")
    .trim();
}

function parseRssOrAtom(xmlText, source) {
  const items = [];
  const raw = String(xmlText || "");
  const isAtom = /<feed[\s>]/i.test(raw) && /<entry[\s>]/i.test(raw);
  const blocks = isAtom
    ? Array.from(raw.matchAll(/<entry\b[^>]*>([\s\S]*?)<\/entry>/gi))
    : Array.from(raw.matchAll(/<item\b[^>]*>([\s\S]*?)<\/item>/gi));
  const nowIso = new Date().toISOString();
  for (const m of blocks.slice(0, 25)) {
    const blk = m[1];
    const tag = (name) => (blk.match(new RegExp(`<${name}\\b[^>]*>([\\s\\S]*?)<\\/${name}>`, "i")) || [])[1] || "";
    const title = decodeXmlEntities(tag("title"));
    let link = "";
    if (isAtom) {
      link = (blk.match(/<link[^>]+href=["']([^"']+)["']/i) || [])[1] || decodeXmlEntities(tag("link"));
    } else {
      link = decodeXmlEntities(tag("link")) || decodeXmlEntities(tag("guid"));
    }
    const pubRaw = decodeXmlEntities(tag("pubDate") || tag("published") || tag("updated") || tag("dc:date"));
    let pubIso = nowIso;
    if (pubRaw) {
      const d = new Date(pubRaw);
      if (!Number.isNaN(d.getTime())) pubIso = d.toISOString();
    }
    const summary = decodeXmlEntities(tag("description") || tag("summary") || tag("content") || tag("content:encoded")).slice(0, 280);
    if (!title || !link || !/^https?:\/\//i.test(link)) continue;
    const idHash = crypto.createHash("sha1").update(link).digest("hex").slice(0, 14);
    items.push({
      id: `${source.id || "src"}-${idHash}`,
      source_id: source.id,
      source_name: source.name || source.id,
      group_name: source.group_name || "资讯",
      title,
      url: link,
      summary,
      published_at: pubIso,
      fetched_at: nowIso,
      is_read: false,
      is_starred: false,
    });
  }
  return items;
}

async function refreshAllFeedsLive() {
  const snap = loadSnapshot();
  const sources = Array.isArray(snap.feeds?.sources) ? snap.feeds.sources : [];
  const enabled = sources.filter((s) => s.enabled !== false && s.feed_url);
  const existingByUrl = new Map((snap.feeds?.items || []).map((it) => [it.url, it]));
  const fetched = [];
  let okSources = 0;

  let cursor = 0;
  const deadline = Date.now() + 18000;
  const workerCount = Math.min(16, Math.max(1, enabled.length));
  await Promise.all(
    Array.from({ length: workerCount }, async () => {
      while (cursor < enabled.length && Date.now() < deadline) {
        const src = enabled[cursor++];
        const rem = Math.max(1500, Math.min(5500, deadline - Date.now()));
        try {
          const r = await fetch(src.feed_url, {
            headers: { "User-Agent": "Mozilla/5.0 (compatible; MyWikiFeed/2.0)" },
            signal: AbortSignal.timeout(rem),
          });
          if (!r.ok) continue;
          const xml = await r.text();
          okSources += 1;
          fetched.push(...parseRssOrAtom(xml, src));
        } catch {}
      }
    })
  );

  for (const item of fetched) {
    const prev = existingByUrl.get(item.url);
    if (prev) {
      existingByUrl.set(item.url, { ...item, id: prev.id, is_read: Boolean(prev.is_read), is_starred: Boolean(prev.is_starred) });
    } else {
      existingByUrl.set(item.url, item);
    }
  }
  const merged = Array.from(existingByUrl.values())
    .sort((a, b) => String(b.published_at || b.fetched_at || "").localeCompare(String(a.published_at || a.fetched_at || "")))
    .slice(0, 260);
  writeJson(SNAPSHOT_FILE, { ...snap, feeds: { sources, items: merged } });
  return { processed: enabled.length, ok_sources: okSources, new_fetched: fetched.length, total_items: merged.length };
}

function buildTasksIcs() {
  const tasks = loadTasks().filter((t) => t.status !== "done" && t.status !== "cancelled" && t.due);
  const milestones = loadMilestones().filter((m) => m.days_until >= -7);
  const lines = [
    "BEGIN:VCALENDAR",
    "VERSION:2.0",
    "PRODID:-//MyWiki Studio//Tablet Local//ZH",
    "CALSCALE:GREGORIAN",
    "X-WR-CALNAME:MyWiki 任务与节点",
  ];
  const dtStamp = new Date().toISOString().replace(/[-:]/g, "").slice(0, 15) + "Z";
  const nextDay = (ymd) => {
    const d = new Date(`${ymd}T00:00:00Z`);
    d.setUTCDate(d.getUTCDate() + 1);
    return d.toISOString().slice(0, 10).replace(/-/g, "");
  };
  const esc = (s) => String(s || "").replace(/[\\,;]/g, (m) => "\\" + m).replace(/\r?\n/g, "\\n");
  for (const t of tasks) {
    const d0 = String(t.due).slice(0, 10).replace(/-/g, "");
    if (!/^\d{8}$/.test(d0)) continue;
    lines.push(
      "BEGIN:VEVENT",
      `UID:mywiki-task-${t.id}@mywiki.local`,
      `DTSTAMP:${dtStamp}`,
      `DTSTART;VALUE=DATE:${d0}`,
      `DTEND;VALUE=DATE:${nextDay(String(t.due).slice(0, 10))}`,
      `SUMMARY:[${t.id}] ${esc(t.title)}`,
      `DESCRIPTION:Priority: ${esc(t.priority)} | File: ${esc(t.file_path)}`,
      "END:VEVENT"
    );
  }
  for (const m of milestones) {
    const d0 = String(m.date).slice(0, 10).replace(/-/g, "");
    if (!/^\d{8}$/.test(d0)) continue;
    lines.push(
      "BEGIN:VEVENT",
      `UID:mywiki-ms-${m.id}-${d0}@mywiki.local`,
      `DTSTAMP:${dtStamp}`,
      `DTSTART;VALUE=DATE:${d0}`,
      `DTEND;VALUE=DATE:${nextDay(String(m.date).slice(0, 10))}`,
      `SUMMARY:📌 ${esc(m.title)}`,
      `DESCRIPTION:${esc(m.notes || m.kind)}`,
      "END:VEVENT"
    );
  }
  lines.push("END:VCALENDAR", "");
  return lines.join("\r\n");
}

async function computeLiveAccount(baseObj) {
  const snap = loadSnapshot();
  const base = baseObj || readJson(PORTFOLIO_FILE, null) || snap.account || {
    account_label: "嘉信国际 · 平板本地账本", account_type: "local", currency: "USD",
    total_equity: "0", cash_balance: "0", buying_power: "0", positions_count: 0, positions: [], updated_at: new Date().toISOString(), source: "tablet-local",
  };
  const posList = Array.isArray(base.positions) ? base.positions : [];
  if (posList.length > 0) {
    try {
      const syms = posList.map((x) => x.symbol).filter(Boolean);
      const qMap = await fetchLongbridgeQuotesBatch(syms);
      if (qMap.size > 0) {
        let totalMv = 0;
        let totalCost = 0;
        let totalDayPnl = 0;
        let hasDayPnl = false;
        const cash = Number(base.cash_balance || 0);
        const updatedPos = posList.map((pos) => {
          const live = qMap.get(String(pos.symbol || "").toUpperCase());
          const qty = Number(pos.quantity || 0);
          const avg = Number(pos.average_price || 0);
          const cur = live?.last ? Number(live.last) : Number(pos.current_price || avg);
          const prev = live?.prev_close ? Number(live.prev_close) : null;
          const mv = qty * cur;
          const cost = qty * avg;
          totalMv += mv;
          totalCost += cost;
          const unreal = mv - cost;
          const unrealPct = cost > 0 ? (unreal / cost) * 100 : null;
          let dayPnl = pos.day_pnl ?? null;
          let dayPnlPct = pos.day_pnl_pct ?? null;
          if (prev && prev > 0) {
            const dp = (cur - prev) * qty;
            totalDayPnl += dp;
            hasDayPnl = true;
            dayPnl = dp.toFixed(2);
            dayPnlPct = (((cur - prev) / prev) * 100).toFixed(2);
          }
          return {
            ...pos,
            name_en: live?.name_en || pos.name_en || pos.symbol,
            name_cn: live?.name_cn || pos.name_cn || null,
            current_price: cur.toFixed(3),
            market_value: mv.toFixed(2),
            cost_basis: cost.toFixed(2),
            day_pnl: dayPnl,
            day_pnl_pct: dayPnlPct,
            unrealized_pnl: unreal.toFixed(2),
            unrealized_pnl_pct: unrealPct != null ? unrealPct.toFixed(2) : null,
          };
        });
        const equity = cash + totalMv;
        const totalUnreal = totalMv - totalCost;
        return {
          ...base,
          total_equity: equity.toFixed(2),
          buying_power: String(base.cash_balance || "0"),
          day_pnl: hasDayPnl ? totalDayPnl.toFixed(2) : base.day_pnl ?? null,
          unrealized_pnl: totalUnreal.toFixed(2),
          unrealized_pnl_pct: totalCost > 0 ? ((totalUnreal / totalCost) * 100).toFixed(2) : null,
          positions_count: updatedPos.length,
          positions: updatedPos.map((x) => ({
            ...x,
            weight_pct: equity > 0 ? ((Number(x.market_value) / equity) * 100).toFixed(1) : x.weight_pct ?? null,
          })),
          updated_at: new Date().toISOString(),
          source: "longbridge-cli-live",
        };
      }
    } catch {}
  }
  return base;
}

const server = http.createServer(async (req, res) => {
  if (req.method === "OPTIONS") {
    res.writeHead(204, {
      "Access-Control-Allow-Origin": "*",
      "Access-Control-Allow-Methods": "GET,POST,PUT,PATCH,DELETE,OPTIONS",
      "Access-Control-Allow-Headers": "Content-Type",
    });
    return res.end();
  }
  const url = new URL(req.url || "/", `http://${HOST}:${PORT}`);
  const p = url.pathname;

  try {
    if (p === "/api/health") {
      const files = scanVaultFiles();
      const snap = loadSnapshot();
      return sendJson(res, 200, {
        app: "MyWiki 平板 Linux 后端",
        port: PORT,
        vault_root: VAULT,
        db_path: DATA_DIR,
        indexed_files: files.length,
        northstar_url: `http://127.0.0.1:${PORT}`,
        northstar_online: Boolean(snap.account || snap.watchlist?.length),
        invest_ready: Boolean(snap.account || snap.watchlist?.length),
        providers: detectProviders(),
      });
    }

    if (p === "/api/today") {
      const tasks = loadTasks();
      const today = todayIso();
      const open = tasks.filter((t) => t.status !== "done" && t.status !== "cancelled");
      const dueToday = open.filter((t) => t.due === today);
      const overdue = open.filter((t) => t.due && t.due < today);
      const inDays = (n) => {
        const d = new Date(`${today}T00:00:00Z`);
        d.setUTCDate(d.getUTCDate() + n);
        const lim = d.toISOString().slice(0, 10);
        return open.filter((t) => t.due && t.due >= today && t.due <= lim);
      };
      const snap = loadSnapshot();
      const jobWatch = readJson(path.join(VAULT, "job-search/companies/latest-job-watch.json"), null);
      const runs = readJson(RUNS_FILE, []);
      return sendJson(res, 200, {
        date: today,
        due_today: dueToday,
        overdue,
        upcoming_7d: inDays(7),
        upcoming_14d: inDays(14),
        milestones: loadMilestones(),
        todo_open_count: open.filter((t) => t.source === "todo").length,
        total_open_count: open.length,
        brief: loadTodayBrief(),
        scripts: SCRIPTS,
        running_scripts: Array.from(runningScripts),
        recent_runs: runs.slice(0, 20),
        northstar_account: snap.account || null,
        finance_summary: snap.finance_summary || null,
        gmail_digest: snap.gmail_digest || null,
        job_watch: jobWatch,
      });
    }

    if (p === "/api/tasks" && req.method === "GET") return sendJson(res, 200, loadTasks());
    if (p === "/api/tasks/resync" && req.method === "POST") return sendJson(res, 200, loadTasks());
    if (p === "/api/tasks" && req.method === "POST") {
      const body = JSON.parse(await readBody(req));
      const title = String(body.title || "新任务").trim();
      if (body.source === "by_task") {
        const id = nextByTaskId();
        const fname = `${id}-${slugifyName(title)}.md`;
        const rel = `task/by-task/${fname}`;
        const full = safeResolve(rel);
        fs.mkdirSync(path.dirname(full), { recursive: true });
        const status = body.status || "todo";
        const due = body.due || "";
        const priority = body.priority || "medium";
        const category = body.category || "personal";
        const md = `---\nid: ${id}\ntitle: ${JSON.stringify(title)}\nstatus: ${status}\ndue: ${due}\npriority: ${priority}\ncategory: ${category}\ncreated: ${todayIso()}\n---\n\n# ${id} · ${title}\n\n${body.description || body.notes || ""}\n`;
        fs.writeFileSync(full, md, "utf8");
        return sendJson(res, 200, { id, title, status, priority, due: due || null, category, source: "by_task", file_path: rel, notes: body.notes || "" });
      }
      const todoPath = path.join(VAULT, "task/TODO.md");
      const id = `NT-${Date.now().toString().slice(-4)}`;
      fs.appendFileSync(todoPath, `\n- [ ] **${id}** · ${title}\n`, "utf8");
      return sendJson(res, 200, { id, title, status: "todo", priority: body.priority || "medium", due: body.due || null, category: body.category || "personal", source: "todo", file_path: "task/TODO.md", notes: "" });
    }
    if (p.startsWith("/api/tasks/") && p.endsWith("/promote") && req.method === "POST") {
      const id = decodeURIComponent(p.slice("/api/tasks/".length, -"/promote".length));
      const body = JSON.parse((await readBody(req)) || "{}");
      const tasks = loadTasks();
      const target = tasks.find((t) => t.id === id);
      if (!target) return sendJson(res, 404, { detail: "Task not found" });
      const newId = nextByTaskId();
      const fname = `${newId}-${slugifyName(target.title)}.md`;
      const rel = `task/by-task/${fname}`;
      const full = safeResolve(rel);
      fs.mkdirSync(path.dirname(full), { recursive: true });
      const due = body.due || todayIso();
      const priority = body.priority || "high";
      const md = `---\nid: ${newId}\ntitle: ${JSON.stringify(target.title)}\nstatus: todo\ndue: ${due}\npriority: ${priority}\ncategory: personal\ncreated: ${todayIso()}\n---\n\n# ${newId} · ${target.title}\n\n从 TODO (${id}) 升级。\n`;
      fs.writeFileSync(full, md, "utf8");
      if (target.source === "todo") {
        const todoPath = path.join(VAULT, "task/TODO.md");
        try {
          const raw = fs.readFileSync(todoPath, "utf8");
          const lines = raw.split(/\r?\n/).map((ln) => (ln.includes(id) || ln.includes(target.title)) ? ln.replace(/^\s*-\s*\[\s\]/, "- [x]") : ln);
          fs.writeFileSync(todoPath, lines.join("\n"), "utf8");
        } catch {}
      }
      return sendJson(res, 200, { id: newId, title: target.title, status: "todo", priority, due, category: "personal", source: "by_task", file_path: rel, notes: "" });
    }
    if (p.startsWith("/api/tasks/") && req.method === "PATCH") {
      const id = decodeURIComponent(p.slice("/api/tasks/".length));
      const body = JSON.parse(await readBody(req));
      const tasks = loadTasks();
      const target = tasks.find((t) => t.id === id);
      if (!target) return sendJson(res, 404, { detail: "Task not found" });
      if (target.source === "by_task") {
        const full = safeResolve(target.file_path);
        let raw = fs.readFileSync(full, "utf8");
        for (const [k, v] of [["status", body.status], ["due", body.due], ["priority", body.priority], ["title", body.title], ["category", body.category]]) {
          if (v === undefined) continue;
          const formatted = k === "title" ? JSON.stringify(String(v)) : String(v ?? "");
          if (new RegExp(`^${k}:\\s*.*$`, "m").test(raw)) {
            raw = raw.replace(new RegExp(`^${k}:\\s*.*$`, "m"), `${k}: ${formatted}`);
          } else {
            raw = raw.replace(/^---\r?\n/, `---\n${k}: ${formatted}\n`);
          }
          target[k] = v;
        }
        fs.writeFileSync(full, raw, "utf8");
      } else if (target.source === "todo" && body.status) {
        const todoPath = path.join(VAULT, "task/TODO.md");
        const raw = fs.readFileSync(todoPath, "utf8");
        const mark = body.status === "done" ? "x" : " ";
        const lines = raw.split(/\r?\n/).map((ln) => {
          if (ln.includes(id) || (target.title && ln.includes(target.title))) {
            return ln.replace(/^(\s*-\s*)\[[ xX]\]/, `$1[${mark}]`);
          }
          return ln;
        });
        fs.writeFileSync(todoPath, lines.join("\n"), "utf8");
        target.status = body.status;
      }
      return sendJson(res, 200, target);
    }

    if (p === "/api/calendar/tasks.ics" && req.method === "GET") {
      res.writeHead(200, {
        "Content-Type": "text/calendar; charset=utf-8",
        "Content-Disposition": 'inline; filename="mywiki-tasks.ics"',
        "Access-Control-Allow-Origin": "*",
      });
      return res.end(buildTasksIcs());
    }

    if (p === "/api/milestones" && req.method === "GET") return sendJson(res, 200, loadMilestones());
    if (p === "/api/milestones" && req.method === "POST") {
      const body = JSON.parse(await readBody(req));
      const mp = path.join(VAULT, "task/milestones.md");
      const date = String(body.date || todayIso()).slice(0, 10);
      const title = String(body.title || "节点").replace(/\|/g, "／").trim();
      const kind = String(body.kind || "event").replace(/\|/g, "／").trim();
      const tag = String(body.tag || "").replace(/\|/g, "／").trim();
      const notes = String(body.notes || "").replace(/\|/g, "／").trim();
      const row = `| ${date} | ${title} | ${kind} | ${tag} | ${notes} |`;
      if (fs.existsSync(mp)) {
        const raw = fs.readFileSync(mp, "utf8");
        const lines = raw.split(/\r?\n/);
        let lastTableIdx = -1;
        for (let i = 0; i < lines.length; i++) {
          if (lines[i].trim().startsWith("|")) lastTableIdx = i;
        }
        if (lastTableIdx >= 0) {
          lines.splice(lastTableIdx + 1, 0, row);
          fs.writeFileSync(mp, lines.join("\n"), "utf8");
        } else {
          fs.appendFileSync(mp, `\n| Date | Title | Kind | Tag | Notes |\n| --- | --- | --- | --- | --- |\n${row}\n`, "utf8");
        }
      } else {
        fs.mkdirSync(path.dirname(mp), { recursive: true });
        fs.writeFileSync(mp, `# 重要时间点\n\n| Date | Title | Kind | Tag | Notes |\n| --- | --- | --- | --- | --- |\n${row}\n`, "utf8");
      }
      const created = loadMilestones().find((m) => m.date === date && m.title === title) || loadMilestones().slice(-1)[0];
      return sendJson(res, 200, created || { id: `M-${Date.now()}`, date, title, kind, tag, notes, days_until: 0, file_path: "task/milestones.md" });
    }

    if (p === "/api/vault/files") {
      const area = url.searchParams.get("area");
      const files = scanVaultFiles().filter((f) => !area || f.area === area);
      return sendJson(res, 200, files);
    }
    if (p === "/api/vault/reindex") {
      return sendJson(res, 200, { indexed_files: scanVaultFiles().length, tasks_count: loadTasks().length });
    }
    if (p === "/api/vault/search") {
      const q = (url.searchParams.get("q") || "").trim().toLowerCase();
      const area = url.searchParams.get("area");
      const files = scanVaultFiles().filter((f) => !area || f.area === area);
      const hits = [];
      for (const f of files) {
        if (!q) {
          hits.push({ path: f.path, title: f.title, area: f.area, snippet: f.path });
          if (hits.length >= 40) break;
          continue;
        }
        if (f.path.toLowerCase().includes(q) || f.title.toLowerCase().includes(q)) {
          hits.push({ path: f.path, title: f.title, area: f.area, snippet: f.path });
          if (hits.length >= 40) break;
          continue;
        }
        if (f.size <= 300000) {
          try {
            const txt = fs.readFileSync(safeResolve(f.path), "utf8");
            const idx = txt.toLowerCase().indexOf(q);
            if (idx >= 0) {
              const snippet = txt.slice(Math.max(0, idx - 40), idx + 120).replace(/\s+/g, " ").trim();
              hits.push({ path: f.path, title: f.title, area: f.area, snippet });
              if (hits.length >= 40) break;
            }
          } catch {}
        }
      }
      return sendJson(res, 200, hits);
    }
    if (p === "/api/vault/asset" && req.method === "GET") {
      const rel = url.searchParams.get("path") || "";
      const full = safeResolve(rel);
      if (!fs.existsSync(full) || fs.statSync(full).isDirectory()) {
        return sendJson(res, 404, { detail: "Asset not found" });
      }
      const ext = path.extname(full).toLowerCase();
      res.writeHead(200, {
        "Content-Type": MIME[ext] || "application/octet-stream",
        "Access-Control-Allow-Origin": "*",
      });
      return fs.createReadStream(full).pipe(res);
    }
    if (p === "/api/vault/file") {
      if (req.method === "GET") {
        const rel = url.searchParams.get("path") || "Home.md";
        const full = safeResolve(rel);
        const content = fs.readFileSync(full, "utf8");
        const stat = fs.statSync(full);
        const { outgoing, tags } = extractWikilinksAndTags(content);
        return sendJson(res, 200, {
          path: rel,
          title: path.basename(rel, ".md"),
          area: rel.includes("/") ? rel.split("/")[0] : "root",
          content,
          frontmatter: parseFrontmatter(content),
          tags,
          mtime: Math.floor(stat.mtimeMs / 1000),
          word_count: content.length,
          backlinks: findBacklinksFor(rel),
          outgoing,
        });
      }
      if (req.method === "PUT") {
        const body = JSON.parse(await readBody(req));
        const full = safeResolve(body.path);
        const text = String(body.content ?? "");
        fs.writeFileSync(full, text, "utf8");
        const stat = fs.statSync(full);
        const { outgoing, tags } = extractWikilinksAndTags(text);
        return sendJson(res, 200, {
          path: body.path,
          title: path.basename(body.path, ".md"),
          area: String(body.path).includes("/") ? String(body.path).split("/")[0] : "root",
          content: text,
          frontmatter: parseFrontmatter(text),
          tags,
          mtime: Math.floor(stat.mtimeMs / 1000),
          word_count: text.length,
          backlinks: findBacklinksFor(body.path),
          outgoing,
        });
      }
      if (req.method === "POST") {
        const body = JSON.parse(await readBody(req));
        const slug = String(body.title || "untitled").replace(/[\\/:*?"<>|]/g, "-");
        const rel = `${body.folder || "notes"}/${slug}.md`;
        const full = safeResolve(rel);
        fs.mkdirSync(path.dirname(full), { recursive: true });
        const tagsLine = Array.isArray(body.tags) && body.tags.length ? `---\ntags: [${body.tags.join(", ")}]\n---\n\n` : "";
        const content = `${tagsLine}# ${body.title || slug}\n\n${body.body || ""}\n`;
        fs.writeFileSync(full, content, "utf8");
        const { outgoing, tags } = extractWikilinksAndTags(content);
        return sendJson(res, 200, {
          path: rel,
          title: body.title || slug,
          area: rel.includes("/") ? rel.split("/")[0] : "root",
          content,
          frontmatter: parseFrontmatter(content),
          tags: Array.isArray(body.tags) && body.tags.length ? body.tags : tags,
          mtime: Math.floor(Date.now() / 1000),
          word_count: content.length,
          backlinks: [],
          outgoing,
        });
      }
    }

    // Scripts execution natively on Tablet Termux Python
    if (p === "/api/scripts/status") return sendJson(res, 200, { running: Array.from(runningScripts) });
    if (p === "/api/scripts/runs") return sendJson(res, 200, readJson(RUNS_FILE, []));
    if (p === "/api/scripts/config") {
      const home = process.env.HOME || "";
      const mailEnv = parseEnvFile(path.join(home, ".config/mywiki-studio/mail.env"));
      const mailConfigured = Boolean(mailEnv.MYWIKI_GMAIL_APP_PASSWORD);
      const googleOauthConfigured =
        fs.existsSync(path.join(home, ".config/mywiki-studio/google_calendar_token.json")) ||
        fs.existsSync(path.join(VAULT, "task/script/google_calendar_token.json"));
      if (req.method === "PUT") {
        const next = JSON.parse((await readBody(req)) || "{}");
        const merged = { ...loadScriptSettings(), ...next };
        writeJson(SCRIPT_SETTINGS_FILE, merged);
        return sendJson(res, 200, {
          settings: merged,
          mail_env_configured: mailConfigured,
          google_oauth_configured: googleOauthConfigured,
          ics_url: `http://127.0.0.1:${PORT}/api/calendar/tasks.ics`,
        });
      }
      return sendJson(res, 200, {
        settings: loadScriptSettings(),
        mail_env_configured: mailConfigured,
        google_oauth_configured: googleOauthConfigured,
        ics_url: `http://127.0.0.1:${PORT}/api/calendar/tasks.ics`,
      });
    }
    if (p.startsWith("/api/scripts/") && p.endsWith("/run") && req.method === "POST") {
      const key = decodeURIComponent(p.slice("/api/scripts/".length, -"/run".length));
      const def = SCRIPTS.find((s) => s.key === key);
      if (!def) return sendJson(res, 404, { detail: "Unknown script" });
      runningScripts.add(key);
      const started = new Date();
      const py = whichBin("python3") || whichBin("python") || "python3";
      const scriptPath = path.join(VAULT, def.script_rel);
      const scriptEnv = { ...loadClaudeDeepSeekEnv(), PYTHONUNBUFFERED: "1", MYWIKI_CLAUDE_SUMMARY: "1" };
      const rec = await new Promise(async (resolve) => {
        if (def.script_rel === "builtin:finance_brief") {
          const snap = loadSnapshot();
          const items = (snap.feeds?.items || []).slice(0, 18);
          const summaryLines = items
            .map((it, idx) => `${idx + 1}. [${it.group_name || "资讯"} | ${it.source_name || ""}] ${it.title}${it.url ? `\n   URL: ${it.url}` : ""}`)
            .join("\n");
          const prompt = `你是用户的个人投研与金融资讯简报 Agent。请仅基于以下 ${items.length} 条最新金融资讯（日期：${todayIso()}），不要编造列表外数据，输出结构化中文 Markdown 简报：\n### 宏观与央行 / 监管动向\n### 市场与科技主线\n### 重点风险与关注信号\n### 今日必读原文（3-5 篇）\n\n--- 资讯列表 ---\n${summaryLines || "当前暂无订阅条目"}`;
          const ai = await runClaudeCli(prompt, { allowWrites: false, timeoutMs: 95000 });
          const md = ai.ok ? ai.stdout : (ai.stderr || summaryLines || "[Tablet Local] 暂无金融订阅条目");
          if (ai.ok) {
            const nextSnap = {
              ...snap,
              finance_summary: {
                generated_at: new Date().toISOString(),
                item_count: items.length,
                markdown: md,
                mailed_to: null,
              },
            };
            writeJson(SNAPSHOT_FILE, nextSnap);
          }
          return resolve({
            id: Date.now(),
            script_key: key,
            command: "claude -p finance_brief (DeepSeek)",
            status: ai.ok ? "ok" : "error",
            exit_code: ai.code,
            started_at: started.toISOString(),
            finished_at: new Date().toISOString(),
            duration_ms: Date.now() - started.getTime(),
            output_log: md.slice(-16000),
          });
        }
        if (!fs.existsSync(scriptPath)) {
          return resolve({ id: Date.now(), script_key: key, command: def.script_rel, status: "error", exit_code: 1, started_at: started.toISOString(), finished_at: new Date().toISOString(), duration_ms: 10, output_log: `[Tablet Local] 脚本不存在：${def.script_rel}` });
        }
        const scriptArgs = [scriptPath];
        const home = process.env.HOME || "";
        const hasGmailCreds =
          Boolean(parseEnvFile(path.join(home, ".config/mywiki-studio/mail.env")).MYWIKI_GMAIL_APP_PASSWORD) ||
          fs.existsSync(path.join(home, ".config/mywiki-studio/gmail_token.json")) ||
          fs.existsSync(path.join(VAULT, "task/script/gmail_token.json"));
        if (key === "today") {
          scriptArgs.push("--base-dir", VAULT, "--ai-summary");
          if (!hasGmailCreds) {
            scriptArgs.push("--no-gmail");
          }
        } else if (key === "blogs") {
          scriptArgs.push("--days", "7");
        } else if (key === "gmail") {
          scriptArgs.push("--max-results", "15", "--json");
        } else if (key === "jobs") {
          scriptArgs.push("--companies", "booking,amazon,nvidia,coupang,airbnb,ebay,intel", "--location", "China", "--limit", "6");
        } else if (key === "calendar_sync") {
          scriptArgs.push("--mode", "status");
        }
        const child = spawn(py, scriptArgs, { cwd: VAULT, env: scriptEnv, stdio: ["ignore", "pipe", "pipe"] });
        let out = "";
        let errOut = "";
        child.stdout.on("data", (d) => (out += d.toString()));
        child.stderr.on("data", (d) => (errOut += d.toString()));
        const timer = setTimeout(() => { try { child.kill(); } catch {} }, 120000);
        child.on("close", async (code) => {
          clearTimeout(timer);
          let combinedLog = (out + (errOut ? `\n${errOut}` : "")).trim();
          // Persist Gmail digest JSON into snapshot when fetch_gmail.py succeeds
          if (key === "gmail" && code === 0 && out.trim().startsWith("{")) {
            try {
              const parsedGmail = JSON.parse(out.trim());
              const snap = loadSnapshot();
              writeJson(SNAPSHOT_FILE, { ...snap, gmail_digest: parsedGmail });
            } catch {}
          }
          // Provide concise Claude Code (DeepSeek) digest on jobs/blogs/whv output
          if (code === 0 && ["jobs", "blogs", "whv"].includes(key) && combinedLog.length > 60) {
            const ai = await runClaudeCli(
              `请用 3 条以内极简中文要点总结以下「${def.label}」脚本结果（直接输出要点，不要寒暄）：\n\n${combinedLog.slice(0, 4500)}`,
              { allowWrites: false, timeoutMs: 45000 },
            );
            if (ai.ok) {
              combinedLog = `=== Claude Code (DeepSeek) 摘要 ===\n${ai.stdout}\n\n=== 原始脚本输出 ===\n${combinedLog}`;
            }
          }
          resolve({
            id: Date.now(),
            script_key: key,
            command: `${py} ${scriptArgs.join(" ")}`,
            status: code === 0 ? "ok" : "error",
            exit_code: code ?? -1,
            started_at: started.toISOString(),
            finished_at: new Date().toISOString(),
            duration_ms: Date.now() - started.getTime(),
            output_log: combinedLog.slice(-16000),
          });
        });
      });
      runningScripts.delete(key);
      const runs = readJson(RUNS_FILE, []);
      runs.unshift(rec);
      writeJson(RUNS_FILE, runs.slice(0, 30));
      return sendJson(res, 200, rec);
    }

    // Feeds, Media & Reader (Live RSS/Atom parser + persistence)
    if (p === "/api/feeds") {
      const snap = loadSnapshot();
      const group = url.searchParams.get("group");
      const sourceId = url.searchParams.get("source_id");
      const unread = url.searchParams.get("unread") === "true";
      const starred = url.searchParams.get("starred") === "true";
      const limit = Math.min(Number(url.searchParams.get("limit") || 160), 260);
      const q = (url.searchParams.get("q") || "").toLowerCase();
      const items = (snap.feeds?.items || []).filter((it) => {
        if (group && it.group_name !== group) return false;
        if (sourceId && it.source_id !== sourceId) return false;
        if (unread && it.is_read) return false;
        if (starred && !it.is_starred) return false;
        if (q && !`${it.title} ${it.summary || ""}`.toLowerCase().includes(q)) return false;
        return true;
      });
      return sendJson(res, 200, { sources: snap.feeds?.sources || [], items: items.slice(0, limit) });
    }
    if (p === "/api/feeds/refresh" && req.method === "POST") {
      const out = await refreshAllFeedsLive();
      return sendJson(res, 200, out);
    }
    if (p === "/api/feeds/sources" && req.method === "POST") {
      const body = JSON.parse(await readBody(req));
      const snap = loadSnapshot();
      const sources = Array.isArray(snap.feeds?.sources) ? [...snap.feeds.sources] : [];
      const src = {
        id: `src-${Date.now()}`,
        name: String(body.name || body.feed_url || "新订阅").trim(),
        group_name: String(body.group_name || "自定义").trim(),
        feed_url: String(body.feed_url || "").trim(),
        site_url: String(body.site_url || "").trim(),
        enabled: true,
      };
      sources.unshift(src);
      writeJson(SNAPSHOT_FILE, { ...snap, feeds: { ...(snap.feeds || { items: [] }), sources } });
      return sendJson(res, 200, src);
    }
    if (p.startsWith("/api/feeds/sources/") && req.method === "PATCH") {
      const id = decodeURIComponent(p.slice("/api/feeds/sources/".length));
      const body = JSON.parse(await readBody(req));
      const snap = loadSnapshot();
      const sources = (snap.feeds?.sources || []).map((s) => (String(s.id) === id ? { ...s, enabled: Boolean(body.enabled) } : s));
      writeJson(SNAPSHOT_FILE, { ...snap, feeds: { ...(snap.feeds || { items: [] }), sources } });
      return sendJson(res, 200, { ok: true });
    }
    if (p.startsWith("/api/feeds/sources/") && req.method === "DELETE") {
      const id = decodeURIComponent(p.slice("/api/feeds/sources/".length));
      const snap = loadSnapshot();
      const sources = (snap.feeds?.sources || []).filter((s) => String(s.id) !== id);
      writeJson(SNAPSHOT_FILE, { ...snap, feeds: { ...(snap.feeds || { items: [] }), sources } });
      return sendJson(res, 200, { ok: true });
    }
    if (p === "/api/feeds/import-opml" && req.method === "POST") {
      const body = JSON.parse(await readBody(req));
      const xml = String(body.opml_xml || "");
      const groupName = String(body.group_name || "导入订阅");
      const snap = loadSnapshot();
      const sources = Array.isArray(snap.feeds?.sources) ? [...snap.feeds.sources] : [];
      const existing = new Set(sources.map((s) => s.feed_url));
      let imported = 0;
      for (const m of xml.matchAll(/<outline\b([^>]+)>/gi)) {
        const attrs = m[1];
        const feedUrl = (attrs.match(/xmlUrl=["']([^"']+)["']/i) || [])[1];
        if (!feedUrl || existing.has(feedUrl)) continue;
        const name = (attrs.match(/(?:title|text)=["']([^"']+)["']/i) || [])[1] || feedUrl;
        const siteUrl = (attrs.match(/htmlUrl=["']([^"']+)["']/i) || [])[1] || "";
        sources.push({ id: `opml-${Date.now()}-${imported}`, name, group_name: groupName, feed_url: feedUrl, site_url: siteUrl, enabled: true });
        existing.add(feedUrl);
        imported += 1;
      }
      writeJson(SNAPSHOT_FILE, { ...snap, feeds: { ...(snap.feeds || { items: [] }), sources } });
      return sendJson(res, 200, { imported });
    }
    if (p.startsWith("/api/feeds/items/") && req.method === "PATCH") {
      const id = decodeURIComponent(p.slice("/api/feeds/items/".length));
      const body = JSON.parse(await readBody(req));
      const snap = loadSnapshot();
      const items = (snap.feeds?.items || []).map((it) => {
        if (String(it.id) !== id) return it;
        return {
          ...it,
          ...(body.is_read !== undefined ? { is_read: Boolean(body.is_read) } : {}),
          ...(body.is_starred !== undefined ? { is_starred: Boolean(body.is_starred) } : {}),
        };
      });
      writeJson(SNAPSHOT_FILE, { ...snap, feeds: { ...(snap.feeds || { sources: [] }), items } });
      return sendJson(res, 200, { ok: true });
    }
    if (p === "/api/media/feed" && req.method === "GET") {
      const snap = loadSnapshot();
      const q = (url.searchParams.get("q") || "").toLowerCase();
      const limit = Math.min(Number(url.searchParams.get("limit") || 80), 200);
      const sources = (snap.feeds?.sources || []).map((s) => ({
        id: s.id, name: s.name, outlet: s.name, category: s.group_name || "markets", language: "en", feed_url: s.feed_url, site_url: s.site_url || "", enabled: s.enabled !== false,
      }));
      const items = (snap.feeds?.items || [])
        .filter((it) => !q || `${it.title} ${it.summary || ""}`.toLowerCase().includes(q))
        .slice(0, limit)
        .map((it) => ({
          id: it.id, source_id: it.source_id, outlet: it.source_name, category: it.group_name || "markets", language: "en",
          title: it.title, url: it.url, summary: it.summary || "", published_at: it.published_at || it.fetched_at,
        }));
      return sendJson(res, 200, { sources, items, fetched_at: new Date().toISOString() });
    }
    if (p === "/api/media/refresh" && req.method === "POST") {
      await refreshAllFeedsLive();
      const snap = loadSnapshot();
      return sendJson(res, 200, {
        sources: (snap.feeds?.sources || []).map((s) => ({ id: s.id, name: s.name, outlet: s.name, category: s.group_name || "markets", language: "en", feed_url: s.feed_url, site_url: s.site_url || "", enabled: s.enabled !== false })),
        items: (snap.feeds?.items || []).slice(0, 80).map((it) => ({ id: it.id, source_id: it.source_id, outlet: it.source_name, category: it.group_name || "markets", language: "en", title: it.title, url: it.url, summary: it.summary || "", published_at: it.published_at || it.fetched_at })),
        fetched_at: new Date().toISOString(),
      });
    }
    if (p === "/api/media/sources" && req.method === "POST") {
      const body = JSON.parse(await readBody(req));
      const snap = loadSnapshot();
      const sources = Array.isArray(snap.feeds?.sources) ? [...snap.feeds.sources] : [];
      sources.unshift({
        id: `media-${Date.now()}`,
        name: String(body.name || body.outlet || body.feed_url || "媒体源").trim(),
        group_name: String(body.category || "核心财经").trim(),
        feed_url: String(body.feed_url || "").trim(),
        site_url: String(body.site_url || "").trim(),
        enabled: true,
      });
      writeJson(SNAPSHOT_FILE, { ...snap, feeds: { ...(snap.feeds || { items: [] }), sources } });
      return sendJson(res, 200, {
        sources: sources.map((s) => ({ id: s.id, name: s.name, outlet: s.name, category: s.group_name || "markets", language: "en", feed_url: s.feed_url, site_url: s.site_url || "", enabled: s.enabled !== false })),
        items: (snap.feeds?.items || []).slice(0, 80).map((it) => ({ id: it.id, source_id: it.source_id, outlet: it.source_name, category: it.group_name || "markets", language: "en", title: it.title, url: it.url, summary: it.summary || "", published_at: it.published_at || it.fetched_at })),
        fetched_at: new Date().toISOString(),
      });
    }
    if (p.startsWith("/api/media/sources/") && (req.method === "PATCH" || req.method === "DELETE")) {
      const id = decodeURIComponent(p.slice("/api/media/sources/".length));
      const snap = loadSnapshot();
      let sources = Array.isArray(snap.feeds?.sources) ? [...snap.feeds.sources] : [];
      if (req.method === "DELETE") {
        sources = sources.filter((s) => String(s.id) !== id);
      } else {
        const body = JSON.parse(await readBody(req));
        sources = sources.map((s) => (String(s.id) === id ? { ...s, enabled: Boolean(body.enabled) } : s));
      }
      writeJson(SNAPSHOT_FILE, { ...snap, feeds: { ...(snap.feeds || { items: [] }), sources } });
      return sendJson(res, 200, {
        sources: sources.map((s) => ({ id: s.id, name: s.name, outlet: s.name, category: s.group_name || "markets", language: "en", feed_url: s.feed_url, site_url: s.site_url || "", enabled: s.enabled !== false })),
        items: (snap.feeds?.items || []).slice(0, 80).map((it) => ({ id: it.id, source_id: it.source_id, outlet: it.source_name, category: it.group_name || "markets", language: "en", title: it.title, url: it.url, summary: it.summary || "", published_at: it.published_at || it.fetched_at })),
        fetched_at: new Date().toISOString(),
      });
    }
    if (p === "/api/reader") {
      const targetUrl = url.searchParams.get("url") || "";
      const r = await fetch(targetUrl, { headers: { "User-Agent": "Mozilla/5.0" }, signal: AbortSignal.timeout(12000) });
      const html = await r.text();
      const title = decodeXmlEntities((html.match(/<title[^>]*>([\s\S]*?)<\/title>/i) || [])[1] || targetUrl);
      const text = html.replace(/<script[\s\S]*?<\/script>/gi, "").replace(/<style[\s\S]*?<\/style>/gi, "").replace(/<[^>]+>/g, "\n").replace(/\n{3,}/g, "\n\n").trim();
      return sendJson(res, 200, { url: targetUrl, title, content_markdown: text.slice(0, 30000), excerpt: text.slice(0, 300), fetched_at: new Date().toISOString() });
    }
    if (p === "/api/reader/archive" && req.method === "POST") {
      const body = JSON.parse(await readBody(req));
      const slug = `${todayIso()}-${slugifyName(body.title || "article")}`;
      const rel = `notes/clipped/${slug}.md`;
      const full = safeResolve(rel);
      fs.mkdirSync(path.dirname(full), { recursive: true });
      const hlBlock = Array.isArray(body.highlights) && body.highlights.length
        ? `\n## 摘录\n\n${body.highlights.map((h) => `> ${h}`).join("\n\n")}\n`
        : "";
      const md = `---\ntitle: ${JSON.stringify(body.title || slug)}\nsource: ${JSON.stringify(body.source_name || "")}\nurl: ${JSON.stringify(body.url || "")}\narchived_at: ${new Date().toISOString()}\n---\n\n# ${body.title || slug}\n\n原文：${body.url || ""}\n\n${body.summary || ""}\n${hlBlock}`;
      fs.writeFileSync(full, md, "utf8");
      return sendJson(res, 200, { path: rel });
    }
    if (p === "/api/reader/highlights") {
      const list = readJson(HIGHLIGHTS_FILE, []);
      if (req.method === "POST") {
        const body = JSON.parse(await readBody(req));
        const item = {
          id: `hl-${Date.now()}`,
          url: String(body.url || ""),
          page_title: String(body.page_title || ""),
          excerpt: String(body.excerpt || ""),
          comment: String(body.comment || ""),
          linked_doc_path: body.linked_doc_path || null,
          created_at: new Date().toISOString(),
        };
        list.unshift(item);
        writeJson(HIGHLIGHTS_FILE, list.slice(0, 400));
        return sendJson(res, 200, item);
      }
      const filterUrl = url.searchParams.get("url");
      return sendJson(res, 200, filterUrl ? list.filter((x) => x.url === filterUrl) : list);
    }

    // Live NASDAQ + S&P 500 + Berkshire K-Line Wallpaper endpoints
    if (p === "/api/wallpaper/kline" && req.method === "POST") {
      const py = whichBin("python3") || whichBin("python") || "python3";
      const script = path.join(VAULT, "mobile/scripts/generate_kline_wallpaper.py");
      if (!fs.existsSync(script)) return sendJson(res, 404, { detail: "Wallpaper script missing" });
      const out = await new Promise((resolve) => {
        const child = spawn(py, [script, "--mode", "both"], { cwd: VAULT, env: loadClaudeDeepSeekEnv(), stdio: ["ignore", "pipe", "pipe"] });
        let stdout = ""; let stderr = "";
        child.stdout.on("data", (d) => (stdout += d.toString()));
        child.stderr.on("data", (d) => (stderr += d.toString()));
        child.on("close", (code) => resolve({ ok: code === 0, stdout: stdout.trim(), stderr: stderr.trim() }));
      });
      if (!out.ok) return sendJson(res, 500, { detail: out.stderr || "Wallpaper generation failed" });
      try { return sendJson(res, 200, JSON.parse(out.stdout)); } catch { return sendJson(res, 200, { ok: true, raw: out.stdout }); }
    }
    if ((p === "/api/wallpaper/kline.png" || p === "/api/wallpaper/kline.svg") && req.method === "GET") {
      const mode = url.searchParams.get("mode") === "portrait" ? "portrait" : "landscape";
      const ext = p.endsWith(".svg") ? "svg" : "png";
      const fp = path.join(WALLPAPER_DIR, `kline-wallpaper-${mode}.${ext}`);
      if (!fs.existsSync(fp)) return sendJson(res, 404, { detail: "Wallpaper not generated yet; POST /api/wallpaper/kline first" });
      res.writeHead(200, { "Content-Type": MIME[`.${ext}`], "Access-Control-Allow-Origin": "*" });
      return fs.createReadStream(fp).pipe(res);
    }

    // Invest / Longbridge standalone APIs (live Longbridge OpenAPI bridge + full Portfolio & Watchlist CRUD)
    if (p === "/api/invest/health") {
      return sendJson(res, 200, await checkLongbridgeEnv());
    }
    if (p === "/api/account") {
      return sendJson(res, 200, await computeLiveAccount());
    }
    if (p === "/api/portfolio/cash" && req.method === "PUT") {
      const body = JSON.parse(await readBody(req));
      const cur = await computeLiveAccount();
      const next = { ...cur, cash_balance: String(Number(body.cash_balance || 0).toFixed(2)), buying_power: String(Number(body.cash_balance || 0).toFixed(2)) };
      writeJson(PORTFOLIO_FILE, next);
      return sendJson(res, 200, await computeLiveAccount(next));
    }
    if (p === "/api/portfolio/positions" && req.method === "POST") {
      const body = JSON.parse(await readBody(req));
      const sym = String(body.symbol || "").trim().toUpperCase();
      if (!sym) return sendJson(res, 400, { detail: "symbol 不能为空" });
      const cur = await computeLiveAccount();
      const list = Array.isArray(cur.positions) ? [...cur.positions] : [];
      const idx = list.findIndex((x) => String(x.symbol).toUpperCase() === sym);
      const item = {
        symbol: sym,
        name_en: sym,
        name_cn: null,
        asset_type: "EQUITY",
        quantity: String(body.quantity),
        average_price: String(body.avg_cost),
        current_price: String(body.avg_cost),
        market_value: "0",
        cost_basis: "0",
        notes: String(body.notes || ""),
      };
      if (idx >= 0) list[idx] = { ...list[idx], ...item };
      else list.push(item);
      const next = { ...cur, positions: list, positions_count: list.length };
      writeJson(PORTFOLIO_FILE, next);
      return sendJson(res, 200, await computeLiveAccount(next));
    }
    if (p.startsWith("/api/portfolio/positions/") && req.method === "DELETE") {
      const sym = decodeURIComponent(p.slice("/api/portfolio/positions/".length)).trim().toUpperCase();
      const cur = await computeLiveAccount();
      const list = (cur.positions || []).filter((x) => String(x.symbol).toUpperCase() !== sym);
      const next = { ...cur, positions: list, positions_count: list.length };
      writeJson(PORTFOLIO_FILE, next);
      return sendJson(res, 200, await computeLiveAccount(next));
    }
    if (p === "/api/portfolio/snapshot" && req.method === "POST") {
      const live = await computeLiveAccount();
      const snap = loadSnapshot();
      const hist = Array.isArray(snap.portfolio_history) ? [...snap.portfolio_history] : [];
      hist.push({
        recorded_at: new Date().toISOString(),
        total_equity: live.total_equity,
        cash_balance: live.cash_balance,
        unrealized_pnl: live.unrealized_pnl || "0",
      });
      writeJson(SNAPSHOT_FILE, { ...snap, account: live, portfolio_history: hist.slice(-200) });
      return sendJson(res, 200, hist.slice(-200));
    }
    if (p === "/api/portfolio/history") {
      return sendJson(res, 200, loadSnapshot().portfolio_history || []);
    }
    if (p === "/api/watchlist" && req.method === "GET") {
      return sendJson(res, 200, loadSnapshot().watchlist || ["AAPL.US", "MSFT.US", "GOOG.US", "NVDA.US"]);
    }
    if (p === "/api/watchlist" && req.method === "POST") {
      const body = JSON.parse(await readBody(req));
      const sym = String(body.symbol || "").trim().toUpperCase();
      const snap = loadSnapshot();
      const wl = Array.from(new Set([...(snap.watchlist || []), sym].filter(Boolean)));
      writeJson(SNAPSHOT_FILE, { ...snap, watchlist: wl });
      return sendJson(res, 200, wl);
    }
    if (p.startsWith("/api/watchlist/") && !p.endsWith("/snapshots") && req.method === "DELETE") {
      const sym = decodeURIComponent(p.slice("/api/watchlist/".length)).trim().toUpperCase();
      const snap = loadSnapshot();
      const wl = (snap.watchlist || []).filter((s) => String(s).toUpperCase() !== sym);
      writeJson(SNAPSHOT_FILE, { ...snap, watchlist: wl });
      return sendJson(res, 200, wl);
    }
    if (p === "/api/watchlist/snapshots") {
      const snap = loadSnapshot();
      const cachedList = snap.watchlist_snapshots || [];
      const syms = (snap.watchlist && snap.watchlist.length ? snap.watchlist : cachedList.map((x) => x.symbol)).filter(Boolean);
      if (syms.length > 0) {
        try {
          const qMap = await fetchLongbridgeQuotesBatch(syms);
          if (qMap.size > 0) {
            const metaBySym = new Map(cachedList.map((x) => [String(x.symbol || "").toUpperCase(), x]));
            const nowIso = new Date().toISOString();
            const merged = syms.map((s) => {
              const u = String(s).toUpperCase();
              const live = qMap.get(u);
              const meta = metaBySym.get(u) || {};
              return {
                symbol: u,
                name_en: meta.name_en || u,
                name_cn: meta.name_cn || null,
                exchange: meta.exchange || (u.endsWith(".HK") ? "HK" : "US"),
                last: live?.last ?? meta.last ?? null,
                previous_close: live?.prev_close ?? meta.previous_close ?? null,
                timestamp: nowIso,
                source: live ? "longbridge-live" : "snapshot",
              };
            });
            return sendJson(res, 200, merged);
          }
        } catch {}
      }
      return sendJson(res, 200, cachedList);
    }
    if (p.startsWith("/api/quotes/")) {
      const sym = decodeURIComponent(p.slice("/api/quotes/".length)).trim().toUpperCase();
      try {
        const qMap = await fetchLongbridgeQuotesBatch([sym]);
        const live = qMap.get(sym);
        if (live && live.last) {
          const info = (live.name_en && live.name_en !== sym) ? live : await fetchLongbridgeStaticInfo(sym);
          const cachedMeta = (loadSnapshot().watchlist_snapshots || []).find((x) => String(x.symbol).toUpperCase() === sym) || {};
          return sendJson(res, 200, {
            symbol: sym,
            name_en: info?.name_en || cachedMeta.name_en || sym,
            name_cn: info?.name_cn || info?.name_hk || cachedMeta.name_cn || null,
            exchange: info?.exchange || cachedMeta.exchange || (sym.endsWith(".HK") ? "HK" : "US"),
            last: String(live.last),
            previous_close: live.prev_close ? String(live.prev_close) : null,
            open: live.open ? String(live.open) : null,
            high: live.high ? String(live.high) : null,
            low: live.low ? String(live.low) : null,
            volume: Number(live.volume ?? 0),
            change_percentage: live.change_percentage ?? null,
            post_market: live.post_market ?? null,
            pre_market: live.pre_market ?? null,
            overnight: live.overnight ?? null,
            timestamp: new Date().toISOString(),
            source: "longbridge-live",
          });
        }
      } catch {}
      try {
        const { meta } = await fetchYahooChart(sym, "day", 5);
        const last = Number(meta.regularMarketPrice ?? 0);
        const prev = Number(meta.chartPreviousClose ?? last);
        return sendJson(res, 200, {
          symbol: sym,
          name_en: meta.shortName || meta.longName || sym,
          name_cn: null,
          exchange: meta.exchangeName || "US",
          last: last.toFixed(3),
          previous_close: prev.toFixed(3),
          open: meta.regularMarketOpen != null ? String(meta.regularMarketOpen) : null,
          high: meta.regularMarketDayHigh != null ? String(meta.regularMarketDayHigh) : null,
          low: meta.regularMarketDayLow != null ? String(meta.regularMarketDayLow) : null,
          volume: Number(meta.regularMarketVolume ?? 0),
          timestamp: new Date().toISOString(),
          source: "yahoo-fallback",
        });
      } catch {
        const cached = (loadSnapshot().watchlist_snapshots || []).find((x) => x.symbol === sym);
        return sendJson(res, 200, cached || { symbol: sym, name_en: sym, name_cn: null, exchange: "US", last: "0", previous_close: "0", open: null, high: null, low: null, volume: 0, timestamp: new Date().toISOString() });
      }
    }
    if (p.startsWith("/api/candles/")) {
      const sym = decodeURIComponent(p.slice("/api/candles/".length)).trim().toUpperCase();
      const period = url.searchParams.get("period") || "day";
      const count = Number(url.searchParams.get("count") || 96);
      try {
        const lbCandles = await fetchLongbridgeCandles(sym, period, count);
        if (lbCandles.length > 0) return sendJson(res, 200, lbCandles);
      } catch {}
      try {
        const { candles } = await fetchYahooChart(sym, period, count);
        if (candles.length > 0) {
          return sendJson(res, 200, candles.map((c) => ({
            timestamp: new Date(c.time * 1000).toISOString(),
            open: String(c.open),
            high: String(c.high),
            low: String(c.low),
            close: String(c.close),
            volume: c.volume,
          })));
        }
      } catch {}
      const byPeriod = loadSnapshot().candles_cache?.[sym];
      const cached = Array.isArray(byPeriod?.[period]) ? byPeriod[period] : [];
      return sendJson(res, 200, cached.slice(-count));
    }
    // Tablet Local Agents (Claude Code DeepSeek + Live Longbridge CLI)
    if (p === "/api/agent/login" && req.method === "POST") {
      const body = JSON.parse((await readBody(req)) || "{}");
      const code = String(body.auth_code || "").trim();
      const lbBin = whichBin("longbridge");
      if (!lbBin || !code) return sendJson(res, 400, { detail: "请提供有效的长桥授权码" });
      await new Promise((resolve, reject) => {
        const ch = spawn(lbBin, ["auth", "login", "--auth-code", code], { env: { ...process.env, LONGBRIDGE_REGION: LB_REGION }, stdio: ["ignore", "pipe", "pipe"] });
        let err = "";
        ch.stderr.on("data", (d) => (err += d.toString()));
        ch.on("close", (c) => (c === 0 ? resolve() : reject(new Error(err || `exit ${c}`))));
      });
      lbCache.delete("auth_status");
      return sendJson(res, 200, await fetchLongbridgeAuthStatus());
    }
    if (p === "/api/agent/status") {
      const claudeBin = whichBin("claude");
      const env = loadClaudeDeepSeekEnv();
      const claudeReady = Boolean(claudeBin && (env.ANTHROPIC_AUTH_TOKEN || env.ANTHROPIC_API_KEY));
      const lbAuth = await fetchLongbridgeAuthStatus();
      const ready = claudeReady || lbAuth.authenticated;
      return sendJson(res, 200, {
        cli_available: Boolean(claudeBin || lbAuth.cli_available),
        authenticated: ready,
        status: ready ? "ready" : "unconfigured",
        dc_region: lbAuth.authenticated ? `LB-${lbAuth.dc_region || "GLOBAL"} + DeepSeek` : "tablet-claude-deepseek",
        logged_in_at: lbAuth.logged_in_at || (ready ? Math.floor(Date.now() / 1000) : null),
        packages_count: lbAuth.packages_count || (claudeReady ? 3 : 0),
        longbridge_authenticated: lbAuth.authenticated,
        claude_ready: claudeReady,
        detail: ready
          ? `Longbridge (${lbAuth.authenticated ? `已连通 · ${lbAuth.packages_count} 行情包` : "未登录"}) + Claude Code (${claudeReady ? (env.ANTHROPIC_MODEL || "deepseek") : "未配置"})`
          : "请先配置 ~/.claude/settings.json 或 longbridge CLI",
      });
    }
    if (p === "/api/agent/list") {
      const claudeBin = whichBin("claude");
      const localAgents = claudeBin
        ? [
            {
              uid: "claude-invest-analyst",
              name: "投研分析 Agent (Claude DeepSeek + 长桥实时行情)",
              description: "实时拉取长桥行情/估值/资金流与本机持仓，由 Claude Code CLI + DeepSeek 深度分析个股与组合风险",
              mode: "invest",
            },
            {
              uid: "claude-wiki-agent",
              name: "Vault 知识库 Agent (Claude · DeepSeek)",
              description: "直接检索、总结并编辑平板本地 MyWiki Markdown 笔记与双链库",
              mode: "vault",
            },
            {
              uid: "claude-daily-brief",
              name: "今日规划与简报 Agent (Claude · DeepSeek)",
              description: "读取任务池、重要时间点、WHV 与简报，生成可执行行动建议",
              mode: "daily",
            },
          ]
        : [];
      let lbAgents = [];
      try {
        const cachedLb = getLbCached("lb_agents", 600000);
        if (cachedLb) {
          lbAgents = cachedLb;
        } else {
          const val = await runLongbridgeJson(["agent", "list", "--format", "json"], 15000);
          lbAgents = (Array.isArray(val?.agents) ? val.agents : [])
            .filter((a) => a.is_published !== false)
            .slice(0, 8)
            .map((a) => ({
              uid: `lb:${a.uid}`,
              name: `[长桥] ${a.name || a.uid}`,
              description: a.description || "",
              mode: a.mode || "agentic_chat",
            }));
          setLbCached("lb_agents", lbAgents);
        }
      } catch {}
      return sendJson(res, 200, { agents: [...localAgents, ...lbAgents] });
    }
    if (p === "/api/agent/chat" && req.method === "POST") {
      const body = JSON.parse((await readBody(req)) || "{}");
      const agentUid = String(body.agent_uid || "claude-invest-analyst");
      const query = String(body.query || "").trim();
      if (!query) return sendJson(res, 400, { detail: "query 不能为空" });
      const t0 = Date.now();
      // Route Longbridge native agent UIDs (`lb:<uid>`) directly to Longbridge CLI
      if (agentUid.startsWith("lb:")) {
        const realUid = agentUid.slice(3);
        try {
          const lbArgs = ["agent", "chat", realUid, "--format", "json", "--lang", "zh-CN"];
          if (body.chat_uid && body.parent_message_id) {
            lbArgs.push("--chat-uid", String(body.chat_uid), "--parent-message-id", String(body.parent_message_id));
          }
          lbArgs.push(query);
          const lbRes = await runLongbridgeJson(lbArgs, 120000);
          return sendJson(res, 200, lbRes);
        } catch (err) {
          return sendJson(res, 200, {
            chat_uid: body.chat_uid || agentUid,
            message_id: `msg-${Date.now()}`,
            status: "error",
            answer: `长桥 Agent 调用失败：${err.message}`,
            further_questions: [],
            elapsed_time: Math.round((Date.now() - t0) / 100) / 10,
            references: [],
          });
        }
      }
      const snap = loadSnapshot();
      let sysContext = "";
      let allowWrites = false;
      if (agentUid === "claude-invest-analyst") {
        const acct = readJson(PORTFOLIO_FILE, null) || snap.account || {};
        const tickers = Array.from(new Set((query.match(/\b[A-Z]{1,5}\.(?:US|HK)\b|\b\d{1,5}\.HK\b/gi) || []).map((s) => s.toUpperCase()))).slice(0, 4);
        let liveSnippet = "";
        if (tickers.length > 0) {
          try {
            const qm = await fetchLongbridgeQuotesBatch(tickers);
            const lines = [];
            for (const tk of tickers) {
              const q = qm.get(tk);
              if (q) lines.push(`${tk}: 最新 ${q.last}, 昨收 ${q.prev_close}, 涨跌幅 ${q.change_percentage}%, 成交量 ${q.volume}`);
            }
            if (lines.length) liveSnippet = `\n长桥实时行情（${LB_REGION}）：\n${lines.join("\n")}`;
          } catch {}
        }
        const wl = (snap.watchlist_snapshots || []).slice(0, 12).map((w) => `${w.symbol}: ${w.last || "-"}`).join(", ");
        const feeds = (snap.feeds?.items || []).slice(0, 8).map((f) => `- ${f.title}`).join("\n");
        sysContext = `你是运行在用户平板本地的投研分析 Agent（Claude Code CLI · DeepSeek + 长桥实时行情）。\n当前账户概览：总资产 ${acct.total_equity || "未知"}，现金 ${acct.cash_balance || "未知"}，持仓数 ${acct.positions_count ?? (acct.positions?.length || 0)}。\n持仓明细：${JSON.stringify((acct.positions || []).slice(0, 15))}\n自选快照：${wl || "暂无"}${liveSnippet}\n最新财经标题：\n${feeds || "暂无"}\n请给出客观、结构化的中文投研分析，不编造未提供的数据。`;
      } else if (agentUid === "claude-daily-brief") {
        const tasks = loadTasks().filter((t) => t.status !== "done" && t.status !== "cancelled").slice(0, 20);
        const ms = loadMilestones().filter((m) => m.days_until >= 0).slice(0, 8);
        sysContext = `你是运行在用户平板本地的个人日程与任务规划 Agent（Claude Code CLI · DeepSeek）。今日日期：${todayIso()}。\n未完成任务：${JSON.stringify(tasks.map((t) => ({ id: t.id, title: t.title, due: t.due, priority: t.priority })))}\n近期里程碑：${JSON.stringify(ms.map((m) => ({ date: m.date, title: m.title, days_until: m.days_until })))}\n请基于真实数据给出清晰中文行动建议。`;
      } else {
        allowWrites = true;
        sysContext = `你是运行在用户平板本地的 MyWiki Vault 知识库 Agent（Claude Code CLI · DeepSeek），工作目录为 ${VAULT}。可直接阅读或按要求更新 Vault 内的 Markdown 笔记。`;
      }
      const ai = await runClaudeCli(`${sysContext}\n\n用户问题：\n${query}`, { allowWrites, timeoutMs: 110000 });
      const elapsed = Math.round((Date.now() - t0) / 100) / 10;
      return sendJson(res, 200, {
        chat_uid: body.chat_uid || `tablet-${agentUid}`,
        message_id: `msg-${Date.now()}`,
        status: ai.ok ? "done" : "error",
        answer: ai.ok ? ai.stdout : `Agent 调用失败：${ai.stderr || `exit ${ai.code}`}`,
        further_questions: [],
        elapsed_time: elapsed,
        references: [],
      });
    }
    if (p.startsWith("/api/agent/intel/")) {
      const sym = decodeURIComponent(p.slice("/api/agent/intel/".length)).trim().toUpperCase();
      const cacheKey = `intel:${sym}`;
      const cachedIntel = getLbCached(cacheKey, 60000);
      if (cachedIntel) return sendJson(res, 200, cachedIntel);

      try {
        const bridgeIntel = await fetchLbBridge(`/intel?symbol=${encodeURIComponent(sym)}`, 12000);
        if (bridgeIntel && (bridgeIntel.market_temp || bridgeIntel.calc || bridgeIntel.news?.length)) {
          return sendJson(res, 200, setLbCached(cacheKey, bridgeIntel));
        }
      } catch {}

      const market = sym.endsWith(".HK") ? "HK" : "US";
      const isIndex = sym.startsWith(".");
      const safeLb = (args) => runLongbridgeJson(args, 15000).catch(() => null);
      const [tempRaw, calcRaw, capRaw, repRaw, newsRaw, filingRaw] = await Promise.all([
        safeLb(["market-temp", market, "--format", "json"]),
        isIndex ? Promise.resolve(null) : safeLb(["calc-index", sym, "--format", "json"]),
        isIndex ? Promise.resolve(null) : safeLb(["capital", sym, "--format", "json"]),
        isIndex ? Promise.resolve(null) : safeLb(["financial-report", sym, "--latest", "--format", "json"]),
        safeLb(["news", sym, "--format", "json", "--lang", "zh-CN"]),
        isIndex ? Promise.resolve(null) : safeLb(["filing", sym, "--format", "json"]),
      ]);

      let market_temp = null;
      if (Array.isArray(tempRaw)) {
        const findField = (k) => tempRaw.find((x) => x.field === k)?.value ?? null;
        const toInt = (v) => (v != null && !Number.isNaN(Number(v)) ? Math.round(Number(v)) : null);
        market_temp = {
          market: findField("Market") || market,
          temperature: toInt(findField("Temperature")),
          valuation: toInt(findField("Valuation")),
          sentiment: toInt(findField("Sentiment")),
          description: findField("Description"),
        };
      }
      const calc = Array.isArray(calcRaw) ? (calcRaw[0] ?? null) : calcRaw;
      const lbNews = Array.isArray(newsRaw) ? newsRaw.slice(0, 10) : [];
      const snap = loadSnapshot();
      const fallbackNews = lbNews.length > 0
        ? lbNews
        : (snap.feeds?.items || [])
            .filter((it) => `${it.title} ${it.summary || ""}`.toUpperCase().includes(sym.split(".")[0].toUpperCase()))
            .slice(0, 8)
            .map((it) => ({ id: String(it.id || it.url), title: it.title, url: it.url, published_at: it.published_at || it.fetched_at }));
      const filings = Array.isArray(filingRaw) ? filingRaw.slice(0, 8) : [];
      const bundle = {
        symbol: sym,
        market_temp,
        calc,
        capital: capRaw,
        report: repRaw,
        news: fallbackNews,
        filings,
      };
      return sendJson(res, 200, setLbCached(cacheKey, bundle));
    }

    // ACP Providers & Sessions (Claude Code CLI & Gemini CLI directly on Xiaomi 14 Termux!)
    if (p === "/api/acp/providers") return sendJson(res, 200, detectProviders());
    if (p === "/api/acp/sessions" && req.method === "GET") return sendJson(res, 200, loadSessions().sessions);
    if (p === "/api/acp/sessions" && req.method === "POST") {
      const body = JSON.parse(await readBody(req));
      const store = loadSessions();
      const s = {
        session_id: crypto.randomUUID(),
        provider: body.provider || "claude",
        title: body.title || "手机本地对话",
        external_session_id: null,
        created_at: new Date().toISOString(),
        updated_at: new Date().toISOString(),
      };
      store.sessions.unshift(s);
      store.events[s.session_id] = [];
      saveSessions(store);
      return sendJson(res, 200, s);
    }
    if (p.startsWith("/api/acp/sessions/") && p.endsWith("/events")) {
      const sid = decodeURIComponent(p.slice("/api/acp/sessions/".length, -"/events".length));
      return sendJson(res, 200, loadSessions().events[sid] || []);
    }
    if (p.startsWith("/api/acp/sessions/") && p.endsWith("/revert") && req.method === "POST") {
      const sid = decodeURIComponent(p.slice("/api/acp/sessions/".length, -"/revert".length));
      const body = JSON.parse((await readBody(req)) || "{}");
      const targetId = Number(body.event_id || 0);
      const store = loadSessions();
      const evs = store.events[sid] || [];
      const cutIdx = evs.findIndex((e) => Number(e.id) === targetId);
      const nextEvs = cutIdx >= 0 ? evs.slice(0, cutIdx) : evs;
      store.events[sid] = nextEvs;
      saveSessions(store);
      return sendJson(res, 200, { ok: true, events: nextEvs });
    }
    if (p.startsWith("/api/acp/sessions/") && req.method === "DELETE") {
      const sid = decodeURIComponent(p.slice("/api/acp/sessions/".length));
      const store = loadSessions();
      store.sessions = store.sessions.filter((s) => s.session_id !== sid);
      delete store.events[sid];
      saveSessions(store);
      return sendJson(res, 200, { ok: true });
    }

    if (p.startsWith("/api/")) {
      return sendJson(res, 404, { detail: `Endpoint not available in phone local mode: ${p}` });
    }
    return serveStatic(res, p);
  } catch (err) {
    return sendJson(res, 500, { detail: err.message });
  }
});

// RFC 6455 WebSocket upgrade for /ws/acp/:id (streams local Termux Claude Code CLI / Gemini CLI)
server.on("upgrade", (req, socket) => {
  const key = req.headers["sec-websocket-key"];
  if (!key) { socket.destroy(); return; }
  const accept = crypto.createHash("sha1").update(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").digest("base64");
  socket.write(
    "HTTP/1.1 101 Switching Protocols\r\n" +
    "Upgrade: websocket\r\n" +
    "Connection: Upgrade\r\n" +
    `Sec-WebSocket-Accept: ${accept}\r\n\r\n`
  );

  const url = new URL(req.url || "/", `http://${HOST}:${PORT}`);
  const sid = decodeURIComponent(url.pathname.replace(/^\/ws\/acp\//, ""));
  let buf = Buffer.alloc(0);
  let activeChild = null;

  socket.on("data", (chunk) => {
    buf = Buffer.concat([buf, chunk]);
    const { msgs, rest } = parseWsFrames(buf);
    buf = rest;
    for (const m of msgs) {
      if (m.close) { socket.end(); return; }
      if (!m.text) continue;
      let payload;
      try { payload = JSON.parse(m.text); } catch { continue; }
      if (payload.type === "cancel") {
        if (activeChild) { try { activeChild.kill(); } catch {} activeChild = null; }
        wsSendFrame(socket, JSON.stringify({ kind: "done", data: { cancelled: true } }));
        continue;
      }
      const prompt = String(payload.prompt || "").trim();
      if (!prompt) continue;
      const contextFiles = Array.isArray(payload.context_files) ? payload.context_files.slice(0, 4) : [];
      const ctxSnippets = [];
      for (const rel of contextFiles) {
        try {
          const full = safeResolve(String(rel));
          if (!fs.existsSync(full) || !fs.statSync(full).isFile()) continue;
          let content = fs.readFileSync(full, "utf8");
          // Compact inline ```ink JSON blocks so handwriting coordinates don't waste LLM tokens
          content = content.replace(/```ink\s*\n([\s\S]*?)\n```/g, (_, rawInk) => {
            try {
              const parsed = JSON.parse(rawInk.trim());
              const n = Array.isArray(parsed.strokes) ? parsed.strokes.length : 0;
              return `[内嵌手写画布: ${n} 条笔画, ${parsed.paper || "grid"} 纸张, 高度 ${parsed.h || 560}px]`;
            } catch {
              return "[内嵌手写画布]";
            }
          });
          ctxSnippets.push(`--- 文件: ${rel} ---\n${content.slice(0, 8000)}`);
        } catch {}
      }
      const effectivePrompt = ctxSnippets.length > 0
        ? `以下是用户附加的本地 Vault 文档上下文：\n\n${ctxSnippets.join("\n\n")}\n\n用户请求：\n${prompt}`
        : prompt;

      const store = loadSessions();
      const sess = store.sessions.find((s) => s.session_id === sid);
      const provider = sess?.provider || "claude";
      const bin = provider.startsWith("gemini") ? "gemini" : "claude";
      const binPath = whichBin(bin);

      const evs = store.events[sid] || [];
      evs.push({ id: Date.now(), session_id: sid, kind: "user", payload_json: JSON.stringify({ text: prompt, context_files: contextFiles }), created_at: new Date().toISOString() });
      store.events[sid] = evs;
      saveSessions(store);

      if (!binPath) {
        wsSendFrame(socket, JSON.stringify({ kind: "error", data: { message: `平板 Termux 中尚未安装 ${bin} CLI，请先运行 bash /sdcard/Documents/my-wiki/mobile/scripts/termux-setup.sh` } }));
        wsSendFrame(socket, JSON.stringify({ kind: "done", data: {} }));
        continue;
      }

      const allowWrites = Boolean(payload.allow_writes);
      const engineLabel = bin === "gemini" ? "Gemini CLI" : "Claude Code (DeepSeek)";
      wsSendFrame(socket, JSON.stringify({ kind: "status", data: { text: `正在平板本地 Termux 中调用 ${engineLabel}${allowWrites ? " · 可编辑 Vault" : " · 只读"}...`, message: `正在平板本地 Termux 中调用 ${engineLabel}...` } }));
      const baseArgs = ["-p", effectivePrompt, "--output-format", "text"];
      if (bin === "claude") {
        if (allowWrites) baseArgs.push("--permission-mode", "acceptEdits");
        else baseArgs.push("--tools", "");
      } else if (bin === "gemini") {
        baseArgs.push("--approval-mode", allowWrites ? "auto_edit" : "plan");
      }
      const { spawnCmd, spawnArgs } = buildClaudeSpawn(binPath, baseArgs);
      const child = spawn(spawnCmd, spawnArgs, { cwd: VAULT, env: loadClaudeDeepSeekEnv(), stdio: ["ignore", "pipe", "pipe"] });
      activeChild = child;
      let fullOut = "";

      child.stdout.on("data", (d) => {
        const chunkText = d.toString();
        fullOut += chunkText;
        wsSendFrame(socket, JSON.stringify({ kind: "delta", data: { text: chunkText } }));
      });
      child.stderr.on("data", (d) => {
        const errText = d.toString();
        if (errText.trim()) {
          fullOut += "\n" + errText;
          wsSendFrame(socket, JSON.stringify({ kind: "status", data: { text: errText.trim().slice(0, 200), message: errText.trim().slice(0, 200) } }));
        }
      });
      child.on("close", (code) => {
        activeChild = null;
        const st = loadSessions();
        const list = st.events[sid] || [];
        list.push({ id: Date.now() + 1, session_id: sid, kind: code === 0 ? "assistant" : "error", payload_json: JSON.stringify({ text: fullOut.trim() || `(退出码 ${code})` }), created_at: new Date().toISOString() });
        st.events[sid] = list;
        const cur = st.sessions.find((s) => s.session_id === sid);
        if (cur) {
          if (!cur.title || cur.title === "手机本地对话" || cur.title === "新对话") cur.title = prompt.slice(0, 28);
          cur.updated_at = new Date().toISOString();
        }
        saveSessions(st);
        wsSendFrame(socket, JSON.stringify({ kind: "done", data: { code } }));
      });
    }
  });
  socket.on("close", () => { if (activeChild) { try { activeChild.kill(); } catch {} } });
});

server.listen(PORT, HOST, () => {
  console.log(`[MyWiki Phone Local] http://${HOST}:${PORT} | static=${STATIC_DIR} | vault=${VAULT}`);
});
