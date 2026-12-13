package ai.nova.app;

import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Unscrambles the API keys that build.gradle injected. Keys never exist as plain text in the APK. */
final class Secrets {
    private Secrets() {}

    static String groq() { return decode(BuildConfig.GROQ_KEY); }

    static String gemini() { return decode(BuildConfig.GEMINI_KEY); }

    private static String decode(String encoded) {
        if (encoded == null || encoded.isEmpty()) return "";
        try {
            byte[] mask = MessageDigest.getInstance("SHA-256")
                    .digest((BuildConfig.APPLICATION_ID + "#nova").getBytes(StandardCharsets.UTF_8));
            byte[] data = Base64.decode(encoded, Base64.DEFAULT);
            byte[] out = new byte[data.length];
            for (int i = 0; i < data.length; i++) out[i] = (byte) (data[i] ^ mask[i % mask.length]);
            return new String(out, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }
}
