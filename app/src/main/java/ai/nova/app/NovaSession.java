package ai.nova.app;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.service.voice.VoiceInteractionSession;

/** Power-button / corner-swipe / home long-press: opens Nova's live voice straight away and stays on screen. */
public class NovaSession extends VoiceInteractionSession {
    public NovaSession(Context c) { super(c); }

    @Override
    public void onShow(Bundle args, int flags) {
        super.onShow(args, flags);
        try {
            Intent i = new Intent(getContext(), MainActivity.class);
            i.setAction("ai.nova.app.WAKE");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            i.putExtra("nova_wake", true);
            i.putExtra("nova_wake_cmd", "\u0001");   // \u0001 = stay on screen (do not step aside)
            startAssistantActivity(i);
        } catch (Throwable t) {
            try { getContext().startActivity(new Intent(getContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); } catch (Throwable ignored) { }
        }
        try { hide(); } catch (Throwable ignored) { }
    }
}
