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

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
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

    private SpeechRecognizer recognizer;
    private int sttGen = 0;

    NovaBridge(MainActivity act, WebView web) {
        this.act = act;
        this.web = web;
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
        boolean isGroq = "groq".equals(provider);
        try {
            if (isGroq) {
                url = new URL("https://api.groq.com/openai/v1/chat/completions");
                key = groqKey;
            } else if ("gemini".equals(provider) && model != null && model.matches("[A-Za-z0-9.\\-]{1,60}")) {
                url = new URL("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent");
                key = geminiKey;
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
                if (isGroq) c.setRequestProperty("Authorization", "Bearer " + key);
                else c.setRequestProperty("x-goog-api-key", key);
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
