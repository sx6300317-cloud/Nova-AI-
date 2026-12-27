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
                    if (i != null) { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); c.startActivity(i); return "Opened " + m.group(1).trim(); }
                } catch (Exception ignored) { }
            }
        }
        return null;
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
