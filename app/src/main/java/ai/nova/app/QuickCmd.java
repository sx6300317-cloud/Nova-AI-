package ai.nova.app;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.Locale;

/** Commands that Nova can do by itself right after "Hey Nova", with no screen and no page: open an app, lock the phone. */
final class QuickCmd {
    private QuickCmd() { }

    /** Returns a short note when the command was done, or null when the full app has to handle it. */
    static String run(Context c, String q) {
        if (q == null) return null;
        String s = q.toLowerCase(Locale.ROOT).trim().replaceAll("[.!?,]+$", "");
        if (s.isEmpty()) return null;
        if (s.matches(".*\\b(lock|sleep)\\b.*\\b(phone|screen|mobile)\\b.*|.*turn off (the )?(screen|display).*|^screen off$")) {
            return NovaAccess.lockScreen() ? "Locked the phone" : null;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(?:please\\s+)?(?:open|launch|start)\\s+(.+)$").matcher(s);
        if (m.find()) {
            String pkg = findApp(c, m.group(1).trim());
            if (pkg != null) {
                try {
                    Intent i = c.getPackageManager().getLaunchIntentForPackage(pkg);
                    if (i != null) { return launch(c, i, m.group(1).trim()) + "Opening " + m.group(1).trim(); }
                } catch (Exception ignored) { }
            }
        }

        // call <name> [on whatsapp | with dialer]
        m = java.util.regex.Pattern.compile("^(?:please\\s+)?(?:(video|voice)\\s+)?(?:call|ring|dial|phone)\\s+(.+?)(?:\\s+(?:on|in|using|with|via|through)\\s+(?:the\\s+)?(whats\\s?app|dialer|phone|mobile|sim))?$").matcher(s);
        if (m.find()) {
            String who = m.group(2).trim().replaceAll("\\s+(?:on|in)\\s+(?:whats\\s?app)$", "");
            boolean wa = m.group(3) != null && m.group(3).replace(" ", "").equals("whatsapp") || s.matches(".*whats\\s?app.*");
            String num = NovaBridge.numberFor(c, who);
            if (num == null || num.startsWith("ERR:")) return null;
            try {
                if (wa) {
                    String d = NovaBridge.whatsDigits(num);
                    Intent i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://wa.me/" + d)).setPackage("com.whatsapp").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    if (i.resolveActivity(c.getPackageManager()) == null) return null;
                    NovaAccess.arm("video".equals(m.group(1)) ? "video" : "voice");
                    return launch(c, i, "WhatsApp") + "WhatsApp call to " + who;
                }
                boolean can = c.checkSelfPermission(android.Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED;
                return launch(c, new Intent(can ? Intent.ACTION_CALL : Intent.ACTION_DIAL, android.net.Uri.parse("tel:" + android.net.Uri.encode(num))), "the call") + "Calling " + who;
            } catch (Exception e) { return null; }
        }
        // torch
        m = java.util.regex.Pattern.compile("^(?:please\\s+)?turn (on|off) (?:the )?(?:torch|flashlight|light)$|^(?:torch|flashlight) (on|off)$").matcher(s);
        if (m.find()) {
            try {
                android.hardware.camera2.CameraManager cm = (android.hardware.camera2.CameraManager) c.getSystemService(Context.CAMERA_SERVICE);
                boolean on = "on".equals(m.group(1) != null ? m.group(1) : m.group(2));
                cm.setTorchMode(cm.getCameraIdList()[0], on);
                return "Torch " + (on ? "on" : "off");
            } catch (Exception e) { return null; }
        }
        // YouTube / web search
        m = java.util.regex.Pattern.compile("^(?:please\\s+)?(?:play|search|find|watch)\\s+(.+?)\\s+(?:on|in)\\s+youtube$").matcher(s);
        if (m.find()) {
            try {
                Intent i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.youtube.com/results?search_query=" + android.net.Uri.encode(m.group(1)))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                i.setPackage("com.google.android.youtube");
                if (i.resolveActivity(c.getPackageManager()) == null) i.setPackage(null);
                return launch(c, i, "YouTube") + "Searching YouTube for " + m.group(1);
            } catch (Exception e) { return null; }
        }
        // volume
        if (s.matches("^(?:please\\s+)?(?:turn |volume )?(?:the )?volume (up|down)$|^(?:turn )?(?:the )?volume (?:up|down)$|^(?:increase|decrease|lower|raise) (?:the )?volume$")) {
            try {
                android.media.AudioManager am = (android.media.AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
                boolean up = s.contains("up") || s.contains("increase") || s.contains("raise");
                for (int k = 0; k < 3; k++) am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, up ? android.media.AudioManager.ADJUST_RAISE : android.media.AudioManager.ADJUST_LOWER, android.media.AudioManager.FLAG_SHOW_UI);
                return "Volume " + (up ? "up" : "down");
            } catch (Exception e) { return null; }
        }
        return null;
    }

    /** Xiaomi/HyperOS blocks opening apps from the background unless "Display pop-up windows while running in the background" is allowed. */
    static boolean miuiBlocked(Context c) {
        try {
            String mf = android.os.Build.MANUFACTURER.toLowerCase(Locale.ROOT);
            if (!(mf.contains("xiaomi") || mf.contains("redmi") || mf.contains("poco"))) return false;
            android.app.AppOpsManager am = (android.app.AppOpsManager) c.getSystemService(Context.APP_OPS_SERVICE);
            java.lang.reflect.Method m = android.app.AppOpsManager.class.getMethod("checkOpNoThrow", int.class, int.class, String.class);
            int r = (Integer) m.invoke(am, 10021, android.os.Process.myUid(), c.getPackageName());
            return r != android.app.AppOpsManager.MODE_ALLOWED;
        } catch (Throwable t) { return false; }
    }

    /** Starts it (through the accessibility service when it is on, which the phone trusts more). If the phone may block it, also offers a tap. Returns a spoken prefix. */
    static String launch(Context c, Intent i, String label) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        boolean blocked = miuiBlocked(c);
        try {
            Context x = NovaAccess.inst != null ? NovaAccess.inst : c;
            x.startActivity(i);
        } catch (Throwable e) { blocked = true; }
        if (blocked) {
            try {
                android.app.NotificationManager nm = (android.app.NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
                if (android.os.Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(new android.app.NotificationChannel("nova_alert", "Hey Nova opened", android.app.NotificationManager.IMPORTANCE_HIGH));
                android.app.PendingIntent pi = android.app.PendingIntent.getActivity(c, 5, i, android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
                android.app.Notification.Builder b = android.os.Build.VERSION.SDK_INT >= 26 ? new android.app.Notification.Builder(c, "nova_alert") : new android.app.Notification.Builder(c);
                nm.notify(78, b.setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle("Tap to open " + label)
                        .setContentText("Your phone blocked opening it from the background. Allow pop-ups in the background for Nova to skip this tap.")
                        .setAutoCancel(true).setContentIntent(pi).build());
            } catch (Throwable ignored) { }
            WakeService.status = "Tried to open " + label + " but the phone blocks it. Allow \"Display pop-up windows while running in the background\" (Settings, button 6).";
            return "Your phone is blocking me from opening apps in the background. Tap the notification, and allow pop-ups in the background in Nova settings. ";
        }
        return "";
    }

    static String findApp(Context c, String name) {
        PackageManager pm = c.getPackageManager();
        String q = NovaBridge.normApp(name);
        String[][] AL = {{"insta", "instagram"}, {"fb", "facebook"}, {"yt", "youtube"}, {"wa", "whatsapp"}, {"gallery", "photos"}, {"files", "file manager"},
                {"browser", "chrome"}, {"camera", "camera"}, {"settings", "settings"}, {"messages", "messages"}, {"play store", "play store"}};
        java.util.ArrayList<String> alts = new java.util.ArrayList<>();
        alts.add(q);
        for (String[] r : AL) if (r[0].equals(q)) alts.add(r[1]);
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        String best = null; int bs = 0;
        for (ResolveInfo r : pm.queryIntentActivities(main, 0)) {
            String label = NovaBridge.normApp(String.valueOf(r.loadLabel(pm)));
            String pk = r.activityInfo.packageName.toLowerCase(Locale.ROOT);
            for (String a : alts) {
                if (a.isEmpty()) continue;
                int sc = label.equals(a) ? 100 : label.startsWith(a) ? 80 : label.contains(a) ? 60
                        : (a.length() >= 4 && label.length() >= 4 && NovaBridge.lev(label, a) <= (a.length() >= 7 ? 2 : 1)) ? 50
                        : (a.length() >= 4 && pk.contains(a.replace(" ", ""))) ? 40 : 0;
                if (sc > bs) { bs = sc; best = r.activityInfo.packageName; }
            }
        }
        return best;
    }
}
