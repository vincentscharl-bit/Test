package app.braindump;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Aufträge im Hintergrund: Stichpunkte, Deep Dive (beide über Claude) und Transkription von Audio.
 * Ergebnisse landen zusätzlich in Dateien, damit nichts verloren geht, wenn die Oberfläche gerade nicht läuft.
 */
final class Ai {
    private Ai() {}

    interface Events { void on(String json); }
    static volatile Events events;

    private static final ExecutorService EX = Executors.newFixedThreadPool(3);
    private static final Map<String, Job> RUNNING = new ConcurrentHashMap<>();

    static final class Job {
        final String id, kind;
        final JSONObject ctx;
        volatile String step = "", detail = "";
        volatile Claude claude;
        final AtomicBoolean cancel = new AtomicBoolean();
        Job(String id, String kind, JSONObject ctx) { this.id = id; this.kind = kind; this.ctx = ctx; }
    }

    // ================================================================= Schlüssel & Einstellungen

    private static final String ALIAS = "bd_claude_key";

    private static SecretKey secret() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) return ((KeyStore.SecretKeyEntry) ks.getEntry(ALIAS, null)).getSecretKey();
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build());
        return kg.generateKey();
    }

    /** Speichert den API-Schlüssel verschlüsselt (Android-Schlüsselspeicher). */
    static boolean setKey(Context c, String key) {
        String k = key == null ? "" : key.trim();
        if (!k.matches("sk-ant-[A-Za-z0-9_\\-]{20,300}")) return false;
        try {
            Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
            ci.init(Cipher.ENCRYPT_MODE, secret());
            byte[] ct = ci.doFinal(k.getBytes(StandardCharsets.UTF_8));
            Store.prefs(c).edit()
                .putString("ai_ct", Base64.encodeToString(ct, Base64.NO_WRAP))
                .putString("ai_iv", Base64.encodeToString(ci.getIV(), Base64.NO_WRAP))
                .putString("ai_hint", k.substring(k.length() - 4))
                .apply();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static void clearKey(Context c) {
        Store.prefs(c).edit().remove("ai_ct").remove("ai_iv").remove("ai_hint").apply();
    }

    private static String key(Context c) {
        SharedPreferences p = Store.prefs(c);
        String ct = p.getString("ai_ct", null), iv = p.getString("ai_iv", null);
        if (ct == null || iv == null) return null;
        try {
            Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
            ci.init(Cipher.DECRYPT_MODE, secret(), new GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)));
            return new String(ci.doFinal(Base64.decode(ct, Base64.NO_WRAP)), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null; // z. B. Schlüsselspeicher zurückgesetzt: dann neu eingeben
        }
    }

    static String model(Context c) {
        String m = Store.prefs(c).getString("ai_model", Claude.DEFAULT_MODEL);
        return Claude.knownModel(m) ? m : Claude.DEFAULT_MODEL;
    }

    static void setModel(Context c, String m) {
        if (Claude.knownModel(m)) Store.prefs(c).edit().putString("ai_model", m).apply();
    }

    /** Eigenes Modell für den Deep Dive (ab Werk Haiku), unabhängig von dem für die Stichpunkte. */
    static String diveModel(Context c) {
        String m = Store.prefs(c).getString("ai_dive_model", Claude.DIVE_DEFAULT_MODEL);
        return Claude.knownModel(m) ? m : Claude.DIVE_DEFAULT_MODEL;
    }

    static void setDiveModel(Context c, String m) {
        if (Claude.knownModel(m)) Store.prefs(c).edit().putString("ai_dive_model", m).apply();
    }

    static boolean deep(Context c) { return Store.prefs(c).getBoolean("ai_deep", true); }

    static void setDeep(Context c, boolean d) { Store.prefs(c).edit().putBoolean("ai_deep", d).apply(); }

    static String status(Context c) {
        JSONObject o = new JSONObject();
        try {
            boolean has = Store.prefs(c).getString("ai_ct", null) != null;
            o.put("key", has);
            o.put("hint", has ? Store.prefs(c).getString("ai_hint", "") : "");
            o.put("model", model(c));
            o.put("diveModel", diveModel(c));
            o.put("deep", deep(c));
        } catch (JSONException ignored) {
        }
        return o.toString();
    }

    // ================================================================= Aufträge

    private static File dir(Context c) { return Store.dir(c, "jobs"); }

    /**
     * Startet einen Auftrag. kind: test | bullets | dive | tr.
     * payload: Eingaben, ctx: wird unverändert mit dem Ergebnis zurückgegeben.
     */
    static boolean start(Context c0, String kind, String id, String payload, String ctx) {
        final Context c = c0.getApplicationContext();
        if (!Store.safeName(id) || RUNNING.containsKey(id)) return false;
        JSONObject in, cx;
        try {
            in = new JSONObject(payload == null || payload.isEmpty() ? "{}" : payload);
            cx = new JSONObject(ctx == null || ctx.isEmpty() ? "{}" : ctx);
        } catch (JSONException e) {
            return false;
        }
        Job j = new Job(id, kind, cx);
        RUNNING.put(id, j);
        try {
            JSONObject run = new JSONObject().put("id", id).put("kind", kind).put("ctx", cx).put("at", System.currentTimeMillis());
            Store.writeText(new File(dir(c), id + ".run"), run.toString());
        } catch (Exception ignored) {
        }
        EX.execute(() -> run(c, j, in));
        return true;
    }

    static void cancel(String id) {
        Job j = RUNNING.get(id);
        if (j == null) return;
        j.cancel.set(true);
        Claude cl = j.claude;
        if (cl != null) cl.cancel();
    }

    private static void run(Context c, Job j, JSONObject in) {
        JSONObject res = new JSONObject();
        try {
            res.put("id", j.id).put("kind", j.kind).put("ctx", j.ctx);
            JSONObject out;
            if ("tr".equals(j.kind)) {
                out = new JSONObject().put("text", Transcriber.file(c, in.optString("ref", ""), (p) -> progress(j, "tr", String.valueOf(p)), j.cancel));
            } else {
                String key = key(c);
                if (key == null) throw new Claude.Failure("nokey", "Kein API-Schlüssel eingerichtet. Trag ihn unter Einstellungen → Claude ein.");
                String m = in.optString("model", "");
                if (!Claude.knownModel(m)) m = "dive".equals(j.kind) ? diveModel(c) : model(c);
                try (Claude cl = new Claude(key, m, null)) {
                    j.claude = cl;
                    if (j.cancel.get()) throw new Claude.Failure("cancelled", "Abgebrochen.");
                    switch (j.kind) {
                        case "test":
                            out = new JSONObject().put("name", cl.test());
                            break;
                        case "bullets":
                            progress(j, "write", "");
                            out = cl.bullets(in.optString("transcript", ""), in.optString("context", ""));
                            break;
                        case "dive": {
                            String today = new SimpleDateFormat("d. MMMM yyyy", Locale.GERMANY).format(new Date());
                            out = cl.deepDive(in.optString("topic", ""), in.optString("context", ""), in.optJSONObject("prev"), today,
                                in.optBoolean("deep", deep(c)), (step, detail) -> progress(j, step, detail));
                            out.put("at", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.ROOT).format(new Date()));
                            break;
                        }
                        default:
                            throw new Claude.Failure("error", "Unbekannter Auftrag.");
                    }
                }
            }
            res.put("type", "done").put("result", out);
        } catch (Claude.Failure f) {
            put(res, "type", "error");
            put(res, "code", f.code);
            put(res, "message", f.getMessage());
        } catch (Throwable t) {
            put(res, "type", "error");
            put(res, "code", j.cancel.get() ? "cancelled" : "error");
            put(res, "message", j.cancel.get() ? "Abgebrochen." : "Fehler: " + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
        }
        RUNNING.remove(j.id);
        File run = new File(dir(c), j.id + ".run");
        try {
            Store.writeText(new File(dir(c), j.id + ".json"), res.toString());
        } catch (Exception ignored) {
        }
        run.delete();
        emit(res.toString());
    }

    private static void put(JSONObject o, String k, Object v) {
        try { o.put(k, v); } catch (JSONException ignored) {}
    }

    private static void progress(Job j, String step, String detail) {
        j.step = step;
        j.detail = detail == null ? "" : detail;
        JSONObject o = new JSONObject();
        put(o, "id", j.id);
        put(o, "kind", j.kind);
        put(o, "type", "progress");
        put(o, "step", step);
        put(o, "detail", j.detail);
        emit(o.toString());
    }

    private static void emit(String json) {
        Events e = events;
        if (e != null) e.on(json);
    }

    /** Laufende Aufträge (für die Oberfläche nach einem Neuladen). */
    static String running() {
        JSONArray a = new JSONArray();
        for (Job j : RUNNING.values()) {
            JSONObject o = new JSONObject();
            put(o, "id", j.id);
            put(o, "kind", j.kind);
            put(o, "ctx", j.ctx);
            put(o, "step", j.step);
            put(o, "detail", j.detail);
            a.put(o);
        }
        return a.toString();
    }

    /** Fertige (und unterbrochene) Aufträge, die die Oberfläche noch nicht übernommen hat. */
    static String results(Context c) {
        JSONArray a = new JSONArray();
        File[] fs = dir(c).listFiles();
        if (fs != null) for (File f : fs) {
            String n = f.getName();
            try {
                if (n.endsWith(".json")) {
                    String s = Store.readText(f);
                    if (s != null) a.put(new JSONObject(s));
                } else if (n.endsWith(".run")) {
                    String id = n.substring(0, n.length() - 4);
                    if (RUNNING.containsKey(id)) continue;
                    // Die App wurde beendet, während der Auftrag lief
                    JSONObject r = new JSONObject(String.valueOf(Store.readText(f)));
                    r.put("type", "error").put("code", "interrupted")
                        .put("message", "Unterbrochen, weil die App beendet wurde. Bitte noch einmal starten.");
                    a.put(r);
                }
            } catch (JSONException ignored) {
                f.delete();
            }
        }
        return a.toString();
    }

    static void ack(Context c, String id) {
        if (!Store.safeName(id)) return;
        new File(dir(c), id + ".json").delete();
        if (!RUNNING.containsKey(id)) new File(dir(c), id + ".run").delete();
    }
}
