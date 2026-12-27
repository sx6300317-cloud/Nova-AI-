package ai.nova.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import java.util.ArrayList;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Always-on "Hey Nova". While the app is not on screen (and no live chat is running) this service keeps the phone's
 * speech recogniser listening. When it hears "Hey Nova" it opens the app in live voice mode and passes along
 * whatever was said after the wake words, so "Hey Nova, open YouTube" works in one sentence.
 */
public class WakeService extends Service {
    private static final String CHANNEL = "nova_wake";
    private static final int NOTIF = 4108;
    private static final Pattern WAKE = Pattern.compile(
            "(?:\\b(?:hey|hay|hi|ok|okay|a|hello)[ ,]*(?:nova|novah|nowa|noah va|no va|nover)\\b|(?:হেই|হে|হ্যালো|ওকে|হাই)\\s*নোভা)[ ,।.!?]*",
            Pattern.CASE_INSENSITIVE);

    private static WakeService inst;
    private static boolean appForeground = true;

    private final Handler main = new Handler(Looper.getMainLooper());
    static volatile String status = "off";
    private SpeechRecognizer sr;
    private VoskWake kws;
    private boolean listening = false;
    private int quickFails = 0;
    private final int[] streams = {AudioManager.STREAM_SYSTEM, AudioManager.STREAM_NOTIFICATION, 10};
    private final boolean[] changed = new boolean[3];
    private boolean beepMuted = false;

    static boolean enabled(Context c) {
        return c.getSharedPreferences("nova_wake", Context.MODE_PRIVATE).getBoolean("on", false);
    }

    static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences("nova_wake", Context.MODE_PRIVATE).edit().putBoolean("on", on).apply();
        try {
            if (on) {
                Intent i = new Intent(c, WakeService.class);
                if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
            } else {
                c.stopService(new Intent(c, WakeService.class));
            }
        } catch (Exception ignored) { }
    }

    /** The app tells us when it is on screen: then the page itself handles "Hey Nova", and the microphone is the app's. */
    static void setAppForeground(boolean f) {
        appForeground = f;
        recheck();
    }

    static void recheck() {
        final WakeService s = inst;
        if (s != null) s.main.post(new Runnable() { @Override public void run() { s.refresh(); } });
    }

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        try {
            Notification n = notification();
            if (Build.VERSION.SDK_INT >= 30) startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            else startForeground(NOTIF, n);
        } catch (Exception e) {
            stopSelf();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "ai.nova.app.WAKE_OFF".equals(intent.getAction())) {
            getSharedPreferences("nova_wake", Context.MODE_PRIVATE).edit().putBoolean("on", false).apply();
            stopListening();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        refresh();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        stopListening();
        if (inst == this) inst = null;
        super.onDestroy();
    }

    private Notification notification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null)
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Hey Nova", NotificationManager.IMPORTANCE_LOW));
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return b.setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle("Nova is listening for “Hey Nova”")
                .setContentText("Say “Hey Nova” and then a command. Turn it off in Nova settings.")
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Turn off",
                        PendingIntent.getService(this, 1, new Intent(this, WakeService.class).setAction("ai.nova.app.WAKE_OFF"), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .setContentIntent(pi).setOngoing(true).build();
    }

    // ------------------------------------------------------------------ listening loop

    private void refresh() {
        boolean liveRunning = LiveService.inst != null;
        if (!appForeground && !liveRunning && enabled(this)) startListening();
        else stopListening();
    }

    private void startListening() {
        if (listening) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;
        if (VoskWake.available(this)) {
            listening = true;
            kws = new VoskWake(this, new VoskWake.Cb() {
                @Override public void onWake(final String rest) { main.post(new Runnable() { @Override public void run() { wake(rest); } }); }
                @Override public void onFail() { main.post(new Runnable() { @Override public void run() { kws = null; if (listening) { if (SpeechRecognizer.isRecognitionAvailable(WakeService.this)) beginRound(); } } }); }
            });
            status = "Offline spotter listening for \"Hey Nova\"";
            kws.start();
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return;
        listening = true;
        beginRound();
    }

    private void stopListening() {
        listening = false;
        main.removeCallbacksAndMessages(null);
        if (kws != null) { VoskWake k = kws; kws = null; k.stop(); }
        destroyRecognizer();
        setBeepMuted(false);
    }

    private void destroyRecognizer() {
        if (sr != null) {
            try { sr.cancel(); } catch (Exception ignored) { }
            try { sr.destroy(); } catch (Exception ignored) { }
            sr = null;
        }
    }

    private void beginRound() {
        if (!listening) return;
        status = "Phone recogniser listening (may beep)";
        destroyRecognizer();
        try {
            setBeepMuted(true);
            sr = SpeechRecognizer.createSpeechRecognizer(this);
            sr.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle p) { }
                @Override public void onBeginningOfSpeech() { quickFails = 0; }
                @Override public void onRmsChanged(float v) { }
                @Override public void onBufferReceived(byte[] b) { }
                @Override public void onEndOfSpeech() { }
                @Override public void onPartialResults(Bundle p) { }
                @Override public void onEvent(int t, Bundle p) { }
                @Override public void onError(int e) {
                    if (!listening) return;
                    quickFails++;
                    long wait = e == SpeechRecognizer.ERROR_NO_MATCH || e == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ? 250 : Math.min(8000, 600L * quickFails);
                    if (e == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) { stopListening(); return; }
                    main.postDelayed(new Runnable() { @Override public void run() { beginRound(); } }, wait);
                }
                @Override public void onResults(Bundle r) {
                    ArrayList<String> list = r.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (list != null) {
                        for (String t : list) {
                            Matcher m = WAKE.matcher(t == null ? "" : t);
                            if (m.find()) { wake(t.substring(m.end()).trim()); return; }
                        }
                    }
                    main.postDelayed(new Runnable() { @Override public void run() { beginRound(); } }, 150);
                }
            });
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US");
            i.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
            i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 4);
            i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1400L);
            i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
            sr.startListening(i);
        } catch (Exception e) {
            main.postDelayed(new Runnable() { @Override public void run() { beginRound(); } }, 3000);
        }
    }

    private void wake(String rest) {
        stopListening();
        status = "Heard Hey Nova at " + new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date()) + (rest == null || rest.isEmpty() ? "" : " + \"" + rest + "\"");
        try { ((android.os.Vibrator) getSystemService(Context.VIBRATOR_SERVICE)).vibrate(90); } catch (Throwable ignored) { }
        // simple commands are done right here, so the app does not need to be open or in the background at all
        try {
            String done = rest == null || rest.isEmpty() ? null : QuickCmd.run(this, rest);
            if (done != null) { status = done + " (by voice, app closed) at " + new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date()); main.postDelayed(new Runnable() { @Override public void run() { refresh(); } }, 2500); return; }
        } catch (Throwable ignored) { }
        try {
            // a visible floating bar lets the phone allow opening the app from the background
            if (LiveService.inst == null) { try { LiveService.start(this); } catch (Throwable ignored) { } }
            Intent i = new Intent(this, MainActivity.class);
            i.setAction("ai.nova.app.WAKE");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            i.putExtra("nova_wake", true);
            i.putExtra("nova_wake_cmd", rest == null ? "" : rest);
            final long t0 = System.currentTimeMillis();
            try { Thread.sleep(350); } catch (Exception ignored) { }
            startActivity(i);
            final Intent wi = i;
            main.postDelayed(new Runnable() {
                @Override public void run() {
                    if (MainActivity.lastResume >= t0) return;
                    // the phone did not let Nova open from the background: say so and offer a tap
                    status = "Heard Hey Nova, but the phone blocked opening Nova. Allow \"Display pop-up windows while running in the background\" (Settings, button 6).";
                    try {
                        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                        if (Build.VERSION.SDK_INT >= 26 && nm != null)
                            nm.createNotificationChannel(new NotificationChannel("nova_alert", "Hey Nova opened", NotificationManager.IMPORTANCE_HIGH));
                        PendingIntent pi = PendingIntent.getActivity(WakeService.this, 3, wi, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(WakeService.this, "nova_alert") : new Notification.Builder(WakeService.this);
                        nm.notify(77, b.setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle("Nova heard you")
                                .setContentText("Tap to open Nova live. (Allow pop-ups in background to skip this tap.)")
                                .setAutoCancel(true).setContentIntent(pi).setFullScreenIntent(pi, true).build());
                    } catch (Throwable ignored) { }
                    refresh();
                }
            }, 2500);
        } catch (Exception ignored) { }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        try {
            if (enabled(this)) {
                android.app.AlarmManager am = (android.app.AlarmManager) getSystemService(Context.ALARM_SERVICE);
                Intent si = new Intent(this, WakeService.class);
                PendingIntent pi = Build.VERSION.SDK_INT >= 26
                        ? PendingIntent.getForegroundService(this, 2, si, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT)
                        : PendingIntent.getService(this, 2, si, PendingIntent.FLAG_ONE_SHOT);
                am.set(android.app.AlarmManager.ELAPSED_REALTIME, android.os.SystemClock.elapsedRealtime() + 1500, pi);
            }
        } catch (Throwable ignored) { }
        super.onTaskRemoved(rootIntent);
    }

    /** Keeps the recogniser's start/stop beep quiet (system and notification streams only: alarms and music are never touched). */
    private void setBeepMuted(boolean mute) {
        if (mute == beepMuted) return;
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        for (int k = 0; k < streams.length; k++) {
            try {
                if (mute) {
                    changed[k] = !am.isStreamMute(streams[k]);
                    if (changed[k]) am.adjustStreamVolume(streams[k], AudioManager.ADJUST_MUTE, 0);
                } else if (changed[k]) {
                    am.adjustStreamVolume(streams[k], AudioManager.ADJUST_UNMUTE, 0);
                    changed[k] = false;
                }
            } catch (Exception ignored) { changed[k] = false; }
        }
        beepMuted = mute;
    }
}
