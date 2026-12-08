package app.braindump;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.widget.Toast;

import org.json.JSONObject;
import org.vosk.Model;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Schnittstelle für die Mindmap-Oberfläche (window.Android). */
final class Bridge {
    private final MainActivity a;

    Bridge(MainActivity a) { this.a = a; }

    // ------------------------------------------------------------------ Daten

    @JavascriptInterface
    public void ready() { a.pageReady(); }

    @JavascriptInterface
    public String load() {
        String s = Store.readText(Store.stateFile(a));
        return s == null ? "" : s;
    }

    @JavascriptInterface
    public boolean save(String json) {
        if (json == null || json.length() < 2) return false;
        try {
            Store.writeText(Store.stateFile(a), json);
            VoiceService.topicsChanged();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Startinhalt (nur in selbst gebauten Versionen vorhanden, siehe README). */
    @JavascriptInterface
    public String seed() {
        try (InputStream in = a.getAssets().open("web/seed.json")) {
            return new String(Store.readBytes(in), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    @JavascriptInterface
    public String putMedia(String b64, String ext) {
        if (b64 == null || ext == null || !ext.matches("[a-z0-9]{1,5}")) return "";
        try {
            byte[] data = Base64.decode(b64, Base64.DEFAULT);
            String name = "m" + Store.newId() + "." + ext;
            Store.writeAtomic(new File(Store.dir(a, "media"), name), data);
            return name;
        } catch (IOException | IllegalArgumentException e) {
            return "";
        }
    }

    @JavascriptInterface
    public void delMedia(String name) {
        if (Store.safeName(name)) new File(Store.dir(a, "media"), name).delete();
    }

    @JavascriptInterface
    public String inbox() { return Inbox.listJson(a); }

    @JavascriptInterface
    public String claim(String id) { return Inbox.claim(a, id); }

    @JavascriptInterface
    public void drop(String id) { Inbox.drop(a, id); }

    @JavascriptInterface
    public String undos() { return Inbox.takeUndos(a); }

    // ------------------------------------------------------------------ Status & Einstellungen

    @JavascriptInterface
    public String status() {
        JSONObject o = new JSONObject();
        try {
            SharedPreferences p = Store.prefs(a);
            o.put("mic", a.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED);
            o.put("notif", Build.VERSION.SDK_INT < 33 || a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED);
            o.put("a11y", ShotService.enabled(a));
            o.put("a11yRunning", ShotService.running());
            o.put("listening", VoiceService.I != null && VoiceService.wanted(a));
            o.put("paused", VoiceService.I != null && VoiceService.I.isPaused());
            o.put("state", VoiceService.state);
            o.put("battery", a.getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(a.getPackageName()));
            o.put("sens", p.getInt("sens", Detector.NORMAL));
            o.put("aec", p.getBoolean("aec", true));
            o.put("pauseVideo", p.getBoolean("pause_video", true));
            o.put("button", p.getBoolean("a11y_button", false));
            o.put("model", Asr.loadedModel() != null ? "ready" : Asr.hasAsset(a) ? Asr.state : "missing");
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("version", a.getPackageManager().getPackageInfo(a.getPackageName(), 0).versionName);
        } catch (Exception ignored) {
        }
        return o.toString();
    }

    @JavascriptInterface
    public void listen(boolean on) {
        a.runOnUiThread(() -> {
            if (on) {
                if (a.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    askMic();
                    return;
                }
                try {
                    VoiceService.start(a);
                } catch (RuntimeException e) {
                    Toast.makeText(a, "Zuhören konnte nicht starten: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            } else {
                VoiceService.stop(a);
            }
            ListenTile.refresh(a);
            a.js("window.__native&&__native('state')");
        });
    }

    @JavascriptInterface
    public void setPause(boolean paused) {
        VoiceService s = VoiceService.I;
        if (s != null) s.setPaused(paused);
    }

    @JavascriptInterface
    public void setPref(String key, String val) {
        SharedPreferences.Editor e = Store.prefs(a).edit();
        switch (String.valueOf(key)) {
            case "sens": e.putInt("sens", Math.max(0, Math.min(2, parseInt(val)))); break;
            case "aec": e.putBoolean("aec", "true".equals(val)); break;
            case "pauseVideo": e.putBoolean("pause_video", "true".equals(val)); break;
            case "button": ShotService.setButton(a, "true".equals(val)); return;
            default: return;
        }
        e.apply();
        VoiceService.settingsChanged();
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return 1; }
    }

    @JavascriptInterface
    public void askMic() {
        a.runOnUiThread(() -> a.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MainActivity.RQ_PERM));
    }

    @JavascriptInterface
    public void askNotif() {
        if (Build.VERSION.SDK_INT >= 33)
            a.runOnUiThread(() -> a.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, MainActivity.RQ_PERM));
    }

    @JavascriptInterface
    public void openA11y() {
        a.runOnUiThread(() -> {
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            // Bei manchen Android-Versionen springt das direkt zum Eintrag der App
            String comp = new android.content.ComponentName(a, ShotService.class).flattenToString();
            Bundle1.put(i, comp);
            try { a.startActivity(i); } catch (ActivityNotFoundException ignored) {}
        });
    }

    /** Kleiner Helfer, um den Einstellungen das hervorzuhebende Element mitzugeben. */
    private static final class Bundle1 {
        static void put(Intent i, String comp) {
            android.os.Bundle b = new android.os.Bundle();
            b.putString(":settings:fragment_args_key", comp);
            i.putExtra(":settings:fragment_args_key", comp);
            i.putExtra(":settings:show_fragment_args", b);
        }
    }

    @JavascriptInterface
    public void openAppInfo() {
        a.runOnUiThread(() -> {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + a.getPackageName()));
            try { a.startActivity(i); } catch (ActivityNotFoundException ignored) {}
        });
    }

    @JavascriptInterface
    public void askBattery() {
        a.runOnUiThread(() -> {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + a.getPackageName()));
            try { a.startActivity(i); } catch (ActivityNotFoundException e) {
                try { a.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); } catch (ActivityNotFoundException ignored) {}
            }
        });
    }

    /** Prüft im Hintergrund, welche Themen per Sprache erkennbar sind; Antwort kommt als __native('topics', json). */
    @JavascriptInterface
    public void voiceTopics() {
        a.bg.execute(() -> {
            try {
                Model m = Asr.model(a);
                Asr.TopicSet ts = Asr.buildTopics(m, Store.readText(Store.stateFile(a)));
                a.js("window.__native&&__native('topics'," + Store.jsonStr(Asr.statusJson(ts)) + ")");
            } catch (IOException e) {
                a.js("window.__native&&__native('topics','')");
            }
        });
    }

    // ------------------------------------------------------------------ Aufnahme im Fenster

    /** @return "" wenn gestartet, sonst Grund: mic | busy | start */
    @JavascriptInterface
    public String recStart(String win, String title) {
        String err = RecService.start(a, win, title);
        if ("mic".equals(err)) askMic();
        return err == null ? "" : err;
    }

    @JavascriptInterface
    public void recStop(boolean discard) { RecService.stop(discard); }

    @JavascriptInterface
    public String recState() { return RecService.state(); }

    @JavascriptInterface
    public String recPending() { return RecService.pending(a); }

    @JavascriptInterface
    public void recAck(String id) { RecService.ack(a, id); }

    // ------------------------------------------------------------------ Claude & Mitschrift

    @JavascriptInterface
    public String aiStatus() { return Ai.status(a); }

    @JavascriptInterface
    public boolean aiSetKey(String key) { return Ai.setKey(a, key); }

    @JavascriptInterface
    public void aiClearKey() { Ai.clearKey(a); }

    @JavascriptInterface
    public void aiSetModel(String m) { Ai.setModel(a, m); }

    @JavascriptInterface
    public void aiSetDiveModel(String m) { Ai.setDiveModel(a, m); }

    @JavascriptInterface
    public void aiSetDeep(boolean d) { Ai.setDeep(a, d); }

    /** kind: test | bullets | dive | tr – Antworten kommen als __native('ai', json). */
    @JavascriptInterface
    public boolean aiStart(String kind, String id, String payload, String ctx) {
        if (!"test".equals(kind) && !"bullets".equals(kind) && !"dive".equals(kind) && !"tr".equals(kind)) return false;
        return Ai.start(a, kind, id, payload, ctx);
    }

    @JavascriptInterface
    public void aiCancel(String id) { Ai.cancel(id); }

    @JavascriptInterface
    public String aiRunning() { return Ai.running(); }

    @JavascriptInterface
    public String aiResults() { return Ai.results(a); }

    @JavascriptInterface
    public void aiAck(String id) { Ai.ack(a, id); }

    /** Text an eine andere App geben (z. B. an die Claude-App), sonst Auswahl anzeigen. */
    @JavascriptInterface
    public void shareText(String text, String preferPkg) {
        if (text == null || text.isEmpty()) return;
        a.runOnUiThread(() -> {
            Intent i = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text);
            if (preferPkg != null && preferPkg.matches("[a-z][a-z0-9_.]{2,100}")) {
                try {
                    a.startActivity(new Intent(i).setPackage(preferPkg));
                    return;
                } catch (ActivityNotFoundException ignored) {
                }
            }
            try { a.startActivity(Intent.createChooser(i, "Senden an …")); } catch (ActivityNotFoundException ignored) {}
        });
    }

    @JavascriptInterface
    public void copyText(String text) {
        if (text == null) return;
        a.runOnUiThread(() -> {
            android.content.ClipboardManager cm = a.getSystemService(android.content.ClipboardManager.class);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("Brain Dump", text));
        });
    }

    // ------------------------------------------------------------------ Sonstiges

    @JavascriptInterface
    public void exportBackup() { a.runOnUiThread(a::startExport); }

    @JavascriptInterface
    public void importBackup() { a.runOnUiThread(a::startImport); }

    @JavascriptInterface
    public void openUrl(String url) { openExternal(a, url); }

    static void openExternal(Context c, String url) {
        if (url == null || !url.matches("(?i)^https?://.+")) return;
        try {
            c.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException ignored) {
        }
    }

    @JavascriptInterface
    public void haptic() { VoiceService.vibrate(a); }
}
