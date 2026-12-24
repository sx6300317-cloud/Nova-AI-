package ai.nova.app;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;

/**
 * Live chat while Nova is behind another app. The page cannot use the microphone then, so the phone itself listens
 * (AudioRecord inside the foreground service), cuts out each sentence, has Groq Whisper turn it into text, and hands the
 * text to the page, which answers as usual. Needs a Groq key; without one the phone's own recogniser is used instead.
 */
final class BgListen {
    private static final int RATE = 16000, FRAME = 320;   // 20 ms
    private final Context ctx;
    private final NovaBridge bridge;
    private volatile Thread worker;
    private volatile boolean paused = false;
    private volatile boolean run = false;

    BgListen(Context c, NovaBridge b) { ctx = c; bridge = b; }

    boolean canRun() {
        return bridge.hasGroqKey() && ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    /** Starts (or un-pauses) listening. Returns false when this phone setup cannot do it. */
    synchronized boolean start() {
        if (!canRun()) return false;
        paused = false;
        if (worker != null && worker.isAlive() && run) return true;
        run = true;
        worker = new Thread(new Runnable() { @Override public void run() { loop(); } }, "nova-bg-listen");
        worker.start();
        return true;
    }

    void pause(boolean p) { paused = p; }

    synchronized void stop() {
        run = false;
        paused = false;
    }

    private void loop() {
        AudioRecord ar = null;
        try {
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            ar = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, FRAME * 2 * 8));
            if (ar.getState() != AudioRecord.STATE_INITIALIZED) { fail("The microphone could not be opened."); return; }
            ar.startRecording();
            short[] buf = new short[FRAME];
            ByteArrayOutputStream utt = new ByteArrayOutputStream();
            short[][] pre = new short[20][];   // 400 ms before the first word
            int preN = 0;
            double noise = 0.01;
            boolean speaking = false;
            int loud = 0, quiet = 0, speechFrames = 0, zeroRuns = 0;
            while (run && LiveService.inst != null) {
                int n = ar.read(buf, 0, FRAME);
                if (n <= 0) { if (++zeroRuns > 200) { fail("The microphone gives no sound while Nova is in the background. Allow Nova to use the microphone in the background."); return; } continue; }
                zeroRuns = 0;
                if (paused) { speaking = false; utt.reset(); loud = 0; quiet = 0; speechFrames = 0; preN = 0; continue; }
                double s = 0;
                for (int i = 0; i < n; i++) s += (buf[i] / 32768.0) * (buf[i] / 32768.0);
                double rms = Math.sqrt(s / n);
                noise = rms < noise ? rms : noise * 1.005 + 0.00001;
                double thr = Math.max(0.006, Math.min(noise * 3.0, 0.06));
                boolean voiced = rms > thr;
                if (!speaking) {
                    pre[preN % pre.length] = buf.clone();
                    preN++;
                    loud = voiced ? loud + 1 : 0;
                    if (loud >= 4) {
                        speaking = true; quiet = 0; speechFrames = 0; utt.reset();
                        int cnt = Math.min(preN, pre.length);
                        for (int k = preN - cnt; k < preN; k++) write(utt, pre[k % pre.length]);
                    }
                } else {
                    write(utt, buf.length == n ? buf : java.util.Arrays.copyOf(buf, n));
                    if (voiced) { quiet = 0; speechFrames++; } else quiet++;
                    boolean longEnough = speechFrames > 12;
                    if ((quiet >= 70 && longEnough) || utt.size() > RATE * 2 * 30 || (quiet >= 50 && !longEnough)) {   // 1.4 s of silence ends a sentence
                        byte[] pcm = utt.toByteArray();
                        boolean ok = longEnough;
                        speaking = false; loud = 0; quiet = 0; preN = 0; utt.reset();
                        if (ok) {
                            paused = true;   // the page resumes us when it has answered
                            final byte[] w = wav(pcm);
                            final int ms = pcm.length / 2 * 1000 / RATE;
                            new Thread(new Runnable() { @Override public void run() { heard(w, ms); } }).start();
                        }
                    }
                }
            }
        } catch (Throwable t) {
            fail("Background listening stopped: " + t.getClass().getSimpleName());
        } finally {
            if (ar != null) { try { ar.stop(); } catch (Throwable ignored) { } try { ar.release(); } catch (Throwable ignored) { } }
            run = false;
        }
    }

    private void heard(byte[] wav, int ms) {
        try {
            JSONObject j = new JSONObject().put("wav", Base64.encodeToString(wav, Base64.NO_WRAP)).put("lang", "");
            int[] code = new int[1];
            String r = bridge.transcribeRaw(j.toString(), code);
            if (code[0] == 401 || code[0] == 403) {
                bridge.groqBad = true;
                stop();
                bridge.js("window.__novaBgSwitch&&window.__novaBgSwitch()");
                return;
            }
            String text = code[0] == 200 ? new JSONObject(r).optString("text", "").trim() : "";
            if (text.isEmpty() || (ms < 2200 && text.matches("(?i)^\\W*(thank you\\.?|thanks for watching\\.?|you|bye\\.?|ধন্যবাদ\\.?)\\W*$"))) {
                paused = false;   // nothing real was said: keep listening
                return;
            }
            bridge.js("window.__novaHeard&&window.__novaHeard(" + JSONObject.quote(text) + ")");
        } catch (Throwable t) {
            paused = false;
        }
    }

    private void fail(String msg) {
        run = false;
        bridge.js("window.__novaBgFail&&window.__novaBgFail(" + JSONObject.quote(msg) + ")");
    }

    private static void write(ByteArrayOutputStream o, short[] s) {
        for (short v : s) { o.write(v & 0xff); o.write((v >> 8) & 0xff); }
    }

    private static byte[] wav(byte[] pcm) {
        int len = pcm.length;
        byte[] h = new byte[44];
        System.arraycopy(new byte[]{'R','I','F','F'}, 0, h, 0, 4);
        put32(h, 4, 36 + len);
        System.arraycopy(new byte[]{'W','A','V','E','f','m','t',' '}, 0, h, 8, 8);
        put32(h, 16, 16); h[20] = 1; h[22] = 1; put32(h, 24, RATE); put32(h, 28, RATE * 2); h[32] = 2; h[34] = 16;
        System.arraycopy(new byte[]{'d','a','t','a'}, 0, h, 36, 4);
        put32(h, 40, len);
        byte[] out = new byte[44 + len];
        System.arraycopy(h, 0, out, 0, 44);
        System.arraycopy(pcm, 0, out, 44, len);
        return out;
    }

    private static void put32(byte[] b, int o, int v) { b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); b[o + 2] = (byte) (v >> 16); b[o + 3] = (byte) (v >> 24); }
}
