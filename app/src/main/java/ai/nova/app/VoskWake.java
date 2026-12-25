package ai.nova.app;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Offline "Hey Nova" spotter. Uses the Vosk speech engine restricted to the phrases "hey nova", "hi nova" ... so it runs fully
 * on the phone (no audio ever leaves it) from a plain AudioRecord, with no recogniser beep. After the wake phrase it listens
 * a few seconds more, still offline, so "Hey Nova, open YouTube" is one sentence.
 */
final class VoskWake {
    interface Cb { void onWake(String rest); void onFail(); }

    private static Model model;
    private final Context ctx;
    private final Cb cb;
    private volatile boolean run;
    private Thread th;

    VoskWake(Context c, Cb cb) { this.ctx = c.getApplicationContext(); this.cb = cb; }

    static boolean available(Context c) {
        try {
            String[] l = c.getAssets().list("vosk-model");
            if (l == null) return false;
            for (String s : l) if ("am".equals(s)) return true;
        } catch (Exception ignored) { }
        return false;
    }

    private static synchronized Model model(Context c) throws Exception {
        if (model != null) return model;
        File dir = new File(c.getFilesDir(), "vosk-model");
        File ok = new File(dir, ".ready");
        if (!ok.exists()) {
            copy(c, "vosk-model", dir);
            new FileOutputStream(ok).close();
        }
        model = new Model(dir.getAbsolutePath());
        return model;
    }

    private static void copy(Context c, String asset, File out) throws Exception {
        String[] kids = c.getAssets().list(asset);
        if (kids != null && kids.length > 0) {
            out.mkdirs();
            for (String k : kids) copy(c, asset + "/" + k, new File(out, k));
        } else {
            try (InputStream in = c.getAssets().open(asset); OutputStream o = new FileOutputStream(out)) {
                byte[] b = new byte[16384]; int n;
                while ((n = in.read(b)) > 0) o.write(b, 0, n);
            }
        }
    }

    synchronized void start() {
        if (run) return;
        run = true;
        th = new Thread(new Runnable() { @Override public void run() { loop(); } }, "nova-kws");
        th.start();
    }

    synchronized void stop() {
        run = false;
        Thread t = th; th = null;
        if (t != null && t != Thread.currentThread()) { try { t.join(1200); } catch (Exception ignored) { } }
    }

    private static String field(String js, String key) {
        try { return new JSONObject(js).optString(key, ""); } catch (Exception e) { return ""; }
    }

    private void loop() {
        AudioRecord ar = null; Recognizer kws = null;
        String rest = null;
        try {
            Model m = model(ctx);
            kws = new Recognizer(m, 16000f, "[\"hey nova\",\"hay nova\",\"hi nova\",\"ok nova\",\"okay nova\",\"hello nova\",\"nova\",\"[unk]\"]");
            int min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            ar = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 16384));
            if (ar.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("mic busy");
            ar.startRecording();
            short[] buf = new short[1600];
            while (run) {
                int n = ar.read(buf, 0, buf.length);
                if (n <= 0) { try { Thread.sleep(30); } catch (Exception ignored) { } continue; }
                boolean fin = kws.acceptWaveForm(buf, n);
                String t = fin ? field(kws.getResult(), "text") : field(kws.getPartialResult(), "partial");
                if (t.contains("nova")) { rest = capture(ar, m); break; }
            }
        } catch (Throwable e) {
            if (run) { run = false; try { cb.onFail(); } catch (Throwable ignored) { } }
            rest = null;
        } finally {
            try { if (ar != null) { ar.stop(); ar.release(); } } catch (Throwable ignored) { }
            try { if (kws != null) kws.close(); } catch (Throwable ignored) { }
        }
        if (rest != null && run) { run = false; cb.onWake(rest); }
    }

    /** After the wake phrase: up to 6 s of free speech, offline, until the person pauses. */
    private String capture(AudioRecord ar, Model m) {
        Recognizer fr = null;
        try {
            fr = new Recognizer(m, 16000f);
            short[] buf = new short[1600];
            long end = System.currentTimeMillis() + 6000;
            String text = "";
            while (run && System.currentTimeMillis() < end) {
                int n = ar.read(buf, 0, buf.length);
                if (n <= 0) continue;
                if (fr.acceptWaveForm(buf, n)) {
                    text = field(fr.getResult(), "text");
                    if (!text.isEmpty()) break;
                }
            }
            if (text.isEmpty()) text = field(fr.getFinalResult(), "text");
            return text.replaceFirst("^(?:(?:hey|hay|hi|ok|okay|hello)\\s+)?nova\\s*", "").trim();
        } catch (Throwable e) {
            return "";
        } finally {
            try { if (fr != null) fr.close(); } catch (Throwable ignored) { }
        }
    }
}
