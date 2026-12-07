package app.braindump;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Nach Neustart/Update darf Android das Mikrofon nicht automatisch im Hintergrund öffnen.
 * Darum nur eine Erinnerung: ein Tipp startet das Zuhören wieder.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        String a = i.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) return;
        if (VoiceService.wanted(c) && VoiceService.I == null) VoiceService.notifyRestart(c);
    }
}
