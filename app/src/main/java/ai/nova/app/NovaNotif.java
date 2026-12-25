package ai.nova.app;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;

/**
 * Optional WhatsApp auto-reply (off by default). When the person turns it on and allows notification access, Nova answers
 * private WhatsApp messages from the notification's own reply box. The first message from someone gets a fixed greeting;
 * later ones get a short AI reply. Groups are never answered. Messages are only read to reply, and are not stored.
 */
public class NovaNotif extends NotificationListenerService {
    static final String FIRST_EN = "I am Sifat's AI assistant. Please talk to me until Sifat boss comes.";
    static final String FIRST_BN = "আমি সিফাতের একটি AI। সিফাত বস আসার আগে আপনি আমার সাথে কথা বলুন।";

    private final Map<String, Long> lastReply = new HashMap<>();
    private final Map<String, Long> greeted = new HashMap<>();
    private final Map<String, Integer> perHour = new HashMap<>();
    private final Map<String, Long> hourStart = new HashMap<>();
    private final java.util.LinkedList<String> seen = new java.util.LinkedList<>();

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("nova_wake", Context.MODE_PRIVATE); }
    static boolean on(Context c) { return prefs(c).getBoolean("autoreply", false); }

    static boolean listenerAllowed(Context c) {
        try {
            String s = android.provider.Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
            return s != null && s.contains(c.getPackageName());
        } catch (Exception e) { return false; }
    }

    @Override
    public void onNotificationPosted(final StatusBarNotification sbn) {
        try {
            if (!on(this) || sbn == null) return;
            String pk = sbn.getPackageName();
            if (!"com.whatsapp".equals(pk) && !"com.whatsapp.w4b".equals(pk)) return;
            final Notification n = sbn.getNotification();
            if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
            Bundle ex = n.extras;
            if (ex == null) return;
            if (ex.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)) return;
            final String who = String.valueOf(ex.getCharSequence(Notification.EXTRA_TITLE));
            CharSequence tx = ex.getCharSequence(Notification.EXTRA_TEXT);
            if (tx == null || who == null || who.equals("null")) return;
            final String text = tx.toString();
            if (who.contains(":") || who.matches(".*\\(\\d+ messages?\\).*") || text.matches("\\d+ new messages?") || text.equals("Checking for new messages")) return;
            String sig = sbn.getKey() + "|" + sbn.getPostTime();
            synchronized (seen) { if (seen.contains(sig)) return; seen.add(sig); if (seen.size() > 50) seen.removeFirst(); }
            // never answer our own reply echo, and keep a calm pace (one reply per 5 s, 12 per hour per person)
            long now = System.currentTimeMillis();
            Long lr = lastReply.get(who);
            if (lr != null && now - lr < 5000) return;
            Long hs = hourStart.get(who);
            if (hs == null || now - hs > 3600000) { hourStart.put(who, now); perHour.put(who, 0); }
            if (perHour.get(who) >= 12) return;
            Notification.Action reply = null;
            if (n.actions != null) for (Notification.Action a : n.actions) {
                if (a.getRemoteInputs() != null && a.getRemoteInputs().length > 0) { reply = a; break; }
            }
            if (reply == null) return;
            final Notification.Action act = reply;
            final boolean first = !greeted.containsKey(who) || now - greeted.get(who) > 12 * 3600000L;
            lastReply.put(who, now);
            perHour.put(who, perHour.get(who) + 1);
            greeted.put(who, now);
            new Thread(new Runnable() {
                @Override public void run() {
                    String out;
                    if (first) out = FIRST_BN + "\n" + FIRST_EN;
                    else { out = aiReply(text); if (out == null || out.isEmpty()) out = FIRST_BN; }
                    send(act, out);
                }
            }, "nova-autoreply").start();
        } catch (Throwable ignored) { }
    }

    private void send(Notification.Action a, String msg) {
        try {
            RemoteInput[] ris = a.getRemoteInputs();
            Intent i = new Intent();
            Bundle b = new Bundle();
            for (RemoteInput ri : ris) b.putCharSequence(ri.getResultKey(), msg);
            RemoteInput.addResultsToIntent(ris, i, b);
            a.actionIntent.send(this, 0, i);
        } catch (Throwable ignored) { }
    }

    private String aiReply(String incoming) {
        try {
            JSONObject body = new JSONObject();
            body.put("model", "openai");
            body.put("max_tokens", 120);
            JSONArray m = new JSONArray();
            m.put(new JSONObject().put("role", "system").put("content",
                    "You are Nova, the AI assistant of Sifat. Sifat is busy and has not arrived yet. Chat with the person politely and briefly (one or two short sentences) in the same language they write (Bengali if Bengali). Do not share private details, do not make promises or payments on Sifat's behalf, and say Sifat will reply when he comes."));
            m.put(new JSONObject().put("role", "user").put("content", incoming));
            body.put("messages", m);
            HttpURLConnection c = (HttpURLConnection) new URL("https://text.pollinations.ai/openai").openConnection();
            c.setConnectTimeout(12000); c.setReadTimeout(25000);
            c.setRequestMethod("POST"); c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = c.getOutputStream()) { o.write(body.toString().getBytes("UTF-8")); }
            if (c.getResponseCode() != 200) return null;
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096]; int r;
            java.io.InputStream in = c.getInputStream();
            while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            String t = new JSONObject(bo.toString("UTF-8")).getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "");
            t = t.replaceAll("\\[[a-z]+\\]\\s*", "").trim();
            return t.length() > 400 ? t.substring(0, 400) : t;
        } catch (Throwable e) { return null; }
    }
}
