package app.braindump;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;

/** Unsichtbar: startet das Zuhören (Android erlaubt das Mikrofon nur aus dem Vordergrund heraus). */
public class StartActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            try {
                VoiceService.start(this);
            } catch (RuntimeException e) {
                startActivity(new Intent(this, MainActivity.class).putExtra("setup", "1"));
            }
        } else {
            startActivity(new Intent(this, MainActivity.class).putExtra("setup", "1"));
        }
        ListenTile.refresh(this);
        finish();
        overridePendingTransition(0, 0);
    }
}
