package ai.nova.app;

import android.Manifest;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;

/**
 * Watches the microphone while Nova is talking. The VOICE_COMMUNICATION source has the phone's echo canceller applied,
 * so Nova's own voice is mostly removed; when you keep talking over it for about a third of a second the page is told
 * to stop Nova and ask what you were saying. Released completely before any recogniser starts.
 */
final class BargeMon {
    private final NovaBridge bridge;
    private final android.content.Context ctx;
    private volatile boolean run = false;
    private Thread th;

    BargeMon(android.content.Context c, NovaBridge b) { ctx = c; bridge = b; }

    synchronized void start() {
        stop();
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;
        run = true;
        th = new Thread(new Runnable() { @Override public void run() { loop(); } }, "nova-barge");
        th.start();
    }

    synchronized void stop() {
        run = false;
        if (th != null) {
            try { th.join(500); } catch (Exception ignored) { }
            th = null;
        }
    }

    private void loop() {
        AudioRecord ar = null;
        AcousticEchoCanceler aec = null;
        NoiseSuppressor ns = null;
        try {
            int min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            ar = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 8192));
            if (ar.getState() != AudioRecord.STATE_INITIALIZED) return;
            try { if (AcousticEchoCanceler.isAvailable()) { aec = AcousticEchoCanceler.create(ar.getAudioSessionId()); if (aec != null) aec.setEnabled(true); } } catch (Exception ignored) { }
            try { if (NoiseSuppressor.isAvailable()) { ns = NoiseSuppressor.create(ar.getAudioSessionId()); if (ns != null) ns.setEnabled(true); } } catch (Exception ignored) { }
            ar.startRecording();
            short[] buf = new short[320];   // 20 ms
            int n = 0, hot = 0;
            double base = 0;
            while (run) {
                int r = ar.read(buf, 0, buf.length);
                if (r <= 0) { Thread.sleep(10); continue; }
                double s = 0;
                for (int k = 0; k < r; k++) s += (double) buf[k] * buf[k];
                double rms = Math.sqrt(s / r) / 32768.0;
                n++;
                if (n <= 20) { base = Math.max(base, rms); continue; }   // first 0.4 s: what Nova's own voice leaves after echo removal
                double thr = Math.max(0.015, base * 1.8);
                hot = rms > thr ? hot + 1 : Math.max(0, hot - 1);
                if (hot >= 10) {
                    run = false;
                    bridge.js("window.__novaBarge&&window.__novaBarge()");
                }
            }
        } catch (Exception ignored) {
        } finally {
            try { if (aec != null) aec.release(); } catch (Exception ignored) { }
            try { if (ns != null) ns.release(); } catch (Exception ignored) { }
            if (ar != null) {
                try { ar.stop(); } catch (Exception ignored) { }
                try { ar.release(); } catch (Exception ignored) { }
            }
        }
    }
}
