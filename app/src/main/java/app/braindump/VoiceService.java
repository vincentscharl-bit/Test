package app.braindump;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.ToneGenerator;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Hört (offline) auf „Brain Dump …“, macht dann über die Bedienungshilfe einen
 * Screenshot und legt ihn im genannten Thema ab.
 */
public class VoiceService extends Service {

    static final String A_START = "app.braindump.START", A_STOP = "app.braindump.STOP",
        A_PAUSE = "app.braindump.PAUSE", A_RESUME = "app.braindump.RESUME", A_QUICK = "app.braindump.QUICK";

    static final String CH_LISTEN = "listen", CH_SHOT = "shot", CH_ASK = "ask", CH_INFO = "info";
    static final int NID_FG = 1, NID_ASK = 2, NID_INFO = 3;

    interface Events { void on(String type, String data); }
    static volatile Events events;
    static volatile VoiceService I;
    /** Für die Oberfläche: off | model | listening | paused | screen_off | await | error:<text> */
    static volatile String state = "off";

    private static final int RATE = 16000, CHUNK = 1600; // 100 ms

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private static final ExecutorService BG = Executors.newSingleThreadExecutor();
    private static volatile int lastFiledNid;
    private final Object lock = new Object();
    private Thread audio;
    private volatile boolean run, userPaused, screenOff, topicsDirty = true;
    private BroadcastReceiver screenRx;

    // ---- Zustand der Unterhaltung (nur im Audio-Thread benutzt)
    private static final int M_IDLE = 0, M_TOPIC = 1, M_NAME = 2;
    private int mode = M_IDLE;
    private long deadline, lastPre, lastFile;
    private boolean awaitHeard, fFeeding, fromButton;
    private String awaitHeardText = "";
    private Asr.TopicSet topics;
    private Map<String, Asr.Topic> phrases;
    private int maxLen = 1;
    private int sens = Detector.NORMAL;

    // ---- Screenshot zwischen „gehört“ und „abgelegt“
    private final Object shotLock = new Object();
    private ShotService.Shot pending;
    private long pendingAt;
    private boolean inFlight;
    private Request waiting;
    private volatile String lastErr;

    static final class Request {
        Asr.Topic topic; String newName; String heard = ""; boolean discard; boolean unsure;
    }

    // ================================================================= Steuerung von außen

    static boolean wanted(Context c) { return Store.prefs(c).getBoolean("want_listen", false); }

    static void start(Context c) {
        Store.prefs(c).edit().putBoolean("want_listen", true).apply();
        Intent i = new Intent(c, VoiceService.class).setAction(A_START);
        c.startForegroundService(i);
    }

    static void stop(Context c) {
        Store.prefs(c).edit().putBoolean("want_listen", false).apply();
        VoiceService s = I;
        if (s != null) s.shutdown();
        else c.stopService(new Intent(c, VoiceService.class));
        setState("off");
    }

    /** Während einer Aufnahme im Fenster gibt das Zuhören das Mikrofon frei. */
    static volatile boolean micHeld;

    static void holdMic(boolean hold) {
        if (micHeld == hold) return;
        micHeld = hold;
        VoiceService s = I;
        if (s != null) {
            synchronized (s.lock) { s.lock.notifyAll(); }
            s.main.post(s::refreshFg);
        }
    }

    static void topicsChanged() {
        VoiceService s = I;
        if (s != null) s.topicsDirty = true;
    }

    static void settingsChanged() {
        VoiceService s = I;
        if (s != null) {
            s.topicsDirty = true; // Recorder/Empfindlichkeit neu einlesen
            s.restartRecorder = true;
        }
    }

    private volatile boolean restartRecorder;

    /** Schwebender Knopf der Bedienungshilfe. */
    static void quickFromButton(Context c) {
        VoiceService s = I;
        if (s != null && s.run && !s.userPaused && !micHeld) { s.quick = true; return; }
        // Ohne Zuhören: sofort in den Eingang legen
        ShotService.capture((shot, err) -> {
            if (shot == null) { notifyError(c, err); return; }
            BG.execute(() -> fileNow(c, shot, null, null, "Knopf", false));
        });
    }

    private volatile boolean quick;

    static void setState(String s) {
        state = s;
        Events e = events;
        if (e != null) e.on("state", s);
    }

    // ================================================================= Lebenszyklus

    @Override
    public void onCreate() {
        super.onCreate();
        I = this;
        channels(this);
        screenRx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                boolean off = Intent.ACTION_SCREEN_OFF.equals(i.getAction());
                synchronized (lock) {
                    screenOff = off;
                    lock.notifyAll();
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(screenRx, f);
        PowerManager pm = getSystemService(PowerManager.class);
        screenOff = pm != null && !pm.isInteractive();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? A_START : String.valueOf(intent.getAction());
        if (A_STOP.equals(a)) { stop(this); return START_NOT_STICKY; }
        if (!goForeground()) return START_NOT_STICKY;
        if (A_PAUSE.equals(a)) setPaused(true);
        else if (A_RESUME.equals(a)) setPaused(false);
        else if (A_QUICK.equals(a)) quick = true;
        if (audio == null) {
            run = true;
            audio = new Thread(this::loop, "bd-audio");
            audio.start();
        }
        return START_STICKY;
    }

    private boolean goForeground() {
        try {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("mic");
            startForeground(NID_FG, fgNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            return true;
        } catch (RuntimeException e) {
            // z. B. Neustart durch das System aus dem Hintergrund: Android erlaubt das Mikrofon dann nicht
            notifyRestart(this);
            setState("off");
            stopSelf();
            return false;
        }
    }

    @Override
    public void onDestroy() {
        run = false;
        synchronized (lock) { lock.notifyAll(); }
        if (audio != null) {
            try { audio.join(1500); } catch (InterruptedException ignored) {}
        }
        audio = null;
        try { unregisterReceiver(screenRx); } catch (RuntimeException ignored) {}
        abandonFocus();
        synchronized (shotLock) {
            if (pending != null && pending.bmp != null) pending.bmp.recycle();
            pending = null;
        }
        io.shutdown();
        if (tone != null) { tone.release(); tone = null; }
        if (I == this) I = null;
        setState("off");
        nm(this).cancel(NID_ASK);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void shutdown() {
        run = false;
        synchronized (lock) { lock.notifyAll(); }
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    void setPaused(boolean p) {
        synchronized (lock) {
            userPaused = p;
            lock.notifyAll();
        }
        main.post(this::refreshFg);
    }

    boolean isPaused() { return userPaused; }

    // ================================================================= Audio-Schleife

    private void loop() {
        AudioRecord ar = null;
        AcousticEchoCanceler aec = null;
        Recognizer g = null, f = null;
        Ring ring = new Ring(RATE * 4);
        short[] buf = new short[CHUNK];
        boolean gate = false;
        long lastSpeech = 0, gateSince = 0;
        int tick = 0;
        float[] hist = new float[100];
        int hi = 0;
        try {
            setState("model");
            main.post(this::refreshFg);
            Model m = Asr.model(this);
            while (run) {
                if (userPaused || screenOff || micHeld) {
                    if (ar != null) { try { ar.stop(); } catch (RuntimeException ignored) {} ar.release(); ar = null; }
                    if (aec != null) { aec.release(); aec = null; }
                    if (g != null && gate) { g.getFinalResult(); gate = false; }
                    endAwait(true);
                    setState(micHeld ? "rec" : userPaused ? "paused" : "screen_off");
                    main.post(this::refreshFg);
                    synchronized (lock) {
                        while (run && (userPaused || screenOff || micHeld)) lock.wait(2000);
                    }
                    continue;
                }
                if (restartRecorder && ar != null) {
                    restartRecorder = false;
                    try { ar.stop(); } catch (RuntimeException ignored) {}
                    ar.release(); ar = null;
                    if (aec != null) { aec.release(); aec = null; }
                }
                Runnable task;
                while ((task = audioTasks.poll()) != null) task.run();
                if (topicsDirty && gate && SystemClock.elapsedRealtime() - gateSince > 15000) {
                    g.getFinalResult();
                    gate = false;
                }
                if (topicsDirty && !gate) {
                    topicsDirty = false;
                    sens = Store.prefs(this).getInt("sens", Detector.NORMAL);
                    topics = Asr.buildTopics(m, Store.readText(Store.stateFile(this)));
                    phrases = Asr.byPhrase(topics);
                    maxLen = 1;
                    for (Asr.Topic t : topics.topics) maxLen = Math.max(maxLen, t.words.length);
                    if (g != null) g.close();
                    g = new Recognizer(m, RATE, Asr.grammar(m, topics));
                    g.setWords(true);
                    Events e = events;
                    if (e != null) e.on("topics", Asr.statusJson(topics));
                }
                if (ar == null) {
                    boolean useAec = Store.prefs(this).getBoolean("aec", true);
                    ar = openRecorder(useAec);
                    if (ar == null) { setState("error:Mikrofon nicht verfügbar"); main.post(this::refreshFg); Thread.sleep(3000); continue; }
                    if (useAec && AcousticEchoCanceler.isAvailable()) {
                        try { aec = AcousticEchoCanceler.create(ar.getAudioSessionId()); if (aec != null) aec.setEnabled(true); } catch (RuntimeException ignored) {}
                    }
                    ar.startRecording();
                    setState(mode == M_IDLE ? "listening" : "await");
                    main.post(this::refreshFg);
                }
                int n = ar.read(buf, 0, CHUNK);
                if (n <= 0) {
                    if (n == AudioRecord.ERROR_DEAD_OBJECT) { ar.release(); ar = null; }
                    Thread.sleep(50);
                    continue;
                }
                ring.write(buf, n);
                long now = SystemClock.elapsedRealtime();

                // einfache Sprach-Erkennung per Lautstärke (spart Akku in Ruhe)
                double sum = 0;
                for (int i = 0; i < n; i++) sum += (double) buf[i] * buf[i];
                float rms = (float) Math.sqrt(sum / n);
                hist[hi = (hi + 1) % hist.length] = rms;
                float floor = Float.MAX_VALUE;
                for (float v : hist) if (v > 0 && v < floor) floor = v;
                boolean speech = rms > Math.max(floor * 2.5f, 90f);
                if (speech) lastSpeech = now;

                if (quick) { quick = false; fromButton = true; precapture(); startAwait(M_TOPIC, now); }
                checkTimeouts(now);

                if (mode == M_NAME) {
                    if (f == null) { f = new Recognizer(m, RATE); }
                    if (!fFeeding) { f.reset(); fFeeding = true; }
                    if (f.acceptWaveForm(buf, n)) {
                        String txt = Detector.text(Detector.parse(f.getResult()));
                        if (!txt.trim().isEmpty()) {
                            fFeeding = false;
                            onName(Detector.nameAfterThema(txt, true));
                        }
                    }
                    continue;
                }

                if (!gate) {
                    if (!speech) continue;
                    gate = true;
                    gateSince = now;
                    short[] pre = ring.last(RATE * 4 / 10 + n); // 0,4 s Vorlauf
                    g.acceptWaveForm(pre, pre.length - n);
                }
                if (fFeeding && f != null) f.acceptWaveForm(buf, n);
                if (g.acceptWaveForm(buf, n)) {
                    onFinal(g.getResult(), f);
                } else if ((++tick & 1) == 0) {
                    String p = Detector.partialText(g.getPartialResult());
                    if (p.contains("brain dump")) precapture();
                    if (p.contains("neues thema") && !fFeeding) {
                        if (f == null) f = new Recognizer(m, RATE);
                        f.reset();
                        short[] back = ring.last(RATE * 2);
                        f.acceptWaveForm(back, back.length);
                        fFeeding = true;
                    }
                }
                if (now - lastSpeech > 1500) {
                    onFinal(g.getFinalResult(), f);
                    gate = false;
                }
            }
        } catch (InterruptedException ignored) {
        } catch (Throwable e) {
            setState("error:" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            main.post(this::refreshFg);
        } finally {
            if (ar != null) { try { ar.stop(); } catch (RuntimeException ignored) {} ar.release(); }
            if (aec != null) aec.release();
            if (g != null) g.close();
            if (f != null) f.close();
        }
    }

    private AudioRecord openRecorder(boolean aec) {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) return null;
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int size = Math.max(min, RATE * 2); // 1 s Puffer
        int[] sources = aec
            ? new int[]{MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC}
            : new int[]{MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC};
        for (int src : sources) {
            try {
                AudioRecord r = new AudioRecord(src, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size);
                if (r.getState() == AudioRecord.STATE_INITIALIZED) return r;
                r.release();
            } catch (RuntimeException ignored) {
            }
        }
        return null;
    }

    // ================================================================= Auswertung

    private void onFinal(String json, Recognizer f) {
        java.util.List<Detector.W> ws = Detector.parse(json);
        String freeName = null;
        if (fFeeding && f != null && mode != M_NAME) {
            freeName = Detector.nameAfterThema(Detector.text(Detector.parse(f.getFinalResult())), false);
            fFeeding = false;
        }
        if (ws.isEmpty()) return;
        long now = SystemClock.elapsedRealtime();
        if (mode == M_IDLE) {
            Detector.Hit h = Detector.command(ws, phrases, maxLen, sens);
            if (h == null) return;
            if (now - lastFile < 2500) return; // doppelt gehört
            String fg = ShotService.foreground();
            if (getPackageName().equals(fg)) {
                // In der App selbst: nur Rückmeldung, kein Screenshot von der Mindmap
                Events e = events;
                if (e != null) e.on("heard", h.kind == Detector.TOPIC ? h.topic.title : h.kind == Detector.NEW ? "+neu" : "");
                dropPending();
                return;
            }
            if (h.kind == Detector.TOPIC) {
                lastFile = now;
                Request r = new Request();
                r.topic = h.topic; r.heard = h.heard;
                requestFile(r);
            } else if (h.kind == Detector.NEW) {
                if (freeName != null && !freeName.isEmpty()) {
                    lastFile = now;
                    Request r = new Request();
                    r.newName = freeName; r.heard = h.heard;
                    requestFile(r);
                } else {
                    precapture();
                    startAwait(M_NAME, now);
                }
            } else if (h.kind == Detector.WAKE) {
                precapture();
                startAwait(M_TOPIC, now);
            }
            return;
        }
        if (mode == M_TOPIC) {
            awaitHeard = true;
            awaitHeardText = Detector.text(ws);
            Detector.Hit h = Detector.answer(ws, phrases, maxLen, sens);
            if (h == null) return;
            if (h.kind == Detector.CANCEL) {
                endAwait(false);
                dropPending();
                info(this, "Abgebrochen", "Kein Screenshot abgelegt.");
            } else if (h.kind == Detector.TOPIC) {
                Request r = new Request();
                r.topic = h.topic; r.heard = h.heard;
                endAwait(false);
                lastFile = now;
                requestFile(r);
            } else if (h.kind == Detector.NEW) {
                if (freeName != null && !freeName.isEmpty()) {
                    Request r = new Request();
                    r.newName = freeName; r.heard = h.heard;
                    endAwait(false);
                    lastFile = now;
                    requestFile(r);
                } else {
                    startAwait(M_NAME, now);
                }
            }
        }
    }

    private void onName(String name) {
        Request r = new Request();
        if (name == null || name.trim().isEmpty()) r.unsure = true; else r.newName = name.trim();
        r.heard = name == null ? "" : name;
        endAwait(false);
        lastFile = SystemClock.elapsedRealtime();
        requestFile(r);
    }

    private void checkTimeouts(long now) {
        if (mode != M_IDLE && now > deadline) {
            int was = mode;
            boolean heard = awaitHeard;
            endAwait(false);
            if (was == M_NAME || heard) {
                // es wurde etwas gesagt, aber kein Thema erkannt → Eingang
                Request r = new Request();
                r.unsure = true;
                r.heard = awaitHeardText;
                lastFile = now;
                requestFile(r);
            } else {
                dropPending(); // wahrscheinlich Fehlalarm: nichts ablegen
                info(this, "Kein Thema gehört", "Der Screenshot wurde verworfen. Sag z. B. „Brain Dump, Uni“.");
            }
        }
        if (mode == M_IDLE) {
            synchronized (shotLock) {
                if (pending != null && waiting == null && now - pendingAt > 15000) {
                    if (pending.bmp != null) pending.bmp.recycle();
                    pending = null;
                }
            }
        }
    }

    private AudioFocusRequest focus;

    private void startAwait(int m, long now) {
        boolean first = mode == M_IDLE;
        mode = m;
        deadline = now + (m == M_NAME ? 7000 : 6000);
        awaitHeard = false;
        awaitHeardText = "";
        fFeeding = false;
        setState("await");
        if (first && Store.prefs(this).getBoolean("pause_video", true)) {
            AudioManager am = getSystemService(AudioManager.class);
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener(fc -> { }, main).build();
            try { am.requestAudioFocus(focus); } catch (RuntimeException ignored) {}
        }
        beep();
        vibrate(this); // falls das Handy lautlos ist
        // Rückfrage erst zeigen, wenn der Screenshot sicher gemacht ist
        final int mm = m;
        runIo(() -> {
            long until = SystemClock.elapsedRealtime() + 2500;
            while (SystemClock.elapsedRealtime() < until) {
                synchronized (shotLock) { if (!inFlight) break; }
                try { Thread.sleep(60); } catch (InterruptedException e) { return; }
            }
            main.post(() -> { if (mode != M_IDLE) showAsk(mm); });
        });
    }

    private void endAwait(boolean silent) {
        if (mode == M_IDLE && focus == null) return;
        mode = M_IDLE;
        fFeeding = false;
        fromButton = false;
        abandonFocus();
        nm(this).cancel(NID_ASK);
        if (run && !userPaused && !screenOff) setState("listening");
    }

    private void abandonFocus() {
        if (focus != null) {
            try { getSystemService(AudioManager.class).abandonAudioFocusRequest(focus); } catch (RuntimeException ignored) {}
            focus = null;
        }
    }

    // ================================================================= Screenshot & Ablage

    private void precapture() {
        long now = SystemClock.elapsedRealtime();
        synchronized (shotLock) {
            if (inFlight) return;
            if (pending != null && now - pendingAt < 4000) return;
            if (now - lastPre < 1200) return;
            inFlight = true;
            lastPre = now;
        }
        nm(this).cancel(NID_INFO);
        if (lastFiledNid != 0) nm(this).cancel(lastFiledNid);
        ShotService.capture((shot, err) -> {
            Request r;
            synchronized (shotLock) {
                inFlight = false;
                if (shot != null) {
                    if (pending != null && pending.bmp != null) pending.bmp.recycle();
                    pending = shot;
                    pendingAt = SystemClock.elapsedRealtime();
                }
                lastErr = err;
                r = waiting;
                waiting = null;
            }
            if (r != null) runIo(() -> complete(r));
        });
    }

    private void requestFile(Request r) {
        boolean start = false;
        synchronized (shotLock) {
            if (inFlight) { waiting = r; return; }
            if (pending != null && SystemClock.elapsedRealtime() - pendingAt < 12000) {
                runIo(() -> complete(r));
                return;
            }
            waiting = r;
            start = true;
        }
        if (start) {
            synchronized (shotLock) { lastPre = 0; }
            precapture();
        }
    }

    private void dropPending() {
        synchronized (shotLock) {
            if (pending != null && pending.bmp != null) pending.bmp.recycle();
            pending = null;
            waiting = null;
        }
    }

    private void complete(Request r) {
        ShotService.Shot s;
        synchronized (shotLock) { s = pending; pending = null; }
        if (s == null) { notifyError(this, lastErr); return; }
        if (r.discard) { s.bmp.recycle(); return; }
        fileNow(this, s, r.topic, r.newName, r.heard, r.unsure);
    }

    /** Legt den Screenshot in den Eingangskorb und meldet es. Läuft im Hintergrund-Thread. */
    static void fileNow(Context c, ShotService.Shot s, Asr.Topic topic, String newName, String heard, boolean unsure) {
        try {
            JSONObject m = new JSONObject();
            m.put("kind", "voice");
            m.put("ts", s.t);
            if (topic != null && topic.id != null) m.put("topicId", topic.id);
            String label = topic != null ? topic.title : (newName != null && !newName.isEmpty() ? newName : "Eingang");
            m.put("topic", topic != null ? topic.title : "");
            if (newName != null && !newName.isEmpty()) m.put("newTopic", newName);
            if (heard != null) m.put("heard", heard);
            if (unsure) m.put("unsure", true);
            m.put("app", s.app);
            m.put("pkg", s.pkg);
            if (!s.url.isEmpty()) m.put("url", s.url);
            if (!s.title.isEmpty()) m.put("title", s.title);
            Bitmap thumb = Inbox.fit(s.bmp, 640);
            if (thumb == s.bmp) thumb = s.bmp.copy(Bitmap.Config.ARGB_8888, false);
            String id = Inbox.addShot(c, s.bmp, m);
            s.bmp.recycle();
            notifyFiled(c, id, label, newName != null && !newName.isEmpty(), unsure, s.app, thumb);
            vibrate(c);
        } catch (Exception e) {
            if (s.bmp != null) s.bmp.recycle();
            info(c, "Screenshot konnte nicht gespeichert werden", String.valueOf(e.getMessage()));
        }
    }

    // ================================================================= Rückmeldung

    private ToneGenerator tone;

    private void beep() {
        try {
            if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 55);
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 120);
        } catch (RuntimeException ignored) {
        }
    }

    static void vibrate(Context c) {
        try {
            Vibrator v = Build.VERSION.SDK_INT >= 31
                ? c.getSystemService(VibratorManager.class).getDefaultVibrator()
                : c.getSystemService(Vibrator.class);
            if (v != null && v.hasVibrator()) v.vibrate(VibrationEffect.createOneShot(35, VibrationEffect.DEFAULT_AMPLITUDE));
        } catch (RuntimeException ignored) {
        }
    }

    static NotificationManager nm(Context c) { return c.getSystemService(NotificationManager.class); }

    static void channels(Context c) {
        NotificationManager n = nm(c);
        NotificationChannel l = new NotificationChannel(CH_LISTEN, "Zuhören", NotificationManager.IMPORTANCE_LOW);
        l.setDescription("Zeigt an, dass Brain Dump auf deinen Sprachbefehl hört.");
        l.setShowBadge(false);
        NotificationChannel s = new NotificationChannel(CH_SHOT, "Abgelegte Screenshots", NotificationManager.IMPORTANCE_HIGH);
        s.setDescription("Kurze Bestätigung mit „Rückgängig“.");
        s.setSound(null, null);
        s.enableVibration(false);
        NotificationChannel a = new NotificationChannel(CH_ASK, "Rückfrage: Welches Thema?", NotificationManager.IMPORTANCE_HIGH);
        a.setSound(null, null);
        a.enableVibration(false);
        NotificationChannel i = new NotificationChannel(CH_INFO, "Hinweise", NotificationManager.IMPORTANCE_DEFAULT);
        i.setSound(null, null);
        n.createNotificationChannel(l);
        n.createNotificationChannel(s);
        n.createNotificationChannel(a);
        n.createNotificationChannel(i);
    }

    static PendingIntent openApp(Context c, String extraKey, String extraVal, int req) {
        Intent i = new Intent(c, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (extraKey != null) i.putExtra(extraKey, extraVal);
        return PendingIntent.getActivity(c, req, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static PendingIntent rx(Context c, String action, String id, int req) {
        Intent i = new Intent(c, Receiver.class).setAction(action);
        if (id != null) i.putExtra("id", id);
        return PendingIntent.getBroadcast(c, req, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification fgNotification() {
        String st = state, text;
        if (micHeld) text = "Pause, solange du im Fenster aufnimmst.";
        else if (userPaused) text = "Pausiert – tippe auf „Weiter“, um wieder zuzuhören.";
        else if (st.equals("model")) text = "Sprachmodell wird vorbereitet … (beim ersten Start ca. 20 s)";
        else if (st.startsWith("error:")) text = "Problem: " + st.substring(6);
        else if (!ShotService.enabled(this)) text = "Screenshot-Dienst ist aus – tippe hier und schalte ihn ein.";
        else text = "Sag „Brain Dump, Uni“ – oder nur „Brain Dump“ und dann das Thema.";
        Notification.Builder b = new Notification.Builder(this, CH_LISTEN)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(userPaused || micHeld ? "Brain Dump: Pause" : "Brain Dump hört zu")
            .setContentText(text)
            .setStyle(new Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(openApp(this, "setup", "1", 10));
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        b.addAction(new Notification.Action.Builder(null, userPaused ? "Weiter" : "Pause", rx(this, userPaused ? Receiver.RESUME : Receiver.PAUSE, null, 11)).build());
        b.addAction(new Notification.Action.Builder(null, "Beenden", rx(this, Receiver.STOP, null, 12)).build());
        return b.build();
    }

    private void refreshFg() {
        if (!run) return;
        try { nm(this).notify(NID_FG, fgNotification()); } catch (RuntimeException ignored) {}
    }

    private void showAsk(int m) {
        String title = m == M_NAME ? "Wie soll das neue Thema heißen?" : "Welches Thema?";
        String text = m == M_NAME ? "Sag jetzt den Namen." : "Sag z. B. „Uni“ – oder „Eingang“, „Abbrechen“.";
        Notification.Builder b = new Notification.Builder(this, CH_ASK)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setTimeoutAfter(m == M_NAME ? 7500 : 6500)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_STATUS);
        b.addAction(new Notification.Action.Builder(null, "In den Eingang", rx(this, Receiver.ASK_INBOX, null, 20)).build());
        b.addAction(new Notification.Action.Builder(null, "Abbrechen", rx(this, Receiver.ASK_CANCEL, null, 21)).build());
        try { nm(this).notify(NID_ASK, b.build()); } catch (RuntimeException ignored) {}
    }

    /** Wird vom Receiver aufgerufen (Knöpfe der Rückfrage). */
    void askButton(boolean inbox) {
        postToAudio(() -> {
            if (mode == M_IDLE) return;
            endAwait(false);
            if (inbox) {
                Request r = new Request();
                r.heard = "Knopf";
                lastFile = SystemClock.elapsedRealtime();
                requestFile(r);
            } else dropPending();
        });
    }

    private final java.util.concurrent.ConcurrentLinkedQueue<Runnable> audioTasks = new java.util.concurrent.ConcurrentLinkedQueue<>();

    private void postToAudio(Runnable r) {
        audioTasks.add(r);
    }

    /** Hintergrundarbeit; nach dem Beenden des Dienstes still verwerfen statt abzustürzen. */
    private void runIo(Runnable r) {
        try { io.execute(r); } catch (RuntimeException ignored) {}
    }

    static void notifyFiled(Context c, String id, String label, boolean isNew, boolean unsure, String app, Bitmap thumb) {
        int nid = 1000 + (id.hashCode() & 0xffff);
        lastFiledNid = nid;
        String title = unsure ? "Thema nicht verstanden → Eingang" : (isNew ? "Neues Thema „" + label + "“" : "In „" + label + "“ abgelegt");
        String text = (app == null || app.isEmpty() ? "Screenshot" : "Screenshot aus " + app) + " · tippe zum Ansehen";
        Notification.Builder b = new Notification.Builder(c, CH_SHOT)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setTimeoutAfter(30000)
            .setContentIntent(openApp(c, "show", id, nid))
            .addAction(new Notification.Action.Builder(null, "Rückgängig", rx(c, Receiver.UNDO, id, nid)).build());
        if (thumb != null) {
            b.setLargeIcon(thumb).setStyle(new Notification.BigPictureStyle().bigPicture(thumb).bigLargeIcon((android.graphics.drawable.Icon) null));
        }
        try { nm(c).notify(nid, b.build()); } catch (RuntimeException ignored) {}
    }

    static void notifyError(Context c, String err) {
        if ("off".equals(err)) {
            Notification n = new Notification.Builder(c, CH_INFO)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle("Screenshot-Dienst ist aus")
                .setContentText("Tippe hier und schalte „Brain Dump Screenshots“ in den Bedienungshilfen ein.")
                .setStyle(new Notification.BigTextStyle().bigText("Tippe hier und schalte „Brain Dump Screenshots“ in den Bedienungshilfen ein."))
                .setAutoCancel(true)
                .setContentIntent(openApp(c, "setup", "1", 30))
                .build();
            try { nm(c).notify(NID_INFO, n); } catch (RuntimeException ignored) {}
        } else if ("secure".equals(err)) {
            info(c, "Diese App erlaubt keine Screenshots", "Geschützte Inhalte (z. B. Banking, manche Videos) lassen sich nicht aufnehmen.");
        } else {
            info(c, "Screenshot hat nicht geklappt", "Bitte versuch es gleich noch einmal.");
        }
    }

    static void info(Context c, String title, String text) {
        Notification n = new Notification.Builder(c, CH_INFO)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(new Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setTimeoutAfter(8000)
            .build();
        try { nm(c).notify(NID_INFO, n); } catch (RuntimeException ignored) {}
    }

    static void notifyRestart(Context c) {
        channels(c);
        Intent i = new Intent(c, StartActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(c, 40, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(c, CH_INFO)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Brain Dump hört gerade nicht zu")
            .setContentText("Tippe hier, um das Zuhören wieder zu starten.")
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build();
        try { nm(c).notify(NID_INFO, n); } catch (RuntimeException ignored) {}
    }

    // ================================================================= Ringpuffer

    static final class Ring {
        final short[] d;
        int pos;
        boolean full;
        Ring(int n) { d = new short[n]; }
        void write(short[] b, int n) {
            for (int i = 0; i < n; i++) {
                d[pos++] = b[i];
                if (pos == d.length) { pos = 0; full = true; }
            }
        }
        short[] last(int n) {
            int have = full ? d.length : pos;
            n = Math.min(n, have);
            short[] out = new short[n];
            int start = pos - n;
            if (start < 0) start += d.length;
            for (int i = 0; i < n; i++) out[i] = d[(start + i) % d.length];
            return out;
        }
    }
}
