package app.braindump;

import android.content.Context;

import com.sun.jna.Native;
import com.sun.jna.Pointer;

import org.json.JSONArray;
import org.json.JSONObject;
import org.vosk.LibVosk;
import org.vosk.LogLevel;
import org.vosk.Model;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Offline-Spracherkennung (Vosk): Modell entpacken/laden, Wortschatz prüfen, Grammatik bauen. */
final class Asr {
    private Asr() {}

    static final String MODEL_NAME = "vosk-model-small-de-0.15";
    static final String MODEL_ASSET = "model/" + MODEL_NAME + ".zip";

    /** Direkter Zugriff auf eine Funktion, die die Java-Bindung nicht anbietet. */
    static final class VoskX {
        static {
            Native.register(VoskX.class, "vosk");
        }
        static native int vosk_model_find_word(Pointer model, String word);
    }

    private static volatile Model model;
    static volatile String state = "none"; // none | unpacking | ready | missing | error

    static boolean hasAsset(Context c) {
        try (InputStream in = c.getAssets().open(MODEL_ASSET)) {
            return in != null;
        } catch (IOException e) {
            return false;
        }
    }

    static synchronized Model model(Context c) throws IOException {
        if (model != null) return model;
        File root = new File(c.getFilesDir(), "model");
        File dir = new File(root, MODEL_NAME);
        File ok = new File(root, MODEL_NAME + ".ok");
        if (!ok.isFile() || !dir.isDirectory()) {
            if (!hasAsset(c)) { state = "missing"; throw new IOException("Sprachmodell fehlt in der App"); }
            state = "unpacking";
            Store.deleteTree(root);
            root.mkdirs();
            unzip(c, root);
            if (!dir.isDirectory()) { state = "error"; throw new IOException("Sprachmodell unvollständig"); }
            ok.createNewFile();
        }
        try {
            LibVosk.setLogLevel(LogLevel.WARNINGS);
            model = new Model(dir.getAbsolutePath());
        } catch (IOException | RuntimeException e) {
            state = "error";
            throw new IOException("Sprachmodell konnte nicht geladen werden", e);
        }
        state = "ready";
        return model;
    }

    /** Blockiert nie (auch nicht, während das Modell entpackt wird). */
    static Model loadedModel() { return model; }

    private static void unzip(Context c, File root) throws IOException {
        String base = root.getCanonicalPath() + File.separator;
        try (ZipInputStream zin = new ZipInputStream(c.getAssets().open(MODEL_ASSET))) {
            ZipEntry e;
            byte[] buf = new byte[128 * 1024];
            while ((e = zin.getNextEntry()) != null) {
                File out = new File(root, e.getName());
                if (!out.getCanonicalPath().startsWith(base)) throw new IOException("ungültiger Pfad im Modell");
                if (e.isDirectory()) { out.mkdirs(); continue; }
                File p = out.getParentFile();
                if (p != null) p.mkdirs();
                try (FileOutputStream fo = new FileOutputStream(out)) {
                    int n;
                    while ((n = zin.read(buf)) > 0) fo.write(buf, 0, n);
                }
            }
        }
    }

    static boolean known(Model m, String w) {
        try {
            return VoskX.vosk_model_find_word(m.getPointer(), w) >= 0;
        } catch (Throwable t) {
            return true; // im Zweifel annehmen, dass das Wort existiert
        }
    }

    // ---------------------------------------------------------------- Themen & Grammatik

    static final String EINGANG = "eingang";

    /** Ein sprechbares Thema. id == null bedeutet: Eingang (wird bei Bedarf angelegt). */
    static final class Topic {
        final String id, title, phrase;
        final String[] words;
        Topic(String id, String title, String phrase) {
            this.id = id; this.title = title; this.phrase = phrase;
            this.words = phrase.split(" ");
        }
    }

    private static final String[] NUM = {"null", "eins", "zwei", "drei", "vier", "fünf", "sechs", "sieben", "acht", "neun", "zehn", "elf", "zwölf"};

    /** „Physik 2!“ → „physik zwei“ */
    static String norm(String s) {
        if (s == null) return "";
        s = s.toLowerCase(Locale.GERMAN).replace('ſ', 's');
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == 'ä' || ch == 'ö' || ch == 'ü' || ch == 'ß';
            sb.append(ok ? ch : ' ');
        }
        StringBuilder out = new StringBuilder();
        for (String w : sb.toString().trim().split("\\s+")) {
            if (w.isEmpty()) continue;
            if (w.matches("\\d+")) {
                int n = Integer.parseInt(w.length() > 3 ? "999" : w);
                if (n < NUM.length) w = NUM[n];
                else continue;
            }
            if (out.length() > 0) out.append(' ');
            out.append(w);
        }
        return out.toString();
    }

    /** Liest die Themen aus dem gespeicherten Mindmap-Stand. */
    static List<String[]> topicsFromState(String stateJson) {
        List<String[]> out = new ArrayList<>(); // {id, title, voice}
        if (stateJson == null) return out;
        try {
            JSONObject st = new JSONObject(stateJson);
            JSONArray n = st.optJSONArray("n");
            if (n == null) return out;
            for (int i = 0; i < n.length(); i++) {
                JSONObject o = n.optJSONObject(i);
                if (o == null || !"topic".equals(o.optString("type"))) continue;
                out.add(new String[]{o.optString("id"), o.optString("title", ""), o.optString("voice", "")});
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** Ergebnis der Prüfung: welche Themen per Sprache erreichbar sind. */
    static final class TopicSet {
        final List<Topic> topics = new ArrayList<>();
        final Map<String, String> status = new LinkedHashMap<>(); // topicId -> "ok" | "dup:<titel>" | "unk:<wörter>" | "empty"
    }

    static TopicSet buildTopics(Model m, String stateJson) {
        TopicSet ts = new TopicSet();
        Set<String> used = new HashSet<>();
        boolean hasEingang = false;
        for (String[] t : topicsFromState(stateJson)) {
            String phrase = norm(t[2].trim().isEmpty() ? t[1] : t[2]);
            if (phrase.isEmpty()) { ts.status.put(t[0], "empty"); continue; }
            List<String> bad = new ArrayList<>();
            if (m != null) for (String w : phrase.split(" ")) if (!known(m, w)) bad.add(w);
            if (!bad.isEmpty()) { ts.status.put(t[0], "unk:" + String.join(", ", bad)); continue; }
            if (phrase.equals("brain dump") || phrase.startsWith("brain dump ") || phrase.equals("neues thema") || phrase.equals("abbrechen")) {
                ts.status.put(t[0], "res"); continue;
            }
            if (used.contains(phrase)) { ts.status.put(t[0], "dup"); continue; }
            used.add(phrase);
            if (phrase.equals(EINGANG)) hasEingang = true;
            ts.topics.add(new Topic(t[0], t[1], phrase));
            ts.status.put(t[0], "ok:" + phrase);
        }
        if (!hasEingang) ts.topics.add(new Topic(null, "Eingang", EINGANG));
        return ts;
    }

    /** Füllwörter: lassen Hintergrund-Gerede (Videos) auf harmlose Wörter abbilden statt auf den Befehl. */
    static final String FILLERS = "abend aber abonnieren about acht all allein alles als also alt am an and andere anderen anfang anfangen "
        + "antwort arbeit arbeiten art auch auf auge augen aus außen außer back bei beispiel beschreibung bin bis bist "
        + "bitte bleiben blut brauchen bremen brennt bringen channel damit dampf danke dann darf darum das dass daumen "
        + "dein deine dem den denken denkt denn der des deshalb dich die diese dieser dieses ding dinge do doch dort "
        + "drei du dumm dumme durch eigentlich ein eine einer einfach ende endlich er erklären erste es essen etwa "
        + "etwas euch euer fahren fangen finden findet folge for frage fragen frau fünf für gab ganz geben gegen gehen "
        + "gehirn geht geld gemacht genau gerade gesagt gesehen gestern get gibt ging glauben glocke go going good got "
        + "great groß grund gut guys habe haben hallo hand hast hat hatte haus he heißen helfen here herz heute hier "
        + "hinten hoch how hundert hätte hören ich ihm ihn ihnen ihr ihre im immer in innen is ist it ja jahr jahre "
        + "jede jeder jedes jemand jetzt just kam kanal kann kaufen kein keine kind kinder klein know kommen kommentare "
        + "kommt kopf kurz können könnt körper land lang langsam lassen laufen leben leider lernen lesen let's leute "
        + "liegen like link links look machen macht mag make mal man mann mehr mein meine mensch menschen mich minute "
        + "mir mit moment monat more morgen much muskel muss my müssen nach nacht natürlich need nehmen nein nerven "
        + "neu neun new nicht nichts niemand nimmt noch now nur oben oder of ohne okay on one our people plump problem "
        + "pumpe rechts rein richtig right sache sachen sagen sagt schlafen schnell schon schreiben schön sechs see "
        + "sehen sehr sein seine seit seite she sich sicher sie sieben sieht sind so soll sollen sondern sowie spiel "
        + "spielen später stadt stehen stunde tag tage teil that the thema then there they thing things think this time "
        + "to today trinken trotzdem trump tschüss um und ungefähr uns unser unsere unten unter versuchen very video "
        + "viel vielleicht vier von vor vorne wahrscheinlich wann want war waren warum was wasser way we weg wegen weil "
        + "weise weiß welche welcher welcome well welt wenn wer werde werden what when which who why wichtig wie wieder "
        + "will willkommen wir wird wirklich wissen with wo woche wollen wurde während würde yeah you your zehn zeigen "
        + "zeigt zeit zelle zellen zu zur zusammen zwanzig zweite zwischen über übrigens";

    static String grammar(Model m, TopicSet ts) {
        Set<String> topicWords = new HashSet<>();
        List<String> phrases = new ArrayList<>();
        phrases.add("brain dump");
        phrases.add("brain dump neues thema");
        for (Topic t : ts.topics) {
            phrases.add("brain dump " + t.phrase);
            for (String w : t.words) topicWords.add(w);
        }
        for (Topic t : ts.topics) phrases.add(t.phrase);
        phrases.add("neues thema");
        phrases.add("abbrechen");
        for (String w : FILLERS.split(" ")) {
            if (topicWords.contains(w) || w.equals("abbrechen")) continue;
            if (m == null || known(m, w)) phrases.add(w);
        }
        phrases.add("[unk]");
        StringBuilder sb = new StringBuilder("[");
        Set<String> seen = new HashSet<>();
        for (String p : phrases) {
            if (!seen.add(p)) continue;
            if (sb.length() > 1) sb.append(',');
            sb.append(Store.jsonStr(p));
        }
        return sb.append(']').toString();
    }

    /** Status für die Oberfläche: {topicId: "ok:phrase" | "unk:wort" | ...} */
    static String statusJson(TopicSet ts) {
        JSONObject o = new JSONObject();
        try {
            for (Map.Entry<String, String> e : ts.status.entrySet()) o.put(e.getKey(), e.getValue());
        } catch (Exception ignored) {
        }
        return o.toString();
    }

    static Map<String, Topic> byPhrase(TopicSet ts) {
        Map<String, Topic> m = new HashMap<>();
        for (Topic t : ts.topics) m.put(t.phrase, t);
        return m;
    }
}
