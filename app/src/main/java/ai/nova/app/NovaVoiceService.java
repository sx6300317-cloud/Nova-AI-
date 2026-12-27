package ai.nova.app;

import android.content.Intent;
import android.service.voice.VoiceInteractionService;

/** Lets Nova be chosen as the phone's digital assistant. While chosen, the system keeps this service bound, which also helps keep "Hey Nova" alive. */
public class NovaVoiceService extends VoiceInteractionService {
    @Override
    public void onReady() {
        super.onReady();
        try {
            if (WakeService.enabled(this)) {
                Intent i = new Intent(this, WakeService.class);
                if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
            }
        } catch (Throwable ignored) { }
    }
}
