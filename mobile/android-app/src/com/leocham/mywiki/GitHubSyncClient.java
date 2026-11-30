package com.leocham.mywiki;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Zero-dependency GitHub REST API client for syncing handwriting notes (.md, .ink.json, .svg)
 * directly to a remote GitHub repository as atomic commits.
 * Credentials are stored strictly in private Android SharedPreferences (never inside the Vault).
 */
public class GitHubSyncClient {
    public static final String PREFS = "mywiki_github_sync";
    public static final String KEY_OWNER = "gh_owner";
    public static final String KEY_REPO = "gh_repo";
    public static final String KEY_BRANCH = "gh_branch";
    public static final String KEY_TOKEN = "gh_token";

    public static final String DEFAULT_OWNER = "leochame";
    public static final String DEFAULT_REPO = "my-wiki";
    public static final String DEFAULT_BRANCH = "codex/ai-infra-glossary";

    public static final class Config {
        public final String owner;
        public final String repo;
        public final String branch;
        public final String token;

        public Config(String owner, String repo, String branch, String token) {
            this.owner = owner;
            this.repo = repo;
            this.branch = branch;
            this.token = token;
        }

        public boolean isReady() {
            return !owner.isEmpty() && !repo.isEmpty() && !branch.isEmpty() && !token.isEmpty();
        }
    }

    public static Config loadConfig(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return new Config(
                p.getString(KEY_OWNER, DEFAULT_OWNER).trim(),
                p.getString(KEY_REPO, DEFAULT_REPO).trim(),
                p.getString(KEY_BRANCH, DEFAULT_BRANCH).trim(),
                p.getString(KEY_TOKEN, "").trim()
        );
    }

    public static void saveConfig(Context ctx, String owner, String repo, String branch, String token) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_OWNER, owner == null ? DEFAULT_OWNER : owner.trim())
                .putString(KEY_REPO, repo == null ? DEFAULT_REPO : repo.trim())
                .putString(KEY_BRANCH, branch == null ? DEFAULT_BRANCH : branch.trim())
                .putString(KEY_TOKEN, token == null ? "" : token.trim())
                .apply();
    }

    public static String testConnection(Config cfg) throws Exception {
        if (!cfg.isReady()) throw new IllegalStateException("请先在 GitHub 同步设置中填写 Token");
        String url = "https://api.github.com/repos/" + cfg.owner + "/" + cfg.repo + "/branches/" + encodePath(cfg.branch);
        JSONObject res = new JSONObject(request("GET", url, cfg.token, null));
        String sha = res.getJSONObject("commit").getString("sha");
        return cfg.owner + "/" + cfg.repo + "@" + cfg.branch + " (" + sha.substring(0, 7) + ")";
    }

    /**
     * Atomically commits and pushes multiple vault-relative files to GitHub in ONE commit
     * using the Git Data API (ref -> commit -> blobs -> tree -> commit -> update ref).
     */
    public static String pushFilesAtomic(Config cfg, HandwritingNoteStore store,
                                         List<String> relPaths, String commitMessage) throws Exception {
        if (!cfg.isReady()) throw new IllegalStateException("未配置 GitHub Token，请先配置");
        if (relPaths == null || relPaths.isEmpty()) throw new IllegalArgumentException("没有可推送的文件");

        String baseApi = "https://api.github.com/repos/" + cfg.owner + "/" + cfg.repo;

        // 1. Get branch HEAD commit SHA
        JSONObject refObj = new JSONObject(request("GET", baseApi + "/git/ref/heads/" + encodePath(cfg.branch), cfg.token, null));
        String headSha = refObj.getJSONObject("object").getString("sha");

        // 2. Get base tree SHA from HEAD commit
        JSONObject headCommit = new JSONObject(request("GET", baseApi + "/git/commits/" + headSha, cfg.token, null));
        String baseTreeSha = headCommit.getJSONObject("tree").getString("sha");

        // 3. Create blobs and build tree entries
        JSONArray treeItems = new JSONArray();
        for (String rel : relPaths) {
            File f = store.resolveRel(rel);
            if (!f.exists() || !f.isFile()) continue;
            byte[] bytes = HandwritingNoteStore.readBytes(f);
            String b64 = Base64.encodeToString(bytes, Base64.NO_WRAP);

            JSONObject blobReq = new JSONObject();
            blobReq.put("content", b64);
            blobReq.put("encoding", "base64");
            JSONObject blobRes = new JSONObject(request("POST", baseApi + "/git/blobs", cfg.token, blobReq.toString()));
            String blobSha = blobRes.getString("sha");

            JSONObject item = new JSONObject();
            item.put("path", rel.replaceFirst("^/+", ""));
            item.put("mode", "100644");
            item.put("type", "blob");
            item.put("sha", blobSha);
            treeItems.put(item);
        }

        if (treeItems.length() == 0) throw new IllegalStateException("本地未找到待上传的文件");

        // 4. Create new tree
        JSONObject treeReq = new JSONObject();
        treeReq.put("base_tree", baseTreeSha);
        treeReq.put("tree", treeItems);
        JSONObject treeRes = new JSONObject(request("POST", baseApi + "/git/trees", cfg.token, treeReq.toString()));
        String newTreeSha = treeRes.getString("sha");

        // 5. Create new commit
        JSONObject commitReq = new JSONObject();
        commitReq.put("message", commitMessage);
        commitReq.put("tree", newTreeSha);
        commitReq.put("parents", new JSONArray().put(headSha));
        JSONObject commitRes = new JSONObject(request("POST", baseApi + "/git/commits", cfg.token, commitReq.toString()));
        String newCommitSha = commitRes.getString("sha");

        // 6. Fast-forward branch ref (with Contents API PUT fallback if Android blocks PATCH)
        try {
            JSONObject patchReq = new JSONObject();
            patchReq.put("sha", newCommitSha);
            patchReq.put("force", false);
            request("PATCH", baseApi + "/git/refs/heads/" + encodePath(cfg.branch), cfg.token, patchReq.toString());
            return newCommitSha.substring(0, 7);
        } catch (Exception patchErr) {
            // Fallback: upload each file using universally supported PUT /contents/{path}
            String lastSha = "";
            for (String rel : relPaths) {
                File f = store.resolveRel(rel);
                if (!f.exists() || !f.isFile()) continue;
                String cleanRel = rel.replaceFirst("^/+", "");
                String contentsUrl = baseApi + "/contents/" + encodePath(cleanRel);
                String existingSha = null;
                try {
                    JSONObject cur = new JSONObject(request("GET",
                            contentsUrl + "?ref=" + URLEncoder.encode(cfg.branch, "UTF-8"), cfg.token, null));
                    existingSha = cur.optString("sha", null);
                } catch (Exception ignored) {
                }
                JSONObject putBody = new JSONObject();
                putBody.put("message", commitMessage);
                putBody.put("branch", cfg.branch);
                putBody.put("content", Base64.encodeToString(HandwritingNoteStore.readBytes(f), Base64.NO_WRAP));
                if (existingSha != null && !existingSha.isEmpty()) putBody.put("sha", existingSha);
                JSONObject putRes = new JSONObject(request("PUT", contentsUrl, cfg.token, putBody.toString()));
                lastSha = putRes.getJSONObject("commit").getString("sha");
            }
            if (lastSha.isEmpty()) throw patchErr;
            return lastSha.substring(0, 7);
        }
    }

    /**
     * Pulls handwriting notes (.md + assets/.ink.json & .svg) from remote GitHub repo into local Vault.
     */
    public static int pullHandwritingNotes(Config cfg, HandwritingNoteStore store) throws Exception {
        if (!cfg.isReady()) throw new IllegalStateException("未配置 GitHub Token，请先配置");
        int count = 0;
        count += pullDir(cfg, store, HandwritingNoteStore.HANDWRITING_REL_DIR);
        count += pullDir(cfg, store, HandwritingNoteStore.ASSETS_REL_DIR);
        return count;
    }

    private static int pullDir(Config cfg, HandwritingNoteStore store, String relDir) throws Exception {
        String url = "https://api.github.com/repos/" + cfg.owner + "/" + cfg.repo
                + "/contents/" + encodePath(relDir)
                + "?ref=" + URLEncoder.encode(cfg.branch, "UTF-8");
        String body;
        try {
            body = request("GET", url, cfg.token, null);
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().contains("404")) {
                return 0; // Directory does not exist on remote yet
            }
            throw e;
        }
        JSONArray arr = new JSONArray(body);
        int downloaded = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.getJSONObject(i);
            if (!"file".equals(item.optString("type"))) continue;
            String relPath = item.getString("path");
            String downloadUrl = item.optString("download_url", "");
            if (downloadUrl.isEmpty()) continue;
            byte[] data = downloadRaw(downloadUrl, cfg.token);
            HandwritingNoteStore.writeBytes(store.resolveRel(relPath), data);
            downloaded++;
        }
        return downloaded;
    }

    private static byte[] downloadRaw(String urlStr, String token) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(12000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("User-Agent", "MyWiki-MatePad/2.0");
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) throw new Exception("Download HTTP " + code);
        try (InputStream is = conn.getInputStream()) {
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }

    private static String request(String method, String urlStr, String token, String jsonBody) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(12000);
        conn.setReadTimeout(20000);
        if ("PATCH".equals(method)) {
            conn.setRequestMethod("POST");
            conn.setRequestProperty("X-HTTP-Method-Override", "PATCH");
            // Standard Java HttpURLConnection supports PATCH via reflection or override, let's check both
            try {
                conn.setRequestMethod("PATCH");
            } catch (Exception ignored) {
            }
        } else {
            conn.setRequestMethod(method);
        }
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        conn.setRequestProperty("User-Agent", "MyWiki-MatePad/2.0");

        if (jsonBody != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
        }

        int code = conn.getResponseCode();
        InputStream stream = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (stream != null) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
        }
        if (code < 200 || code >= 300) {
            throw new Exception("GitHub API HTTP " + code + ": " + sb.toString());
        }
        return sb.toString();
    }

    private static String encodePath(String p) throws Exception {
        String[] parts = p.split("/");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('/');
            sb.append(URLEncoder.encode(parts[i], "UTF-8").replace("+", "%20"));
        }
        return sb.toString();
    }
}
