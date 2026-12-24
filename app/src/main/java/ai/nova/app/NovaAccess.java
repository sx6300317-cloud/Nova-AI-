package ai.nova.app;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;

/**
 * Lets Nova press the Send button for you after it has opened a WhatsApp chat with your message already typed.
 * It only acts for a few seconds after Nova asked it to, and only inside WhatsApp. Turned on by the person in
 * Android Settings > Accessibility.
 */
public class NovaAccess extends AccessibilityService {
    private static volatile long armedUntil = 0;
    private static NovaAccess inst;

    static void arm() { armedUntil = System.currentTimeMillis() + 25000; }

    static boolean enabled(Context c) {
        try {
            String s = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (s == null) return false;
            String me = new ComponentName(c, NovaAccess.class).flattenToString();
            return s.contains(me) || s.contains(c.getPackageName() + "/" + NovaAccess.class.getName());
        } catch (Exception e) { return false; }
    }

    @Override protected void onServiceConnected() { inst = this; }
    @Override public void onInterrupt() { }
    @Override public boolean onUnbind(android.content.Intent i) { if (inst == this) inst = null; return super.onUnbind(i); }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent ev) {
        if (System.currentTimeMillis() > armedUntil) return;
        CharSequence pk = ev.getPackageName();
        if (pk == null || !pk.toString().startsWith("com.whatsapp")) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        try {
            AccessibilityNodeInfo send = find(root);
            if (send != null) {
                AccessibilityNodeInfo n = send;
                while (n != null && !n.isClickable()) n = n.getParent();
                if (n != null && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) armedUntil = 0;
            }
        } catch (Exception ignored) { }
    }

    private AccessibilityNodeInfo find(AccessibilityNodeInfo root) {
        for (String id : new String[]{"com.whatsapp:id/send", "com.whatsapp.w4b:id/send"}) {
            List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByViewId(id);
            if (l != null && !l.isEmpty()) return l.get(0);
        }
        for (String d : new String[]{"Send", "পাঠান", "পাঠাও"}) {
            List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByText(d);
            if (l != null) for (AccessibilityNodeInfo n : l) {
                CharSequence cd = n.getContentDescription();
                if (cd != null && cd.toString().equalsIgnoreCase(d)) return n;
            }
        }
        return null;
    }
}
