package ai.nova.app;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The only door between the web page and the outside world.
 *  - call(): sends an AI request to Groq or Gemini. The API key is added HERE, in native code,
 *    so the page's JavaScript never sees it.
 *  - sttStart()/sttStop(): Android speech recognition (WebView has none of its own).
 */
public class NovaBridge {
    private final MainActivity act;
    private final WebView web;
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final String groqKey = Secrets.groq();
    private final String geminiKey = Secrets.gemini();
    private final Vault vault;
    private static final java.util.List<String> CONNECTORS = java.util.Arrays.asList("openai", "anthropic", "openrouter", "groq", "gemini", "custom", "custom2", "custom3", "custom4", "cerebras", "mistral", "github", "nvidia", "huggingface");
    /** Services that speak the OpenAI format; address, model and key are saved together as JSON {u, m, k}. */
    private static final java.util.List<String> COMPAT = java.util.Arrays.asList("custom", "custom2", "custom3", "custom4", "cerebras", "mistral", "github", "nvidia", "huggingface");

    private SpeechRecognizer recognizer;
    private int sttGen = 0;

    NovaBridge(MainActivity act, WebView web) {
        this.act = act;
        this.web = web;
        this.vault = new Vault(act);
    }

    // ------------------------------------------------------------------ AI calls

    @JavascriptInterface
    public void call(final String id, final String provider, final String model, final String body) {
        if (id == null || !id.matches("\\d{1,9}") || body == null) return;
        try {
            pool.execute(new Runnable() {
                @Override public void run() { doCall(id, provider, model, body); }
            });
        } catch (Exception ignored) { }
    }

    private void doCall(String id, String provider, String model, String body) {
        URL url;
        String key;
        String style; // "bearer", "anthropic" or "gemini"
        if ("geminilist".equals(provider)) { doModels(id, "gemini"); return; }
        if ("models".equals(provider)) {
            if (model != null && model.matches("[a-z0-9]{1,20}")) doModels(id, model); else deliver(id, 400, "{}");
            return;
        }
        try {
            if ("groq".equals(provider)) {
                url = new URL("https://api.groq.com/openai/v1/chat/completions");
                key = vault.has("groq") ? vault.get("groq") : groqKey; style = "bearer";
            } else if ("openai".equals(provider)) {
                url = new URL("https://api.openai.com/v1/chat/completions");
                key = vault.get("openai"); style = "bearer";
            } else if ("openrouter".equals(provider)) {
                url = new URL("https://openrouter.ai/api/v1/chat/completions");
                key = vault.get("openrouter"); style = "bearer";
            } else if (COMPAT.contains(provider)) {
                // OpenAI-compatible service: address, model and key were saved together (encrypted).
                if (!vault.has(provider)) { deliver(id, 401, "{}"); return; }
                JSONObject cfg = new JSONObject(vault.get(provider));
                String base = cfg.optString("u", "").trim();
                if (!base.toLowerCase().startsWith("https://")) { deliver(id, 400, "{}"); return; }
                while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
                if (!base.endsWith("/chat/completions")) base += "/chat/completions";
                url = new URL(base);
                key = cfg.optString("k", ""); style = "bearer";
            } else if ("anthropic".equals(provider)) {
                url = new URL("https://api.anthropic.com/v1/messages");
                key = vault.get("anthropic"); style = "anthropic";
            } else if ("gemini".equals(provider) && model != null && model.matches("[A-Za-z0-9.\\-]{1,60}")) {
                key = vault.has("gemini") ? vault.get("gemini") : geminiKey; style = "gemini";
                // Keys starting with "AQ." are Google Cloud / Vertex AI express keys; they use a different endpoint.
                url = key.startsWith("AQ.")
                        ? new URL("https://aiplatform.googleapis.com/v1/publishers/google/models/" + model + ":generateContent")
                        : new URL("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent");
            } else {
                deliver(id, 400, "{}");
                return;
            }
            if (key.isEmpty()) {
                deliver(id, 401, "{}");
                return;
            }
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            try {
                c.setRequestMethod("POST");
                c.setConnectTimeout(15000);
                c.setReadTimeout(60000);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setRequestProperty("User-Agent", "NovaAI-Android/1.0");
                if ("bearer".equals(style)) c.setRequestProperty("Authorization", "Bearer " + key);
                else if ("anthropic".equals(style)) {
                    c.setRequestProperty("x-api-key", key);
                    c.setRequestProperty("anthropic-version", "2023-06-01");
                } else c.setRequestProperty("x-goog-api-key", key);
                byte[] out = body.getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(out.length);
                OutputStream os = c.getOutputStream();
                try { os.write(out); } finally { os.close(); }

                int code = c.getResponseCode();
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                deliver(id, code, in == null ? "{}" : readAll(in));
            } finally {
                c.disconnect();
            }
        } catch (Exception e) {
            deliver(id, 0, "{}");
        }
    }

    /** Asks a service which models this key can use, so the app can offer any of them. */
    private void doModels(String id, String target) {
        try {
            URL url;
            String key;
            String style = "bearer";
            if ("groq".equals(target)) {
                url = new URL("https://api.groq.com/openai/v1/models");
                key = vault.has("groq") ? vault.get("groq") : groqKey;
            } else if ("openai".equals(target)) {
                url = new URL("https://api.openai.com/v1/models");
                key = vault.get("openai");
            } else if ("openrouter".equals(target)) {
                url = new URL("https://openrouter.ai/api/v1/models");
                key = vault.get("openrouter");
            } else if ("anthropic".equals(target)) {
                url = new URL("https://api.anthropic.com/v1/models?limit=100");
                key = vault.get("anthropic"); style = "anthropic";
            } else if ("gemini".equals(target)) {
                key = vault.has("gemini") ? vault.get("gemini") : geminiKey; style = "gemini";
                if (key.startsWith("AQ.")) { deliver(id, 404, "{}"); return; }
                url = new URL("https://generativelanguage.googleapis.com/v1beta/models?pageSize=200");
            } else if (COMPAT.contains(target)) {
                if (!vault.has(target)) { deliver(id, 401, "{}"); return; }
                JSONObject cfg = new JSONObject(vault.get(target));
                String base = cfg.optString("u", "").trim();
                if (!base.toLowerCase().startsWith("https://")) { deliver(id, 400, "{}"); return; }
                while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
                if (base.endsWith("/chat/completions")) base = base.substring(0, base.length() - "/chat/completions".length());
                url = new URL(base + "/models");
                key = cfg.optString("k", "");
            } else {
                deliver(id, 400, "{}");
                return;
            }
            if (key == null || key.isEmpty()) { deliver(id, 401, "{}"); return; }
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            try {
                c.setRequestMethod("GET");
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setRequestProperty("User-Agent", "NovaAI-Android/1.0");
                if ("bearer".equals(style)) c.setRequestProperty("Authorization", "Bearer " + key);
                else if ("anthropic".equals(style)) {
                    c.setRequestProperty("x-api-key", key);
                    c.setRequestProperty("anthropic-version", "2023-06-01");
                } else c.setRequestProperty("x-goog-api-key", key);
                int code = c.getResponseCode();
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                deliver(id, code, in == null ? "{}" : readAll(in));
            } finally {
                c.disconnect();
            }
        } catch (Exception e) {
            deliver(id, 0, "{}");
        }
    }

    private static String readAll(InputStream in) throws Exception {
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            in.close();
        }
    }

    private void deliver(String id, int status, String text) {
        String b64 = Base64.encodeToString(text.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        runJs("window.__novaDone&&window.__novaDone('" + id + "'," + status + ",'" + b64 + "')");
    }

    // ------------------------------------------------------------------ speech recognition

    @JavascriptInterface
    public void sttStart(final String lang) {
        act.runOnUiThread(new Runnable() {
            @Override public void run() { startStt(lang); }
        });
    }

    @JavascriptInterface
    public void sttStop() {
        act.runOnUiThread(new Runnable() {
            @Override public void run() { stopStt(false); }
        });
    }

    private void startStt(String lang) {
        stopStt(false);
        if (!SpeechRecognizer.isRecognitionAvailable(act)) {
            stt("error", "service-not-allowed");
            stt("end", "");
            return;
        }
        if (act.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            act.askStartupPermissions();
            stt("error", "not-allowed");
            stt("end", "");
            return;
        }
        final int gen = ++sttGen;
        recognizer = SpeechRecognizer.createSpeechRecognizer(act);
        recognizer.setRecognitionListener(new RecognitionListener() {
            @Override public void onReadyForSpeech(Bundle params) { }
            @Override public void onBeginningOfSpeech() { if (gen == sttGen) stt("speechstart", ""); }
            @Override public void onRmsChanged(float rmsdB) { }
            @Override public void onBufferReceived(byte[] buffer) { }
            @Override public void onEndOfSpeech() { if (gen == sttGen) stt("speechend", ""); }
            @Override public void onPartialResults(Bundle partialResults) { }
            @Override public void onEvent(int eventType, Bundle params) { }

            @Override public void onResults(Bundle results) {
                if (gen != sttGen) return;
                ArrayList<String> list = results == null ? null
                        : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (list != null && !list.isEmpty()) stt("result", list.get(0));
                stt("end", "");
            }

            @Override public void onError(int error) {
                if (gen != sttGen) return;
                String code;
                switch (error) {
                    case SpeechRecognizer.ERROR_NO_MATCH:
                    case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                        code = "no-speech"; break;
                    case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                        code = "not-allowed"; break;
                    case SpeechRecognizer.ERROR_NETWORK:
                    case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                        code = "network"; break;
                    default:
                        code = "aborted";
                }
                stt("error", code);
                stt("end", "");
            }
        });
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, (lang == null || lang.isEmpty()) ? "en-US" : lang);
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        recognizer.startListening(i);
    }

    /** @param notify true when Android (not the page) stopped us, e.g. the app went to the background. */
    void stopStt(boolean notify) {
        boolean wasActive = recognizer != null;
        sttGen++;
        if (recognizer != null) {
            try { recognizer.cancel(); } catch (Exception ignored) { }
            try { recognizer.destroy(); } catch (Exception ignored) { }
            recognizer = null;
        }
        if (notify && wasActive) stt("end", "");
    }

    private void stt(String type, String data) {
        runJs("window.__novaSTT&&window.__novaSTT('" + type + "'," + JSONObject.quote(data) + ")");
    }

    // ------------------------------------------------------------------ connectors (user-supplied keys)

    @JavascriptInterface
    public String connectorSet(String provider, String key) {
        if (provider == null || key == null || !CONNECTORS.contains(provider)) return "bad";
        key = key.trim();
        if (COMPAT.contains(provider)) {
            // Saved as JSON {u: address, m: model, k: key}.
            try {
                JSONObject o = new JSONObject(key);
                if (!o.optString("u").toLowerCase().startsWith("https://") || o.optString("m").isEmpty()
                        || o.optString("k").length() < 8) return "bad";
            } catch (Exception e) { return "bad"; }
            if (key.length() > 1200) return "bad";
        } else if (key.length() < 10 || key.length() > 400) {
            return "bad";
        }
        return vault.put(provider, key) ? "ok" : "fail";
    }

    /** Address and model of each OpenAI-compatible connector. Never includes the keys. */
    @JavascriptInterface
    public String compatInfo() {
        JSONObject all = new JSONObject();
        for (String p : COMPAT) {
            try {
                if (!vault.has(p)) continue;
                JSONObject c = new JSONObject(vault.get(p));
                JSONObject o = new JSONObject();
                o.put("url", c.optString("u"));
                o.put("model", c.optString("m"));
                String n = c.optString("n", "");
                if (n.length() > 40) n = n.substring(0, 40);
                o.put("n", n);
                all.put(p, o);
            } catch (Exception ignored) { }
        }
        return all.toString();
    }

    @JavascriptInterface
    public void connectorRemove(String provider) {
        if (provider != null && CONNECTORS.contains(provider)) vault.remove(provider);
    }

    /** Names of connected providers only. Keys are never returned to the page. */
    @JavascriptInterface
    public String connectorList() {
        JSONArray a = new JSONArray();
        for (String p : CONNECTORS) if (vault.has(p)) a.put(p);
        return a.toString();
    }

    @JavascriptInterface
    public void share(final String text) {
        if (text == null) return;
        act.runOnUiThread(new Runnable() {
            @Override public void run() {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_TEXT, text);
                act.startActivity(Intent.createChooser(i, "Share"));
            }
        });
    }

    /** Providers whose key was baked in at build time (names only). */
    @JavascriptInterface
    public String builtinList() {
        JSONArray a = new JSONArray();
        if (!groqKey.isEmpty()) a.put("groq");
        if (!geminiKey.isEmpty()) a.put("gemini");
        return a.toString();
    }

    // ------------------------------------------------------------------ APK library

    private File apkDir() {
        File d = new File(act.getFilesDir(), "apks");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    private File apkFile(String name) {
        if (name == null || !name.matches("[A-Za-z0-9._\\-]{1,100}\\.apk")) return null;
        File f = new File(apkDir(), name);
        return f.isFile() ? f : null;
    }

    @JavascriptInterface
    public void apkPick() {
        act.runOnUiThread(new Runnable() {
            @Override public void run() { act.pickApks(); }
        });
    }

    @JavascriptInterface
    public String apkList() {
        JSONArray arr = new JSONArray();
        File[] files = apkDir().listFiles();
        if (files != null) {
            java.util.Arrays.sort(files);
            for (File f : files) {
                if (!f.getName().endsWith(".apk")) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("file", f.getName());
                    o.put("size", f.length());
                    android.content.pm.PackageInfo info =
                            act.getPackageManager().getPackageArchiveInfo(f.getAbsolutePath(), 0);
                    if (info != null) {
                        o.put("pkg", info.packageName);
                        info.applicationInfo.sourceDir = f.getAbsolutePath();
                        info.applicationInfo.publicSourceDir = f.getAbsolutePath();
                        o.put("name", String.valueOf(info.applicationInfo.loadLabel(act.getPackageManager())));
                    }
                    arr.put(o);
                } catch (Exception ignored) { }
            }
        }
        return arr.toString();
    }

    @JavascriptInterface
    public void apkInstall(final String name) {
        final File f = apkFile(name);
        if (f == null) return;
        act.runOnUiThread(new Runnable() {
            @Override public void run() {
                if (!act.installApk(f)) runJs("window.__novaApk&&window.__novaApk('need-permission')");
            }
        });
    }

    @JavascriptInterface
    public void apkRemove(String name) {
        File f = apkFile(name);
        if (f != null) //noinspection ResultOfMethodCallIgnored
            f.delete();
    }

    /** Copy APKs the user picked into the app's private library (runs off the UI thread). */
    void importApks(final java.util.List<android.net.Uri> uris) {
        pool.execute(new Runnable() {
            @Override public void run() {
                String result = "";
                for (android.net.Uri u : uris) {
                    File tmp = null;
                    try {
                        String display = null;
                        android.database.Cursor c = act.getContentResolver().query(u, null, null, null, null);
                        if (c != null) {
                            try {
                                int i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                                if (i >= 0 && c.moveToFirst()) display = c.getString(i);
                            } finally { c.close(); }
                        }
                        String base = (display == null ? "app" : display).replaceAll("(?i)\\.apk$", "")
                                .replaceAll("[^A-Za-z0-9._\\-]", "_");
                        if (base.isEmpty()) base = "app";
                        if (base.length() > 80) base = base.substring(0, 80);
                        tmp = new File(apkDir(), base + ".tmp");
                        InputStream in = act.getContentResolver().openInputStream(u);
                        if (in == null) throw new Exception("no stream");
                        java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
                        try {
                            byte[] buf = new byte[65536];
                            int n;
                            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        } finally { out.close(); in.close(); }
                        if (act.getPackageManager().getPackageArchiveInfo(tmp.getAbsolutePath(), 0) == null)
                            throw new Exception("not an apk");
                        File dest = new File(apkDir(), base + ".apk");
                        //noinspection ResultOfMethodCallIgnored
                        dest.delete();
                        if (!tmp.renameTo(dest)) throw new Exception("rename failed");
                    } catch (Exception e) {
                        result = "notapk";
                        if (tmp != null) //noinspection ResultOfMethodCallIgnored
                            tmp.delete();
                    }
                }
                runJs("window.__novaApk&&window.__novaApk('" + result + "')");
            }
        });
    }

    // ------------------------------------------------------------------ plumbing

    private void runJs(final String js) {
        act.runOnUiThread(new Runnable() {
            @Override public void run() { web.evaluateJavascript(js, null); }
        });
    }

    void shutdown() {
        stopStt(false);
        pool.shutdownNow();
    }
}
