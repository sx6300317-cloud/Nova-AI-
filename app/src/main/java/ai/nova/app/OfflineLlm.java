package ai.nova.app;

import android.content.Context;
import android.net.Uri;

import com.google.mediapipe.tasks.genai.llminference.LlmInference;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.json.JSONObject;

/** A small AI that runs on the phone itself (no internet). The model file is downloaded or chosen once. */
final class OfflineLlm {
    private final Context ctx;
    private final NovaBridge bridge;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private LlmInference engine;
    private volatile boolean cancel;

    OfflineLlm(Context c, NovaBridge b) {
        ctx = c;
        bridge = b;
    }

    private File dir() {
        File d = new File(ctx.getFilesDir(), "offline");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    private File target(boolean lite) { return new File(dir(), lite ? "model.litertlm" : "model.task"); }
    private File model() { File l = target(true); return l.isFile() ? l : target(false); }
    boolean isLite() { return model().getName().endsWith(".litertlm"); }
    private File nameFile() { return new File(dir(), "model.name"); }

    String status() {
        try {
            JSONObject o = new JSONObject();
            File f = model();
            o.put("ready", f.isFile() && f.length() > 1000000);
            File lf = target(true);
            o.put("vision", lf.isFile() && lf.length() > 1000000);   // decided by the real file, not by a saved name
            o.put("format", f.isFile() ? (f.getName().endsWith(".litertlm") ? "litertlm" : "mediapipe-task") : "none");
            o.put("mb", f.isFile() ? f.length() / 1048576 : 0);
            String name = "";
            if (nameFile().isFile()) {
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(nameFile()));
                try { name = String.valueOf(r.readLine()); } finally { r.close(); }
            }
            if (name.isEmpty() || "null".equals(name)) name = f.isFile() ? f.getName() : "";
            o.put("name", name);
            return o.toString();
        } catch (Exception e) {
            return "{\"ready\":false}";
        }
    }

    private void js(String type, String data) {
        bridge.js("window.__novaOffline&&window.__novaOffline('" + type + "'," + JSONObject.quote(data) + ")");
    }

    private String modelName() {
        try {
            if (nameFile().isFile()) {
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(nameFile()));
                try { String l = r.readLine(); return l == null ? "" : l; } finally { r.close(); }
            }
        } catch (Exception ignored) { }
        return "";
    }

    private void saveName(String n) {
        try {
            FileOutputStream os = new FileOutputStream(nameFile());
            try { os.write(n.getBytes("UTF-8")); } finally { os.close(); }
        } catch (Exception ignored) { }
    }

    void cancelDownload() { cancel = true; }

    void download(final String urlIn) {
        cancel = false;
        io.execute(new Runnable() {
            @Override public void run() {
                File part = new File(dir(), "model.part");
                try {
                    if (!urlIn.matches("(?i)^https://[^\\s]+$")) { js("error", "The link must start with https://"); return; }
                    long have = part.isFile() ? part.length() : 0;
                    String cur = urlIn;
                    String wantSha = null;   // Hugging Face sends the file's SHA-256 in x-linked-etag
                    HttpURLConnection c = null;
                    for (int hop = 0; hop < 6; hop++) {
                        c = (HttpURLConnection) new URL(cur).openConnection();
                        c.setInstanceFollowRedirects(false);
                        c.setConnectTimeout(20000);
                        c.setReadTimeout(60000);
                        c.setRequestProperty("User-Agent", "NovaAI-Android/1.0");
                        if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
                        int code = c.getResponseCode();
                        String le = c.getHeaderField("x-linked-etag");
                        if (le != null && le.replace("\"", "").matches("[0-9a-fA-F]{64}")) wantSha = le.replace("\"", "").toLowerCase(java.util.Locale.ROOT);
                        if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                            cur = new URL(new URL(cur), c.getHeaderField("Location")).toString();
                            if (!cur.startsWith("https://")) { js("error", "The link redirected to an unsafe address."); return; }
                            c.disconnect();
                            continue;
                        }
                        break;
                    }
                    int code = c.getResponseCode();
                    if (code != 200 && code != 206) { js("error", "The download failed (code " + code + ").  The link may need a login."); return; }
                    boolean append = code == 206;
                    long total = c.getContentLengthLong();
                    if (append && total > 0) total += have;
                    if (!append) have = 0;
                    InputStream in = c.getInputStream();
                    OutputStream out = new FileOutputStream(part, append);
                    try {
                        byte[] buf = new byte[65536];
                        long done = have, lastTick = 0;
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            if (cancel) { js("error", "Stopped. Tap download again to continue."); return; }
                            out.write(buf, 0, n);
                            done += n;
                            long now = System.currentTimeMillis();
                            if (now - lastTick > 700) {
                                lastTick = now;
                                js("progress", (total > 0 ? (done * 100 / total) : -1) + "|" + (done / 1048576));
                            }
                        }
                    } finally {
                        out.close();
                        in.close();
                    }
                    if (part.length() < 1000000) { js("error", "The file is too small to be a model."); part.delete(); return; }
                    if (total > 0 && part.length() != total) { js("error", "The download is incomplete (" + (part.length() / 1048576) + " of " + (total / 1048576) + " MB). Tap download again to continue."); return; }
                    if (wantSha != null) {
                        js("progress", "-1|" + (part.length() / 1048576));   // verifying
                        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                        try (InputStream fin = new java.io.FileInputStream(part)) {
                            byte[] b2 = new byte[1 << 20];
                            int r2;
                            while ((r2 = fin.read(b2)) > 0) md.update(b2, 0, r2);
                        }
                        StringBuilder hex = new StringBuilder();
                        for (byte x : md.digest()) hex.append(String.format("%02x", x));
                        if (!hex.toString().equals(wantSha)) { part.delete(); js("error", "The model file is damaged (checksum mismatch). I deleted it, please download again."); return; }
                    }
                    closeEngine();
                    String nm = urlIn.substring(urlIn.lastIndexOf('/') + 1);
                    int q = nm.indexOf('?');
                    if (q > 0) nm = nm.substring(0, q);
                    target(nm.endsWith(".litertlm")).delete();   // only replace the same kind: a vision model is never deleted by a text model download
                    if (!part.renameTo(target(nm.endsWith(".litertlm")))) { js("error", "Could not save the model."); return; }
                    saveName(nm);
                    js("ready", "");
                } catch (Exception e) {
                    js("error", "Download problem: " + e.getClass().getSimpleName() + ". Check the internet and try again (it continues where it stopped).");
                }
            }
        });
    }

    void importUri(final Uri uri, final String name) {
        cancel = false;
        io.execute(new Runnable() {
            @Override public void run() {
                try {
                    InputStream in = ctx.getContentResolver().openInputStream(uri);
                    if (in == null) { js("error", "Could not open that file."); return; }
                    File part = new File(dir(), "model.part");
                    OutputStream out = new FileOutputStream(part, false);
                    try {
                        byte[] buf = new byte[65536];
                        long done = 0, lastTick = 0;
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            done += n;
                            long now = System.currentTimeMillis();
                            if (now - lastTick > 700) { lastTick = now; js("progress", "-1|" + (done / 1048576)); }
                        }
                    } finally {
                        out.close();
                        in.close();
                    }
                    closeEngine();
                    String nm2 = name == null || name.isEmpty() ? "model.task" : name;
                    target(nm2.endsWith(".litertlm")).delete();
                    if (!part.renameTo(target(nm2.endsWith(".litertlm")))) { js("error", "Could not save the model."); return; }
                    saveName(nm2);
                    js("ready", "");
                } catch (Exception e) {
                    js("error", "Could not copy the file: " + e.getClass().getSimpleName());
                }
            }
        });
    }

    void delete() {
        io.execute(new Runnable() {
            @Override public void run() {
                closeEngine();
                //noinspection ResultOfMethodCallIgnored
                target(true).delete();
                //noinspection ResultOfMethodCallIgnored
                target(false).delete();
                //noinspection ResultOfMethodCallIgnored
                nameFile().delete();
                //noinspection ResultOfMethodCallIgnored
                new File(dir(), "model.part").delete();
                js("status", "");
            }
        });
    }

    private LiteVision lite;

    volatile String lastError = "";
    volatile boolean loadedOk = false;

    /** Looks at the real files on the phone and reports what is installed and whether it can be used. */
    String diag() {
        try {
            JSONObject o = new JSONObject();
            org.json.JSONArray files = new org.json.JSONArray();
            File[] fs = dir().listFiles();
            if (fs != null) for (File f : fs) {
                JSONObject j = new JSONObject().put("file", f.getName()).put("mb", f.length() / 1048576.0);
                if (f.length() > 16) {
                    byte[] h = new byte[8];
                    try (java.io.FileInputStream in = new java.io.FileInputStream(f)) { int n = in.read(h); j.put("header", new String(h, 0, Math.max(0, n), "ISO-8859-1").replaceAll("[^\\x20-\\x7e]", ".")); }
                    catch (Exception e) { j.put("header", "unreadable: " + e.getClass().getSimpleName()); }
                }
                j.put("readable", f.canRead());
                files.put(j);
            }
            o.put("files", files);
            o.put("status", new JSONObject(status()));
            o.put("path", dir().getAbsolutePath());
            o.put("freeMb", dir().getUsableSpace() / 1048576);
            android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) { android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo(); am.getMemoryInfo(mi); o.put("ramFreeMb", mi.availMem / 1048576).put("ramTotalMb", mi.totalMem / 1048576); }
            o.put("engineLoaded", loadedOk);
            o.put("lastError", lastError);
            return o.toString();
        } catch (Exception e) {
            return "{\"error\":\"" + e.getClass().getSimpleName() + "\"}";
        }
    }

    /** Real test: loads the model and shows it a plain red picture. Nothing here is faked: the answer is the model's own. */
    void test() {
        io.execute(new Runnable() {
            @Override public void run() {
                long t0 = System.currentTimeMillis();
                try {
                    if (!model().isFile()) { js("test", "No model is installed."); return; }
                    if (!isLite()) {
                        String r = generate("<start_of_turn>user\nSay OK.<end_of_turn>\n<start_of_turn>model\n");
                        js("test", "Text test passed in " + (System.currentTimeMillis() - t0) / 1000 + " s. Answer: " + r.trim() + "\nThis model cannot look at pictures.");
                        return;
                    }
                    android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(160, 160, android.graphics.Bitmap.Config.ARGB_8888);
                    bm.eraseColor(0xFFD32F2F);
                    File img = new File(ctx.getCacheDir(), "vision-test.jpg");
                    try (FileOutputStream fo = new FileOutputStream(img)) { bm.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, fo); }
                    String r = generateLite("You are a careful assistant.", "What colour fills this picture? Answer with one word.", img.getAbsolutePath());
                    js("test", "Picture test passed in " + (System.currentTimeMillis() - t0) / 1000 + " s. I showed it a red picture and the model answered: " + r.trim());
                } catch (Throwable t) {
                    js("test", "Test FAILED: " + t.getClass().getSimpleName() + ": " + t.getMessage());
                }
            }
        });
    }

    private synchronized void closeEngine() {
        if (engine != null) { try { engine.close(); } catch (Throwable ignored) { } engine = null; }
        if (lite != null) { lite.close(); }
    }

    /** Offline AI that can look at a picture. Needs a .litertlm model (for example Gemma). */
    synchronized String generateLite(String system, String prompt, String imagePath) throws Exception {
        if (!model().isFile()) throw new IllegalStateException("no model");
        if (lite == null) lite = new LiteVision(ctx);
        try {
            String r = lite.generate(model().getAbsolutePath(), imagePath, system, prompt);
            lastError = ""; loadedOk = true;
            return r;
        } catch (Throwable t) {
            lastError = t.getClass().getSimpleName() + ": " + t.getMessage();
            loadedOk = false;
            if (t instanceof Exception) throw (Exception) t;
            throw new RuntimeException(lastError);
        }
    }

    /** Runs the model. The first call also loads it, which can take a little while. */
    synchronized String generate(String prompt) throws Exception {
        if (!model().isFile()) throw new IllegalStateException("no model");
        if (isLite()) return generateLite("You are Nova, a friendly assistant.", prompt, null);
        if (engine == null) {
            LlmInference.LlmInferenceOptions opts = LlmInference.LlmInferenceOptions.builder()
                    .setModelPath(model().getAbsolutePath())
                    .setMaxTokens(modelName().contains("ekv4096") ? 3072 : 1024)
                    .build();
            engine = LlmInference.createFromOptions(ctx, opts);
        }
        return engine.generateResponse(prompt);
    }

    void shutdown() {
        closeEngine();
        io.shutdownNow();
    }
}
