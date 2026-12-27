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
        try { if (tts != null) tts.shutdown(); } catch (Throwable ignored) { }
        stopListening();
        try { android.view.WindowManager w0 = (android.view.WindowManager) getSystemService(Context.WINDOW_SERVICE); if (logoView != null) w0.removeView(logoView); if (glowView != null) w0.removeView(glowView); } catch (Throwable ignored) { }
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
                @Override public void onHeard() {
                    showLogo("Ask Nova…");
                    status = "Heard Hey Nova at " + new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date());
                    try { ((android.os.Vibrator) getSystemService(Context.VIBRATOR_SERVICE)).vibrate(90); } catch (Throwable ignored) { }
                }
                @Override public String handle(String text) { return brain(text); }
                @Override public void speak(String t) { say(t); }
                @Override public void onDone() { main.post(new Runnable() { @Override public void run() { hideLogo(); kws = null; listening = false; status = "Finished talking (app closed)"; refresh(); } }); }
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

    // ---- native conversation (no screen, no WebView): works with the app closed ----
    private android.speech.tts.TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private final java.util.ArrayList<String[]> hist = new java.util.ArrayList<>();

    private void say(String text) {
        if (text != null && !text.isEmpty()) showLogo(text);
        try {
            if (tts == null) {
                final java.util.concurrent.CountDownLatch init = new java.util.concurrent.CountDownLatch(1);
                tts = new android.speech.tts.TextToSpeech(getApplicationContext(), new android.speech.tts.TextToSpeech.OnInitListener() {
                    @Override public void onInit(int s) { ttsReady = s == android.speech.tts.TextToSpeech.SUCCESS; if (ttsReady) tts.setLanguage(Locale.US); init.countDown(); }
                });
                init.await(4, java.util.concurrent.TimeUnit.SECONDS);
            }
            if (!ttsReady || text == null || text.isEmpty()) return;
            final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            tts.setOnUtteranceProgressListener(new android.speech.tts.UtteranceProgressListener() {
                @Override public void onStart(String id) { }
                @Override public void onDone(String id) { done.countDown(); }
                @Override public void onError(String id) { done.countDown(); }
            });
            tts.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "nova");
            done.await(25, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Throwable ignored) { }
        showLogo("Ask Nova…");
    }

    /** One turn without the app: quick commands, goodbyes, or a short AI answer. Returns null when only the full app can do it. */
    private String brain(String text) {
        showLogo(text);
        String s = text.toLowerCase(Locale.ROOT).trim();
        String off = offlineAnswer(s);
        if (off != null) return off;
        if (s.matches("^(?:(?:ok|okay|thanks|thank you|that is all|that's all|nothing|never ?mind|bye|goodbye|stop|cancel)[ ,.!]*)+$")) return "\u0001bye";
        String note = QuickCmd.run(this, text);
        if (note != null) { status = note + " (app closed)"; return note + "."; }
        if (s.matches(".*\\b(message|send|whatsapp|scroll|click|tap|install|download|github|repository|reels?)\\b.*")) return null;
        String key = "";
        try { Vault v = new Vault(this); key = v.has("groq") ? v.get("groq") : Secrets.groq(); } catch (Throwable ignored) { }
        boolean free = key == null || key.isEmpty();
        if (free && !NovaNotif.prefs(this).getBoolean("freeai", true)) return "I need a Groq key, or allow the free online AI in Nova settings, to answer questions.";
        try {
            org.json.JSONArray msgs = new org.json.JSONArray();
            msgs.put(new org.json.JSONObject().put("role", "system").put("content", "You are Nova, a friendly voice assistant made for Sifat. Answer in one or two short plain sentences, spoken style, no lists, no emojis, no tags."));
            for (String[] h : hist) msgs.put(new org.json.JSONObject().put("role", h[0]).put("content", h[1]));
            msgs.put(new org.json.JSONObject().put("role", "user").put("content", text));
            org.json.JSONObject body = new org.json.JSONObject().put("model", free ? "openai" : "llama-3.3-70b-versatile").put("max_tokens", 150).put("messages", msgs);
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(free ? "https://text.pollinations.ai/openai" : "https://api.groq.com/openai/v1/chat/completions").openConnection();
            c.setConnectTimeout(10000); c.setReadTimeout(25000); c.setRequestMethod("POST"); c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json"); if (!free) c.setRequestProperty("Authorization", "Bearer " + key);
            try (java.io.OutputStream o = c.getOutputStream()) { o.write(body.toString().getBytes("UTF-8")); }
            if (c.getResponseCode() != 200) return "Sorry, my answer service did not respond.";
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096]; int r; java.io.InputStream in = c.getInputStream();
            while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            String a = new org.json.JSONObject(bo.toString("UTF-8")).getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "").replaceAll("\\[[a-z]+\\]\\s*", "").trim();
            hist.add(new String[]{"user", text}); hist.add(new String[]{"assistant", a});
            while (hist.size() > 8) hist.remove(0);
            return a.isEmpty() ? "Sorry, I have no answer for that." : a;
        } catch (Throwable e) { return "Sorry, I could not reach the internet."; }
    }

    private String offlineAnswer(String s) {
        s = s.replaceAll("[.!?,]+$", "");
        if (s.matches(".*\\bwhat(?:'s| is)? the time\\b.*|.*\\bwhat time is it\\b.*|.*\\bcurrent time\\b.*|^time$"))
            return "It is " + new java.text.SimpleDateFormat("h:mm a", Locale.US).format(new java.util.Date()) + ".";
        if (s.matches(".*\\b(today'?s date|what is the date|what'?s the date|what day is it|which day is it)\\b.*"))
            return "Today is " + new java.text.SimpleDateFormat("EEEE, d MMMM yyyy", Locale.US).format(new java.util.Date()) + ".";
        if (s.matches(".*\\bbattery\\b.*")) {
            try { int p = ((android.os.BatteryManager) getSystemService(Context.BATTERY_SERVICE)).getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY); return "Your battery is at " + p + " percent."; } catch (Throwable ignored) { }
        }
        if (s.matches(".*\\b(who are you|your name|what are you)\\b.*")) return "I am Nova, Sifat's AI assistant.";
        if (s.matches(".*\\b(who (?:made|created|built) you|your creator)\\b.*")) return "Sifat created me.";
        if (s.matches("^(?:hi|hello|hey)(?: nova)?$")) return "Hi! How can I help?";
        if (s.matches("^how are you(?: today)?$")) return "I am great, thanks! What can I do for you?";
        return null;
    }

    // ---- Gemini-style overlay: a soft glow around the screen and a bottom bar with the Nova logo, a hint/words and a live wave ----
    private android.view.View logoView, glowView;
    private android.widget.TextView logoText;
    private android.view.View[] bars;
    private final Runnable waveTick = new Runnable() {
        @Override public void run() {
            if (bars == null) return;
            for (android.view.View b : bars) b.setScaleY(0.25f + (float) Math.random() * 0.75f);
            main.postDelayed(this, 120);
        }
    };

    private void showLogo(final String label) {
        main.post(new Runnable() {
            @Override public void run() {
                try {
                    if (Build.VERSION.SDK_INT >= 23 && !android.provider.Settings.canDrawOverlays(WakeService.this)) return;
                    android.view.WindowManager wm = (android.view.WindowManager) getSystemService(Context.WINDOW_SERVICE);
                    if (logoView == null) {
                        final float d = getResources().getDisplayMetrics().density;
                        int type = Build.VERSION.SDK_INT >= 26 ? android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY : android.view.WindowManager.LayoutParams.TYPE_PHONE;
                        int fl = android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
                        // glow around the screen edge
                        android.view.View glow = new android.view.View(WakeService.this);
                        android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
                        gd.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
                        gd.setStroke((int) (5 * d), android.graphics.Color.argb(150, 120, 140, 255));
                        gd.setCornerRadius(28 * d);
                        glow.setBackground(gd);
                        glow.setAlpha(0f);
                        wm.addView(glow, new android.view.WindowManager.LayoutParams(android.view.WindowManager.LayoutParams.MATCH_PARENT, android.view.WindowManager.LayoutParams.MATCH_PARENT, type, fl, android.graphics.PixelFormat.TRANSLUCENT));
                        glow.animate().alpha(1f).setDuration(350).start();
                        glowView = glow;
                        // the bar
                        android.widget.LinearLayout row = new android.widget.LinearLayout(WakeService.this);
                        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TL_BR, new int[]{android.graphics.Color.WHITE, android.graphics.Color.rgb(228, 236, 255)});
                        bg.setCornerRadius(30 * d);
                        row.setBackground(bg);
                        row.setElevation(8 * d);
                        row.setPadding((int) (10 * d), (int) (8 * d), (int) (14 * d), (int) (8 * d));
                        android.widget.ImageView iv = new android.widget.ImageView(WakeService.this);
                        android.graphics.drawable.GradientDrawable og = new android.graphics.drawable.GradientDrawable();
                        og.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                        og.setColor(android.graphics.Color.WHITE);
                        iv.setBackground(og);
                        iv.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
                        iv.setClipToOutline(true);
                        iv.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
                        android.graphics.Bitmap bm = null;
                        try { bm = android.graphics.BitmapFactory.decodeFile(new java.io.File(getFilesDir(), "face.img").getAbsolutePath()); } catch (Throwable ignored) { }
                        if (bm == null) {
                            android.graphics.drawable.Drawable ic = getPackageManager().getApplicationIcon(getPackageName());
                            bm = android.graphics.Bitmap.createBitmap(192, 192, android.graphics.Bitmap.Config.ARGB_8888);
                            android.graphics.Canvas cv = new android.graphics.Canvas(bm);
                            ic.setBounds(0, 0, 192, 192); ic.draw(cv);
                        }
                        iv.setImageBitmap(bm);
                        row.addView(iv, new android.widget.LinearLayout.LayoutParams((int) (44 * d), (int) (44 * d)));
                        logoText = new android.widget.TextView(WakeService.this);
                        logoText.setTextColor(android.graphics.Color.rgb(40, 50, 90));
                        logoText.setTextSize(16);
                        logoText.setMaxLines(3);
                        logoText.setPadding((int) (12 * d), 0, (int) (8 * d), 0);
                        row.addView(logoText, new android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                        android.widget.LinearLayout wave = new android.widget.LinearLayout(WakeService.this);
                        wave.setGravity(android.view.Gravity.CENTER_VERTICAL);
                        bars = new android.view.View[5];
                        for (int k = 0; k < 5; k++) {
                            android.view.View b = new android.view.View(WakeService.this);
                            android.graphics.drawable.GradientDrawable bgd = new android.graphics.drawable.GradientDrawable();
                            bgd.setCornerRadius(3 * d);
                            bgd.setColor(android.graphics.Color.rgb(80, 110, 230));
                            b.setBackground(bgd);
                            android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams((int) (5 * d), (int) (28 * d));
                            lp.leftMargin = (int) (3 * d);
                            wave.addView(b, lp);
                            bars[k] = b;
                        }
                        row.addView(wave);
                        android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(
                                android.view.WindowManager.LayoutParams.MATCH_PARENT, android.view.WindowManager.LayoutParams.WRAP_CONTENT, type, fl, android.graphics.PixelFormat.TRANSLUCENT);
                        lp.gravity = android.view.Gravity.BOTTOM;
                        lp.leftMargin = (int) (14 * d); lp.rightMargin = (int) (14 * d); lp.y = (int) (26 * d);
                        lp.horizontalMargin = 0.03f;
                        wm.addView(row, lp);
                        logoView = row;
                        main.post(waveTick);
                    }
                    logoText.setText(label);
                } catch (Throwable ignored) { }
            }
        });
    }

    private void hideLogo() {
        main.post(new Runnable() {
            @Override public void run() {
                try {
                    main.removeCallbacks(waveTick); bars = null;
                    android.view.WindowManager wm = (android.view.WindowManager) getSystemService(Context.WINDOW_SERVICE);
                    if (logoView != null) { wm.removeView(logoView); logoView = null; }
                    if (glowView != null) { wm.removeView(glowView); glowView = null; }
                } catch (Throwable ignored) { logoView = null; glowView = null; }
            }
        });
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
        hideLogo();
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
