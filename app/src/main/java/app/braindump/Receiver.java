package app.braindump;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Knöpfe in den Benachrichtigungen. */
public class Receiver extends BroadcastReceiver {
    static final String UNDO = "app.braindump.UNDO", PAUSE = "app.braindump.N_PAUSE", RESUME = "app.braindump.N_RESUME",
        STOP = "app.braindump.N_STOP", ASK_INBOX = "app.braindump.ASK_INBOX", ASK_CANCEL = "app.braindump.ASK_CANCEL",
        REC_STOP = "app.braindump.REC_STOP", REC_DISCARD = "app.braindump.REC_DISCARD";

    @Override
    public void onReceive(Context c, Intent i) {
        String a = String.valueOf(i.getAction());
        VoiceService s = VoiceService.I;
        switch (a) {
            case UNDO: {
                String id = i.getStringExtra("id");
                if (id != null) {
                    Inbox.undo(c, id);
                    VoiceService.nm(c).cancel(1000 + (id.hashCode() & 0xffff));
                    VoiceService.info(c, "Rückgängig gemacht", "Der Screenshot wurde entfernt.");
                }
                break;
            }
            case PAUSE: if (s != null) s.setPaused(true); break;
            case RESUME: if (s != null) s.setPaused(false); break;
            case STOP: VoiceService.stop(c); ListenTile.refresh(c); break;
            case ASK_INBOX: if (s != null) s.askButton(true); VoiceService.nm(c).cancel(VoiceService.NID_ASK); break;
            case ASK_CANCEL: if (s != null) s.askButton(false); VoiceService.nm(c).cancel(VoiceService.NID_ASK); break;
            case REC_STOP: RecService.stop(false); break;
            case REC_DISCARD: RecService.stop(true); break;
            default: break;
        }
    }
}
