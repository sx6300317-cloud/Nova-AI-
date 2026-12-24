package ai.nova.app;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import org.json.JSONObject;

import java.util.ArrayList;

/**
 * Live chat while Nova is behind another app, with NO key at all: the phone's own speech recogniser runs inside the
 * foreground service (the page cannot use the microphone in the background, a service can). Each sentence is handed
 * to the page as text; the page answers and starts us again. Errors never stop it for good: it just tries again.
 */
final class BgSr {
    private static BgSr cur;
    private final Context ctx;
    private final NovaBridge bridge;
    private final Handler main = new Handler(Looper.getMainLooper());
    private SpeechRecognizer sr;
    private boolean run = false, paused = false, listening = false;
    private int fails = 0, gen = 0;
    private String lang = "en-US";
    private final int[] streams = {AudioManager.STREAM_MUSIC, AudioManager.STREAM_SYSTEM, AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_ALARM, 10};
    private final boolean[] changed = new boolean[5];
    private boolean beepMuted = false;

    BgSr(Context c, NovaBridge b) { ctx = c; bridge = b; cur = this; }

    static void stopAll() {
        final BgSr s = cur;
        if (s != null) s.main.post(new Runnable() { @Override public void run() { s.stopNow(); } });
    }

    boolean canRun() {
        return ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                && SpeechRecognizer.isRecognitionAvailable(ctx);
    }

    boolean start(final String l) {
        if (!canRun()) return false;
        main.post(new Runnable() {
            @Override public void run() {
                if (l != null && l.length() > 1) lang = l;
                paused = false;
                if (run && listening) return;
                run = true;
                fails = 0;
                round(0);
            }
        });
        return true;
    }

    void stop() {
        main.post(new Runnable() { @Override public void run() { stopNow(); } });
    }

    private void stopNow() {
        run = false; listening = false; gen++;
        main.removeCallbacksAndMessages(null);
        kill();
        mute(false);
    }

    private void kill() {
        if (sr != null) {
            try { sr.cancel(); } catch (Exception ignored) { }
            try { sr.destroy(); } catch (Exception ignored) { }
            sr = null;
        }
    }

    private void round(long delay) {
        final int g = ++gen;
        main.postDelayed(new Runnable() { @Override public void run() { if (g == gen) begin(); } }, delay);
    }

    private void begin() {
        if (!run) return;
        if (LiveService.inst == null) { stopNow(); return; }
        kill();
        listening = true;
        try {
            mute(true);
            sr = SpeechRecognizer.createSpeechRecognizer(ctx);
            sr.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle p) { }
                @Override public void onBeginningOfSpeech() { fails = 0; }
                @Override public void onRmsChanged(float v) { }
                @Override public void onBufferReceived(byte[] b) { }
                @Override public void onEndOfSpeech() { }
                @Override public void onPartialResults(Bundle p) {
                    ArrayList<String> l = p.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (l != null && !l.isEmpty() && l.get(0) != null && l.get(0).length() > 0)
                        bridge.js("window.__novaPartial&&window.__novaPartial(" + JSONObject.quote(l.get(0)) + ")");
                }
                @Override public void onEvent(int t, Bundle p) { }
                @Override public void onError(int e) {
                    if (!run) return;
                    fails++;
                    if (e == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        stopNow();
                        bridge.js("window.__novaBgFail&&window.__novaBgFail('Allow the microphone for Nova in phone settings.')");
                        return;
                    }
                    long wait = (e == SpeechRecognizer.ERROR_NO_MATCH || e == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) ? 150
                            : Math.min(6000, 500L * fails);
                    if (fails >= 3 && fails % 3 == 0) bridge.js("window.__novaBgNote&&window.__novaBgNote('Listening problem (code " + e + "). Trying again…')");
                    round(wait);
                }
                @Override public void onResults(Bundle r) {
                    ArrayList<String> list = r.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    float[] conf = r.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES);
                    String t = (list == null || list.isEmpty() || list.get(0) == null) ? "" : list.get(0).trim();
                    if (t.isEmpty()) { round(100); return; }
                    listening = false;
                    paused = true;   // the page starts us again after it has answered
                    kill();
                    mute(false);
                    bridge.js("window.__novaHeard&&window.__novaHeard(" + JSONObject.quote(t) + ")");
                }
            });
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
            i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
            i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L);
            i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L);
            i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.getPackageName());
            sr.startListening(i);
        } catch (Exception e) {
            fails++;
            round(Math.min(6000, 700L * fails));
        }
    }

    /** Keeps the recogniser's start/stop beep quiet (system and notification streams only). */
    private void mute(boolean m) {
        if (m == beepMuted) return;
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        for (int k = 0; k < streams.length; k++) {
            try {
                if (m) {
                    changed[k] = !am.isStreamMute(streams[k]);
                    if (changed[k]) am.adjustStreamVolume(streams[k], AudioManager.ADJUST_MUTE, 0);
                } else if (changed[k]) {
                    am.adjustStreamVolume(streams[k], AudioManager.ADJUST_UNMUTE, 0);
                    changed[k] = false;
                }
            } catch (Exception ignored) { changed[k] = false; }
        }
        beepMuted = m;
    }
}
