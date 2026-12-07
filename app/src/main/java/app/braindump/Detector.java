package app.braindump;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Wertet Erkennungsergebnisse aus. Regeln (aus Tests mit Video-Gerede abgeleitet):
 * - „brain dump <thema>“ legt direkt ab,
 * - „brain dump“ allein fragt nach dem Thema (das Video pausiert kurz),
 * - „brain dump neues thema <name>“ legt ein neues Thema an.
 */
final class Detector {
    private Detector() {}

    static final int STRICT = 0, NORMAL = 1, LOOSE = 2;
    static final int WAKE = 1, TOPIC = 2, NEW = 3, CANCEL = 4;

    static final class W {
        final String w; final float conf; final double s, e;
        W(String w, float conf, double s, double e) { this.w = w; this.conf = conf; this.s = s; this.e = e; }
    }

    static final class Hit {
        int kind;
        Asr.Topic topic;
        boolean hasRest;   // nach „neues thema“ wurde noch etwas gesagt
        String heard = "";
        float conf;
    }

    static List<W> parse(String json) {
        List<W> out = new ArrayList<>();
        try {
            JSONArray a = new JSONObject(json).optJSONArray("result");
            if (a == null) return out;
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                out.add(new W(o.optString("word"), (float) o.optDouble("conf", 0), o.optDouble("start", 0), o.optDouble("end", 0)));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static String text(List<W> ws) {
        StringBuilder sb = new StringBuilder();
        for (W w : ws) { if (sb.length() > 0) sb.append(' '); sb.append(w.w); }
        return sb.toString();
    }

    static String partialText(String json) {
        try {
            return new JSONObject(json).optString("partial", "");
        } catch (Exception e) {
            return "";
        }
    }

    // Schwellen je Empfindlichkeit: [Befehl+Thema: brain/dump, Thema] [nur Befehl] [Antwort auf Rückfrage]
    private static float thCmd(int s) { return s == STRICT ? .9f : s == NORMAL ? .7f : .5f; }
    private static float thTopic(int s) { return s == STRICT ? .9f : s == NORMAL ? .7f : .5f; }
    private static float thWake(int s) { return s == STRICT ? .95f : s == NORMAL ? .9f : .7f; }
    static float thAnswer(int s) { return s == STRICT ? .8f : s == NORMAL ? .6f : .45f; }

    private static boolean bd(String t) { return "brain".equals(t) || "dump".equals(t); }

    /** Längstes Thema, das an Position j beginnt. Rückgabe: Länge (0 = keins). */
    private static int matchAt(List<W> ws, int j, Map<String, Asr.Topic> topics, int maxLen, Asr.Topic[] out, float[] conf) {
        for (int L = Math.min(maxLen, ws.size() - j); L >= 1; L--) {
            StringBuilder sb = new StringBuilder();
            float c = 1f;
            for (int k = j; k < j + L; k++) {
                if (k > j) sb.append(' ');
                sb.append(ws.get(k).w);
                c = Math.min(c, ws.get(k).conf);
            }
            Asr.Topic t = topics.get(sb.toString());
            if (t != null) { out[0] = t; conf[0] = c; return L; }
        }
        return 0;
    }

    /** Sucht den Befehl in einem fertigen Satz (Ruhezustand). */
    static Hit command(List<W> ws, Map<String, Asr.Topic> topics, int maxLen, int sens) {
        int n = ws.size();
        for (int i = 0; i + 1 < n; i++) {
            if (!"brain".equals(ws.get(i).w) || !"dump".equals(ws.get(i + 1).w)) continue;
            String prev = i > 0 ? ws.get(i - 1).w : null;
            if (sens == STRICT && i > 0) continue;
            if (sens != LOOSE && prev != null && bd(prev)) continue;
            float cb = Math.min(ws.get(i).conf, ws.get(i + 1).conf);
            int j = i + 2;
            // neues Thema
            if (j + 1 < n && "neues".equals(ws.get(j).w) && "thema".equals(ws.get(j + 1).w)) {
                float c = Math.min(cb, Math.min(ws.get(j).conf, ws.get(j + 1).conf));
                if (c >= thCmd(sens)) {
                    Hit h = new Hit();
                    h.kind = NEW; h.conf = c; h.hasRest = j + 2 < n; h.heard = text(ws);
                    return h;
                }
            }
            Asr.Topic[] t = new Asr.Topic[1];
            float[] ct = new float[1];
            int L = matchAt(ws, j, topics, maxLen, t, ct);
            if (L > 0) {
                String next = j + L < n ? ws.get(j + L).w : null;
                boolean clean = !(sens != LOOSE && next != null && bd(next)) && !(sens == STRICT && next != null);
                if (clean && cb >= thCmd(sens) && ct[0] >= thTopic(sens)) {
                    Hit h = new Hit();
                    h.kind = TOPIC; h.topic = t[0]; h.conf = Math.min(cb, ct[0]); h.heard = text(ws);
                    return h;
                }
            }
            String next = j < n ? ws.get(j).w : null;
            if (sens != LOOSE && next != null && bd(next)) continue;
            if (sens == STRICT && next != null) continue;
            if (cb >= thWake(sens)) {
                Hit h = new Hit();
                h.kind = WAKE; h.conf = cb; h.heard = text(ws);
                return h;
            }
        }
        return null;
    }

    /** Antwort nach der Rückfrage „Welches Thema?“. */
    static Hit answer(List<W> ws, Map<String, Asr.Topic> topics, int maxLen, int sens) {
        int n = ws.size();
        float th = thAnswer(sens);
        Hit best = null;
        for (int j = 0; j < n; j++) {
            W w = ws.get(j);
            if ("abbrechen".equals(w.w) && w.conf >= th) {
                Hit h = new Hit(); h.kind = CANCEL; h.conf = w.conf; h.heard = text(ws);
                return h;
            }
            if ("neues".equals(w.w) && j + 1 < n && "thema".equals(ws.get(j + 1).w) && Math.min(w.conf, ws.get(j + 1).conf) >= th) {
                Hit h = new Hit(); h.kind = NEW; h.hasRest = j + 2 < n; h.conf = w.conf; h.heard = text(ws);
                return h;
            }
            Asr.Topic[] t = new Asr.Topic[1];
            float[] ct = new float[1];
            int L = matchAt(ws, j, topics, maxLen, t, ct);
            if (L > 0 && ct[0] >= th && (best == null || ct[0] > best.conf)) {
                best = new Hit(); best.kind = TOPIC; best.topic = t[0]; best.conf = ct[0]; best.heard = text(ws);
            }
        }
        return best;
    }

    /** Aus dem frei erkannten Text den Namen nach „thema“ holen. */
    static String nameAfterThema(String free, boolean whole) {
        if (free == null) return "";
        String[] t = free.trim().split("\\s+");
        int k = -1;
        for (int i = 0; i < t.length; i++) if (t[i].equals("thema") || t[i].equals("themen") || t[i].equals("tema")) k = i;
        int from = k >= 0 ? k + 1 : (whole ? 0 : t.length);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < t.length && i < from + 4; i++) {
            String w = t[i];
            if (w.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(w.substring(0, 1).toUpperCase(Locale.GERMAN)).append(w.substring(1));
        }
        return sb.toString();
    }
}
