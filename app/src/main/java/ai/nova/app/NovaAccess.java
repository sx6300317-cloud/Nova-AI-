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


    // ---- general screen control: scripts such as "click:Downloads", "clickc:Naruto", "scroll:down", "swipe:up", "type:text" ----
    private static final java.util.ArrayList<String> script = new java.util.ArrayList<>();
    private static int si = 0, sTries = 0;
    private static long stepStart = 0;
    private static volatile boolean scriptOn = false;
    static volatile String lastNote = "";

    /** Turns the screen off and locks the phone (Android 9+; needs the accessibility service on). */
    static boolean lockScreen() {
        NovaAccess s = inst;
        if (s == null || android.os.Build.VERSION.SDK_INT < 28) return false;
        return s.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
    }

    static boolean runScript(String[] steps) {
        NovaAccess s = inst;
        if (s == null) return false;
        script.clear();
        for (String x : steps) if (x != null && !x.trim().isEmpty()) script.add(x.trim());
        si = 0; sTries = 0; stepStart = 0; lastNote = ""; scriptOn = true;
        s.h.removeCallbacks(s.sTick);
        s.h.postDelayed(s.sTick, 300);
        return true;
    }

    private final Runnable sTick = new Runnable() {
        @Override public void run() {
            if (!scriptOn) return;
            if (si >= script.size()) { scriptOn = false; lastNote = "done"; return; }
            String st = script.get(si);
            int c = st.indexOf(':');
            String op = c < 0 ? st : st.substring(0, c), arg = c < 0 ? "" : st.substring(c + 1);
            long now = System.currentTimeMillis();
            if (stepStart == 0) stepStart = now;
            boolean ok = false;
            try { ok = doStep(op, arg, now - stepStart); } catch (Exception ignored) { }
            long limit = op.equals("clickc") ? 22000 : 8000;
            if (ok) { si++; stepStart = 0; sTries = 0; h.postDelayed(this, 500); return; }
            if (now - stepStart > limit) {
                if (op.startsWith("t")) { si++; stepStart = 0; sTries = 0; h.postDelayed(this, 300); return; }   // optional step: skip
                scriptOn = false; lastNote = "stuck:" + st; return;
            }
            sTries++;
            h.postDelayed(this, 800);
        }
    };

    private boolean doStep(String op, String arg, long waited) {
        if (op.equals("wait")) return waited >= Long.parseLong(arg);
        if (op.equals("back")) return performGlobalAction(GLOBAL_ACTION_BACK);
        if (op.equals("home")) return performGlobalAction(GLOBAL_ACTION_HOME);
        if (op.equals("recents")) return performGlobalAction(GLOBAL_ACTION_RECENTS);
        if (op.equals("swipe")) return swipe(arg);
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        try {
            if (op.equals("click") || op.equals("tclick")) {
                for (String alt : arg.split("\\|")) {
                    AccessibilityNodeInfo n = findAny(root, alt.trim(), false);
                    if (n != null && clickNode(n)) return true;
                }
                return false;
            }
            if (op.equals("clickc")) {
                AccessibilityNodeInfo n = findAny(root, arg.trim(), true);
                if (n != null && clickNode(n)) return true;
                scrollOnce(root, true);
                return false;
            }
            if (op.equals("scroll")) {
                if (!scrollOnce(root, !"up".equals(arg))) swipe("up".equals(arg) ? "down" : "up");
                return true;
            }
            if (op.equals("first")) {
                android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
                AccessibilityNodeInfo n = firstItem(root, dm.widthPixels, dm.heightPixels);
                return n != null && clickNode(n);
            }
            if (op.equals("type")) {
                AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (f == null || !f.isEditable()) f = firstEdit(root);
                if (f == null) return false;
                f.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                android.os.Bundle b = new android.os.Bundle();
                b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, arg);
                return f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
            }
            if (op.equals("enter")) {
                AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (f != null && android.os.Build.VERSION.SDK_INT >= 30
                        && f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) return true;
                AccessibilityNodeInfo n = findAny(root, "Search", false);
                if (n == null) n = findAny(root, "সার্চ", false);
                return n != null && clickNode(n);
            }
        } finally { try { root.recycle(); } catch (Exception ignored) { } }
        return false;
    }

    private AccessibilityNodeInfo findAny(AccessibilityNodeInfo root, String q, boolean contains) {
        if (q.isEmpty()) return null;
        List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByText(q);
        if (l == null) return null;
        AccessibilityNodeInfo part = null;
        for (AccessibilityNodeInfo n : l) {
            CharSequence tx = n.getText(), cd = n.getContentDescription();
            String a = tx == null ? "" : tx.toString().trim(), b = cd == null ? "" : cd.toString().trim();
            if (a.equalsIgnoreCase(q) || b.equalsIgnoreCase(q)) return n;
            if (contains && part == null) part = n;
        }
        return part;
    }

    private boolean clickNode(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo p = n;
        while (p != null && !p.isClickable()) p = p.getParent();
        if (p != null && p.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        android.graphics.Rect r = new android.graphics.Rect();
        n.getBoundsInScreen(r);
        return tap(r.centerX(), r.centerY());
    }

    private boolean tap(int x, int y) {
        if (android.os.Build.VERSION.SDK_INT < 24) return false;
        android.graphics.Path p = new android.graphics.Path();
        p.moveTo(x, y);
        return dispatchGesture(new android.accessibilityservice.GestureDescription.Builder().addStroke(
                new android.accessibilityservice.GestureDescription.StrokeDescription(p, 0, 60)).build(), null, null);
    }

    private boolean swipe(String dir) {
        if (android.os.Build.VERSION.SDK_INT < 24) return false;
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        float w = dm.widthPixels, hh = dm.heightPixels, x1 = w / 2, y1 = hh * 0.5f, x2 = w / 2, y2 = hh * 0.5f;
        if ("up".equals(dir)) { y1 = hh * 0.75f; y2 = hh * 0.25f; }
        else if ("down".equals(dir)) { y1 = hh * 0.25f; y2 = hh * 0.75f; }
        else if ("left".equals(dir)) { x1 = w * 0.8f; x2 = w * 0.2f; }
        else { x1 = w * 0.2f; x2 = w * 0.8f; }
        android.graphics.Path p = new android.graphics.Path();
        p.moveTo(x1, y1); p.lineTo(x2, y2);
        return dispatchGesture(new android.accessibilityservice.GestureDescription.Builder().addStroke(
                new android.accessibilityservice.GestureDescription.StrokeDescription(p, 0, 320)).build(), null, null);
    }

    private boolean scrollOnce(AccessibilityNodeInfo root, boolean forward) {
        AccessibilityNodeInfo best = bestScrollable(root);
        if (best == null) return false;
        return best.performAction(forward ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
    }

    private AccessibilityNodeInfo bestScrollable(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo best = null; long bestA = -1;
        java.util.ArrayDeque<AccessibilityNodeInfo> q = new java.util.ArrayDeque<>();
        q.add(n);
        int guard = 0;
        while (!q.isEmpty() && guard++ < 600) {
            AccessibilityNodeInfo x = q.poll();
            if (x == null) continue;
            if (x.isScrollable()) {
                android.graphics.Rect r = new android.graphics.Rect(); x.getBoundsInScreen(r);
                long a = (long) r.width() * r.height();
                if (a > bestA) { bestA = a; best = x; }
            }
            for (int i = 0; i < x.getChildCount(); i++) { AccessibilityNodeInfo ch = x.getChild(i); if (ch != null) q.add(ch); }
        }
        return best;
    }

    private AccessibilityNodeInfo firstEdit(AccessibilityNodeInfo n) {
        java.util.ArrayDeque<AccessibilityNodeInfo> q = new java.util.ArrayDeque<>();
        q.add(n);
        int guard = 0;
        while (!q.isEmpty() && guard++ < 600) {
            AccessibilityNodeInfo x = q.poll();
            if (x == null) continue;
            if (x.isEditable()) return x;
            for (int i = 0; i < x.getChildCount(); i++) { AccessibilityNodeInfo ch = x.getChild(i); if (ch != null) q.add(ch); }
        }
        return null;
    }

    /** First big clickable tile below the top bar: the first video/result in a list. */
    private AccessibilityNodeInfo firstItem(AccessibilityNodeInfo root, int sw, int sh) {
        java.util.ArrayDeque<AccessibilityNodeInfo> q = new java.util.ArrayDeque<>();
        q.add(root);
        int guard = 0;
        AccessibilityNodeInfo best = null; int bestTop = Integer.MAX_VALUE;
        while (!q.isEmpty() && guard++ < 900) {
            AccessibilityNodeInfo x = q.poll();
            if (x == null) continue;
            android.graphics.Rect r = new android.graphics.Rect(); x.getBoundsInScreen(r);
            if (x.isClickable() && r.width() > sw * 0.4 && r.height() > sh * 0.06 && r.top > sh * 0.12 && r.top < bestTop) { best = x; bestTop = r.top; }
            for (int i = 0; i < x.getChildCount(); i++) { AccessibilityNodeInfo ch = x.getChild(i); if (ch != null) q.add(ch); }
        }
        return best;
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
