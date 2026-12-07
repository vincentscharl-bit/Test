package app.braindump;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.vosk.Model;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Nimmt für ein Fenster Audio auf: als AAC-Datei und gleichzeitig offline mitgeschrieben (Vosk).
 * Läuft als Vordergrunddienst, damit die Aufnahme auch bei ausgeschaltetem Bildschirm weitergeht.
 * Während der Aufnahme pausiert das Zuhören auf „Brain Dump …“.
 */
public class RecService extends Service {

    static final String A_START = "app.braindump.REC_START";
    static final String CH_REC = "rec";
    static final int NID = 5;
    private static final int RATE = Transcriber.RATE, CHUNK = 1600; // 100 ms
    private static final long MAX_SAMPLES = RATE * 60L * 60 * 3;    // höchstens 3 Stunden

    interface Events { void on(String json); }
    static volatile Events events;
    static volatile RecService I;

    // ---- Zustand für die Oberfläche
    private volatile String id, win, title;
    private volatile long t0;
    private volatile float level;
    private volatile String partial = "", text = "";
    private volatile String phase = "off"; // off | rec | finishing
    private volatile boolean asrReady;

    private volatile boolean run, cancelled, failed;
    private volatile int startIdRec;
    private Thread audioT, asrT;
    private final LinkedBlockingQueue<short[]> q = new LinkedBlockingQueue<>();
    private static final short[] EOS = new short[0];
    private volatile String fileExt;
    private volatile boolean fileOk;
    private volatile long samples;

    // ================================================================= Steuerung

    /** Startet eine Aufnahme für das Fenster. @return Fehlertext oder null */
    static String start(Context c, String win, String title) {
        if (c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return "mic";
        RecService s = I;
        if (s != null && !"off".equals(s.phase)) return "busy";
        Intent i = new Intent(c, RecService.class).setAction(A_START)
            .putExtra("win", win == null ? "" : win).putExtra("title", title == null ? "" : title);
        try {
            c.startForegroundService(i);
            return null;
        } catch (RuntimeException e) {
            return "start";
        }
    }

    static void stop(boolean discard) {
        RecService s = I;
        if (s != null) s.finish(discard);
    }

    static String state() {
        JSONObject o = new JSONObject();
        RecService s = I;
        try {
            if (s == null || "off".equals(s.phase)) {
                o.put("phase", "off");
            } else {
                o.put("phase", s.phase).put("id", s.id).put("win", s.win)
                    .put("sec", (SystemClock.elapsedRealtime() - s.t0) / 1000.0)
                    .put("level", s.level).put("text", s.text).put("partial", s.partial).put("asr", s.asrReady);
            }
        } catch (JSONException ignored) {
        }
        return o.toString();
    }

    // ================================================================= Lebenszyklus

    @Override
    public void onCreate() {
        super.onCreate();
        I = this;
        NotificationChannel ch = new NotificationChannel(CH_REC, "Aufnahme", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Zeigt an, dass Brain Dump gerade eine Audionotiz aufnimmt.");
        ch.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !A_START.equals(intent.getAction()) || !"off".equals(phase)) {
            // Jeder Start als Vordergrunddienst verlangt startForeground – auch wenn schon aufgenommen wird
            try { startForeground(NID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE); } catch (RuntimeException ignored) {}
            if ("off".equals(phase)) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); }
            return START_NOT_STICKY;
        }
        startIdRec = startId;
        win = intent.getStringExtra("win");
        title = intent.getStringExtra("title");
        id = Store.newId();
        t0 = SystemClock.elapsedRealtime();
        try {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) throw new SecurityException("mic");
            startForeground(NID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } catch (RuntimeException e) {
            emit("error", "Die Aufnahme konnte nicht starten.");
            stopSelf();
            return START_NOT_STICKY;
        }
        phase = "rec";
        partial = "";
        text = "";
        level = 0;
        samples = 0;
        cancelled = false;
        failed = false;
        fileOk = false;
        fileExt = null;
        run = true;
        q.clear();
        VoiceService.holdMic(true);
        cleanRecDir();
        audioT = new Thread(this::audioLoop, "bd-rec");
        asrT = new Thread(this::asrLoop, "bd-rec-asr");
        audioT.start();
        asrT.start();
        emit("start", null);
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        run = false;
        if (I == this) I = null;
        VoiceService.holdMic(false);
        super.onDestroy();
    }

    private Notification notification() {
        String t = title == null || title.trim().isEmpty() ? "dein Fenster" : "„" + title.trim() + "“";
        Notification.Builder b = new Notification.Builder(this, CH_REC)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Aufnahme läuft")
            .setContentText("Für " + t + " – wird offline mitgeschrieben.")
            .setOngoing(true)
            .setUsesChronometer(true)
            .setWhen(System.currentTimeMillis() - (SystemClock.elapsedRealtime() - t0))
            .setShowWhen(true)
            .setContentIntent(VoiceService.openApp(this, "show", "w:" + win, 20));
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        b.addAction(new Notification.Action.Builder(null, "Stopp & speichern", VoiceService.rx(this, Receiver.REC_STOP, null, 21)).build());
        b.addAction(new Notification.Action.Builder(null, "Verwerfen", VoiceService.rx(this, Receiver.REC_DISCARD, null, 22)).build());
        return b.build();
    }

    // ================================================================= Aufnahme

    private AudioRecord openRecorder() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return null;
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int size = Math.max(min, RATE * 4); // 2 s Puffer
        for (int src : new int[]{MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_RECOGNITION}) {
            try {
                AudioRecord r = new AudioRecord(src, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size);
                if (r.getState() == AudioRecord.STATE_INITIALIZED) return r;
                r.release();
            } catch (RuntimeException ignored) {
            }
        }
        return null;
    }

    private File recDir() { return Store.dir(this, "rec"); }

    /** Reste abgebrochener Aufnahmen (z. B. nach einem Absturz) entfernen. */
    private void cleanRecDir() {
        File[] fs = recDir().listFiles();
        if (fs != null) for (File f : fs) if (f.getName().endsWith(".m4a") || f.getName().endsWith(".wav")) f.delete();
    }

    private void audioLoop() {
        AudioRecord ar = null;
        AacWriter w = null;
        short[] buf = new short[CHUNK];
        long lastEmit = 0;
        try {
            // Ein laufendes Zuhören gibt das Mikrofon gleich frei
            for (int i = 0; i < 20 && ar == null && run; i++) {
                ar = openRecorder();
                if (ar == null) Thread.sleep(100);
            }
            if (ar == null) { failed = true; emit("error", "Das Mikrofon ist gerade nicht verfügbar."); return; }
            w = AacWriter.open(new File(recDir(), id), RATE);
            if (w == null) { failed = true; emit("error", "Die Aufnahme konnte nicht gespeichert werden."); return; }
            fileExt = w.ext();
            ar.startRecording();
            while (run) {
                int n = ar.read(buf, 0, CHUNK);
                if (n <= 0) {
                    if (n == AudioRecord.ERROR_DEAD_OBJECT) { emit("error", "Das Mikrofon wurde getrennt."); break; }
                    Thread.sleep(20);
                    continue;
                }
                w.write(buf, n);
                q.offer(Arrays.copyOf(buf, n));
                samples += n;
                double sum = 0;
                for (int i = 0; i < n; i++) sum += (double) buf[i] * buf[i];
                level = (float) Math.min(1, Math.sqrt(sum / n) / 6000);
                long now = SystemClock.elapsedRealtime();
                if (now - lastEmit > 250) { lastEmit = now; emit("level", null); }
                if (samples >= MAX_SAMPLES) break; // Höchstdauer erreicht: speichern
            }
        } catch (Exception e) {
            emit("error", "Aufnahme unterbrochen: " + e.getMessage());
        } finally {
            if (ar != null) {
                try { ar.stop(); } catch (RuntimeException ignored) {}
                ar.release();
            }
            fileOk = w != null && w.finish();
            q.offer(EOS);
            // Nicht über finish() beendet (Fehler, Höchstdauer): abschließen, das Aufgenommene bleibt erhalten
            if (run) {
                boolean discard = failed;
                main(() -> finish(discard));
            }
        }
    }

    private void asrLoop() {
        Transcriber.Live live = null;
        long lastPartial = 0;
        try {
            Model m = Asr.model(this); // beim ersten Mal wird das Sprachmodell ausgepackt (ca. 20 s)
            live = new Transcriber.Live(m);
            asrReady = true;
            emit("asr", null);
            while (true) {
                short[] b = q.poll(500, TimeUnit.MILLISECONDS);
                if (b == null) { if (!run && audioT != null && !audioT.isAlive() && q.isEmpty()) break; continue; }
                if (b == EOS) break;
                if (cancelled) continue;
                if (live.feed(b, b.length)) {
                    text = live.out.toString();
                    partial = "";
                    emit("text", null);
                } else {
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastPartial > 600) {
                        lastPartial = now;
                        String p = live.partial();
                        if (!p.equals(partial)) { partial = p; emit("text", null); }
                    }
                }
            }
            text = live.finish();
            partial = "";
        } catch (Exception e) {
            // Ohne Sprachmodell gibt es nur die Aufnahme, keine Mitschrift
            while (true) {
                try {
                    short[] b = q.poll(500, TimeUnit.MILLISECONDS);
                    if (b == EOS || (b == null && !run && audioT != null && !audioT.isAlive())) break;
                } catch (InterruptedException ie) {
                    break;
                }
            }
        } finally {
            if (live != null) live.close();
        }
    }

    /** Beendet die Aufnahme; das Abschließen läuft im Hintergrund. */
    synchronized void finish(boolean discard) {
        if (!"rec".equals(phase)) return;
        phase = "finishing";
        cancelled = discard;
        run = false;
        if (!failed) emit("finishing", null);
        final int sid = startIdRec;
        new Thread(() -> {
            try {
                if (audioT != null) audioT.join(5000);
                if (asrT != null) asrT.join(discard ? 3000 : 120000);
            } catch (InterruptedException ignored) {
            }
            File f = new File(recDir(), id + "." + (fileExt == null ? "m4a" : fileExt));
            String ev, msg = null;
            JSONObject done = null;
            if (discard || !fileOk || !f.isFile()) {
                f.delete();
                if (failed) ev = "off"; // Fehler wurde schon gemeldet
                else if (discard) ev = "discarded";
                else { ev = "error"; msg = "Die Aufnahme war zu kurz oder konnte nicht gespeichert werden."; }
            } else {
                ev = "error";
                msg = "Die Aufnahme konnte nicht gespeichert werden.";
                String name = "m" + id + "." + fileExt;
                File dst = new File(Store.dir(this, "media"), name);
                if (f.renameTo(dst)) {
                    try {
                        done = new JSONObject()
                            .put("id", id).put("win", win).put("ref", "m:" + name)
                            .put("dur", Math.round(samples * 10.0 / RATE) / 10.0)
                            .put("tr", text == null ? "" : text)
                            .put("name", "Aufnahme " + new SimpleDateFormat("d.M. HH:mm", Locale.GERMANY).format(new Date()))
                            .put("at", System.currentTimeMillis());
                        Store.writeText(new File(Store.dir(this, "recs"), id + ".json"), done.toString());
                    } catch (Exception e) {
                        done = null;
                        dst.delete();
                    }
                }
            }
            VoiceService.holdMic(false);
            phase = "off";
            Events e = events;
            if (done != null) {
                if (e != null) {
                    try { e.on(new JSONObject().put("type", "done").put("rec", done).toString()); } catch (JSONException ignored) {}
                }
            } else {
                emit(ev, msg);
            }
            main(() -> {
                // Inzwischen eine neue Aufnahme gestartet? Dann weiterlaufen lassen.
                if (!"off".equals(phase)) return;
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf(sid);
            });
        }, "bd-rec-finish").start();
    }

    private final android.os.Handler mainH = new android.os.Handler(android.os.Looper.getMainLooper());

    private void main(Runnable r) { mainH.post(r); }

    private void emit(String type, String msg) {
        Events e = events;
        if (e == null) return;
        try {
            JSONObject o;
            if ("level".equals(type)) {
                // häufig: nur das Nötigste (ohne Text)
                o = new JSONObject().put("phase", phase).put("id", id)
                    .put("sec", (SystemClock.elapsedRealtime() - t0) / 1000.0).put("level", level);
            } else {
                o = new JSONObject(state());
            }
            o.put("type", type);
            if (msg != null) o.put("message", msg);
            e.on(o.toString());
        } catch (JSONException ignored) {
        }
    }

    // ================================================================= Fertige Aufnahmen

    /** Fertige Aufnahmen, die die Oberfläche noch nicht ins Fenster übernommen hat. */
    static String pending(Context c) {
        JSONArray a = new JSONArray();
        File[] fs = Store.dir(c, "recs").listFiles();
        if (fs != null) for (File f : fs) {
            if (!f.getName().endsWith(".json")) continue;
            try {
                a.put(new JSONObject(String.valueOf(Store.readText(f))));
            } catch (JSONException e) {
                f.delete();
            }
        }
        return a.toString();
    }

    static void ack(Context c, String id) {
        if (Store.safeName(id)) new File(Store.dir(c, "recs"), id + ".json").delete();
    }
}
