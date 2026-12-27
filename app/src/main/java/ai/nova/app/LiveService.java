package ai.nova.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * Keeps live chat alive when Nova is in the background: a foreground service (so the microphone keeps working),
 * a floating round bubble drawn over other apps, a small control bar that opens when the bubble is tapped,
 * and screen sharing (the screen is captured a little at a time and the newest picture is handed to the AI).
 */
public class LiveService extends Service {
    interface Listener { void onAction(String action); }

    static LiveService inst;
    static Listener listener;
    /** Actions from the bubble (mute, end, screen_on ...). The page picks them up by asking, so it works even when the page is in the background. */
    static final java.util.concurrent.ConcurrentLinkedQueue<String> actions = new java.util.concurrent.ConcurrentLinkedQueue<>();
    static volatile byte[] face;
    static volatile boolean appVisible = true;
    static volatile String note = "";
    static volatile boolean nativeMode = false;      // "Hey Nova" talking with no app: same bubble and bar, wired to WakeService
    static Runnable nativeEnd, nativeMute;

    static void showNative(Context c, Runnable end, Runnable mute) {
        nativeMode = true; nativeEnd = end; nativeMute = mute; muted = false; appVisible = false;
        if (inst == null) start(c); else inst.refresh();
    }

    static void hideNative(Context c) {
        if (!nativeMode) return;
        nativeMode = false; nativeEnd = null; nativeMute = null; note = ""; muted = false;
        stop(c);
    }
    private static boolean muted = false;
    private static int pendingCode = 0;
    private static Intent pendingData = null;

    private static final String CHANNEL = "nova_live";
    private static final int NOTIF = 4107;

    private final Handler main = new Handler(Looper.getMainLooper());
    private WindowManager wm;
    private View orb;
    private LinearLayout bar;
    private WindowManager.LayoutParams orbParams;
    private boolean expanded = false;

    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private volatile byte[] lastJpeg;
    private boolean sharing = false;
    private boolean stoppingCapture = false;

    // ------------------------------------------------------------------ static helpers (called from the app)

    static void start(Context c) {
        try {
            Intent i = new Intent(c, LiveService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (Exception ignored) { }
    }

    static void stop(Context c) {
        try { c.stopService(new Intent(c, LiveService.class)); } catch (Exception ignored) { }
    }

    static void setVisible(boolean v) {
        appVisible = v;
        if (inst != null) inst.refresh();
    }

    static void setMuted(boolean m) {
        muted = m;
        if (inst != null) inst.refresh();
    }

    static void emit(String a) { actions.add(a); }

    static boolean isSharing() { return inst != null && inst.sharing; }

    static void beginProjection(Context c, int code, Intent data) {
        if (inst != null) { inst.startProjection(code, data); return; }
        pendingCode = code; pendingData = data;
        start(c);
    }

    static void endProjection() {
        if (inst != null) inst.main.post(new Runnable() { @Override public void run() { inst.stopCapture(true); } });
    }

    static String frame() {
        LiveService s = inst;
        if (s == null || s.lastJpeg == null) return "";
        return "data:image/jpeg;base64," + Base64.encodeToString(s.lastJpeg, Base64.NO_WRAP);
    }

    // ------------------------------------------------------------------ service

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "ai.nova.app.END".equals(intent.getAction())) { endAll(); return START_NOT_STICKY; }
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 30) startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            else startForeground(NOTIF, n);
        } catch (Exception e) {
            // no microphone permission yet: keep running without the foreground promotion
        }
        if (pendingData != null) {
            Intent d = pendingData; int code = pendingCode;
            pendingData = null; pendingCode = 0;
            startProjection(code, d);
        }
        refresh();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopCapture(false);
        BgSr.stopAll();
        removeBar();
        removeOrb();
        if (inst == this) inst = null;
        WakeService.recheck();
        super.onDestroy();
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Nova live", NotificationManager.IMPORTANCE_LOW));
        }
        boolean noOverlay = Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this);
        Intent open = noOverlay
                ? new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + getPackageName()))
                : new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        Intent endI = new Intent(this, LiveService.class).setAction("ai.nova.app.END");
        PendingIntent endP = Build.VERSION.SDK_INT >= 26
                ? PendingIntent.getForegroundService(this, 1, endI, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)
                : PendingIntent.getService(this, 1, endI, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        try { b.addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "End", endP).build()); } catch (Exception ignored) { }
        b.setContentTitle("Nova live is on").setContentText(noOverlay ? "Tap to allow 'Display over other apps' so the Nova logo can show" : sharing ? "Sharing your screen" : "Tap to open Nova")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentIntent(pi).setOngoing(true);
        return b.build();
    }

    // ------------------------------------------------------------------ floating bubble and bar

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    void refresh() {
        main.post(new Runnable() {
            @Override public void run() {
                boolean show = !appVisible && (Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(LiveService.this));
                if (!appVisible && !show) {   // no permission: say so in the notification
                    try { ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).notify(NOTIF, buildNotification()); } catch (Exception ignored) { }
                }
                if (show) { try { ensureOrb(); if (nativeMode) expanded = true; updateBar(); } catch (Exception ignored) { } }
                else { removeBar(); removeOrb(); expanded = false; }
            }
        });
    }

    private static GradientDrawable circle(int fill) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(fill);
        return g;
    }

    private int overlayType() {
        return Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY : WindowManager.LayoutParams.TYPE_PHONE;
    }

    private void ensureOrb() {
        if (orb != null) return;
        final int size = dp(54);
        android.widget.ImageView v = new android.widget.ImageView(this);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{Color.WHITE, Color.rgb(176, 205, 255)});
        g.setShape(GradientDrawable.OVAL);
        g.setStroke(dp(2), Color.WHITE);
        v.setBackground(g);
        v.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
        v.setClipToOutline(true);
        v.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
        v.setElevation(dp(6));
        try {
            Bitmap logo = null;
            byte[] f = face;
            if (f != null) logo = android.graphics.BitmapFactory.decodeByteArray(f, 0, f.length);
            if (logo == null) {
                android.graphics.drawable.Drawable d = getPackageManager().getApplicationIcon(getPackageName());
                logo = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888);
                android.graphics.Canvas c = new android.graphics.Canvas(logo);
                d.setBounds(0, 0, 192, 192);
                d.draw(c);
            }
            v.setImageBitmap(logo);
        } catch (Exception ignored) { }
        DisplayMetrics dm = getResources().getDisplayMetrics();
        orbParams = new WindowManager.LayoutParams(size, size, overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        orbParams.gravity = Gravity.TOP | Gravity.START;
        orbParams.x = dm.widthPixels - size - dp(6);
        orbParams.y = (int) (dm.heightPixels * 0.45f);
        v.setOnTouchListener(new View.OnTouchListener() {
            float dx, dy; int sx, sy; boolean moved;
            @Override public boolean onTouch(View view, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        dx = e.getRawX(); dy = e.getRawY(); sx = orbParams.x; sy = orbParams.y; moved = false; return true;
                    case MotionEvent.ACTION_MOVE:
                        if (Math.abs(e.getRawX() - dx) > dp(8) || Math.abs(e.getRawY() - dy) > dp(8)) moved = true;
                        if (moved) {
                            orbParams.x = sx + (int) (e.getRawX() - dx);
                            orbParams.y = sy + (int) (e.getRawY() - dy);
                            try { wm.updateViewLayout(orb, orbParams); } catch (Exception ignored) { }
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!moved) { expanded = !expanded; updateBar(); }
                        return true;
                    default: return false;
                }
            }
        });
        orb = v;
        wm.addView(orb, orbParams);
    }

    private void removeOrb() {
        if (orb != null) { try { wm.removeView(orb); } catch (Exception ignored) { } orb = null; }
    }

    private TextView button(String label, final String action, boolean on) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(20);
        t.setGravity(Gravity.CENTER);
        t.setTextColor(Color.BLACK);
        t.setBackground(circle(on ? Color.rgb(190, 235, 205) : Color.WHITE));
        t.setElevation(dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(46), dp(46));
        lp.setMargins(dp(3), 0, dp(3), 0);
        t.setLayoutParams(lp);
        t.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { act(action); }
        });
        return t;
    }

    private void updateBar() {
        removeBar();
        if (!expanded) return;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        row.addView(button("+", "open", false));
        row.addView(button("🖥", "screen", sharing));
        TextView pill = new TextView(this);
        pill.setText(muted ? "Muted" : (note == null || note.isEmpty() ? "Nova live" : note));
        pill.setTextSize(13);
        pill.setGravity(Gravity.CENTER);
        pill.setTextColor(Color.rgb(30, 60, 120));
        GradientDrawable pg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{Color.WHITE, Color.rgb(176, 205, 255)});
        pg.setCornerRadius(dp(26));
        pill.setBackground(pg);
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(dp(84), dp(46));
        pl.setMargins(dp(3), 0, dp(3), 0);
        pill.setLayoutParams(pl);
        row.addView(pill);
        row.addView(button(muted ? "🔇" : "🎙", "mute", muted));
        row.addView(button("✕", "end", false));
        bar = row;
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(), WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        p.y = dp(60);
        try { wm.addView(bar, p); } catch (Exception e) { bar = null; }
    }

    private void removeBar() {
        if (bar != null) { try { wm.removeView(bar); } catch (Exception ignored) { } bar = null; }
    }

    private void act(String a) {
        if (nativeMode) {
            if ("mute".equals(a)) { muted = !muted; if (nativeMute != null) nativeMute.run(); refresh(); return; }
            Runnable e = nativeEnd;
            if (e != null) e.run();
            if ("end".equals(a)) return;
            if ("screen".equals(a)) openApp(true); else openApp(false);
            return;
        }
        if ("open".equals(a)) { openApp(false); return; }
        if ("screen".equals(a)) {
            if (sharing) stopCapture(true); else openApp(true);
            return;
        }
        if ("end".equals(a)) { endAll(); return; }
        emit(a);
    }

    /** The X: stop listening, remove the bubble, close Nova's screen and stop the process so nothing keeps running. */
    private void endAll() {
        emit("end");
        BgSr.stopAll();
        try { removeBar(); removeOrb(); } catch (Exception ignored) { }
        final MainActivity m = MainActivity.current;
        if (m != null) {
            try { m.runOnUiThread(new Runnable() { @Override public void run() { try { m.endLiveAndClose(); } catch (Exception ignored) { } } }); } catch (Exception ignored) { }
        }
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) for (android.app.ActivityManager.AppTask t : am.getAppTasks()) t.finishAndRemoveTask();
        } catch (Exception ignored) { }
        try { stopForeground(true); } catch (Exception ignored) { }
        stopSelf();
        main.postDelayed(new Runnable() {
            @Override public void run() { android.os.Process.killProcess(android.os.Process.myPid()); }
        }, 900);
    }

    private void openApp(boolean askScreen) {
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (askScreen) i.putExtra("nova_screen", true);
            startActivity(i);
        } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------------ screen sharing

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (reader == null) return;
            grab();
            main.postDelayed(this, 1200);
        }
    };

    void startProjection(int code, Intent data) {
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 30)
                startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            else if (Build.VERSION.SDK_INT >= 29)
                startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            else startForeground(NOTIF, n);
            MediaProjectionManager m = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            projection = m.getMediaProjection(code, data);
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() {
                    main.post(new Runnable() { @Override public void run() { stopCapture(true); } });
                }
            }, main);
            DisplayMetrics dm = getResources().getDisplayMetrics();
            float k = Math.min(1f, 1280f / Math.max(dm.widthPixels, dm.heightPixels));
            int w = Math.max(2, Math.round(dm.widthPixels * k)), h = Math.max(2, Math.round(dm.heightPixels * k));
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
            display = projection.createVirtualDisplay("nova-screen", w, h, dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, main);
            sharing = true;
            stoppingCapture = false;
            main.postDelayed(tick, 500);
            emit("screen_on");
            refresh();
        } catch (Exception e) {
            stopCapture(true);
        }
    }

    private void grab() {
        Image img = null;
        try {
            img = reader.acquireLatestImage();
            if (img == null) return;
            Image.Plane pl = img.getPlanes()[0];
            ByteBuffer buf = pl.getBuffer();
            int ps = pl.getPixelStride(), rs = pl.getRowStride(), w = img.getWidth(), h = img.getHeight();
            Bitmap full = Bitmap.createBitmap(rs / ps, h, Bitmap.Config.ARGB_8888);
            full.copyPixelsFromBuffer(buf);
            Bitmap crop = (full.getWidth() == w) ? full : Bitmap.createBitmap(full, 0, 0, w, h);
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            crop.compress(Bitmap.CompressFormat.JPEG, 72, o);
            lastJpeg = o.toByteArray();
            if (crop != full) crop.recycle();
            full.recycle();
        } catch (Exception ignored) {
        } finally {
            if (img != null) img.close();
        }
    }

    private void stopCapture(boolean notify) {
        if (stoppingCapture) return;
        stoppingCapture = true;
        main.removeCallbacks(tick);
        try { if (display != null) display.release(); } catch (Exception ignored) { }
        try { if (reader != null) reader.close(); } catch (Exception ignored) { }
        try { if (projection != null) projection.stop(); } catch (Exception ignored) { }
        display = null; reader = null; projection = null; lastJpeg = null;
        boolean was = sharing;
        sharing = false;
        if (was && Build.VERSION.SDK_INT >= 30) {
            try { startForeground(NOTIF, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE); } catch (Exception ignored) { }
        }
        if (notify && was && listener != null) listener.onAction("screen_off");
        if (notify && !was && listener != null) listener.onAction("screen_off");
        refresh();
    }
}
