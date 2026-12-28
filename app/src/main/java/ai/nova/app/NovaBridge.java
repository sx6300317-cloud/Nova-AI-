package ai.nova.app;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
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
import java.util.List;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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

    // Android plays a "tu-dut" beep when listening starts and stops. We silence it while listening.
    private final Handler ui = new Handler(Looper.getMainLooper());
    // STREAM_ACCESSIBILITY = 10 (some voice services play their earcon there)
    private final int[] beepStreams = { AudioManager.STREAM_MUSIC, AudioManager.STREAM_SYSTEM, AudioManager.STREAM_NOTIFICATION,
            AudioManager.STREAM_ALARM, 10, 11, AudioManager.STREAM_VOICE_CALL, AudioManager.STREAM_DTMF };
    private final boolean[] beepChanged = new boolean[8];
    private boolean onDeviceBroken = false, usingOnDevice = false;
    private boolean beepMuted = false;
    private final Runnable unmuteTask = new Runnable() {
        @Override public void run() { setBeepMuted(false); }
    };

    // The phone's own text-to-speech engine, so every installed voice (also Bengali) can be listed and chosen.
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private int ttsSeq = 0;
    private final Map<String, Voice> ttsVoices = new HashMap<>();

    NovaBridge(MainActivity act, WebView web) {
        this.act = act;
        this.web = web;
        this.vault = new Vault(act);
        // If the app was killed while the beep was muted, give the sound back now.
        if (act.getSharedPreferences("nova_audio", Context.MODE_PRIVATE).getBoolean("muted", false)) {
            AudioManager am = (AudioManager) act.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                for (int s : beepStreams) {
                    try { am.adjustStreamVolume(s, AudioManager.ADJUST_UNMUTE, 0); } catch (Exception ignored) { }
                }
            }
            act.getSharedPreferences("nova_audio", Context.MODE_PRIVATE).edit().putBoolean("muted", false).apply();
        }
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
        if ("transcribe".equals(provider)) { doTranscribe(id, body); return; }
        if ("offline".equals(provider)) { doOffline(id, body); return; }
        if ("websearch".equals(provider)) { doWebSearch(id, body); return; }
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
            } else if ("free".equals(provider)) {
                // keyless public AI (text and pictures) used only when nothing with a key is connected
                url = new URL("https://text.pollinations.ai/openai");
                key = "free"; style = "none";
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
                c.setReadTimeout(120000);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setRequestProperty("User-Agent", "NovaAI-Android/1.0");
                if ("none".equals(style)) { /* no key */ }
                else if ("bearer".equals(style)) c.setRequestProperty("Authorization", "Bearer " + key);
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

    /** Turns a recorded sound (16 kHz wav, base64) into text with Groq Whisper. Used so listening can be silent (no recogniser beep). */
    /** Live web search with no key: DuckDuckGo, then Bing, plus a Wikipedia summary. Returns {"results":[{"t","s","u"}],"wiki":{"t","x","u"}}. */
    private void doWebSearch(String id, String body) {
        JSONArray out = new JSONArray();
        JSONObject wiki = null;
        try {
            JSONObject req = new JSONObject(body);
            String q = req.optString("q", "").trim();
            if (q.isEmpty() || q.length() > 300) { deliver(id, 400, "{}"); return; }
            String kind = req.optString("kind", "web");
            if ("images".equals(kind)) {
                try {
                    String hb = httpGet("https://www.bing.com/images/search?setlang=en&adlt=moderate&q=" + java.net.URLEncoder.encode(q, "UTF-8"), 3000000, true);
                    java.util.regex.Matcher im = java.util.regex.Pattern.compile("class=\"iusc\"[^>]*?\\sm=\"([^\"]+)\"").matcher(hb);
                    while (im.find() && out.length() < 12) {
                        try {
                            JSONObject o = new JSONObject(im.group(1).replace("&quot;", "\"").replace("&amp;", "&"));
                            String turl = o.optString("turl"), purl = o.optString("purl");
                            if (!turl.startsWith("http") || !purl.startsWith("http")) continue;
                            String host = "";
                            try { host = new java.net.URI(purl).getHost(); } catch (Exception ignored) { }
                            out.put(new JSONObject().put("t", clean(o.optString("t"))).put("s", host == null ? "" : host.replaceFirst("^www\\.", "")).put("u", purl).put("img", turl));
                        } catch (Exception ignored) { }
                    }
                } catch (Exception ignored) { }
                deliver(id, 200, new JSONObject().put("results", out).toString());
                return;
            }
            if ("youtube".equals(kind)) {
                try { out = youtube(q, req.optBoolean("latest", false)); } catch (Exception ignored) { }
                if (out.length() > 0) { deliver(id, 200, new JSONObject().put("results", out).toString()); return; }
            }
            String site = "tiktok".equals(kind) ? "tiktok.com" : "facebook".equals(kind) ? "facebook.com" : "instagram".equals(kind) ? "instagram.com" : "twitter".equals(kind) ? "x.com" : "youtube".equals(kind) ? "youtube.com/watch" : null;
            if (site != null) q = "site:" + site + " " + q;
            String enc = java.net.URLEncoder.encode(q, "UTF-8");
            try {
                String html = httpGet("https://html.duckduckgo.com/html/?q=" + enc);
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>.*?class=\"result__snippet\"[^>]*>(.*?)</a>", java.util.regex.Pattern.DOTALL).matcher(html);
                while (m.find() && out.length() < 6) {
                    String u = m.group(1);
                    int k = u.indexOf("uddg=");
                    if (k >= 0) { u = u.substring(k + 5); int e = u.indexOf('&'); if (e > 0) u = u.substring(0, e); u = java.net.URLDecoder.decode(u, "UTF-8"); }
                    if (u.startsWith("//")) u = "https:" + u;
                    out.put(new JSONObject().put("t", clean(m.group(2))).put("s", clean(m.group(3))).put("u", u));
                }
            } catch (Exception ignored) { }
            if (out.length() == 0) {
                try {
                    String html = httpGet("https://www.bing.com/search?setlang=en&q=" + enc);
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("<li class=\"b_algo\".*?<h2[^>]*><a[^>]*href=\"(http[^\"]+)\"[^>]*>(.*?)</a></h2>(.*?)</li>", java.util.regex.Pattern.DOTALL).matcher(html);
                    while (m.find() && out.length() < 6) {
                        java.util.regex.Matcher sp = java.util.regex.Pattern.compile("<p[^>]*>(.*?)</p>", java.util.regex.Pattern.DOTALL).matcher(m.group(3));
                        out.put(new JSONObject().put("t", clean(m.group(2))).put("s", sp.find() ? clean(sp.group(1)) : "").put("u", m.group(1)));
                    }
                } catch (Exception ignored) { }
            }
            if (site != null) { deliver(id, 200, new JSONObject().put("results", out).toString()); return; }
            try {
                String host = q.matches(".*[\\u0980-\\u09FF].*") ? "bn" : "en";
                JSONArray arr = new JSONObject(httpGet("https://" + host + ".wikipedia.org/w/api.php?action=query&list=search&utf8=1&format=json&srlimit=3&srsearch=" + enc)).getJSONObject("query").getJSONArray("search");
                if (arr.length() > 0) {
                    String ti = arr.getJSONObject(0).optString("title");
                    String pu = "https://" + host + ".wikipedia.org/wiki/" + java.net.URLEncoder.encode(ti.replace(' ', '_'), "UTF-8");
                    try {
                        JSONObject sm = new JSONObject(httpGet("https://" + host + ".wikipedia.org/api/rest_v1/page/summary/" + java.net.URLEncoder.encode(ti.replace(' ', '_'), "UTF-8")));
                        String ex = sm.optString("extract", "");
                        if (!ex.isEmpty()) wiki = new JSONObject().put("t", ti).put("x", ex.length() > 600 ? ex.substring(0, 600) + "…" : ex).put("u", pu);
                    } catch (Exception ignored) { }
                    if (out.length() == 0) {
                        for (int n = 0; n < arr.length(); n++) {
                            JSONObject o = arr.getJSONObject(n);
                            String t2 = o.optString("title");
                            out.put(new JSONObject().put("t", t2).put("s", clean(o.optString("snippet"))).put("u", "https://" + host + ".wikipedia.org/wiki/" + java.net.URLEncoder.encode(t2.replace(' ', '_'), "UTF-8")));
                        }
                    }
                }
            } catch (Exception ignored) { }
        } catch (Exception ignored) { }
        try {
            JSONObject res = new JSONObject().put("results", out);
            if (wiki != null) res.put("wiki", wiki);
            deliver(id, 200, res.toString());
        } catch (Exception e) { deliver(id, 500, "{}"); }
    }

    /** YouTube search with no key: reads the results page. Newest first when asked. */
    private JSONArray youtube(String q, boolean latest) throws Exception {
        JSONArray out = new JSONArray();
        String html = httpGet("https://www.youtube.com/results?hl=en&search_query=" + java.net.URLEncoder.encode(q, "UTF-8") + (latest ? "&sp=CAI%253D" : ""), 4000000, true);
        int i = html.indexOf("ytInitialData = ");
        if (i < 0) return out;
        int st = html.indexOf('{', i), en = html.indexOf(";</script>", st);
        if (st < 0 || en < 0) return out;
        JSONObject d = new JSONObject(html.substring(st, en));
        JSONArray secs = d.getJSONObject("contents").getJSONObject("twoColumnSearchResultsRenderer").getJSONObject("primaryContents").getJSONObject("sectionListRenderer").getJSONArray("contents");
        for (int a = 0; a < secs.length() && out.length() < 6; a++) {
            JSONObject isr = secs.getJSONObject(a).optJSONObject("itemSectionRenderer");
            if (isr == null) continue;
            JSONArray items = isr.optJSONArray("contents");
            if (items == null) continue;
            for (int b = 0; b < items.length() && out.length() < 6; b++) {
                JSONObject v = items.getJSONObject(b).optJSONObject("videoRenderer");
                if (v == null) continue;
                String vid = v.optString("videoId");
                if (vid.isEmpty()) continue;
                JSONArray tr = v.optJSONObject("title") == null ? null : v.getJSONObject("title").optJSONArray("runs");
                String title = tr != null && tr.length() > 0 ? tr.getJSONObject(0).optString("text") : "Video";
                JSONArray or = v.optJSONObject("ownerText") == null ? null : v.getJSONObject("ownerText").optJSONArray("runs");
                String ch = or != null && or.length() > 0 ? or.getJSONObject(0).optString("text") : "";
                String when = v.optJSONObject("publishedTimeText") == null ? "" : v.getJSONObject("publishedTimeText").optString("simpleText");
                String views = v.optJSONObject("viewCountText") == null ? "" : v.getJSONObject("viewCountText").optString("simpleText");
                String len = v.optJSONObject("lengthText") == null ? "" : v.getJSONObject("lengthText").optString("simpleText");
                StringBuilder sb = new StringBuilder(ch);
                if (!when.isEmpty()) sb.append(sb.length() > 0 ? " · " : "").append(when);
                if (!views.isEmpty()) sb.append(sb.length() > 0 ? " · " : "").append(views);
                if (!len.isEmpty()) sb.append(sb.length() > 0 ? " · " : "").append(len);
                out.put(new JSONObject().put("t", title).put("s", sb.toString()).put("u", "https://www.youtube.com/watch?v=" + vid).put("img", "https://i.ytimg.com/vi/" + vid + "/hqdefault.jpg"));
            }
        }
        return out;
    }

    private static String clean(String s) {
        return s.replaceAll("<[^>]*>", "").replace("&amp;", "&").replace("&quot;", "\"").replace("&#x27;", "'").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">").replaceAll("\\s+", " ").trim();
    }

    private static String httpGet(String u) throws Exception { return httpGet(u, 600000, false); }

    private static String httpGet(String u, int cap, boolean desktop) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        try {
            c.setConnectTimeout(8000);
            c.setReadTimeout(12000);
            c.setRequestProperty("User-Agent", desktop ? "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36" : "Mozilla/5.0 (Linux; Android 13) NovaAI/1.0");
            if (desktop) { c.setRequestProperty("Accept-Language", "en-US,en;q=0.9"); c.setRequestProperty("Cookie", "CONSENT=YES+1; SOCS=CAI"); }
            InputStream in = c.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n, total = 0;
            while ((n = in.read(chunk)) > 0 && total < cap) { buf.write(chunk, 0, n); total += n; }
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        } finally { c.disconnect(); }
    }

    private void doTranscribe(String id, String body) {
        int[] c = new int[1];
        String r = transcribeRaw(body, c);
        deliver(id, c[0], r);
    }

    boolean hasGroqKey() { return vault.has("groq") || !groqKey.isEmpty(); }

    String transcribeRaw(String body, int[] codeOut) {
        try {
            JSONObject j = new JSONObject(body);
            byte[] wav = Base64.decode(j.optString("wav", ""), Base64.DEFAULT);
            String lang = j.optString("lang", "");
            String key = vault.has("groq") ? vault.get("groq") : groqKey;
            if (key.isEmpty()) { codeOut[0] = 401; return "{}"; }
            if (wav.length < 100 || wav.length > 20 * 1024 * 1024) { codeOut[0] = 400; return "{}"; }
            String bnd = "----nova" + System.currentTimeMillis();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            java.util.LinkedHashMap<String, String> fields = new java.util.LinkedHashMap<>();
            String model = j.optString("model", "whisper-large-v3-turbo");
            if (!model.equals("whisper-large-v3") && !model.equals("whisper-large-v3-turbo")) model = "whisper-large-v3";
            fields.put("model", model);
            fields.put("response_format", j.has("model") ? "verbose_json" : "json");   // verbose gives per-sentence confidence for the smart checks
            fields.put("temperature", "0");
            if (lang.matches("[a-z]{2,3}")) fields.put("language", lang);   // empty = Whisper detects English / Bengali by itself
            String hint = j.optString("prompt", "");
            if (!hint.isEmpty()) fields.put("prompt", hint.length() > 600 ? hint.substring(0, 600) : hint);
            for (Map.Entry<String, String> e : fields.entrySet()) {
                out.write(("--" + bnd + "\r\nContent-Disposition: form-data; name=\"" + e.getKey() + "\"\r\n\r\n" + e.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
            }
            out.write(("--" + bnd + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(wav);
            out.write(("\r\n--" + bnd + "--\r\n").getBytes(StandardCharsets.UTF_8));
            byte[] data = out.toByteArray();
            HttpURLConnection c = (HttpURLConnection) new URL("https://api.groq.com/openai/v1/audio/transcriptions").openConnection();
            try {
                c.setRequestMethod("POST");
                c.setConnectTimeout(15000);
                c.setReadTimeout(60000);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + bnd);
                c.setRequestProperty("Authorization", "Bearer " + key);
                c.setRequestProperty("User-Agent", "NovaAI-Android/1.0");
                c.setFixedLengthStreamingMode(data.length);
                OutputStream os = c.getOutputStream();
                try { os.write(data); } finally { os.close(); }
                int code = c.getResponseCode();
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                codeOut[0] = code;
                return in == null ? "{}" : readAll(in);
            } finally {
                c.disconnect();
            }
        } catch (Exception e) {
            codeOut[0] = 0;
            return "{}";
        }
    }

    /** Saves a website the AI wrote into the phone's Downloads folder. Returns a short message for the user. */
    @JavascriptInterface
    public String saveSite(String name, String html) {
        try {
            if (html == null || html.isEmpty() || html.length() > 8 * 1024 * 1024) return "ERR";
            String fn = (name == null ? "" : name).replaceAll("[^A-Za-z0-9._-]", "_");
            if (fn.isEmpty()) fn = "nova-site.html";
            if (!fn.toLowerCase(Locale.ROOT).endsWith(".html")) fn += ".html";
            byte[] data = html.getBytes(StandardCharsets.UTF_8);
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                android.content.ContentValues cv = new android.content.ContentValues();
                cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, fn);
                cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/html");
                cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS);
                android.net.Uri u = act.getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (u == null) return "ERR";
                OutputStream os = act.getContentResolver().openOutputStream(u);
                if (os == null) return "ERR";
                try { os.write(data); } finally { os.close(); }
                return "OK:Downloads/" + fn;
            }
            File dir = act.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS);
            if (dir == null) return "ERR";
            dir.mkdirs();
            File f = new File(dir, fn);
            java.io.FileOutputStream os = new java.io.FileOutputStream(f);
            try { os.write(data); } finally { os.close(); }
            return "OK:" + f.getAbsolutePath();
        } catch (Exception e) {
            return "ERR";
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

    // ------------------------------------------------------------------ silence the listening beep

    private void setBeepMuted(boolean mute) {
        if (mute == beepMuted) return;
        AudioManager am = (AudioManager) act.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        for (int i = 0; i < beepStreams.length; i++) {
            try {
                if (mute) {
                    beepChanged[i] = !am.isStreamMute(beepStreams[i]); // never touch a stream the user muted
                    if (beepChanged[i]) am.adjustStreamVolume(beepStreams[i], AudioManager.ADJUST_MUTE, 0);
                } else if (beepChanged[i]) {
                    am.adjustStreamVolume(beepStreams[i], AudioManager.ADJUST_UNMUTE, 0);
                    beepChanged[i] = false;
                }
            } catch (Exception ignored) {
                beepChanged[i] = false; // some phones refuse (Do Not Disturb); the beep may still play there
            }
        }
        beepMuted = mute;
        act.getSharedPreferences("nova_audio", Context.MODE_PRIVATE).edit().putBoolean("muted", mute).apply();
    }

    /** Sound back on shortly after listening ends, so the "stop" beep is also silent. */
    private void unmuteSoon() {
        ui.removeCallbacks(unmuteTask);
        ui.postDelayed(unmuteTask, 700);
    }

    /** The page calls this right before it speaks, so a quick answer is never muted. */
    @JavascriptInterface
    public void audioRestore() {
        act.runOnUiThread(new Runnable() {
            @Override public void run() { ui.removeCallbacks(unmuteTask); setBeepMuted(false); }
        });
    }

    // ------------------------------------------------------------------ speech recognition

    @JavascriptInterface
    public void sttStart(final String lang) {
        act.runOnUiThread(new Runnable() {
            @Override public void run() { startStt(lang, false, false); }
        });
    }

    /** Dictation: partial words while you talk, and optionally the phone's offline recogniser. */
    @JavascriptInterface
    public void sttStartEx(final String lang, final boolean partial, final boolean offline) {
        act.runOnUiThread(new Runnable() {
            @Override public void run() { startStt(lang, partial, offline); }
        });
    }

    /** Stop listening now but still deliver what was heard. */
    @JavascriptInterface
    public void sttFinish() {
        act.runOnUiThread(new Runnable() {
            @Override public void run() { try { if (recognizer != null) recognizer.stopListening(); } catch (Exception ignored) { } }
        });
    }

    @JavascriptInterface
    public void sttStop() {
        act.runOnUiThread(new Runnable() {
            @Override public void run() { stopStt(false); }
        });
    }

    private void startStt(String lang, final boolean partial, boolean offline) {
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
        ui.removeCallbacks(unmuteTask);
        setBeepMuted(true);
        usingOnDevice = false;
        // The phone's on-device recogniser (Android 12+) works without internet; fall back to the normal one if it is not ready
        if (android.os.Build.VERSION.SDK_INT >= 31 && !onDeviceBroken) {
            try {
                if (SpeechRecognizer.isOnDeviceRecognitionAvailable(act)) {
                    recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(act);
                    usingOnDevice = true;
                }
            } catch (Exception e) { recognizer = null; usingOnDevice = false; }
        }
        if (recognizer == null) recognizer = SpeechRecognizer.createSpeechRecognizer(act);
        final boolean onDev = usingOnDevice;
        final String lang0 = lang;
        final boolean offline0 = offline;
        recognizer.setRecognitionListener(new RecognitionListener() {
            @Override public void onReadyForSpeech(Bundle params) { }
            @Override public void onBeginningOfSpeech() { if (gen == sttGen) stt("speechstart", ""); }
            private long lastRms = 0;
            @Override public void onRmsChanged(float rmsdB) {
                if (!partial || gen != sttGen) return;
                long n = System.currentTimeMillis();
                if (n - lastRms < 80) return;
                lastRms = n;
                stt("rms", String.valueOf(rmsdB));
            }
            @Override public void onBufferReceived(byte[] buffer) { }
            @Override public void onEndOfSpeech() { if (gen == sttGen) stt("speechend", ""); }
            @Override public void onPartialResults(Bundle partialResults) {
                if (!partial || gen != sttGen || partialResults == null) return;
                ArrayList<String> pl = partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (pl != null && !pl.isEmpty() && pl.get(0) != null && !pl.get(0).isEmpty()) stt("partial", pl.get(0));
            }
            @Override public void onEvent(int eventType, Bundle params) { }

            @Override public void onResults(Bundle results) {
                if (gen != sttGen) return;
                ArrayList<String> list = results == null ? null
                        : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                unmuteSoon();
                float[] cs = results == null ? null : results.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES);
                if (cs != null && cs.length > 0) stt("conf", String.valueOf(cs[0]));
                if (list != null && !list.isEmpty()) stt("result", list.get(0));
                stt("end", "");
            }

            @Override public void onError(int error) {
                if (gen != sttGen) return;
                if (onDev && (error == 12 || error == 13 || error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_SERVER
                        || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_AUDIO)) {
                    onDeviceBroken = true;     // no language pack or not usable: use the normal recogniser from now on
                    startStt(lang0, partial, offline0);
                    return;
                }
                String code;
                switch (error) {
                    case SpeechRecognizer.ERROR_NO_MATCH:
                    case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                        code = "no-speech"; break;
                    case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                        code = "not-allowed"; break;
                    case SpeechRecognizer.ERROR_NETWORK:
                    case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                    case SpeechRecognizer.ERROR_SERVER:
                        code = "network"; break;
                    case 12:
                    case 13:
                        code = "language-not-supported"; break;
                    default:
                        code = "aborted";
                }
                unmuteSoon();
                stt("error", code);
                stt("end", "");
            }
        });
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, (lang == null || lang.isEmpty()) ? "en-US" : lang);
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, partial);
        if (offline) i.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5);
        // Wait a little longer before deciding you finished talking, so short pauses do not cut you off.
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, partial ? 3000L : 1800L);
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L);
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
        if (wasActive) unmuteSoon();
        if (notify && wasActive) stt("end", "");
    }

    // ------------------------------------------------------------------ voices (text-to-speech)

    @JavascriptInterface
    public void ttsInit() {
        act.runOnUiThread(new Runnable() {
            @Override public void run() {
                if (tts != null) { if (ttsReady) pushVoices(); return; }
                try {
                    tts = new TextToSpeech(act.getApplicationContext(), new TextToSpeech.OnInitListener() {
                        @Override public void onInit(int status) {
                            if (status != TextToSpeech.SUCCESS) {
                                tts = null;
                                runJs("window.__novaTTS&&window.__novaTTS('unavailable','')");
                                return;
                            }
                            ttsReady = true;
                            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                                @Override public void onStart(String utteranceId) { }
                                @Override public void onDone(String utteranceId) {
                                    if (utteranceId != null && utteranceId.startsWith("r")) renderDone(utteranceId, true); else ttsEvent("done", utteranceId);
                                }
                                @Override public void onError(String utteranceId) {
                                    if (utteranceId != null && utteranceId.startsWith("r")) renderDone(utteranceId, false); else ttsEvent("error", utteranceId);
                                }
                            });
                            pushVoices();
                        }
                    });
                } catch (Exception e) {
                    tts = null;
                    runJs("window.__novaTTS&&window.__novaTTS('unavailable','')");
                }
            }
        });
    }

    private void ttsEvent(String type, String utteranceId) {
        // only the newest sentence reports back; a stopped or replaced one stays quiet
        if (utteranceId != null && utteranceId.equals("n" + ttsSeq)) {
            runJs("window.__novaTTS&&window.__novaTTS('" + type + "','')");
        }
    }

    private void pushVoices() {
        JSONArray arr = new JSONArray();
        try {
            Set<Voice> all = tts.getVoices();
            ttsVoices.clear();
            if (all != null) {
                ArrayList<Voice> list = new ArrayList<>(all);
                Collections.sort(list, new Comparator<Voice>() {
                    @Override public int compare(Voice a, Voice b) { return a.getName().compareTo(b.getName()); }
                });
                Map<String, Integer> count = new HashMap<>();
                for (Voice v : list) {
                    if (v.getFeatures() != null && v.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
                    String tag = v.getLocale().toLanguageTag();
                    Integer n = count.get(tag);
                    n = (n == null) ? 1 : n + 1;
                    count.put(tag, n);
                    JSONObject o = new JSONObject();
                    o.put("name", v.getName());
                    o.put("lang", tag);
                    o.put("label", v.getLocale().getDisplayName() + " · Voice " + n
                            + (v.isNetworkConnectionRequired() ? " (online)" : ""));
                    arr.put(o);
                    ttsVoices.put(v.getName(), v);
                }
            }
        } catch (Exception ignored) { }
        runJs("window.__novaTTS&&window.__novaTTS('voices'," + JSONObject.quote(arr.toString()) + ")");
    }

    @JavascriptInterface
    public void ttsSpeak(final String text, final String voiceName, final String lang,
                         final double rate, final double pitch, final double volume) {
        if (text == null || text.isEmpty()) return;
        act.runOnUiThread(new Runnable() {
            @Override public void run() {
                if (tts == null || !ttsReady) { runJs("window.__novaTTS&&window.__novaTTS('error','')"); return; }
                ui.removeCallbacks(unmuteTask);
                setBeepMuted(false);
                try {
                    Voice v = (voiceName == null || voiceName.isEmpty()) ? null : ttsVoices.get(voiceName);
                    if (v != null) tts.setVoice(v);
                    else if (lang != null && !lang.isEmpty()) tts.setLanguage(Locale.forLanguageTag(lang));
                    tts.setSpeechRate((float) Math.max(0.3, Math.min(3.0, rate)));
                    tts.setPitch((float) Math.max(0.1, Math.min(2.0, pitch)));
                    Bundle params = new Bundle();
                    params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, (float) Math.max(0.0, Math.min(1.0, volume)));
                    String uid = "n" + (++ttsSeq);
                    String t = text.length() > 3900 ? text.substring(0, 3900) : text;
                    if (tts.speak(t, TextToSpeech.QUEUE_FLUSH, params, uid) != TextToSpeech.SUCCESS) {
                        runJs("window.__novaTTS&&window.__novaTTS('error','')");
                    }
                } catch (Exception e) {
                    runJs("window.__novaTTS&&window.__novaTTS('error','')");
                }
            }
        });
    }

    /** Turns text into a sound file with the phone's own voice (works offline) so the page can play it with a time bar. */
    @JavascriptInterface
    public void ttsRender(final String reqId, final String text, final String voiceName, final String lang,
                          final double rate, final double pitch) {
        if (text == null || text.isEmpty() || reqId == null || !reqId.matches("[0-9]{1,9}")) return;
        act.runOnUiThread(new Runnable() {
            @Override public void run() {
                if (tts == null || !ttsReady) { runJs("window.__novaTTS&&window.__novaTTS('renderfail','" + reqId + "')"); return; }
                try {
                    ttsSeq++;
                    try { tts.stop(); } catch (Exception ignored) { }
                    Voice v = (voiceName == null || voiceName.isEmpty()) ? null : ttsVoices.get(voiceName);
                    if (v != null) tts.setVoice(v);
                    else if (lang != null && !lang.isEmpty()) tts.setLanguage(Locale.forLanguageTag(lang));
                    tts.setSpeechRate((float) Math.max(0.3, Math.min(3.0, rate)));
                    tts.setPitch((float) Math.max(0.1, Math.min(2.0, pitch)));
                    File f = new File(act.getCacheDir(), "tts_" + reqId + ".wav");
                    String t = text.length() > 3900 ? text.substring(0, 3900) : text;
                    if (tts.synthesizeToFile(t, new Bundle(), f, "r" + reqId) != TextToSpeech.SUCCESS) {
                        runJs("window.__novaTTS&&window.__novaTTS('renderfail','" + reqId + "')");
                    }
                } catch (Exception e) {
                    runJs("window.__novaTTS&&window.__novaTTS('renderfail','" + reqId + "')");
                }
            }
        });
    }

    private void renderDone(final String utteranceId, final boolean ok) {
        final String reqId = utteranceId.substring(1);
        pool.execute(new Runnable() {
            @Override public void run() {
                File f = new File(act.getCacheDir(), "tts_" + reqId + ".wav");
                try {
                    if (!ok || !f.isFile() || f.length() < 100 || f.length() > 24L * 1024 * 1024) {
                        runJs("window.__novaTTS&&window.__novaTTS('renderfail','" + reqId + "')");
                        return;
                    }
                    java.io.FileInputStream in = new java.io.FileInputStream(f);
                    byte[] data = new byte[(int) f.length()];
                    int off = 0;
                    try { while (off < data.length) { int n = in.read(data, off, data.length - off); if (n < 0) break; off += n; } } finally { in.close(); }
                    String b64 = Base64.encodeToString(data, Base64.NO_WRAP);
                    runJs("window.__novaTTS&&window.__novaTTS('rendered','" + reqId + "|data:audio/wav;base64," + b64 + "')");
                } catch (Exception e) {
                    runJs("window.__novaTTS&&window.__novaTTS('renderfail','" + reqId + "')");
                } finally {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        });
    }

    @JavascriptInterface
    public void ttsStop() {
        act.runOnUiThread(new Runnable() {
            @Override public void run() {
                ttsSeq++;
                if (tts != null) { try { tts.stop(); } catch (Exception ignored) { } }
            }
        });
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

    void js(String code) { runJs(code); }

    // ------------------------------------------------------------------ offline AI (runs on the phone)

    private OfflineLlm offlineLlm;

    private synchronized OfflineLlm offline() {
        if (offlineLlm == null) offlineLlm = new OfflineLlm(act.getApplicationContext(), this);
        return offlineLlm;
    }

    @JavascriptInterface public String offlineStatus() { return offline().status(); }
    @JavascriptInterface public void offlineDownload(String url) { offline().download(url == null ? "" : url.trim()); }
    @JavascriptInterface public void offlineCancel() { offline().cancelDownload(); }
    @JavascriptInterface public String offlineDiag() { return offline().diag(); }
    @JavascriptInterface public void offlineTest() { offline().test(); }
    @JavascriptInterface public void offlineDelete() { offline().delete(); }

    @JavascriptInterface
    public void offlinePick() {
        act.runOnUiThread(new Runnable() { @Override public void run() { act.pickModel(); } });
    }

    void offlineImport(android.net.Uri u, String name) { offline().importUri(u, name); }

    private void doOffline(String id, String body) {
        try {
            JSONObject jo = new JSONObject(body);
            String prompt = jo.optString("prompt", "");
            if (prompt.isEmpty() || prompt.length() > 20000) { deliver(id, 400, "{}"); return; }
            String text;
            if (offline().isLite()) {
                String path = null;
                String b64 = jo.optString("image", "");
                if (!b64.isEmpty()) {
                    int k = b64.indexOf(',');
                    byte[] raw = android.util.Base64.decode(k >= 0 ? b64.substring(k + 1) : b64, android.util.Base64.DEFAULT);
                    java.io.File f = new java.io.File(act.getCacheDir(), "vision.jpg");
                    java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
                    try { fo.write(raw); } finally { fo.close(); }
                    path = f.getAbsolutePath();
                }
                text = offline().generateLite(jo.optString("system", "You are Nova, a friendly assistant."), prompt, path);
            } else {
                text = offline().generate(prompt);
            }
            deliver(id, 200, new JSONObject().put("text", text == null ? "" : text).toString());
        } catch (Throwable e) {
            try { deliver(id, 500, new JSONObject().put("error", String.valueOf(e.getMessage())).toString()); } catch (Exception ignored) { }
        }
    }

    void runJsPublic(String js) { runJs(js); }

    @JavascriptInterface
    public void pickImages(final boolean camera) {
        act.runOnUiThread(new Runnable() {
            @Override public void run() { act.pickImages(camera); }
        });
    }

    void deliverImages(final List<Uri> uris) {
        pool.execute(new Runnable() {
            @Override public void run() {
                org.json.JSONArray out = new org.json.JSONArray();
                for (Uri u : uris) {
                    try {
                        android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                        o.inJustDecodeBounds = true;
                        try (java.io.InputStream in = act.getContentResolver().openInputStream(u)) { android.graphics.BitmapFactory.decodeStream(in, null, o); }
                        int s = 1;
                        while (Math.max(o.outWidth, o.outHeight) / (s * 2) >= 1400) s *= 2;
                        android.graphics.BitmapFactory.Options o2 = new android.graphics.BitmapFactory.Options();
                        o2.inSampleSize = s;
                        android.graphics.Bitmap bm;
                        try (java.io.InputStream in = act.getContentResolver().openInputStream(u)) { bm = android.graphics.BitmapFactory.decodeStream(in, null, o2); }
                        if (bm == null) continue;
                        try (java.io.InputStream in = act.getContentResolver().openInputStream(u)) {
                            int deg = 0;
                            int ori = new android.media.ExifInterface(in).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1);
                            if (ori == 6) deg = 90; else if (ori == 3) deg = 180; else if (ori == 8) deg = 270;
                            if (deg != 0) {
                                android.graphics.Matrix m = new android.graphics.Matrix();
                                m.postRotate(deg);
                                bm = android.graphics.Bitmap.createBitmap(bm, 0, 0, bm.getWidth(), bm.getHeight(), m, true);
                            }
                        } catch (Throwable ignored) { }
                        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                        bm.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, bo);
                        out.put(new JSONObject().put("name", "photo_" + System.currentTimeMillis() + ".jpg").put("mime", "image/jpeg")
                                .put("b64", android.util.Base64.encodeToString(bo.toByteArray(), android.util.Base64.NO_WRAP)));
                    } catch (Throwable ignored) { }
                }
                runJs("window.__novaPicked&&window.__novaPicked(" + JSONObject.quote(out.toString()) + ")");
            }
        });
    }

    private void runJs(final String js) {
        act.runOnUiThread(new Runnable() {
            @Override public void run() { web.evaluateJavascript(js, null); }
        });
    }

    // ------------------------------------------------------------------ live chat in the background, screen sharing

    private static boolean askedOverlay = false;

    void liveEvent(String what) {
        runJs("window.__novaLive&&window.__novaLive('" + what + "')");
    }

    @JavascriptInterface
    public void wakeSet(final boolean on) {
        act.runOnUiThread(new Runnable() {
            @Override public void run() { WakeService.setEnabled(act, on); WakeService.recheck(); }
        });
    }

    @JavascriptInterface
    public boolean wakeOn() { return WakeService.enabled(act); }

    @JavascriptInterface
    public void pageReady() {
        act.runOnUiThread(new Runnable() {
            @Override public void run() { act.pageReady(); }
        });
    }

    @JavascriptInterface
    public void liveStart() {
        act.runOnUiThread(new Runnable() {
            @Override public void run() {
                LiveService.actions.clear();
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 23 && !android.provider.Settings.canDrawOverlays(act)) {
                        liveEvent("need_overlay");
                        act.startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                android.net.Uri.parse("package:" + act.getPackageName())));
                    }
                } catch (Exception ignored) { }
                LiveService.start(act);
            }
        });
    }

    @JavascriptInterface
    public boolean accessEnabled() { return NovaAccess.enabled(act); }

    @JavascriptInterface
    public void openAccessSettings() {
        try { act.startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); } catch (Exception ignored) { }
    }

    /** Opens the exact phone settings page for background listening: mic, notifications, battery, overlay, autostart. */
    @JavascriptInterface
    public void openSetting(String kind) {
        String pkg = act.getPackageName();
        Intent i;
        try {
            switch (kind == null ? "" : kind) {
                case "notif":
                    i = new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, pkg); break;
                case "battery":
                    i = new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS); break;
                case "overlay":
                    i = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + pkg)); break;
                case "popup":
                    i = new Intent("miui.intent.action.APP_PERM_EDITOR").setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity").putExtra("extra_pkgname", pkg); break;
                case "assistant":
                    i = new Intent(android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS); break;
                case "autostart":
                    i = new Intent().setClassName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"); break;
                default:
                    i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + pkg));
            }
            act.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            try { act.startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + pkg)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); } catch (Exception ignored) { }
        }
    }

    /** "nova" or "jarvis": saved so the Hey Nova service answers with the same name and manner. */
    @JavascriptInterface
    public void personaSet(String p) {
        try { NovaNotif.prefs(act).edit().putString("persona", "jarvis".equals(p) ? "jarvis" : "nova").apply(); } catch (Throwable ignored) { }
    }

    /** Asks for one group of permissions: mic, notif, contacts (contacts + phone calls). */
    @JavascriptInterface
    public void askPerm(final String kind) {
        final String[] p;
        switch (kind == null ? "" : kind) {
            case "mic": p = new String[]{Manifest.permission.RECORD_AUDIO}; break;
            case "notif": p = android.os.Build.VERSION.SDK_INT >= 33 ? new String[]{"android.permission.POST_NOTIFICATIONS"} : null; break;
            case "contacts": p = new String[]{Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE}; break;
            default: p = null;
        }
        if (p == null) return;
        act.runOnUiThread(new Runnable() { @Override public void run() { try { act.requestPermissions(p, 31); } catch (Exception ignored) { } } });
    }

    /** "mic=1,notif=1,contacts=0,overlay=1,battery=0,access=0": what is already allowed, so setup can tick it off. */
    @JavascriptInterface
    public String permState() {
        StringBuilder s = new StringBuilder();
        try {
            s.append("mic=").append(act.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ? 1 : 0);
            s.append(",notif=").append(android.os.Build.VERSION.SDK_INT < 33 || act.checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED ? 1 : 0);
            s.append(",contacts=").append(act.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED && act.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED ? 1 : 0);
            s.append(",overlay=").append(android.os.Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(act) ? 1 : 0);
            android.os.PowerManager pm = (android.os.PowerManager) act.getSystemService(Context.POWER_SERVICE);
            s.append(",battery=").append(pm != null && pm.isIgnoringBatteryOptimizations(act.getPackageName()) ? 1 : 0);
            s.append(",access=").append(NovaAccess.enabled(act) ? 1 : 0);
            String va = android.provider.Settings.Secure.getString(act.getContentResolver(), "assistant");
            s.append(",assistant=").append(va != null && va.startsWith(act.getPackageName() + "/") ? 1 : 0);
        } catch (Exception e) { return ""; }
        return s.toString();
    }

    @JavascriptInterface
    public void liveNote(String s) { LiveService.note = s; if (LiveService.inst != null) LiveService.inst.refresh(); }

    @JavascriptInterface
    public boolean wakeFreeOn() { return NovaNotif.prefs(act).getBoolean("freeai", true); }

    @JavascriptInterface
    public void wakeFreeSet(boolean on) { NovaNotif.prefs(act).edit().putBoolean("freeai", on).apply(); }

    @JavascriptInterface
    public String lockScreen() { return NovaAccess.lockScreen() ? "OK" : "ERR:access"; }

    /** True while another app (a video, music) is making sound, so the page can tell it from the person talking. */
    @JavascriptInterface
    public boolean mediaPlaying() {
        try { return ((android.media.AudioManager) act.getSystemService(Context.AUDIO_SERVICE)).isMusicActive(); } catch (Exception e) { return false; }
    }

    /** Puts Nova behind the app the person was using, leaving the floating live bar on screen. */
    @JavascriptInterface
    public void sendToBack() {
        act.runOnUiThread(new Runnable() { @Override public void run() { try { act.moveTaskToBack(true); } catch (Exception ignored) { } } });
    }

    /** Runs a short script of screen steps (see NovaAccess.runScript). Returns OK, or ERR:access when the accessibility service is off. */
    @JavascriptInterface
    public String screenDo(String steps) {
        if (!NovaAccess.enabled(act)) return "ERR:access";
        return NovaAccess.runScript(steps.split("\n")) ? "OK" : "ERR:access";
    }

    @JavascriptInterface
    public String screenNote() { return NovaAccess.lastNote; }

    @JavascriptInterface
    public String wakeStatus() { return WakeService.status; }

    /** The names the person calls most, so speech recognition can spell them right. */
    @JavascriptInterface
    public String contactNames() {
        try {
            if (act.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return "";
            android.database.Cursor c = act.getContentResolver().query(android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME}, null, null,
                    android.provider.ContactsContract.CommonDataKinds.Phone.TIMES_CONTACTED + " DESC");
            java.util.LinkedHashSet<String> s = new java.util.LinkedHashSet<>();
            try { while (c != null && c.moveToNext() && s.size() < 60) { String n = c.getString(0); if (n != null && n.length() < 30) s.add(n.trim()); } } finally { if (c != null) c.close(); }
            return android.text.TextUtils.join(", ", s);
        } catch (Exception e) { return ""; }
    }

    @JavascriptInterface
    public boolean autoReplyOn() { return NovaNotif.on(act); }

    @JavascriptInterface
    public boolean autoReplyReady() { return NovaNotif.listenerAllowed(act); }

    @JavascriptInterface
    public void autoReplySet(boolean on) {
        NovaNotif.prefs(act).edit().putBoolean("autoreply", on).apply();
        if (on && !NovaNotif.listenerAllowed(act)) {
            try { act.startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); } catch (Exception ignored) { }
        }
    }

    private BgListen bg;

    private BgSr bgSr;
    private BargeMon barge;

    @JavascriptInterface
    public void bargeStart() { if (barge == null) barge = new BargeMon(act.getApplicationContext(), this); barge.start(); }

    @JavascriptInterface
    public void bargeStop() { if (barge != null) barge.stop(); }
    volatile boolean groqBad = false;   // the Groq key was refused: listen with the phone's own recogniser instead

    /** Starts background listening. With a Groq key: own microphone + Whisper. Without any key: the phone's recogniser inside the service. */
    @JavascriptInterface
    public boolean bgListenStartL(String lang) {
        if (bg == null) bg = new BgListen(act.getApplicationContext(), this);
        if (!groqBad && bg.canRun()) { if (bgSr != null) bgSr.stop(); return bg.start(); }
        if (bgSr == null) bgSr = new BgSr(act.getApplicationContext(), this);
        return bgSr.start(lang);
    }

    @JavascriptInterface
    public boolean bgListenStart() { return bgListenStartL("en-US"); }

    @JavascriptInterface
    public void bgListenStop() { if (bg != null) bg.stop(); if (bgSr != null) bgSr.stop(); }

    /** False while the app is behind another app (the floating bubble is showing). */
    @JavascriptInterface
    public boolean appVisible() { return LiveService.appVisible; }

    @JavascriptInterface
    public String pollLive() {
        String a = LiveService.actions.poll();
        return a == null ? "" : a;
    }

    @JavascriptInterface
    public void liveFace(String dataUrl) {
        try {
            if (dataUrl == null || !dataUrl.startsWith("data:image") || dataUrl.length() > 3000000) { LiveService.face = null; return; }
            LiveService.face = Base64.decode(dataUrl.substring(dataUrl.indexOf(',') + 1), Base64.DEFAULT);
            try (java.io.FileOutputStream fo = new java.io.FileOutputStream(new java.io.File(act.getFilesDir(), "face.img"))) { fo.write(LiveService.face); } catch (Exception ignored) { }
        } catch (Exception e) { LiveService.face = null; }
    }

    /** Does something on the phone for the person: open an app or page, search, dial, set an alarm, open a settings page. */
        static String normApp(String s) {
        s = s == null ? "" : s.toLowerCase(Locale.ROOT).trim();
        s = s.replaceAll("^(open|launch|start|the|my|app|application)\\s+", "").replaceAll("\\s+(app|application)$", "");
        s = s.replaceAll("[^\\p{L}\\p{N} ]", " ").replaceAll("\\s+", " ").trim();
        return s;
    }
    static int lev(String a, String b) {
        int[] p = new int[b.length() + 1], c = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) p[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            c[0] = i;
            for (int j = 1; j <= b.length(); j++)
                c[j] = Math.min(Math.min(c[j - 1] + 1, p[j] + 1), p[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
            int[] x = p; p = c; c = x;
        }
        return p[b.length()];
    }

    @JavascriptInterface
    public String launch(String kind, String arg) {
        try {
            if (kind == null || arg == null) return "ERR";
            arg = arg.trim();
            if (arg.isEmpty() || arg.length() > 300) return "ERR";
            Intent i = null;
            String done = arg;
            switch (kind) {
                case "open": {
                    String low = arg.toLowerCase(Locale.ROOT).replaceAll("^(the|app)\\s+", "");
                    android.content.pm.PackageManager pm = act.getPackageManager();
                    Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
                    String bestPkg = null; int bestScore = 0;
                    String nq = normApp(low);
                    java.util.List<String> alts = new java.util.ArrayList<>();
                    alts.add(nq);
                    String[][] AL = {{"gallery","photos","gallery","album"},{"photos","photos","gallery"},{"camera","camera"},{"files","files","file manager","filemanager","documents"},{"messages","messages","messaging","sms","mms"},{"phone","dialer","phone","call"},{"contacts","contacts","people"},{"clock","clock","alarm","deskclock"},{"settings","settings"},{"calculator","calculator","calc"},{"notes","notes","note","keep"},{"music","music","player"},{"video","video","videos","movies"},{"browser","chrome","browser","internet"},{"play store","play store","vending","market","store"},{"play","play store","vending"},{"security","security"},{"scanner","scanner"},{"weather","weather"},{"recorder","recorder","voice recorder","sound recorder"},{"calendar","calendar"},{"mail","gmail","mail","email"},{"email","gmail","mail","email"},{"insta","instagram"},{"fb","facebook"},{"yt","youtube"},{"wa","whatsapp"},{"tiktok","tiktok","musically"},{"bkash","bkash"},{"nagad","nagad"},{"rocket","rocket"},{"imo","imo"},{"messenger","messenger","orca"},{"drive","drive"},{"maps","maps","map"},{"translate","translate"},{"telegram","telegram"},{"snapchat","snapchat","snap"},{"zoom","zoom"},{"facebook lite","facebook lite","facebook"}};
                    for (String[] row : AL) if (row[0].equals(nq)) for (int q = 1; q < row.length; q++) alts.add(row[q]);
                    for (android.content.pm.ResolveInfo r : pm.queryIntentActivities(main, 0)) {
                        String label = normApp(String.valueOf(r.loadLabel(pm)));
                        String pkgn = r.activityInfo.packageName.toLowerCase(Locale.ROOT);
                        int score = 0;
                        for (int q = 0; q < alts.size(); q++) {
                            String s = alts.get(q); if (s.isEmpty()) continue;
                            int sc = 0;
                            if (label.equals(s)) sc = 100;
                            else if (label.startsWith(s)) sc = 80;
                            else if (label.contains(s)) sc = 60;
                            else if (s.length() >= 4 && label.length() >= 4 && lev(label, s) <= (s.length() >= 7 ? 2 : 1)) sc = 50;
                            else if (s.length() >= 4 && pkgn.contains(s.replace(" ", ""))) sc = 40;
                            else {
                                String[] tk = s.split(" "); int hit = 0;
                                for (String w : tk) if (w.length() >= 3 && label.contains(w)) hit++;
                                if (hit > 0 && hit == tk.length) sc = 45;
                            }
                            if (q > 0) sc -= 5;
                            if (sc > score) score = sc;
                        }
                        if (score > bestScore) { bestScore = score; bestPkg = r.activityInfo.packageName; }
                    }
                    if (bestPkg != null) { i = pm.getLaunchIntentForPackage(bestPkg); break; }
                    String url = siteFor(low);
                    if (url != null) { i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)); break; }
                    return "ERR:notfound";
                }
                case "tab": {
                    String u = arg.matches("(?i)^https?://.*") ? arg : "https://" + arg;
                    if (!u.matches("(?i)^https?://[^\\s]+$")) return "ERR";
                    i = new androidx.browser.customtabs.CustomTabsIntent.Builder().setShowTitle(true).build().intent;
                    i.setData(android.net.Uri.parse(u));
                    break;
                }
                case "web": {
                    String u = arg.matches("(?i)^https?://.*") ? arg : "https://" + arg;
                    if (!u.matches("(?i)^https?://[^\\s]+$")) return "ERR";
                    i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(u));
                    break;
                }
                case "search":
                    i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.google.com/search?q=" + java.net.URLEncoder.encode(arg, "UTF-8")));
                    break;
                case "youtube":
                    i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.youtube.com/results?search_query=" + java.net.URLEncoder.encode(arg, "UTF-8")));
                    break;
                case "map":
                    i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("geo:0,0?q=" + java.net.URLEncoder.encode(arg, "UTF-8")));
                    break;
                case "playstore": {
                    String q = java.net.URLEncoder.encode(arg, "UTF-8");
                    i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://search?q=" + q + "&c=apps")).setPackage("com.android.vending");
                    if (i.resolveActivity(act.getPackageManager()) == null)
                        i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://play.google.com/store/search?q=" + q + "&c=apps"));
                    else if (NovaAccess.enabled(act)) { NovaAccess.arm("install"); done = arg + "|auto"; }
                    break;
                }
                case "torch": {
                    String s = arg.toLowerCase(Locale.ROOT);
                    boolean on = !(s.contains("off") || s.contains("বন্ধ"));
                    android.hardware.camera2.CameraManager cm = (android.hardware.camera2.CameraManager) act.getSystemService(Context.CAMERA_SERVICE);
                    String cam = null;
                    for (String id : cm.getCameraIdList()) {
                        android.hardware.camera2.CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                        Boolean fl = cc.get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE);
                        Integer face = cc.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING);
                        if (fl != null && fl && face != null && face == android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK) { cam = id; break; }
                    }
                    if (cam == null) return "ERR:notfound";
                    cm.setTorchMode(cam, on);
                    return "OK:" + (on ? "on" : "off");
                }
                case "volume": {
                    AudioManager am = (AudioManager) act.getSystemService(Context.AUDIO_SERVICE);
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                    String s = arg.toLowerCase(Locale.ROOT).trim();
                    int step = Math.max(1, Math.round(max * 0.15f)), v = cur;
                    if (s.matches("\\d{1,3}")) v = Math.round(max * Math.min(100, Integer.parseInt(s)) / 100f);
                    else if (s.contains("max") || s.contains("full")) v = max;
                    else if (s.contains("unmute")) v = Math.max(cur, Math.round(max * 0.4f));
                    else if (s.contains("mute")) v = 0;
                    else if (s.contains("down") || s.contains("low")) v = Math.max(0, cur - step);
                    else v = Math.min(max, cur + step);
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, v, AudioManager.FLAG_SHOW_UI);
                    return "OK:" + Math.round(100f * v / max) + "%";
                }
                case "media": {
                    String s = arg.toLowerCase(Locale.ROOT);
                    int key = s.contains("next") ? android.view.KeyEvent.KEYCODE_MEDIA_NEXT
                            : s.contains("prev") ? android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
                            : s.contains("pause") || s.contains("stop") ? android.view.KeyEvent.KEYCODE_MEDIA_PAUSE
                            : android.view.KeyEvent.KEYCODE_MEDIA_PLAY;
                    AudioManager am = (AudioManager) act.getSystemService(Context.AUDIO_SERVICE);
                    am.dispatchMediaKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, key));
                    am.dispatchMediaKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, key));
                    return "OK:" + s;
                }
                case "battery": {
                    Intent b = act.registerReceiver(null, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                    int lv = b == null ? -1 : b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1), sc = b == null ? 100 : b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
                    return "OK:" + (lv < 0 ? "?" : Math.round(100f * lv / sc) + "%");
                }
                case "message": {
                    String[] p = arg.split("\\|", -1);
                    String who = p[0].trim(), text = p.length > 1 ? p[1].trim() : "", app = p.length > 2 ? p[2].trim().toLowerCase(Locale.ROOT) : "";
                    String num = numberFor(who);
                    if (num != null && num.startsWith("ERR:")) return num;
                    boolean found = num != null;
                    if (app.contains("whats") && !found && NovaAccess.enabled(act)) {   // not in the contacts: do it by hand in WhatsApp
                        Intent wa = act.getPackageManager().getLaunchIntentForPackage("com.whatsapp");
                        if (wa != null && NovaAccess.startTask("msg", who, text)) {
                            wa.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            act.getApplicationContext().startActivity(wa);
                            return "OK:" + who + "|steps";
                        }
                    }
                    if (app.contains("whats")) {
                        String d = found ? whatsDigits(num) : "";
                        i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://wa.me/" + d + (text.isEmpty() ? "" : "?text=" + java.net.URLEncoder.encode(text, "UTF-8"))));
                    } else {
                        i = new Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("smsto:" + (found ? num : "")));
                        i.putExtra("sms_body", text);
                    }
                    done = (found ? "" : "?") + who;
                    if (found && app.contains("whats")) {
                        boolean auto = NovaAccess.enabled(act);
                        if (auto) NovaAccess.arm("send");
                        done += auto ? "|auto" : "|manual";
                    }
                    break;
                }
                case "wacall": {
                    String[] p = arg.split("\\|", -1);
                    String who = p[0].trim();
                    boolean video = p.length > 1 && p[1].contains("video");
                    String num = numberFor(who);
                    if (num == null && NovaAccess.enabled(act)) {
                        Intent wa = act.getPackageManager().getLaunchIntentForPackage("com.whatsapp");
                        if (wa != null && NovaAccess.startTask(video ? "video" : "voice", who, "")) {
                            wa.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            act.getApplicationContext().startActivity(wa);
                            return "OK:" + who + "|steps";
                        }
                    }
                    if (num != null && num.startsWith("ERR:")) return num;
                    if (num == null) return "ERR:nocontact";
                    i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://wa.me/" + whatsDigits(num)));
                    boolean auto = NovaAccess.enabled(act);
                    if (auto) NovaAccess.arm(video ? "video" : "voice");
                    done = who + (auto ? "|auto" : "|manual");
                    break;
                }
                case "call": {
                    String num = arg.replaceAll("[^0-9+]", "");
                    if (!arg.matches("[0-9+\\s-]+")) {
                        String n2 = numberFor(arg);
                        if (n2 != null && n2.startsWith("ERR:")) return n2;
                        if (n2 == null) return "ERR:nocontact";
                        num = n2.replaceAll("[^0-9+]", "");
                        done = arg;
                    }
                    if (num.length() < 3) return "ERR";
                    if (act.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED)
                        i = new Intent(Intent.ACTION_CALL, android.net.Uri.parse("tel:" + num));   // calls straight away
                    else {
                        act.runOnUiThread(new Runnable() { @Override public void run() { act.requestPermissions(new String[]{Manifest.permission.CALL_PHONE}, 9); } });
                        i = new Intent(Intent.ACTION_DIAL, android.net.Uri.parse("tel:" + num));   // dialer until the person allows direct calls
                    }
                    if (done.equals(arg) && arg.matches("[0-9+\\s-]+")) done = num;
                    break;
                }
                case "alarm": {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d{1,2})\\s*[:.]\\s*(\\d{2})").matcher(arg);
                    if (!m.find()) return "ERR";
                    int h = Integer.parseInt(m.group(1)), mi = Integer.parseInt(m.group(2));
                    if (h > 23 || mi > 59) return "ERR";
                    i = new Intent(android.provider.AlarmClock.ACTION_SET_ALARM)
                            .putExtra(android.provider.AlarmClock.EXTRA_HOUR, h)
                            .putExtra(android.provider.AlarmClock.EXTRA_MINUTES, mi)
                            .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true);
                    done = String.format(Locale.ROOT, "%02d:%02d", h, mi);
                    break;
                }
                case "settings": {
                    String s = arg.toLowerCase(Locale.ROOT);
                    String act2 = s.contains("wifi") || s.contains("wi-fi") ? android.provider.Settings.ACTION_WIFI_SETTINGS
                            : s.contains("bluetooth") ? android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
                            : s.contains("display") || s.contains("bright") ? android.provider.Settings.ACTION_DISPLAY_SETTINGS
                            : s.contains("sound") || s.contains("volume") ? android.provider.Settings.ACTION_SOUND_SETTINGS
                            : s.contains("location") || s.contains("gps") ? android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS
                            : s.contains("battery") ? android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS
                            : android.provider.Settings.ACTION_SETTINGS;
                    i = new Intent(act2);
                    break;
                }
                default:
                    return "ERR";
            }
            if (i == null) return "ERR";
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.getApplicationContext().startActivity(i);   // also works while Nova is behind another app (live chat bubble)
            return "OK:" + done;
        } catch (android.content.ActivityNotFoundException e) {
            return "ERR:notfound";
        } catch (Exception e) {
            return "ERR";
        }
    }

    /** Finds a phone number for a contact name. Null when none; "ERR:perm" when contacts permission is missing (it is requested). */
    private static final String[] BN_K = {"ক","k","খ","kh","গ","g","ঘ","gh","ঙ","ng","চ","ch","ছ","ch","জ","j","ঝ","jh","ঞ","n","ট","t","ঠ","th","ড","d","ঢ","dh","ণ","n","ত","t","থ","th","দ","d","ধ","dh","ন","n","প","p","ফ","f","ব","b","ভ","bh","ম","m","য","j","র","r","ল","l","শ","sh","ষ","sh","স","s","হ","h","ড়","r","ঢ়","r","য়","y","ৎ","t","ং","ng","ঃ","h","অ","o","আ","a","ই","i","ঈ","i","উ","u","ঊ","u","ঋ","ri","এ","e","ঐ","oi","ও","o","ঔ","ou","া","a","ি","i","ী","i","ু","u","ূ","u","ে","e","ৈ","oi","ো","o","ৌ","ou","ঁ","","্",""};
    // a rough sound key: Bengali or English spelling of the same name gives the same key (হাসান / Hassan -> sn)
    private static String skel(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            String ch = s.substring(i, i + 1); boolean hit = false;
            if (i + 1 < s.length()) {
                String two = s.substring(i, i + 2);
                for (int k = 0; k < BN_K.length; k += 2) if (BN_K[k].equals(two)) { sb.append(BN_K[k + 1]); i++; hit = true; break; }
            }
            if (hit) continue;
            for (int k = 0; k < BN_K.length; k += 2) if (BN_K[k].equals(ch)) { sb.append(BN_K[k + 1]); hit = true; break; }
            if (!hit) sb.append(ch.toLowerCase(Locale.ROOT));
        }
        String x = sb.toString().replaceAll("[^a-z]", "");
        x = x.replace("sh", "s").replace("ch", "c").replace("kh", "k").replace("th", "t").replace("dh", "d").replace("bh", "b").replace("gh", "g").replace("jh", "j").replace("ph", "f").replace("ng", "n");
        x = x.replace("w", "b").replace("v", "b").replace("z", "j").replace("q", "k").replace("x", "ks").replace("c", "k").replace("y", "").replace("h", "").replaceAll("[aeiouo]", "");
        return x.replaceAll("(.)\\1+", "$1");
    }

    private String numberFor(String who) { return numberFor(act, who); }

    static String numberFor(final Context ctx, String who) {
        try {
            if (who == null || who.trim().isEmpty()) return null;
            who = who.trim();
            if (who.matches("[0-9+\\s-]{3,}")) return who.replaceAll("[^0-9+]", "");
            if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                if (ctx instanceof MainActivity) { final MainActivity ma = (MainActivity) ctx; ma.runOnUiThread(new Runnable() { @Override public void run() { ma.requestPermissions(new String[]{Manifest.permission.READ_CONTACTS}, 8); } }); }
                return "ERR:perm";
            }
            android.database.Cursor c = ctx.getContentResolver().query(android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER, android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME},
                    null, null,
                    android.provider.ContactsContract.CommonDataKinds.Phone.TIMES_CONTACTED + " DESC");
            String best = null; int bestSc = 0;
            java.util.LinkedHashMap<String, Integer> cand = new java.util.LinkedHashMap<>();
            java.util.LinkedHashMap<String, String> candNum = new java.util.LinkedHashMap<>();
            String wl = who.toLowerCase(Locale.ROOT), wk = skel(who);
            try {
                while (c != null && c.moveToNext()) {
                    String nm = c.getString(1); if (nm == null) continue;
                    String nl = nm.toLowerCase(Locale.ROOT), nk = skel(nm);
                    int sc = 0;
                    if (nl.equals(wl)) sc = 100;
                    else if (nl.contains(wl)) sc = 90;
                    else if (!wk.isEmpty() && nk.equals(wk)) sc = 80;
                    else {
                        for (String tok : nl.split("\\s+")) {
                            String tk = skel(tok);
                            if (tok.equals(wl)) sc = Math.max(sc, 88);
                            else if (!wk.isEmpty() && !tk.isEmpty() && tk.equals(wk)) sc = Math.max(sc, 75);
                        }
                        if (sc == 0 && wk.length() >= 2 && nk.contains(wk)) sc = 60;
                        if (sc == 0 && wk.length() >= 3 && nk.length() >= 3) {
                            for (String tok : nl.split("\\s+")) {
                                String tk = skel(tok);
                                if (tk.length() >= 3 && lev(tk, wk) <= 1) sc = Math.max(sc, 55);
                            }
                        }
                    }
                    if (sc > 0) { String key = nm.trim(); if (!cand.containsKey(key) || cand.get(key) < sc) { cand.put(key, sc); if (!candNum.containsKey(key)) candNum.put(key, c.getString(0)); } }
                    if (sc > bestSc) { bestSc = sc; best = c.getString(0); }
                }
            } finally { if (c != null) c.close(); }
            if (best != null) {
                java.util.List<String> close = new java.util.ArrayList<>();
                for (java.util.Map.Entry<String, Integer> e : cand.entrySet()) if (e.getValue() >= bestSc - 10 && bestSc < 100) close.add(e.getKey());
                if (close.size() > 1) {
                    StringBuilder sb = new StringBuilder("ERR:multi:");
                    for (int z = 0; z < close.size() && z < 5; z++) sb.append(z > 0 ? "|" : "").append(close.get(z));
                    return sb.toString();
                }
                return best;
            }
        } catch (Exception ignored) { }
        return null;
    }

    static String whatsDigits(String num) {
        String d = num.replaceAll("[^0-9]", "");
        if (num.trim().startsWith("+")) return d;
        if (d.startsWith("00")) return d.substring(2);
        if (d.startsWith("0") && d.length() == 11) return "880" + d.substring(1);   // Bangladesh mobile
        return d;
    }

    private static String siteFor(String name) {
        if (name.contains("google")) return "https://www.google.com";
        if (name.contains("youtube")) return "https://m.youtube.com";
        if (name.contains("facebook")) return "https://m.facebook.com";
        if (name.contains("gmail")) return "https://mail.google.com";
        if (name.contains("map")) return "https://maps.google.com";
        if (name.contains("whatsapp")) return "https://web.whatsapp.com";
        if (name.contains("instagram")) return "https://www.instagram.com";
        if (name.contains("twitter") || name.equals("x")) return "https://x.com";
        if (name.contains("wikipedia")) return "https://www.wikipedia.org";
        if (name.matches("[a-z0-9-]+(\\.[a-z0-9-]+)+(/\\S*)?")) return "https://" + name;
        return null;
    }

    /** Saves a file made in the page (for example a picture) into the Downloads folder. */
    @JavascriptInterface
    public String saveFile(String name, String mime, String b64) {
        try {
            byte[] data = Base64.decode(b64, Base64.DEFAULT);
            if (data.length == 0 || data.length > 30 * 1024 * 1024) return "ERR";
            String fn = (name == null ? "" : name).replaceAll("[^A-Za-z0-9._-]", "_");
            if (fn.isEmpty()) fn = "nova-file";
            String mt = (mime != null && mime.matches("(image|video|audio|text)/[a-z0-9.+-]+")) ? mime : "application/octet-stream";
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                android.content.ContentValues cv = new android.content.ContentValues();
                cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, fn);
                cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mt);
                cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS);
                android.net.Uri u = act.getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (u == null) return "ERR";
                OutputStream os = act.getContentResolver().openOutputStream(u);
                if (os == null) return "ERR";
                try { os.write(data); } finally { os.close(); }
                return "OK:Downloads/" + fn;
            }
            File dir = act.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS);
            if (dir == null) return "ERR";
            dir.mkdirs();
            java.io.FileOutputStream os = new java.io.FileOutputStream(new File(dir, fn));
            try { os.write(data); } finally { os.close(); }
            return "OK:" + fn;
        } catch (Exception e) {
            return "ERR";
        }
    }

    @JavascriptInterface
    public void liveStop() {
        act.runOnUiThread(new Runnable() { @Override public void run() { LiveService.stop(act); } });
    }

    @JavascriptInterface
    public void liveState(boolean muted) {
        LiveService.setMuted(muted);
    }

    @JavascriptInterface
    public void screenStart() {
        act.runOnUiThread(new Runnable() { @Override public void run() { act.requestScreenCapture(); } });
    }

    @JavascriptInterface
    public void screenStop() {
        LiveService.endProjection();
    }

    @JavascriptInterface
    public String screenFrame() {
        return LiveService.frame();
    }

    void shutdown() {
        if (offlineLlm != null) offlineLlm.shutdown();
        stopStt(false);
        ui.removeCallbacks(unmuteTask);
        setBeepMuted(false);
        if (tts != null) { try { tts.stop(); tts.shutdown(); } catch (Exception ignored) { } tts = null; }
        pool.shutdownNow();
    }
}
