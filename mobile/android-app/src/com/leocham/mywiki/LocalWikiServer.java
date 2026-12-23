package com.leocham.mywiki;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Self-contained embedded HTTP server inside MyWiki APK (127.0.0.1:8792).
 * Guarantees MyWiki works 100% offline/unplugged even if Mac is off AND Termux was killed by HyperOS.
 */
public class LocalWikiServer {
    public static final int DEFAULT_PORT = 8792;
    private static final String VAULT_PATH = "/sdcard/Documents/my-wiki";
    private static final Set<String> SKIP_DIRS = new HashSet<>(Arrays.asList(
            ".git", "node_modules", "target", ".venv", "venv", ".obsidian", ".idea",
            "build", "trading-platform", "assistant-studio", "rust-remote-office", "mobile", ".agentero",
            ".agents", ".claude", ".cursor", ".github", "__pycache__"
    ));

    private final int port;
    private final File vaultDir;
    private final android.content.res.AssetManager webAssets;
    private final File snapshotFile;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private ServerSocket serverSocket;
    private volatile boolean running = false;

    public LocalWikiServer(int port, android.content.res.AssetManager webAssets) {
        this.port = port;
        this.vaultDir = new File(VAULT_PATH);
        this.webAssets = webAssets;
        this.snapshotFile = new File(vaultDir, "mobile/cache/snapshot.json");
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        pool.execute(() -> {
            try {
                serverSocket = new ServerSocket();
                serverSocket.setReuseAddress(true);
                serverSocket.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 32);
                while (running) {
                    Socket sock = serverSocket.accept();
                    pool.execute(() -> handleClient(sock));
                }
            } catch (IOException ignored) {
            }
        });
    }

    public synchronized void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }
        pool.shutdownNow();
    }

    private void handleClient(Socket sock) {
        try {
            sock.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = new BufferedOutputStream(sock.getOutputStream());

            String reqLine = readLine(in);
            if (reqLine == null || reqLine.isEmpty()) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String rawTarget = parts[1];

            int contentLen = 0;
            String headerLine;
            while ((headerLine = readLine(in)) != null && !headerLine.isEmpty()) {
                int colon = headerLine.indexOf(':');
                if (colon > 0 && headerLine.substring(0, colon).trim().equalsIgnoreCase("content-length")) {
                    try {
                        contentLen = Integer.parseInt(headerLine.substring(colon + 1).trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
            }

            String bodyStr = "";
            if (contentLen > 0 && contentLen < 4 * 1024 * 1024) {
                byte[] buf = new byte[contentLen];
                int read = 0;
                while (read < contentLen) {
                    int n = in.read(buf, read, contentLen - read);
                    if (n < 0) break;
                    read += n;
                }
                bodyStr = new String(buf, 0, read, StandardCharsets.UTF_8);
            }

            if ("OPTIONS".equalsIgnoreCase(method)) {
                sendBytes(out, 204, "text/plain", new byte[0]);
                return;
            }

            String path = rawTarget;
            String query = "";
            int qIdx = rawTarget.indexOf('?');
            if (qIdx >= 0) {
                path = rawTarget.substring(0, qIdx);
                query = rawTarget.substring(qIdx + 1);
            }
            Map<String, String> qs = parseQuery(query);

            if (path.startsWith("/api/")) {
                handleApi(method, path, qs, bodyStr, out);
            } else {
                serveStatic(path, out);
            }
        } catch (Exception ignored) {
        } finally {
            try { sock.close(); } catch (IOException ignored) {}
        }
    }

    private void handleApi(String method, String path, Map<String, String> qs, String bodyStr, OutputStream out) throws Exception {
        if ("/api/health".equals(path)) {
            JSONArray files = scanVaultFiles(null);
            JSONObject snap = loadSnapshot();
            JSONObject res = new JSONObject();
            res.put("app", "MyWiki 手机内置引擎");
            res.put("port", port);
            res.put("vault_root", VAULT_PATH);
            res.put("db_path", "Android Embedded");
            res.put("indexed_files", files.length());
            res.put("northstar_url", "http://127.0.0.1:" + port);
            res.put("northstar_online", snap.has("account") || snap.has("watchlist"));
            res.put("invest_ready", snap.has("account") || snap.has("watchlist"));
            res.put("providers", buildProviders());
            sendJson(out, 200, res.toString());
            return;
        }

        if ("/api/today".equals(path)) {
            JSONArray tasks = loadTasks();
            String today = todayIso();
            JSONArray dueToday = new JSONArray();
            JSONArray overdue = new JSONArray();
            JSONArray up7 = new JSONArray();
            JSONArray up14 = new JSONArray();
            int todoOpen = 0;
            int totalOpen = 0;
            String d7 = addDaysIso(today, 7);
            String d14 = addDaysIso(today, 14);
            for (int i = 0; i < tasks.length(); i++) {
                JSONObject t = tasks.getJSONObject(i);
                String st = t.optString("status", "todo");
                if ("done".equals(st) || "cancelled".equals(st)) continue;
                totalOpen++;
                if ("todo".equals(t.optString("source"))) todoOpen++;
                String due = t.optString("due", "");
                if (!due.isEmpty() && !"null".equals(due)) {
                    if (due.equals(today)) dueToday.put(t);
                    else if (due.compareTo(today) < 0) overdue.put(t);
                    if (due.compareTo(today) >= 0 && due.compareTo(d7) <= 0) up7.put(t);
                    if (due.compareTo(today) >= 0 && due.compareTo(d14) <= 0) up14.put(t);
                }
            }
            JSONObject snap = loadSnapshot();
            JSONObject res = new JSONObject();
            res.put("date", today);
            res.put("due_today", dueToday);
            res.put("overdue", overdue);
            res.put("upcoming_7d", up7);
            res.put("upcoming_14d", up14);
            res.put("milestones", loadMilestones());
            res.put("todo_open_count", todoOpen);
            res.put("total_open_count", totalOpen);
            res.put("brief", loadTodayBrief());
            res.put("scripts", new JSONArray());
            res.put("running_scripts", new JSONArray());
            res.put("recent_runs", new JSONArray());
            res.put("northstar_account", snap.opt("account"));
            res.put("finance_summary", snap.opt("finance_summary"));
            res.put("gmail_digest", snap.opt("gmail_digest"));
            File jobFile = new File(vaultDir, "job-search/companies/latest-job-watch.json");
            res.put("job_watch", jobFile.exists() ? new JSONObject(readFileStr(jobFile)) : JSONObject.NULL);
            sendJson(out, 200, res.toString());
            return;
        }

        if ("/api/tasks".equals(path) && "GET".equals(method)) {
            sendJson(out, 200, loadTasks().toString());
            return;
        }
        if ("/api/tasks/resync".equals(path)) {
            sendJson(out, 200, loadTasks().toString());
            return;
        }
        if ("/api/tasks".equals(path) && "POST".equals(method)) {
            JSONObject body = new JSONObject(bodyStr.isEmpty() ? "{}" : bodyStr);
            String id = "NT-" + String.valueOf(System.currentTimeMillis()).substring(9);
            String title = body.optString("title", "新任务");
            File todoFile = new File(vaultDir, "task/TODO.md");
            appendFileStr(todoFile, "\n- [ ] **" + id + "** · " + title + "\n");
            JSONObject created = new JSONObject();
            created.put("id", id).put("title", title).put("status", "todo")
                    .put("priority", body.optString("priority", "medium"))
                    .put("source", "todo").put("file_path", "task/TODO.md");
            sendJson(out, 200, created.toString());
            return;
        }
        if (path.startsWith("/api/tasks/") && "PATCH".equals(method)) {
            String id = URLDecoder.decode(path.substring("/api/tasks/".length()), "UTF-8");
            JSONObject body = new JSONObject(bodyStr.isEmpty() ? "{}" : bodyStr);
            JSONArray tasks = loadTasks();
            for (int i = 0; i < tasks.length(); i++) {
                JSONObject t = tasks.getJSONObject(i);
                if (id.equals(t.optString("id"))) {
                    if ("by_task".equals(t.optString("source")) && body.has("status")) {
                        File f = safeFile(t.optString("file_path"));
                        String raw = readFileStr(f);
                        String next = raw.replaceFirst("(?m)^status:\\s*.*$", "status: " + body.getString("status"));
                        writeFileStr(f, next);
                        t.put("status", body.getString("status"));
                    }
                    sendJson(out, 200, t.toString());
                    return;
                }
            }
            sendJson(out, 404, "{\"detail\":\"Task not found\"}");
            return;
        }

        if ("/api/milestones".equals(path)) {
            if ("POST".equals(method)) {
                JSONObject b = new JSONObject(bodyStr.isEmpty() ? "{}" : bodyStr);
                File mf = new File(vaultDir, "task/milestones.md");
                appendFileStr(mf, "\n| " + b.optString("date", todayIso()) + " | "
                        + b.optString("title", "新节点") + " | "
                        + b.optString("kind", "event") + " | "
                        + b.optString("tag", "") + " | "
                        + b.optString("notes", "") + " |\n");
                sendJson(out, 200, b.toString());
            } else {
                sendJson(out, 200, loadMilestones().toString());
            }
            return;
        }

        if ("/api/wallpaper/kline.png".equals(path)) {
            String mode = "portrait".equalsIgnoreCase(qs.get("mode")) ? "portrait" : "landscape";
            File wp = new File(vaultDir, "mobile/cache/wallpapers/kline-wallpaper-" + mode + ".png");
            if (wp.exists() && wp.isFile()) {
                sendBytes(out, 200, "image/png", readFileBytes(wp));
            } else {
                sendJson(out, 404, "{\"detail\":\"Wallpaper not found\"}");
            }
            return;
        }

        if ("/api/vault/files".equals(path)) {
            sendJson(out, 200, scanVaultFiles(qs.get("area")).toString());
            return;
        }
        if ("/api/vault/reindex".equals(path)) {
            JSONObject r = new JSONObject();
            r.put("indexed_files", scanVaultFiles(null).length());
            r.put("tasks_count", loadTasks().length());
            sendJson(out, 200, r.toString());
            return;
        }
        if ("/api/vault/search".equals(path)) {
            String q = qs.containsKey("q") ? qs.get("q").toLowerCase(Locale.ROOT) : "";
            JSONArray files = scanVaultFiles(null);
            JSONArray hits = new JSONArray();
            for (int i = 0; i < files.length() && hits.length() < 40; i++) {
                JSONObject f = files.getJSONObject(i);
                if (q.isEmpty() || f.optString("path").toLowerCase(Locale.ROOT).contains(q)
                        || f.optString("title").toLowerCase(Locale.ROOT).contains(q)) {
                    JSONObject h = new JSONObject();
                    h.put("path", f.optString("path")).put("title", f.optString("title"))
                            .put("area", f.optString("area")).put("snippet", f.optString("path"));
                    hits.put(h);
                }
            }
            sendJson(out, 200, hits.toString());
            return;
        }
        if ("/api/vault/asset".equals(path) && "GET".equals(method)) {
            String rel = qs.containsKey("path") ? qs.get("path") : "";
            File f = safeFile(rel);
            if (!f.exists() || f.isDirectory()) {
                sendJson(out, 404, "{\"detail\":\"Asset not found\"}");
                return;
            }
            sendBytes(out, 200, guessMime(f.getName()), readFileBytes(f));
            return;
        }
        if ("/api/vault/file".equals(path)) {
            if ("GET".equals(method)) {
                String rel = qs.containsKey("path") ? qs.get("path") : "Home.md";
                File f = safeFile(rel);
                String content = readFileStr(f);
                JSONObject d = new JSONObject();
                d.put("path", rel).put("title", f.getName().replaceAll("\\.md$", ""))
                        .put("area", rel.contains("/") ? rel.substring(0, rel.indexOf('/')) : "root")
                        .put("content", content)
                        .put("frontmatter", new JSONObject(parseFrontmatter(content)))
                        .put("tags", new JSONArray())
                        .put("mtime", f.lastModified() / 1000L)
                        .put("word_count", content.length())
                        .put("backlinks", new JSONArray())
                        .put("outgoing", new JSONArray());
                sendJson(out, 200, d.toString());
                return;
            }
            if ("PUT".equals(method)) {
                JSONObject b = new JSONObject(bodyStr);
                String rel = b.getString("path");
                String content = b.optString("content", "");
                File f = safeFile(rel);
                writeFileStr(f, content);
                JSONObject d = new JSONObject();
                d.put("path", rel).put("title", f.getName().replaceAll("\\.md$", ""))
                        .put("area", rel.contains("/") ? rel.substring(0, rel.indexOf('/')) : "root")
                        .put("content", content)
                        .put("frontmatter", new JSONObject(parseFrontmatter(content)))
                        .put("tags", new JSONArray())
                        .put("mtime", f.lastModified() / 1000L)
                        .put("word_count", content.length())
                        .put("backlinks", new JSONArray())
                        .put("outgoing", new JSONArray());
                sendJson(out, 200, d.toString());
                return;
            }
            if ("POST".equals(method)) {
                JSONObject b = new JSONObject(bodyStr);
                String title = b.optString("title", "untitled");
                String slug = title.replaceAll("[\\\\/:*?\"<>|]", "-");
                String rel = b.optString("folder", "notes") + "/" + slug + ".md";
                File f = safeFile(rel);
                if (f.getParentFile() != null) f.getParentFile().mkdirs();
                String content = "# " + title + "\n\n" + b.optString("body", "") + "\n";
                writeFileStr(f, content);
                JSONObject d = new JSONObject();
                d.put("path", rel).put("title", title)
                        .put("area", rel.contains("/") ? rel.substring(0, rel.indexOf('/')) : "root")
                        .put("content", content)
                        .put("frontmatter", new JSONObject(parseFrontmatter(content)))
                        .put("tags", new JSONArray())
                        .put("mtime", f.lastModified() / 1000L)
                        .put("word_count", content.length())
                        .put("backlinks", new JSONArray())
                        .put("outgoing", new JSONArray());
                sendJson(out, 200, d.toString());
                return;
            }
        }

        // Feeds & Reader
        if ("/api/feeds".equals(path)) {
            JSONObject snap = loadSnapshot();
            JSONObject feeds = snap.optJSONObject("feeds");
            if (feeds == null) feeds = new JSONObject().put("sources", new JSONArray()).put("items", new JSONArray());
            sendJson(out, 200, feeds.toString());
            return;
        }
        if ("/api/feeds/refresh".equals(path)) {
            sendJson(out, 200, "{\"processed\":0}");
            return;
        }
        if (path.startsWith("/api/feeds/items/")) {
            sendJson(out, 200, "{\"ok\":true}");
            return;
        }
        if ("/api/reader/highlights".equals(path)) {
            sendJson(out, 200, "[]");
            return;
        }
        if ("/api/reader".equals(path)) {
            String targetUrl = qs.get("url");
            String html = httpGet(targetUrl, 10000);
            String text = html.replaceAll("(?is)<script.*?</script>", "")
                    .replaceAll("(?is)<style.*?</style>", "")
                    .replaceAll("<[^>]+>", "\n")
                    .replaceAll("\n{3,}", "\n\n").trim();
            JSONObject r = new JSONObject();
            r.put("url", targetUrl).put("title", targetUrl)
                    .put("content_markdown", text.substring(0, Math.min(text.length(), 25000)))
                    .put("excerpt", text.substring(0, Math.min(text.length(), 300)))
                    .put("fetched_at", isoTime(System.currentTimeMillis()));
            sendJson(out, 200, r.toString());
            return;
        }

        // Embedded MyWiki investment data is read-only.
        if ("/api/invest/health".equals(path)) {
            sendJson(out, 200, "{\"snapshot_only\":true,\"longbridge_ready\":false,\"longbridge_missing\":[],\"env_file_loaded\":false,\"env_file_path\":\"Android 本地快照\"}");
            return;
        }
        if ("/api/account".equals(path)) {
            JSONObject snap = loadSnapshot();
            JSONObject acc = snap.optJSONObject("account");
            sendJson(out, 200, acc == null ? "null" : acc.toString());
            return;
        }
        if ("/api/portfolio/history".equals(path)) {
            JSONArray arr = loadSnapshot().optJSONArray("portfolio_history");
            sendJson(out, 200, (arr != null ? arr : new JSONArray()).toString());
            return;
        }
        if ("/api/watchlist".equals(path)) {
            if (!"GET".equals(method)) {
                sendJson(out, 405, "{\"detail\":\"本地快照只读\"}");
                return;
            }
            JSONArray arr = loadSnapshot().optJSONArray("watchlist");
            sendJson(out, 200, (arr != null ? arr : new JSONArray()).toString());
            return;
        }
        if ("/api/watchlist/snapshots".equals(path)) {
            JSONArray arr = loadSnapshot().optJSONArray("watchlist_snapshots");
            sendJson(out, 200, (arr != null ? arr : new JSONArray()).toString());
            return;
        }
        if (path.startsWith("/api/quotes/")) {
            String sym = URLDecoder.decode(path.substring("/api/quotes/".length()), "UTF-8");
            JSONObject q = fetchQuoteOrCache(sym);
            if (q == null) sendJson(out, 404, "{\"detail\":\"暂无该标的报价快照\"}");
            else sendJson(out, 200, q.toString());
            return;
        }
        if (path.startsWith("/api/candles/")) {
            String sym = URLDecoder.decode(path.substring("/api/candles/".length()), "UTF-8");
            JSONArray c = fetchCandlesOrCache(sym, qs.get("period"));
            sendJson(out, 200, c.toString());
            return;
        }
        if ("/api/agent/status".equals(path)) {
            sendJson(out, 200, "{\"installed\":false,\"authenticated\":false,\"detail\":\"内置离线引擎模式（打开 Termux 服务可调用本机 Claude/Gemini CLI）\"}");
            return;
        }
        if ("/api/agent/list".equals(path)) {
            sendJson(out, 200, "{\"agents\":[]}");
            return;
        }

        // ACP / Scripts endpoints
        if ("/api/acp/providers".equals(path)) {
            sendJson(out, 200, buildProviders().toString());
            return;
        }
        if ("/api/acp/sessions".equals(path)) {
            sendJson(out, 200, "[]");
            return;
        }
        if ("/api/scripts/status".equals(path)) {
            sendJson(out, 200, "{\"running\":[]}");
            return;
        }
        if ("/api/scripts/runs".equals(path)) {
            sendJson(out, 200, "[]");
            return;
        }

        sendJson(out, 404, "{\"detail\":\"Not available in embedded mode\"}");
    }

    private JSONArray buildProviders() throws Exception {
        JSONArray arr = new JSONArray();
        arr.put(new JSONObject()
                .put("id", "claude")
                .put("label", "Claude Code (需 Termux 常驻)")
                .put("protocol", "claude-stream")
                .put("available", false)
                .put("is_default", true)
                .put("detail", "当前为 APK 内置免电脑引擎；打开 Termux 运行 mywiki-daemon-start 可启用本机 Claude/Gemini CLI")
                .put("install_cmd", "mywiki-daemon-start")
                .put("capabilities", new JSONArray(Arrays.asList("手机离线可用", "Termux 本地运行"))));
        return arr;
    }

    private JSONObject fetchQuoteOrCache(String sym) throws Exception {
        JSONObject snap = loadSnapshot();
        JSONArray snaps = snap.optJSONArray("watchlist_snapshots");
        if (snaps != null) {
            for (int i = 0; i < snaps.length(); i++) {
                JSONObject item = snaps.getJSONObject(i);
                if (sym.equalsIgnoreCase(item.optString("symbol"))) {
                    return item;
                }
            }
        }
        return null;
    }

    private JSONArray fetchCandlesOrCache(String sym, String period) {
        try {
            String ysym = sym.toUpperCase(Locale.ROOT);
            if (ysym.startsWith(".")) ysym = "^" + ysym.substring(1).replace(".US", "");
            else if (ysym.endsWith(".US")) ysym = ysym.substring(0, ysym.length() - 3).replace('.', '-');
            if (ysym.matches("[0-9]{1,3}\\.HK"))
                ysym = String.format(Locale.ROOT, "%04d.HK", Integer.parseInt(ysym.split("\\.")[0]));
            if (period == null) period = "day";
            String interval, range;
            switch (period) {
                case "1m": case "5m": case "15m": case "30m": case "60m":
                    interval = period; range = "5d"; break;
                case "day": interval = "1d"; range = "2y"; break;
                case "week": interval = "1wk"; range = "2y"; break;
                case "month": interval = "1mo"; range = "5y"; break;
                default: return new JSONArray();
            }
            String raw = httpGet("https://query1.finance.yahoo.com/v8/finance/chart/" + ysym + "?interval=" + interval + "&range=" + range, 4000);
            JSONObject root = new JSONObject(raw);
            JSONObject r = root.getJSONObject("chart").getJSONArray("result").getJSONObject(0);
            JSONArray ts = r.getJSONArray("timestamp");
            JSONObject q = r.getJSONObject("indicators").getJSONArray("quote").getJSONObject(0);
            JSONArray opens = q.getJSONArray("open");
            JSONArray highs = q.getJSONArray("high");
            JSONArray lows = q.getJSONArray("low");
            JSONArray closes = q.getJSONArray("close");
            JSONArray vols = q.getJSONArray("volume");
            JSONArray out = new JSONArray();
            for (int i = 0; i < ts.length(); i++) {
                if (closes.isNull(i)) continue;
                double c = closes.getDouble(i);
                out.put(new JSONObject()
                        .put("timestamp", isoTime(ts.getLong(i) * 1000L))
                        .put("open", String.valueOf(opens.isNull(i) ? c : opens.getDouble(i)))
                        .put("high", String.valueOf(highs.isNull(i) ? c : highs.getDouble(i)))
                        .put("low", String.valueOf(lows.isNull(i) ? c : lows.getDouble(i)))
                        .put("close", String.valueOf(c))
                        .put("volume", vols.isNull(i) ? 0 : vols.getLong(i)));
            }
            if (out.length() > 0) return out;
        } catch (Exception ignored) {
        }
        JSONObject cache = loadSnapshot().optJSONObject("candles_cache");
        if (cache != null) {
            JSONObject periods = cache.optJSONObject(sym);
            JSONArray c = periods == null ? null : periods.optJSONArray(period);
            if (c != null) return c;
        }
        return new JSONArray();
    }

    private void serveStatic(String path, OutputStream out) throws IOException {
        String clean = "/".equals(path) ? "index.html" : path.replaceFirst("^/+", "");
        if (!clean.contains("..") && (clean.equals("index.html") || clean.startsWith("assets/"))) {
            try (InputStream input = webAssets.open(clean)) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[16384];
                int n;
                while ((n = input.read(buffer)) > 0) bytes.write(buffer, 0, n);
                sendBytes(out, 200, guessMime(clean), bytes.toByteArray());
                return;
            } catch (java.io.FileNotFoundException ignored) {
                // User attachments can also be relative to the notes directory.
            }
        }
        if (clean.startsWith("assets/") && !clean.contains("..")) {
            String assetName = clean.substring("assets/".length());
            File hwAsset = new File(vaultDir, "notes/handwriting/assets/" + assetName);
            File notesAsset = new File(vaultDir, "notes/assets/" + assetName);
            if (hwAsset.exists() && hwAsset.isFile()) {
                sendBytes(out, 200, guessMime(hwAsset.getName()), readFileBytes(hwAsset));
                return;
            } else if (notesAsset.exists() && notesAsset.isFile()) {
                sendBytes(out, 200, guessMime(notesAsset.getName()), readFileBytes(notesAsset));
                return;
            }
        }
        sendBytes(out, 404, "text/plain", new byte[0]);
    }

    private JSONArray scanVaultFiles(String areaFilter) throws Exception {
        JSONArray out = new JSONArray();
        walkVault(vaultDir, "", areaFilter, out);
        return out;
    }

    private void walkVault(File dir, String rel, String areaFilter, JSONArray out) throws Exception {
        File[] list = dir.listFiles();
        if (list == null) return;
        Arrays.sort(list, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File f : list) {
            String name = f.getName();
            if (SKIP_DIRS.contains(name) || name.startsWith("._")) continue;
            String nextRel = rel.isEmpty() ? name : rel + "/" + name;
            if (f.isDirectory()) {
                if (out.length() < 1200) walkVault(f, nextRel, areaFilter, out);
            } else if (name.endsWith(".md")) {
                String area = nextRel.contains("/") ? nextRel.substring(0, nextRel.indexOf('/')) : "root";
                if (areaFilter != null && !areaFilter.isEmpty() && !areaFilter.equals(area)) continue;
                JSONObject o = new JSONObject();
                o.put("path", nextRel)
                        .put("title", name.substring(0, name.length() - 3))
                        .put("area", area)
                        .put("tags", new JSONArray())
                        .put("mtime", isoTime(f.lastModified()))
                        .put("word_count", (int) (f.length() / 3));
                out.put(o);
            }
        }
    }

    private JSONArray loadTasks() throws Exception {
        JSONArray arr = new JSONArray();
        File byTask = new File(vaultDir, "task/by-task");
        File[] files = byTask.listFiles();
        if (files != null) {
            Arrays.sort(files, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            for (File f : files) {
                if (!f.getName().endsWith(".md")) continue;
                String raw = readFileStr(f);
                Map<String, String> fm = parseFrontmatter(raw);
                String id = fm.getOrDefault("id", f.getName().replaceAll("\\.md$", ""));
                String title = fm.getOrDefault("title", id);
                Matcher h1 = Pattern.compile("(?m)^#\\s+(.+)$").matcher(raw);
                if (!fm.containsKey("title") && h1.find()) {
                    title = h1.group(1).replaceFirst("^T-\\d+\\s*[·:-]\\s*", "");
                }
                JSONObject t = new JSONObject();
                t.put("id", id).put("title", title)
                        .put("status", fm.getOrDefault("status", "todo"))
                        .put("priority", fm.getOrDefault("priority", "medium"))
                        .put("due", fm.containsKey("due") ? fm.get("due") : JSONObject.NULL)
                        .put("category", fm.getOrDefault("category", "personal"))
                        .put("source", "by_task")
                        .put("file_path", "task/by-task/" + f.getName())
                        .put("notes", "");
                arr.put(t);
            }
        }
        File todoFile = new File(vaultDir, "task/TODO.md");
        if (todoFile.exists()) {
            int idx = 1;
            for (String line : readFileStr(todoFile).split("\\r?\\n")) {
                Matcher m = Pattern.compile("^\\s*-\\s*\\[( |x|X)\\]\\s*(.+)$").matcher(line);
                if (!m.matches()) continue;
                boolean done = "x".equalsIgnoreCase(m.group(1));
                String txt = m.group(2).trim();
                JSONObject t = new JSONObject();
                t.put("id", String.format(Locale.US, "NT-%03d", idx++))
                        .put("title", txt.replaceFirst("\\*\\*NT-\\d+\\*\\*\\s*[·:-]?\\s*", ""))
                        .put("status", done ? "done" : "todo")
                        .put("priority", "medium")
                        .put("due", JSONObject.NULL)
                        .put("category", "todo")
                        .put("source", "todo")
                        .put("file_path", "task/TODO.md")
                        .put("notes", "");
                arr.put(t);
            }
        }
        return arr;
    }

    private JSONArray loadMilestones() throws Exception {
        JSONArray arr = new JSONArray();
        File f = new File(vaultDir, "task/milestones.md");
        if (!f.exists()) return arr;
        long todayMs = parseIsoDate(todayIso());
        int idx = 1;
        for (String line : readFileStr(f).split("\\r?\\n")) {
            String t = line.trim();
            if (!t.startsWith("|")) continue;
            String[] rawCols = t.split("\\|");
            List<String> cols = new ArrayList<>();
            for (int i = 1; i < rawCols.length; i++) cols.add(rawCols[i].trim());
            if (cols.size() >= 2 && cols.get(0).matches("\\d{4}-\\d{2}-\\d{2}")) {
                String date = cols.get(0);
                long days = Math.round((parseIsoDate(date) - todayMs) / 86400000.0);
                arr.put(new JSONObject()
                        .put("id", "M-" + (idx++))
                        .put("date", date)
                        .put("title", cols.get(1))
                        .put("kind", cols.size() > 2 ? cols.get(2) : "event")
                        .put("tag", cols.size() > 3 ? cols.get(3) : "")
                        .put("notes", cols.size() > 4 ? cols.get(4) : "")
                        .put("days_until", days)
                        .put("file_path", "task/milestones.md"));
            }
        }
        return arr;
    }

    private JSONObject loadTodayBrief() throws Exception {
        File f = new File(vaultDir, "task/today.md");
        JSONObject o = new JSONObject();
        if (!f.exists()) {
            return o.put("exists", false).put("whv_lines", new JSONArray()).put("whv_alert", false)
                    .put("blog_links", new JSONArray()).put("raw_markdown", "");
        }
        String raw = readFileStr(f);
        JSONArray whv = new JSONArray();
        boolean inWhv = false;
        for (String line : raw.split("\\r?\\n")) {
            if (line.startsWith("## WHV")) { inWhv = true; continue; }
            if (inWhv && line.startsWith("## ")) break;
            if (inWhv && line.trim().startsWith("- ") && whv.length() < 4) whv.put(line.trim());
        }
        return o.put("exists", true).put("whv_lines", whv).put("whv_alert", false)
                .put("blog_links", new JSONArray()).put("raw_markdown", raw);
    }

    private JSONObject loadSnapshot() {
        try {
            if (snapshotFile.exists()) return new JSONObject(readFileStr(snapshotFile));
        } catch (Exception ignored) {
        }
        return new JSONObject();
    }

    private Map<String, String> parseFrontmatter(String raw) {
        Map<String, String> m = new HashMap<>();
        Matcher fm = Pattern.compile("^---\\r?\\n([\\s\\S]*?)\\r?\\n---").matcher(raw);
        if (!fm.find()) return m;
        for (String line : fm.group(1).split("\\r?\\n")) {
            int idx = line.indexOf(':');
            if (idx > 0) {
                String k = line.substring(0, idx).trim();
                String v = line.substring(idx + 1).trim().replaceAll("^[\"']|[\"']$", "");
                m.put(k, v);
            }
        }
        return m;
    }

    private File safeFile(String rel) throws IOException {
        String clean = rel == null ? "" : rel.replaceFirst("^/+", "");
        File f = new File(vaultDir, clean).getCanonicalFile();
        String root = vaultDir.getCanonicalPath();
        if (!f.getPath().startsWith(root)) throw new IOException("Outside vault");
        return f;
    }

    private String httpGet(String urlStr, int timeoutMs) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestProperty("User-Agent", "Mozilla/5.0");
        try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        }
    }

    private void sendJson(OutputStream out, int code, String json) throws IOException {
        sendBytes(out, code, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
    }

    private void sendBytes(OutputStream out, int code, String mime, byte[] body) throws IOException {
        String status = code == 200 ? "OK" : code == 204 ? "No Content" : "Error";
        String headers = "HTTP/1.1 " + code + " " + status + "\r\n"
                + "Content-Type: " + mime + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: GET,POST,PUT,PATCH,DELETE,OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.US_ASCII));
        if (body.length > 0) out.write(body);
        out.flush();
    }

    private String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        if (b == -1 && baos.size() == 0) return null;
        return baos.toString("UTF-8");
    }

    private Map<String, String> parseQuery(String q) {
        Map<String, String> map = new HashMap<>();
        if (q == null || q.isEmpty()) return map;
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            try {
                if (i >= 0) {
                    map.put(URLDecoder.decode(kv.substring(0, i), "UTF-8"),
                            URLDecoder.decode(kv.substring(i + 1), "UTF-8"));
                }
            } catch (Exception ignored) {}
        }
        return map;
    }

    private String guessMime(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".html")) return "text/html; charset=utf-8";
        if (n.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (n.endsWith(".css")) return "text/css; charset=utf-8";
        if (n.endsWith(".json")) return "application/json; charset=utf-8";
        if (n.endsWith(".svg")) return "image/svg+xml";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".woff2")) return "font/woff2";
        if (n.endsWith(".woff")) return "font/woff";
        if (n.endsWith(".ttf")) return "font/ttf";
        return "application/octet-stream";
    }

    private byte[] readFileBytes(File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) > 0) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }

    private String readFileStr(File f) throws IOException {
        return new String(readFileBytes(f), StandardCharsets.UTF_8);
    }

    private void writeFileStr(File f, String content) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void appendFileStr(File f, String content) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f, true)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private String todayIso() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        return sdf.format(new Date());
    }

    private long parseIsoDate(String iso) {
        try {
            SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
            return sdf.parse(iso).getTime();
        } catch (Exception e) {
            return System.currentTimeMillis();
        }
    }

    private String addDaysIso(String iso, int days) {
        long ms = parseIsoDate(iso) + days * 86400000L;
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date(ms));
    }

    private String isoTime(long ms) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date(ms));
    }
}
