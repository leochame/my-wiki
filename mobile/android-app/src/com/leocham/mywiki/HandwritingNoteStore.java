package com.leocham.mywiki;

import android.content.Context;
import android.os.Environment;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Local file storage & SVG/Markdown exporter for MyWiki handwriting notes.
 *
 * Each note is persisted as pure Git-friendly files inside Vault:
 *   notes/handwriting/<slug>.md
 *   notes/handwriting/assets/<slug>.ink.json
 *   notes/handwriting/assets/<slug>-p1.svg, -p2.svg, ...
 */
public class HandwritingNoteStore {
    public static final String HANDWRITING_REL_DIR = "notes/handwriting";
    public static final String ASSETS_REL_DIR = "notes/handwriting/assets";
    public static final float DEFAULT_PAGE_WIDTH = 1600f;
    public static final float DEFAULT_PAGE_HEIGHT = 2200f;

    public static final class InkPoint {
        public final float x;
        public final float y;
        public final float p;    // pressure 0..1
        public final float tilt; // radians 0..pi/2
        public final long t;     // ms offset

        public InkPoint(float x, float y, float p, float tilt, long t) {
            this.x = x;
            this.y = y;
            this.p = Math.max(0.05f, Math.min(1.5f, p));
            this.tilt = tilt;
            this.t = t;
        }
    }

    public static final class Stroke {
        public String tool;      // "pen", "fountain", "highlighter"
        public int color;        // ARGB
        public float baseWidth;  // logical px
        public final List<InkPoint> points = new ArrayList<>();

        public Stroke(String tool, int color, float baseWidth) {
            this.tool = tool;
            this.color = color;
            this.baseWidth = baseWidth;
        }
    }

    public static final class Page {
        public float width = DEFAULT_PAGE_WIDTH;
        public float height = DEFAULT_PAGE_HEIGHT;
        public String bgImage = ""; // filename inside notes/handwriting/assets/
        public final List<Stroke> strokes = new ArrayList<>();
    }

    public static final class NoteDoc {
        public String slug;
        public String title;
        public String paperStyle = "grid"; // blank | grid | lined | dot
        public boolean darkPaper = false;
        public String textNote = "";
        public String createdAt;
        public String updatedAt;
        public final List<Page> pages = new ArrayList<>();

        public NoteDoc(String slug, String title) {
            this.slug = slug;
            this.title = title;
            String now = nowIso();
            this.createdAt = now;
            this.updatedAt = now;
            this.pages.add(new Page());
        }
    }

    public static final class NoteSummary {
        public final String slug;
        public final String title;
        public final String mdRelPath;
        public final int pageCount;
        public final long lastModified;

        public NoteSummary(String slug, String title, String mdRelPath, int pageCount, long lastModified) {
            this.slug = slug;
            this.title = title;
            this.mdRelPath = mdRelPath;
            this.pageCount = pageCount;
            this.lastModified = lastModified;
        }
    }

    public static final class SavedFiles {
        public final String mdRelPath;
        public final List<String> allRelPaths = new ArrayList<>();

        public SavedFiles(String mdRelPath) {
            this.mdRelPath = mdRelPath;
        }
    }

    private final File vaultRoot;

    public HandwritingNoteStore(Context ctx) {
        File preferred = new File("/sdcard/Documents/my-wiki");
        if (preferred.exists() && preferred.canWrite()) {
            this.vaultRoot = preferred;
        } else {
            boolean created = preferred.mkdirs();
            if (created && preferred.canWrite()) {
                this.vaultRoot = preferred;
            } else {
                File ext = ctx.getExternalFilesDir("my-wiki");
                this.vaultRoot = (ext != null) ? ext : new File(ctx.getFilesDir(), "my-wiki");
                this.vaultRoot.mkdirs();
            }
        }
    }

    public File getVaultRoot() {
        return vaultRoot;
    }

    public File resolveRel(String relPath) {
        return new File(vaultRoot, relPath);
    }

    public File getHandwritingDir() {
        File d = new File(vaultRoot, HANDWRITING_REL_DIR);
        d.mkdirs();
        return d;
    }

    public File getAssetsDir() {
        File d = new File(vaultRoot, ASSETS_REL_DIR);
        d.mkdirs();
        return d;
    }

    public static String sanitizeSlug(String raw) {
        if (raw == null) return defaultSlug();
        String s = raw.trim();
        if (s.endsWith(".md")) s = s.substring(0, s.length() - 3);
        if (s.endsWith(".ink.json")) s = s.substring(0, s.length() - 9);
        int slash = s.lastIndexOf('/');
        if (slash >= 0) s = s.substring(slash + 1);
        s = s.replaceAll("[\\\\/:*?\"<>|\\s]+", "-").replaceAll("-{2,}", "-");
        s = s.replaceAll("^-+|-+$", "");
        return s.isEmpty() ? defaultSlug() : s;
    }

    public static String defaultSlug() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US);
        return "note-" + sdf.format(new Date());
    }

    public static String defaultTitle() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
        return "手写笔记 " + sdf.format(new Date());
    }

    public List<NoteSummary> listNotes() {
        List<NoteSummary> out = new ArrayList<>();
        File assets = getAssetsDir();
        File[] files = assets.listFiles();
        if (files != null) {
            for (File f : files) {
                if (!f.getName().endsWith(".ink.json")) continue;
                String slug = f.getName().substring(0, f.getName().length() - ".ink.json".length());
                String title = slug;
                int pages = 1;
                try {
                    JSONObject obj = new JSONObject(readStr(f));
                    title = obj.optString("title", slug);
                    JSONArray pArr = obj.optJSONArray("pages");
                    if (pArr != null && pArr.length() > 0) pages = pArr.length();
                } catch (Exception ignored) {
                }
                out.add(new NoteSummary(slug, title, HANDWRITING_REL_DIR + "/" + slug + ".md", pages, f.lastModified()));
            }
        }
        Collections.sort(out, (a, b) -> Long.compare(b.lastModified, a.lastModified));
        return out;
    }

    public NoteDoc loadOrCreate(String slugOrPath, String fallbackTitle) {
        String slug = sanitizeSlug(slugOrPath);
        File inkFile = new File(getAssetsDir(), slug + ".ink.json");
        if (inkFile.exists()) {
            try {
                return fromJson(new JSONObject(readStr(inkFile)));
            } catch (Exception ignored) {
            }
        }
        String title = (fallbackTitle != null && !fallbackTitle.trim().isEmpty()) ? fallbackTitle.trim() : slug;
        return new NoteDoc(slug, title);
    }

    public SavedFiles save(NoteDoc doc) throws Exception {
        doc.slug = sanitizeSlug(doc.slug != null && !doc.slug.isEmpty() ? doc.slug : doc.title);
        if (doc.title == null || doc.title.trim().isEmpty()) {
            doc.title = doc.slug;
        }
        doc.updatedAt = nowIso();
        if (doc.pages.isEmpty()) doc.pages.add(new Page());

        File hwDir = getHandwritingDir();
        File assetsDir = getAssetsDir();

        String mdRel = HANDWRITING_REL_DIR + "/" + doc.slug + ".md";
        String inkRel = ASSETS_REL_DIR + "/" + doc.slug + ".ink.json";
        SavedFiles saved = new SavedFiles(mdRel);

        // 1. Write vector ink source (.ink.json)
        writeStr(new File(assetsDir, doc.slug + ".ink.json"), toJson(doc).toString());
        saved.allRelPaths.add(inkRel);

        // 2. Render each page to crisp standalone SVG
        List<String> svgNames = new ArrayList<>();
        for (int i = 0; i < doc.pages.size(); i++) {
            Page page = doc.pages.get(i);
            if (page.bgImage != null && !page.bgImage.isEmpty()) {
                String bgRel = ASSETS_REL_DIR + "/" + page.bgImage;
                if (!saved.allRelPaths.contains(bgRel) && resolveRel(bgRel).exists()) {
                    saved.allRelPaths.add(bgRel);
                }
            }
            String svgName = doc.slug + "-p" + (i + 1) + ".svg";
            String svgRel = ASSETS_REL_DIR + "/" + svgName;
            writeStr(new File(assetsDir, svgName), renderPageSvg(page, doc.paperStyle, doc.darkPaper));
            svgNames.add(svgName);
            saved.allRelPaths.add(svgRel);
        }

        // 3. Write clean Markdown note referencing the SVGs
        StringBuilder md = new StringBuilder();
        md.append("---\n");
        md.append("title: ").append(escapeYaml(doc.title)).append("\n");
        md.append("type: handwriting\n");
        md.append("ink_source: ./assets/").append(doc.slug).append(".ink.json\n");
        md.append("paper: ").append(doc.paperStyle).append("\n");
        md.append("pages: ").append(doc.pages.size()).append("\n");
        md.append("created: ").append(doc.createdAt).append("\n");
        md.append("updated: ").append(doc.updatedAt).append("\n");
        md.append("---\n\n");
        md.append("# ").append(doc.title).append("\n\n");
        if (doc.textNote != null && !doc.textNote.trim().isEmpty()) {
            md.append(doc.textNote.trim()).append("\n\n");
        }
        for (int i = 0; i < svgNames.size(); i++) {
            if (svgNames.size() > 1) {
                md.append("## 第 ").append(i + 1).append(" 页\n\n");
            }
            md.append("![第 ").append(i + 1).append(" 页](./assets/").append(svgNames.get(i)).append(")\n\n");
        }
        writeStr(new File(hwDir, doc.slug + ".md"), md.toString());
        saved.allRelPaths.add(mdRel);
        return saved;
    }

    public boolean deleteNote(String slug) {
        String clean = sanitizeSlug(slug);
        boolean ok = false;
        File md = new File(getHandwritingDir(), clean + ".md");
        if (md.exists()) ok |= md.delete();
        File ink = new File(getAssetsDir(), clean + ".ink.json");
        if (ink.exists()) ok |= ink.delete();
        File[] assets = getAssetsDir().listFiles();
        if (assets != null) {
            String prefix = clean + "-p";
            for (File f : assets) {
                if (f.getName().startsWith(prefix) && f.getName().endsWith(".svg")) {
                    ok |= f.delete();
                }
            }
        }
        return ok;
    }

    private static JSONObject toJson(NoteDoc doc) throws Exception {
        JSONObject root = new JSONObject();
        root.put("version", 1);
        root.put("slug", doc.slug);
        root.put("title", doc.title);
        root.put("paperStyle", doc.paperStyle);
        root.put("darkPaper", doc.darkPaper);
        root.put("textNote", doc.textNote == null ? "" : doc.textNote);
        root.put("createdAt", doc.createdAt);
        root.put("updatedAt", doc.updatedAt);

        JSONArray pagesArr = new JSONArray();
        for (Page page : doc.pages) {
            JSONObject po = new JSONObject();
            po.put("w", page.width);
            po.put("h", page.height);
            if (page.bgImage != null && !page.bgImage.isEmpty()) {
                po.put("bgImage", page.bgImage);
            }
            JSONArray strokesArr = new JSONArray();
            for (Stroke s : page.strokes) {
                JSONObject so = new JSONObject();
                so.put("tool", s.tool);
                so.put("color", String.format(Locale.US, "#%08X", s.color));
                so.put("width", round1(s.baseWidth));
                JSONArray pts = new JSONArray();
                for (InkPoint pt : s.points) {
                    JSONArray p = new JSONArray();
                    p.put(round1(pt.x));
                    p.put(round1(pt.y));
                    p.put(round2(pt.p));
                    p.put(round2(pt.tilt));
                    pts.put(p);
                }
                so.put("pts", pts);
                strokesArr.put(so);
            }
            po.put("strokes", strokesArr);
            pagesArr.put(po);
        }
        root.put("pages", pagesArr);
        return root;
    }

    private static NoteDoc fromJson(JSONObject root) throws Exception {
        NoteDoc doc = new NoteDoc(root.optString("slug", defaultSlug()), root.optString("title", "手写笔记"));
        doc.paperStyle = root.optString("paperStyle", "grid");
        doc.darkPaper = root.optBoolean("darkPaper", false);
        doc.textNote = root.optString("textNote", "");
        doc.createdAt = root.optString("createdAt", nowIso());
        doc.updatedAt = root.optString("updatedAt", nowIso());
        doc.pages.clear();

        JSONArray pagesArr = root.optJSONArray("pages");
        if (pagesArr != null) {
            for (int i = 0; i < pagesArr.length(); i++) {
                JSONObject po = pagesArr.getJSONObject(i);
                Page page = new Page();
                page.width = (float) po.optDouble("w", DEFAULT_PAGE_WIDTH);
                page.height = (float) po.optDouble("h", DEFAULT_PAGE_HEIGHT);
                page.bgImage = po.optString("bgImage", "");
                JSONArray strokesArr = po.optJSONArray("strokes");
                if (strokesArr != null) {
                    for (int j = 0; j < strokesArr.length(); j++) {
                        JSONObject so = strokesArr.getJSONObject(j);
                        String tool = so.optString("tool", "fountain");
                        int color = parseColorHex(so.optString("color", "#FF1E222B"));
                        float width = (float) so.optDouble("width", 4.5);
                        Stroke s = new Stroke(tool, color, width);
                        JSONArray pts = so.optJSONArray("pts");
                        if (pts != null) {
                            for (int k = 0; k < pts.length(); k++) {
                                JSONArray p = pts.getJSONArray(k);
                                float x = (float) p.optDouble(0, 0);
                                float y = (float) p.optDouble(1, 0);
                                float pr = (float) p.optDouble(2, 0.5);
                                float tl = (float) p.optDouble(3, 0.0);
                                s.points.add(new InkPoint(x, y, pr, tl, k * 4L));
                            }
                        }
                        if (!s.points.isEmpty()) page.strokes.add(s);
                    }
                }
                doc.pages.add(page);
            }
        }
        if (doc.pages.isEmpty()) doc.pages.add(new Page());
        return doc;
    }

    public static String renderPageSvg(Page page, String paperStyle, boolean darkPaper) {
        int w = Math.round(page.width);
        int h = Math.round(page.height);
        String bg = darkPaper ? "#14171D" : "#FCFBF7";
        String lineColor = darkPaper ? "#232833" : "#E6E2D8";
        StringBuilder sb = new StringBuilder(Math.max(4096, page.strokes.size() * 256));
        sb.append("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 ").append(w).append(' ').append(h)
                .append("\" width=\"").append(w).append("\" height=\"").append(h).append("\">\n");
        sb.append("<rect width=\"100%\" height=\"100%\" fill=\"").append(bg).append("\"/>\n");
        if (page.bgImage != null && !page.bgImage.isEmpty()) {
            sb.append("<image href=\"./").append(page.bgImage.replace("\"", ""))
                    .append("\" x=\"0\" y=\"0\" width=\"").append(w).append("\" height=\"").append(h)
                    .append("\" preserveAspectRatio=\"xMidYMid meet\"/>\n");
        }

        // Paper template lines
        int step = 64;
        if ("grid".equals(paperStyle)) {
            sb.append("<g stroke=\"").append(lineColor).append("\" stroke-width=\"1.2\">\n");
            for (int x = step; x < w; x += step) {
                sb.append("<line x1=\"").append(x).append("\" y1=\"0\" x2=\"").append(x).append("\" y2=\"").append(h).append("\"/>\n");
            }
            for (int y = step; y < h; y += step) {
                sb.append("<line x1=\"0\" y1=\"").append(y).append("\" x2=\"").append(w).append("\" y2=\"").append(y).append("\"/>\n");
            }
            sb.append("</g>\n");
        } else if ("lined".equals(paperStyle)) {
            sb.append("<g stroke=\"").append(lineColor).append("\" stroke-width=\"1.5\">\n");
            for (int y = step * 2; y < h; y += step) {
                sb.append("<line x1=\"80\" y1=\"").append(y).append("\" x2=\"").append(w - 80).append("\" y2=\"").append(y).append("\"/>\n");
            }
            sb.append("</g>\n");
        } else if ("dot".equals(paperStyle)) {
            sb.append("<g fill=\"").append(lineColor).append("\">\n");
            for (int y = step; y < h; y += step) {
                for (int x = step; x < w; x += step) {
                    sb.append("<circle cx=\"").append(x).append("\" cy=\"").append(y).append("\" r=\"2\"/>");
                }
                sb.append('\n');
            }
            sb.append("</g>\n");
        }

        // Strokes
        for (Stroke s : page.strokes) {
            if (s.points.isEmpty()) continue;
            String rgb = String.format(Locale.US, "#%06X", s.color & 0xFFFFFF);
            boolean isHighlighter = "highlighter".equals(s.tool);
            float opacity = isHighlighter ? 0.34f : ((s.color >>> 24) / 255f);
            String cap = isHighlighter ? "butt" : "round";

            if (s.points.size() == 1) {
                InkPoint pt = s.points.get(0);
                float r = Math.max(1f, computeStrokeWidth(s, pt) / 2f);
                sb.append("<circle cx=\"").append(fmt(pt.x)).append("\" cy=\"").append(fmt(pt.y))
                        .append("\" r=\"").append(fmt(r)).append("\" fill=\"").append(rgb)
                        .append("\" fill-opacity=\"").append(fmt(opacity)).append("\"/>\n");
                continue;
            }

            if (isHighlighter || "pen".equals(s.tool)) {
                // Single smooth quadratic path
                float avgP = 0f;
                for (InkPoint pt : s.points) avgP += pt.p;
                avgP /= s.points.size();
                float sw = isHighlighter ? s.baseWidth * 3.8f : s.baseWidth * (0.75f + 0.45f * avgP);
                sb.append("<path fill=\"none\" stroke=\"").append(rgb)
                        .append("\" stroke-opacity=\"").append(fmt(opacity))
                        .append("\" stroke-width=\"").append(fmt(sw))
                        .append("\" stroke-linecap=\"").append(cap)
                        .append("\" stroke-linejoin=\"round\" d=\"");
                InkPoint p0 = s.points.get(0);
                sb.append('M').append(fmt(p0.x)).append(' ').append(fmt(p0.y));
                for (int i = 1; i < s.points.size(); i++) {
                    InkPoint prev = s.points.get(i - 1);
                    InkPoint cur = s.points.get(i);
                    float mx = (prev.x + cur.x) * 0.5f;
                    float my = (prev.y + cur.y) * 0.5f;
                    sb.append(" Q").append(fmt(prev.x)).append(' ').append(fmt(prev.y))
                            .append(' ').append(fmt(mx)).append(' ').append(fmt(my));
                }
                InkPoint last = s.points.get(s.points.size() - 1);
                sb.append(" L").append(fmt(last.x)).append(' ').append(fmt(last.y)).append("\"/>\n");
            } else {
                // Fountain pen: variable-width segments reflecting real M-Pencil pressure & tilt
                sb.append("<g fill=\"none\" stroke=\"").append(rgb)
                        .append("\" stroke-opacity=\"").append(fmt(opacity))
                        .append("\" stroke-linecap=\"round\">\n");
                for (int i = 1; i < s.points.size(); i++) {
                    InkPoint a = s.points.get(i - 1);
                    InkPoint b = s.points.get(i);
                    float sw = (computeStrokeWidth(s, a) + computeStrokeWidth(s, b)) * 0.5f;
                    sb.append("<line x1=\"").append(fmt(a.x)).append("\" y1=\"").append(fmt(a.y))
                            .append("\" x2=\"").append(fmt(b.x)).append("\" y2=\"").append(fmt(b.y))
                            .append("\" stroke-width=\"").append(fmt(sw)).append("\"/>\n");
                }
                sb.append("</g>\n");
            }
        }
        sb.append("</svg>\n");
        return sb.toString();
    }

    public static float computeStrokeWidth(Stroke s, InkPoint pt) {
        if ("highlighter".equals(s.tool)) {
            return s.baseWidth * 3.8f;
        }
        if ("pen".equals(s.tool)) {
            return s.baseWidth * (0.78f + 0.44f * Math.min(1.0f, pt.p));
        }
        // Fountain pen: sensitive to M-Pencil pressure + slight tilt shading boost
        float pFactor = 0.32f + 1.35f * Math.min(1.1f, pt.p);
        float tiltBoost = 1.0f + 0.25f * Math.min(1.0f, pt.tilt / 1.1f);
        return Math.max(1.2f, s.baseWidth * pFactor * tiltBoost);
    }

    private static int parseColorHex(String hex) {
        try {
            return android.graphics.Color.parseColor(hex);
        } catch (Exception e) {
            return 0xFF1E222B;
        }
    }

    private static double round1(float v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(float v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String fmt(float v) {
        return String.format(Locale.US, "%.1f", v);
    }

    private static String escapeYaml(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    public static String nowIso() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date());
    }

    public static String readStr(File f) throws IOException {
        return new String(readBytes(f), StandardCharsets.UTF_8);
    }

    public static byte[] readBytes(File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) > 0) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }

    public static void writeStr(File f, String content) throws IOException {
        if (f.getParentFile() != null) f.getParentFile().mkdirs();
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    public static void writeBytes(File f, byte[] data) throws IOException {
        if (f.getParentFile() != null) f.getParentFile().mkdirs();
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
        }
    }

    public String savePngExport(NoteDoc doc, int pageIdx, android.graphics.Bitmap bmp) throws IOException {
        String slug = sanitizeSlug(doc.slug != null && !doc.slug.isEmpty() ? doc.slug : doc.title);
        String name = slug + "-p" + (pageIdx + 1) + ".png";
        File out = new File(getAssetsDir(), name);
        if (out.getParentFile() != null) out.getParentFile().mkdirs();
        try (FileOutputStream fos = new FileOutputStream(out)) {
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 95, fos);
        }
        return ASSETS_REL_DIR + "/" + name;
    }
}
