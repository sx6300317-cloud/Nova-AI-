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

    private static volatile String mode = "send";

    static void arm(String m) { mode = m; armedUntil = System.currentTimeMillis() + 25000; }

    static boolean enabled(Context c) {
        try {
            String s = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (s == null) return false;
            String me = new ComponentName(c, NovaAccess.class).flattenToString();
            return s.contains(me) || s.contains(c.getPackageName() + "/" + NovaAccess.class.getName());
        } catch (Exception e) { return false; }
    }

    // ---- step by step: open WhatsApp, search the name, open the chat, then type+send or call ----
    private final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
    private static volatile boolean taskOn = false;
    private static String tKind = "", tName = "", tText = "";
    private static long tEnd = 0;
    private static boolean tTyped = false, tClicked = false;

    /** kind: "msg", "voice" or "video". Returns false when the accessibility service is not running. */
    static boolean startTask(String kind, String name, String text) {
        NovaAccess s = inst;
        if (s == null) return false;
        tKind = kind; tName = name == null ? "" : name.trim(); tText = text == null ? "" : text;
        tTyped = false; tClicked = false;
        tEnd = System.currentTimeMillis() + 45000;
        taskOn = true;
        s.h.removeCallbacksAndMessages(null);
        s.h.postDelayed(s.tick, 1500);
        return true;
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!taskOn) return;
            if (System.currentTimeMillis() > tEnd) { taskOn = false; return; }
            try { step(); } catch (Exception ignored) { }
            h.postDelayed(this, 700);
        }
    };

    private AccessibilityNodeInfo editable(AccessibilityNodeInfo n, String idPart) {
        if (n == null) return null;
        String id = n.getViewIdResourceName();
        if (n.isEditable() && (idPart == null || (id != null && id.endsWith(idPart)))) return n;
        for (int k = 0; k < n.getChildCount(); k++) {
            AccessibilityNodeInfo r = editable(n.getChild(k), idPart);
            if (r != null) return r;
        }
        return null;
    }

    private static boolean has(CharSequence c, String s) {
        return c != null && c.toString().toLowerCase().contains(s.toLowerCase());
    }

    private AccessibilityNodeInfo byText(AccessibilityNodeInfo n, String s, AccessibilityNodeInfo skip) {
        if (n == null) return null;
        if (n != skip && !n.isEditable() && has(n.getText(), s)) return n;
        for (int k = 0; k < n.getChildCount(); k++) {
            AccessibilityNodeInfo r = byText(n.getChild(k), s, skip);
            if (r != null) return r;
        }
        return null;
    }

    private static boolean click(AccessibilityNodeInfo n) {
        while (n != null && !n.isClickable()) n = n.getParent();
        return n != null && n.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    private static boolean setText(AccessibilityNodeInfo n, String s) {
        android.os.Bundle b = new android.os.Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s);
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
    }

    private void step() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        CharSequence pk = root.getPackageName();
        if (pk == null || !pk.toString().startsWith("com.whatsapp")) return;
        AccessibilityNodeInfo box = editable(root, "entry");          // the message box: we are inside a chat
        AccessibilityNodeInfo search = editable(root, "search_src_text");
        if (box != null) {
            if (tName.length() > 0 && byText(root, tName, box) == null) { /* wrong chat still loading */ }
            if ("msg".equals(tKind)) {
                if (!tTyped) { if (setText(box, tText)) tTyped = true; return; }
                AccessibilityNodeInfo send = find(root);
                if (send != null && click(send)) taskOn = false;
            } else {
                AccessibilityNodeInfo c = "video".equals(tKind) ? findDesc(root, new String[]{"Video call", "ভিডিও কল"})
                        : findDesc(root, new String[]{"Voice call", "Audio call", "ভয়েস কল"});
                if (c != null && click(c)) { mode = "confirm"; armedUntil = System.currentTimeMillis() + 8000; taskOn = false; }
            }
            return;
        }
        if (search != null) {
            CharSequence cur = search.getText();
            if (cur == null || !cur.toString().trim().equalsIgnoreCase(tName)) { setText(search, tName); return; }
            AccessibilityNodeInfo hit = byText(root, tName, search);
            if (hit != null) click(hit);
            return;
        }
        AccessibilityNodeInfo s = findDesc(root, new String[]{"Search", "সার্চ", "অনুসন্ধান"});
        if (s != null) click(s);
    }

    @Override protected void onServiceConnected() { inst = this; }
    @Override public void onInterrupt() { }
    @Override public boolean onUnbind(android.content.Intent i) { if (inst == this) inst = null; return super.onUnbind(i); }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent ev) {
        if (System.currentTimeMillis() > armedUntil) return;
        CharSequence pk = ev.getPackageName();
        if (pk == null) return;
        if ("install".equals(mode)) { if (!pk.toString().equals("com.android.vending")) return; }
        else if (!pk.toString().startsWith("com.whatsapp")) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        try {
            AccessibilityNodeInfo send = "install".equals(mode) ? findText(root, new String[]{"Install", "ইনস্টল", "Update"})
                    : "confirm".equals(mode) ? findText(root, new String[]{"Call", "CALL", "কল করুন", "কল"})
                    : "voice".equals(mode) ? findDesc(root, new String[]{"Voice call", "Audio call", "ভয়েস কল"})
                    : "video".equals(mode) ? findDesc(root, new String[]{"Video call", "ভিডিও কল"}) : find(root);
            if (send != null) {
                AccessibilityNodeInfo n = send;
                while (n != null && !n.isClickable()) n = n.getParent();
                if (n != null && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    if ("install".equals(mode)) armedUntil = 0;
                    else if ("voice".equals(mode) || "video".equals(mode)) { mode = "confirm"; armedUntil = System.currentTimeMillis() + 8000; }   // WhatsApp may ask once more
                    else armedUntil = 0;
                }
            }
        } catch (Exception ignored) { }
    }

    private AccessibilityNodeInfo findDesc(AccessibilityNodeInfo root, String[] names) {
        for (String d : names) {
            List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByText(d);
            if (l != null) for (AccessibilityNodeInfo n : l) {
                CharSequence cd = n.getContentDescription();
                if (cd != null && cd.toString().equalsIgnoreCase(d)) return n;
            }
        }
        return null;
    }

    private AccessibilityNodeInfo findText(AccessibilityNodeInfo root, String[] names) {
        for (String d : names) {
            List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByText(d);
            if (l != null) for (AccessibilityNodeInfo n : l) {
                CharSequence tx = n.getText();
                if (tx != null && tx.toString().trim().equalsIgnoreCase(d) && n.isClickable()) return n;
            }
        }
        return null;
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
