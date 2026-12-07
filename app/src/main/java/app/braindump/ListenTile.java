package app.braindump;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Schnelleinstellung: Zuhören an/aus. */
public class ListenTile extends TileService {

    static void refresh(Context c) {
        try {
            TileService.requestListeningState(c, new ComponentName(c, ListenTile.class));
        } catch (RuntimeException ignored) {
        }
    }

    @Override
    public void onStartListening() {
        update();
    }

    private void update() {
        Tile t = getQsTile();
        if (t == null) return;
        boolean on = VoiceService.I != null && VoiceService.wanted(this);
        t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setLabel("Brain Dump");
        t.setSubtitle(on ? (VoiceService.I.isPaused() ? "Pause" : "hört zu") : "aus");
        t.updateTile();
    }

    @Override
    public void onClick() {
        boolean on = VoiceService.I != null && VoiceService.wanted(this);
        if (on) {
            VoiceService.stop(this);
            update();
            return;
        }
        Intent i = new Intent(this, StartActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 50, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        } else {
            startActivityAndCollapseCompat(i);
        }
    }

    @SuppressWarnings("deprecation")
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated") // nur für Android 11–13
    private void startActivityAndCollapseCompat(Intent i) {
        startActivityAndCollapse(i);
    }
}
