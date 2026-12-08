package app.braindump;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.BadRequestException;
import com.anthropic.errors.InternalServerException;
import com.anthropic.errors.NotFoundException;
import com.anthropic.errors.OverloadedException;
import com.anthropic.errors.PermissionDeniedException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.errors.ServiceUnavailableException;
import com.anthropic.errors.SseException;
import com.anthropic.errors.UnauthorizedException;
import com.anthropic.helpers.BetaMessageAccumulator;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral;
import com.anthropic.models.beta.messages.BetaContainer;
import com.anthropic.models.beta.messages.BetaContentBlock;
import com.anthropic.models.beta.messages.BetaContentBlockParam;
import com.anthropic.models.beta.messages.BetaJsonOutputFormat;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaRawContentBlockDelta;
import com.anthropic.models.beta.messages.BetaRawContentBlockStartEvent;
import com.anthropic.models.beta.messages.BetaRawMessageStreamEvent;
import com.anthropic.models.beta.messages.BetaServerToolUseBlock;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaFallbackMessageIterationUsage;
import com.anthropic.models.beta.messages.BetaMessageIterationUsage;
import com.anthropic.models.beta.messages.BetaUsage;
import com.anthropic.models.beta.messages.BetaWebFetchBlock;
import com.anthropic.models.beta.messages.BetaWebFetchTool20260318;
import com.anthropic.models.beta.messages.BetaWebSearchResultBlock;
import com.anthropic.models.beta.messages.BetaWebSearchTool20260318;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.anthropic.models.messages.Model;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Claude über das offizielle Anthropic-SDK, mit dem eigenen API-Schlüssel des Nutzers.
 * Bewusst ohne Android-Klassen, damit es sich auch auf dem PC testen lässt.
 */
final class Claude implements AutoCloseable {

    static final String OPUS = "claude-opus-5-5", SONNET = "claude-sonnet-5-5", HAIKU = "claude-haiku-5-5";
    static final String DEFAULT_MODEL = OPUS;
    /** Deep Dive ab Werk mit Haiku: viele Such-Durchgänge, daher das günstigste Modell. */
    static final String DIVE_DEFAULT_MODEL = HAIKU;

    static boolean knownModel(String m) { return OPUS.equals(m) || SONNET.equals(m) || HAIKU.equals(m); }

    /** US-Dollar je Million Tokens (Eingabe, Ausgabe, Lesen aus dem Cache) – nur für die Kostenschätzung. */
    static double[] price(String model) {
        String m = model == null ? "" : model;
        if (m.startsWith(SONNET)) return new double[]{2.00, 10.00, 0.10};
        if (m.startsWith(HAIKU)) return new double[]{0.10, 0.50, 0.01};
        if (m.startsWith(OPUS)) return new double[]{4.00, 20.00, 0.20};
        // Modelle, die nach einer Ablehnung einspringen können
        if (m.startsWith("claude-opus-5") || m.startsWith("claude-opus-4")) return new double[]{5.00, 25.00, 0.50};
        if (m.startsWith("claude-sonnet-5")) return new double[]{2.00, 10.00, 0.20};
        if (m.startsWith("claude-sonnet-4")) return new double[]{3.00, 15.00, 0.30};
        return new double[]{4.00, 20.00, 0.20};
    }

    static final double SEARCH_USD = 0.01; // 10 $ je 1000 Websuchen

    /** Fortschritt für die Oberfläche: step = plan | search | fetch | think | write | check. */
    interface Progress { void on(String step, String detail); }

    /** Fehler mit verständlicher (deutscher) Meldung. */
    static final class Failure extends Exception {
        final String code;
        Failure(String code, String msg) { super(msg); this.code = code; }
        Failure(String code, String msg, Throwable cause) { super(msg, cause); this.code = code; }
    }

    private final AnthropicClient client;
    final String model;
    private volatile boolean cancelled;
    private volatile StreamResponse<?> open;

    // Für die Kostenschätzung über alle Anfragen eines Auftrags
    private double tokUsd;
    private long searches, fetches;

    Claude(String apiKey, String model, String baseUrl) {
        AnthropicOkHttpClient.Builder b = AnthropicOkHttpClient.builder()
            .apiKey(apiKey)
            .maxRetries(2)
            .timeout(Duration.ofMinutes(10));
        if (baseUrl != null) b.baseUrl(baseUrl);
        client = b.build();
        this.model = knownModel(model) ? model : DEFAULT_MODEL;
    }

    @Override
    public void close() {
        try { client.close(); } catch (RuntimeException ignored) {}
    }

    /** Bricht einen laufenden Auftrag ab (von einem anderen Thread aus). */
    void cancel() {
        cancelled = true;
        StreamResponse<?> s = open;
        if (s != null) {
            try { s.close(); } catch (RuntimeException ignored) {}
        }
    }

    private void checkCancel() throws Failure {
        if (cancelled) throw new Failure("cancelled", "Abgebrochen.");
    }

    /** Grundeinstellungen jeder Anfrage: Modell und – wo es das gibt – Ausweichmodell bei Ablehnung. */
    private MessageCreateParams.Builder base(long maxTokens, BetaOutputConfig cfg) {
        MessageCreateParams.Builder b = MessageCreateParams.builder()
            .model(model)
            .maxTokens(maxTokens)
            .outputConfig(cfg);
        if (!HAIKU.equals(model)) {
            // Lehnt das Modell ab (Sicherheitsfilter), antwortet automatisch ein passendes anderes Modell.
            b.addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01).fallbacksDefault();
        }
        return b;
    }

    // =================================================================== Verbindung prüfen

    /** Prüft Schlüssel und Modell, ohne Tokens zu verbrauchen. */
    String test() throws Failure {
        try {
            return client.models().retrieve(model).displayName();
        } catch (RuntimeException e) {
            throw explain(e);
        }
    }

    // =================================================================== Stichpunkte

    private static final String BULLET_SYSTEM =
        "Du machst aus gesprochenen Notizen kurze, prägnante Stichpunkte für eine Mindmap-App.\n"
        + "Das Transkript stammt von einer Offline-Spracherkennung: ohne Satzzeichen, alles klein und mit Hörfehlern.\n"
        + "Regeln:\n"
        + "- Telegrammstil: höchstens etwa 12 Wörter je Stichpunkt, keine Füllwörter, kein „Ich habe gesagt …“.\n"
        + "- Nur was im Transkript steht. Nichts erfinden, nichts kommentieren.\n"
        + "- Offensichtliche Hörfehler sinngemäß korrigieren (vor allem Fachbegriffe und Namen); Unklares weglassen.\n"
        + "- Zahlen, Namen, Termine und Entscheidungen behalten. Aufgaben beginnen mit „To-do:“.\n"
        + "- Logisch ordnen, Wiederholungen zusammenfassen; je nach Länge 2 bis 12 Stichpunkte.\n"
        + "- title: Überschrift aus höchstens 5 Wörtern.\n"
        + "- Immer auf Deutsch.";

    private static final String BULLET_SCHEMA = "{\"type\":\"object\",\"properties\":{"
        + "\"title\":{\"type\":\"string\"},"
        + "\"bullets\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}},"
        + "\"required\":[\"title\",\"bullets\"],\"additionalProperties\":false}";

    /** Antwort: {"title":"…","bullets":["…"],"cost":0.0012} */
    JSONObject bullets(String transcript, String context) throws Failure {
        String tr = transcript == null ? "" : transcript.trim();
        if (tr.length() < 3) throw new Failure("empty", "Im Transkript steht noch nichts.");
        if (tr.length() > 120_000) tr = tr.substring(0, 120_000); // ca. 3 Stunden Sprache
        StringBuilder u = new StringBuilder();
        if (context != null && !context.trim().isEmpty()) u.append(context.trim()).append("\n\n");
        u.append("Transkript:\n").append(tr);
        MessageCreateParams p = base(8000, BetaOutputConfig.builder()
                .effort(BetaOutputConfig.Effort.LOW)
                .format(jsonFormat(BULLET_SCHEMA))
                .build())
            .system(BULLET_SYSTEM)
            .addUserMessage(u.toString())
            .build();
        BetaMessage m;
        try {
            m = client.beta().messages().create(p);
        } catch (RuntimeException e) {
            throw explain(e);
        }
        checkCancel();
        count(m);
        checkStop(m);
        JSONObject o = extractJson(text(m), "bullets");
        if (o == null) throw new Failure("format", "Claude hat keine Stichpunkte geliefert. Bitte noch einmal versuchen.");
        JSONArray in = o.optJSONArray("bullets"), out = new JSONArray();
        if (in != null) for (int i = 0; i < in.length() && out.length() < 20; i++) {
            String s = in.optString(i, "").trim().replaceFirst("^[-•*–]\\s*", "");
            if (!s.isEmpty()) out.put(s.length() > 300 ? s.substring(0, 300) : s);
        }
        if (out.length() == 0) throw new Failure("format", "Claude hat keine Stichpunkte gefunden.");
        try {
            JSONObject r = new JSONObject();
            r.put("title", clip(o.optString("title", ""), 80));
            r.put("bullets", out);
            r.put("cost", cost());
            r.put("model", model);
            if (fallbackModel != null) r.put("fallback", fallbackModel);
            return r;
        } catch (JSONException e) {
            throw new Failure("format", "Antwort unlesbar.");
        }
    }

    // =================================================================== Deep Dive

    private static final String DIVE_SYSTEM =
        "Du bist ein gründlicher Recherche-Assistent in einer Mindmap-App. Du recherchierst im Netz und baust ein Dossier, "
        + "damit der Nutzer ein Thema in wenigen Minuten wirklich versteht: Was ist der Stand, was ist sicher, was ist umstritten, "
        + "welche Quellen lohnen sich. Du arbeitest sorgfältig, nennst nur Quellen, die du in dieser Recherche gefunden hast, "
        + "und schreibst auf Deutsch, in eigenen Worten, kurz und prägnant.";

    static final String DOSSIER_SHAPE = "{\"title\":\"…\",\"overview\":\"2–4 Sätze: worum es geht und wo es steht\","
        + "\"keyPoints\":[{\"text\":\"…\",\"refs\":[1,2],\"neu\":false}],"
        + "\"concepts\":[{\"term\":\"…\",\"explain\":\"…\"}],"
        + "\"timeline\":[{\"date\":\"…\",\"text\":\"…\"}],"
        + "\"openQuestions\":[\"…\"],"
        + "\"uniqueBits\":[{\"text\":\"…\",\"i\":3}],"
        + "\"consensus\":[\"…\"],"
        + "\"disagreements\":[\"…\"],"
        + "\"sources\":[{\"i\":1,\"title\":\"…\",\"url\":\"https://…\",\"outlet\":\"…\",\"type\":\"artikel\",\"date\":\"…\","
        + "\"infoScore\":7,\"overlap\":4,\"niche\":false,\"unique\":\"…\",\"take\":\"…\"}],"
        + "\"videoOverlap\":\"…\",\"watchFirst\":{\"i\":2,\"why\":\"…\"}}";

    private static String divePrompt(String topic, String context, JSONObject prev, String today, boolean deep) {
        StringBuilder s = new StringBuilder();
        s.append("Thema für den Deep Dive: „").append(topic).append("“\nHeute ist ").append(today).append(".\n");
        if (context != null && !context.trim().isEmpty()) {
            s.append("\nDas steht dazu schon im Brain Dump des Nutzers (nutze es als Hinweis, worum es ihm geht; "
                + "Fakten daraus bitte prüfen):\n").append(context.trim()).append("\n");
        }
        if (prev != null) {
            s.append("\nEs gibt schon ein Dossier vom ").append(prev.optString("at", "letzten Mal").replaceFirst("T.*", ""))
                .append(". Aktualisiere es: Übernimm, was weiterhin stimmt, ergänze, was seitdem neu ist, "
                    + "und setze bei neuen Kernpunkten \"neu\": true.\nBisherige Kernpunkte:\n");
            JSONArray kp = prev.optJSONArray("keyPoints");
            if (kp != null) for (int i = 0; i < kp.length() && i < 10; i++) {
                JSONObject k = kp.optJSONObject(i);
                if (k != null) s.append("- ").append(clip(k.optString("text", ""), 300)).append('\n');
            }
            JSONArray src = prev.optJSONArray("sources");
            if (src != null && src.length() > 0) {
                s.append("Bisherige Quellen (dürfen wieder vorkommen, wenn du sie erneut findest):\n");
                for (int i = 0; i < src.length() && i < 15; i++) {
                    JSONObject q = src.optJSONObject(i);
                    if (q != null) s.append("- ").append(clip(q.optString("title", q.optString("outlet", "")), 120))
                        .append(" ").append(q.optString("url", "")).append('\n');
                }
            }
        }
        s.append("\nSo gehst du vor:\n")
            .append("1. Plane ").append(deep ? "8–10" : "5–7").append(" Suchanfragen, die das Thema von verschiedenen Seiten beleuchten: ")
            .append("deutsch und englisch gemischt, mindestens zwei nach Videos (site:youtube.com), eine nach Diskussionen (site:reddit.com), ")
            .append("eine nach Studien oder Fachartikeln, eine nach dem neuesten Stand.\n")
            .append("2. Suche mit web_search. Öffne mit web_fetch die ").append(deep ? "4–6" : "2–4")
            .append(" gehaltvollsten Treffer, um Details zu lesen.\n")
            .append("3. Vergleiche die Quellen: Was sagen alle? Wo widersprechen sie sich? Was steht nur in einer Quelle? ")
            .append("Wie viel Neues bringt jede Quelle im Vergleich zu den anderen?\n")
            .append("4. Antworte zum Schluss NUR mit einem JSON-Objekt – kein Markdown, kein Text davor oder danach – in dieser Form:\n")
            .append(DOSSIER_SHAPE).append('\n')
            .append("\nRegeln für das JSON:\n")
            .append("- sources: nur Quellen, die du in dieser Recherche wirklich gefunden hast, mit exakter URL; nummeriert ab 1 (\"i\"). ")
            .append("keyPoints verweisen über \"refs\" auf diese Nummern, uniqueBits und watchFirst über \"i\".\n")
            .append("- keyPoints: 4–8 Kernpunkte, je ein bis zwei kurze Sätze. concepts: die 3–6 wichtigsten Begriffe einfach erklärt. ")
            .append("timeline: wichtige Daten (darf leer sein). openQuestions: 2–4 offene Fragen.\n")
            .append("- uniqueBits: Infos, die nur eine einzige Quelle bringt. consensus und disagreements: je 1–4 Punkte (dürfen leer sein).\n")
            .append("- type: \"artikel\", \"video\", \"reddit\", \"studie\", \"blog\", \"offiziell\" oder \"sonstiges\". ")
            .append("infoScore 0–10: Informationsgehalt. overlap 0–10: wie sehr sie sich mit den anderen Quellen deckt. ")
            .append("niche: true bei Spezial- oder Nischenquellen. unique: was nur diese Quelle bringt (sonst leer). take: ihre Kernaussage in einem Satz.\n")
            .append("- videoOverlap: ein Satz, ob sich die Videos inhaltlich überschneiden und welches reicht (leer, wenn keine Videos). ")
            .append("watchFirst: womit man anfangen sollte (am besten ein Video) und warum.\n")
            .append("- Deutsch, eigene Worte, keine wörtlichen Zitate über 10 Wörter. Was du nicht weißt, lässt du leer, statt zu raten.");
        return s.toString();
    }

    /**
     * Recherchiert mit Websuche und liefert das Dossier als JSON.
     * @param deep gründlich (mehr Suchen und gelesene Seiten) oder kompakt
     */
    JSONObject deepDive(String topic, String context, JSONObject prev, String today, boolean deep, Progress pg) throws Failure {
        if (topic == null || topic.trim().isEmpty()) throw new Failure("empty", "Ohne Thema kann Claude nicht recherchieren.");
        pg.on("plan", "");
        MessageCreateParams.Builder b = base(32000, BetaOutputConfig.builder()
                .effort(deep ? BetaOutputConfig.Effort.HIGH : BetaOutputConfig.Effort.MEDIUM)
                .build())
            .system(DIVE_SYSTEM)
            // Zwischenspeicher: Bei jedem Such-Durchgang wird der bisherige Verlauf billig aus dem Cache gelesen
            .cacheControl(BetaCacheControlEphemeral.builder().build())
            .addTool(BetaWebSearchTool20260318.builder().maxUses(deep ? 10L : 7L).build())
            .addTool(BetaWebFetchTool20260318.builder().maxUses(deep ? 6L : 4L).maxContentTokens(12000L).build())
            .addUserMessage(divePrompt(topic.trim(), clip(context, 8000), prev, today, deep));

        Set<String> seen = new LinkedHashSet<>();   // URLs, die wirklich in den Ergebnissen standen
        List<String> queries = new ArrayList<>();
        StringBuilder all = new StringBuilder();
        String container = null;
        BetaMessage m = null;
        for (int round = 0; round < 6; round++) {
            checkCancel();
            if (container != null) b.container(container);
            m = stream(b.build(), pg, seen, queries);
            count(m);
            String t = text(m);
            if (!t.isEmpty()) all.append(t).append('\n');
            Optional<BetaContainer> c = m.container();
            if (c.isPresent()) container = c.get().id();
            if (!isStop(m, BetaStopReason.PAUSE_TURN)) break;
            // Der Server hat seine Werkzeug-Schleife unterbrochen: Antwort anhängen und weitermachen
            b.addAssistantMessageOfContentBlockParams(echo(m.content()));
            pg.on("think", "");
        }
        checkCancel();
        if (m == null) throw new Failure("format", "Keine Antwort von Claude.");
        checkStop(m);
        if (isStop(m, BetaStopReason.PAUSE_TURN)) throw new Failure("format", "Die Recherche wurde nicht fertig. Bitte noch einmal versuchen.");

        JSONObject d = extractJson(all.toString(), "keyPoints");
        if (d == null) {
            // Notfalls den Text ohne Websuche in die richtige Form bringen lassen
            pg.on("check", "");
            d = repair(all.toString());
        }
        return finishDossier(d, seen, queries);
    }

    /** Streamt eine Anfrage und meldet unterwegs Suchen, gelesene Seiten und Schreibfortschritt. */
    private BetaMessage stream(MessageCreateParams p, Progress pg, Set<String> seen, List<String> queries) throws Failure {
        BetaMessageAccumulator acc = BetaMessageAccumulator.create();
        Map<Long, StringBuilder> toolInput = new LinkedHashMap<>();
        Map<Long, String> toolName = new LinkedHashMap<>();
        long[] chars = {0, 0};
        try (StreamResponse<BetaRawMessageStreamEvent> s = client.beta().messages().createStreaming(p)) {
            open = s;
            Iterator<BetaRawMessageStreamEvent> it = s.stream().iterator();
            while (it.hasNext()) {
                BetaRawMessageStreamEvent ev = it.next();
                acc.accumulate(ev);
                if (cancelled) break;
                if (ev.isContentBlockStart()) {
                    BetaRawContentBlockStartEvent st = ev.contentBlockStart().get();
                    BetaRawContentBlockStartEvent.ContentBlock cb = st.contentBlock();
                    if (cb.serverToolUse().isPresent()) {
                        BetaServerToolUseBlock u = cb.serverToolUse().get();
                        toolName.put(st.index(), u.name().asString());
                        toolInput.put(st.index(), new StringBuilder());
                    } else if (cb.webSearchToolResult().isPresent()) {
                        Optional<List<BetaWebSearchResultBlock>> rs = cb.webSearchToolResult().get().content().resultBlocks();
                        if (rs.isPresent()) for (BetaWebSearchResultBlock r : rs.get()) seen.add(normUrl(r.url()));
                    } else if (cb.webFetchToolResult().isPresent()) {
                        Optional<BetaWebFetchBlock> f = cb.webFetchToolResult().get().content().betaWebFetchBlock();
                        if (f.isPresent()) seen.add(normUrl(f.get().url()));
                    } else if (cb.thinking().isPresent()) {
                        pg.on("think", "");
                    }
                } else if (ev.isContentBlockDelta()) {
                    long idx = ev.contentBlockDelta().get().index();
                    BetaRawContentBlockDelta d = ev.contentBlockDelta().get().delta();
                    if (d.isInputJson()) {
                        StringBuilder sb = toolInput.get(idx);
                        if (sb != null) sb.append(d.asInputJson().partialJson());
                    } else if (d.isText()) {
                        chars[0] += d.asText().text().length();
                        if (chars[0] - chars[1] >= 400) {
                            chars[1] = chars[0];
                            pg.on("write", String.valueOf(chars[0]));
                        }
                    }
                } else if (ev.isContentBlockStop()) {
                    long idx = ev.contentBlockStop().get().index();
                    String name = toolName.remove(idx);
                    StringBuilder sb = toolInput.remove(idx);
                    if (name != null) toolStarted(name, sb == null ? "" : sb.toString(), pg, queries);
                }
            }
        } catch (RuntimeException e) {
            if (cancelled) throw new Failure("cancelled", "Abgebrochen.");
            throw explain(e);
        } finally {
            open = null;
        }
        checkCancel();
        try {
            return acc.message();
        } catch (RuntimeException e) {
            throw new Failure("network", "Die Antwort von Claude kam unvollständig an. Bitte noch einmal versuchen.", e);
        }
    }

    private void toolStarted(String name, String inputJson, Progress pg, List<String> queries) {
        JSONObject in;
        try { in = new JSONObject(inputJson.isEmpty() ? "{}" : inputJson); } catch (JSONException e) { in = new JSONObject(); }
        if ("web_search".equals(name)) {
            String q = in.optString("query", "").trim();
            if (!q.isEmpty() && queries.size() < 30) queries.add(clip(q, 160));
            searches++;
            pg.on("search", q);
        } else if ("web_fetch".equals(name)) {
            fetches++;
            pg.on("fetch", host(in.optString("url", "")));
        }
    }

    /** Bringt einen Text ohne gültiges JSON in die Dossier-Form (ohne Websuche, mit festem Schema). */
    private JSONObject repair(String text) throws Failure {
        String t = text == null ? "" : text.trim();
        if (t.length() < 40) throw new Failure("format", "Claude hat kein Dossier geliefert. Bitte noch einmal versuchen.");
        MessageCreateParams p = base(16000, BetaOutputConfig.builder()
                .effort(BetaOutputConfig.Effort.LOW)
                .format(jsonFormat(DOSSIER_SCHEMA))
                .build())
            .addUserMessage("Bring dieses Recherche-Ergebnis ohne neue Inhalte in die verlangte JSON-Form. "
                + "Übernimm Quellen nur mit der URL, die im Text steht.\n\n" + clip(t, 60000))
            .build();
        try {
            BetaMessage m = client.beta().messages().create(p);
            count(m);
            checkStop(m);
            JSONObject o = extractJson(text(m), "keyPoints");
            if (o == null) throw new Failure("format", "Claude hat kein lesbares Dossier geliefert. Bitte noch einmal versuchen.");
            return o;
        } catch (RuntimeException e) {
            throw explain(e);
        }
    }

    /** Prüft Quellen gegen die tatsächlich gefundenen Adressen und ergänzt Suchanfragen und Kosten. */
    private JSONObject finishDossier(JSONObject d, Set<String> seen, List<String> queries) throws Failure {
        try {
            JSONArray src = d.optJSONArray("sources");
            if (src != null) for (int i = 0; i < src.length(); i++) {
                JSONObject s = src.optJSONObject(i);
                if (s == null) continue;
                String url = s.optString("url", "");
                boolean ok = url.matches("(?i)^https?://.+") && seen.contains(normUrl(url));
                s.put("verified", ok);
            }
            JSONArray q = new JSONArray();
            for (String s : queries) q.put(s);
            d.put("queries", q);
            d.put("searches", searches);
            d.put("fetches", fetches);
            d.put("cost", cost());
            d.put("model", model);
            if (fallbackModel != null) d.put("fallback", fallbackModel);
            if (!d.has("title")) d.put("title", "");
            return d;
        } catch (JSONException e) {
            throw new Failure("format", "Dossier unlesbar.");
        }
    }

    // =================================================================== Hilfen

    private static final String DOSSIER_SCHEMA = "{\"type\":\"object\",\"additionalProperties\":false,"
        + "\"required\":[\"title\",\"overview\",\"keyPoints\",\"concepts\",\"timeline\",\"openQuestions\",\"uniqueBits\","
        + "\"consensus\",\"disagreements\",\"sources\",\"videoOverlap\",\"watchFirst\"],"
        + "\"properties\":{"
        + "\"title\":{\"type\":\"string\"},\"overview\":{\"type\":\"string\"},"
        + "\"keyPoints\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"additionalProperties\":false,\"required\":[\"text\",\"refs\",\"neu\"],"
        + "\"properties\":{\"text\":{\"type\":\"string\"},\"refs\":{\"type\":\"array\",\"items\":{\"type\":\"integer\"}},\"neu\":{\"type\":\"boolean\"}}}},"
        + "\"concepts\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"additionalProperties\":false,\"required\":[\"term\",\"explain\"],"
        + "\"properties\":{\"term\":{\"type\":\"string\"},\"explain\":{\"type\":\"string\"}}}},"
        + "\"timeline\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"additionalProperties\":false,\"required\":[\"date\",\"text\"],"
        + "\"properties\":{\"date\":{\"type\":\"string\"},\"text\":{\"type\":\"string\"}}}},"
        + "\"openQuestions\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},"
        + "\"uniqueBits\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"additionalProperties\":false,\"required\":[\"text\",\"i\"],"
        + "\"properties\":{\"text\":{\"type\":\"string\"},\"i\":{\"type\":\"integer\"}}}},"
        + "\"consensus\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},"
        + "\"disagreements\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},"
        + "\"sources\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"additionalProperties\":false,"
        + "\"required\":[\"i\",\"title\",\"url\",\"outlet\",\"type\",\"date\",\"infoScore\",\"overlap\",\"niche\",\"unique\",\"take\"],"
        + "\"properties\":{\"i\":{\"type\":\"integer\"},\"title\":{\"type\":\"string\"},\"url\":{\"type\":\"string\"},\"outlet\":{\"type\":\"string\"},"
        + "\"type\":{\"type\":\"string\",\"enum\":[\"artikel\",\"video\",\"reddit\",\"studie\",\"blog\",\"offiziell\",\"sonstiges\"]},"
        + "\"date\":{\"type\":\"string\"},\"infoScore\":{\"type\":\"integer\"},\"overlap\":{\"type\":\"integer\"},\"niche\":{\"type\":\"boolean\"},"
        + "\"unique\":{\"type\":\"string\"},\"take\":{\"type\":\"string\"}}}},"
        + "\"videoOverlap\":{\"type\":\"string\"},"
        + "\"watchFirst\":{\"type\":\"object\",\"additionalProperties\":false,\"required\":[\"i\",\"why\"],"
        + "\"properties\":{\"i\":{\"type\":\"integer\"},\"why\":{\"type\":\"string\"}}}}}";

    private static BetaJsonOutputFormat jsonFormat(String schema) {
        try {
            JSONObject o = new JSONObject(schema);
            BetaJsonOutputFormat.Schema.Builder sb = BetaJsonOutputFormat.Schema.builder();
            for (Iterator<String> k = o.keys(); k.hasNext(); ) {
                String key = k.next();
                sb.putAdditionalProperty(key, JsonValue.from(plain(o.get(key))));
            }
            return BetaJsonOutputFormat.builder().schema(sb.build()).build();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** org.json → Map/List, damit das SDK es als JSON weitergeben kann. */
    private static Object plain(Object v) throws JSONException {
        if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v;
            Map<String, Object> m = new LinkedHashMap<>();
            for (Iterator<String> k = o.keys(); k.hasNext(); ) {
                String key = k.next();
                m.put(key, plain(o.get(key)));
            }
            return m;
        }
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            List<Object> l = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) l.add(plain(a.get(i)));
            return l;
        }
        return v;
    }

    private static boolean isStop(BetaMessage m, BetaStopReason r) {
        return m.stopReason().map(s -> s.asString().equals(r.asString())).orElse(false);
    }

    private void checkStop(BetaMessage m) throws Failure {
        if (isStop(m, BetaStopReason.REFUSAL))
            throw new Failure("refusal", HAIKU.equals(model)
                ? "Haiku hat diese Anfrage aus Sicherheitsgründen abgelehnt. Bei Haiku springt kein anderes Modell ein – mit Opus 5.5 klappt es meist."
                : "Claude hat diese Anfrage aus Sicherheitsgründen abgelehnt.");
        if (isStop(m, BetaStopReason.MODEL_CONTEXT_WINDOW_EXCEEDED))
            throw new Failure("toolong", "Das war zu viel Text auf einmal. Bitte mit weniger Inhalt versuchen.");
    }

    private static String text(BetaMessage m) {
        StringBuilder sb = new StringBuilder();
        for (BetaContentBlock b : m.content()) b.text().ifPresent(t -> sb.append(t.text()));
        return sb.toString();
    }

    /** Sucht im Text das (letzte) JSON-Objekt, das das erwartete Feld enthält. */
    static JSONObject extractJson(String text, String mustHave) {
        if (text == null) return null;
        String s = text.replace("```json", "").replace("```", "").trim();
        int tries = 0;
        for (int end = s.lastIndexOf('}'); end > 0 && tries < 40; end = s.lastIndexOf('}', end - 1)) {
            for (int start = s.indexOf('{'); start >= 0 && start < end && tries < 40; start = s.indexOf('{', start + 1)) {
                tries++;
                try {
                    JSONObject o = new JSONObject(s.substring(start, end + 1));
                    if (mustHave == null || o.has(mustHave)) return o;
                } catch (JSONException ignored) {
                }
            }
        }
        return null;
    }

    /**
     * Inhalt einer pausierten Antwort für die Fortsetzung. Ist mitten in der Antwort ein anderes
     * Modell eingesprungen, bleiben vor der letzten Übergabestelle nur Text, vollständige
     * Werkzeug-Paare und die Übergabe-Markierung selbst stehen; so verlangt es die API.
     * Ohne Modellwechsel geht alles unverändert zurück.
     */
    static List<BetaContentBlockParam> echo(List<BetaContentBlock> content) {
        int last = -1;
        Set<String> answered = new HashSet<>();
        for (int i = 0; i < content.size(); i++) {
            BetaContentBlock c = content.get(i);
            if (c.isFallback()) last = i;
            String id = resultOf(c);
            if (id != null) answered.add(id);
        }
        List<BetaContentBlockParam> out = new ArrayList<>();
        for (int i = 0; i < content.size(); i++) {
            BetaContentBlock c = content.get(i);
            boolean keep = i >= last || c.isText() || resultOf(c) != null
                || (c.isServerToolUse() && answered.contains(c.asServerToolUse().id()));
            if (keep) out.add(c.toParam());
        }
        return out;
    }

    /** Die tool_use_id, wenn der Block das Ergebnis eines Server-Werkzeugs ist, sonst null. */
    private static String resultOf(BetaContentBlock c) {
        if (c.isWebSearchToolResult()) return c.asWebSearchToolResult().toolUseId();
        if (c.isWebFetchToolResult()) return c.asWebFetchToolResult().toolUseId();
        if (c.isCodeExecutionToolResult()) return c.asCodeExecutionToolResult().toolUseId();
        if (c.isBashCodeExecutionToolResult()) return c.asBashCodeExecutionToolResult().toolUseId();
        if (c.isTextEditorCodeExecutionToolResult()) return c.asTextEditorCodeExecutionToolResult().toolUseId();
        return null;
    }

    /** Modell, das nach einer Ablehnung eingesprungen ist (sonst null). */
    String fallbackModel;

    private void count(BetaMessage m) {
        BetaUsage u = m.usage();
        double usd = 0;
        long tokens = 0;
        // Bei Server-Werkzeugen und nach einem Modellwechsel steht jeder Durchgang einzeln in den Iterationen
        for (BetaUsage.Iteration it : u.iterations().orElse(Collections.emptyList())) {
            if (it.isMessage()) {
                BetaMessageIterationUsage x = it.asMessage();
                String who = x.model().map(Model::asString).orElse(model);
                usd += usd(who, x.inputTokens(), x.outputTokens(), x.cacheCreationInputTokens(), x.cacheReadInputTokens());
                tokens += x.inputTokens() + x.outputTokens();
            } else if (it.isFallbackMessage()) {
                // Ein anderes Claude-Modell ist eingesprungen; es kostet seine eigenen Preise
                BetaFallbackMessageIterationUsage f = it.asFallbackMessage();
                fallbackModel = f.model().asString();
                usd += usd(fallbackModel, f.inputTokens(), f.outputTokens(), f.cacheCreationInputTokens(), f.cacheReadInputTokens());
                tokens += f.inputTokens() + f.outputTokens();
            }
        }
        // Ohne Einzelaufstellung zählen die Gesamtwerte der Antwort
        if (tokens == 0) usd = usd(m.model().asString(), u.inputTokens(), u.outputTokens(),
            u.cacheCreationInputTokens().orElse(0L), u.cacheReadInputTokens().orElse(0L));
        tokUsd += usd;
    }

    private static double usd(String model, long in, long out, long cacheWrite, long cacheRead) {
        double[] p = price(model);
        // Haiku kostet das Fünffache, sobald eine Anfrage mehr als 100.000 Tokens Eingabe hat
        if (model != null && model.startsWith(HAIKU) && in + cacheWrite + cacheRead > 100_000) p = new double[]{0.50, 2.50, 0.05};
        return (in * p[0] + cacheWrite * p[0] * 1.25 + cacheRead * p[2] + out * p[1]) / 1e6;
    }

    /** Geschätzte Kosten in US-Dollar für alles bisher in diesem Auftrag. */
    double cost() {
        double usd = tokUsd + searches * SEARCH_USD;
        return Math.round(usd * 10000) / 10000.0;
    }

    static String normUrl(String u) {
        if (u == null) return "";
        String s = u.trim().toLowerCase(Locale.ROOT).replaceFirst("^https?://", "").replaceFirst("^www\\.", "");
        int h = s.indexOf('#');
        if (h >= 0) s = s.substring(0, h);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    static String host(String u) {
        String s = u == null ? "" : u.replaceFirst("(?i)^https?://", "").replaceFirst("^www\\.", "");
        int i = s.indexOf('/');
        return i > 0 ? s.substring(0, i) : s;
    }

    static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + " …";
    }

    /** Übersetzt Fehler des SDK in verständliche Meldungen. */
    private Failure explain(RuntimeException e) {
        if (cancelled) return new Failure("cancelled", "Abgebrochen.");
        if (e instanceof UnauthorizedException)
            return new Failure("key", "Der API-Schlüssel wird nicht akzeptiert. Prüfe ihn in den Einstellungen.", e);
        if (e instanceof PermissionDeniedException)
            return new Failure("permission", "Dieser API-Schlüssel darf das nicht. Für den Deep Dive muss die Websuche in der Claude Console "
                + "(Einstellungen → Privacy) erlaubt sein.", e);
        if (e instanceof NotFoundException)
            return new Failure("model", "Das gewählte Modell ist mit diesem Schlüssel nicht verfügbar. Wähle in den Einstellungen ein anderes.", e);
        if (e instanceof RateLimitException)
            return new Failure("rate", "Zu viele Anfragen in kurzer Zeit. Bitte eine Minute warten.", e);
        if (e instanceof OverloadedException || e instanceof ServiceUnavailableException || e instanceof InternalServerException)
            return new Failure("busy", "Claude ist gerade überlastet. Bitte gleich noch einmal versuchen.", e);
        if (e instanceof BadRequestException) {
            String msg = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
            if (msg.contains("credit balance"))
                return new Failure("credit", "Dein Guthaben in der Claude Console ist aufgebraucht. Lade es unter console.anthropic.com auf.", e);
            return new Failure("request", "Claude hat die Anfrage abgelehnt: " + clip(e.getMessage(), 200), e);
        }
        if (e instanceof SseException)
            return new Failure("busy", "Claude hat die Antwort abgebrochen. Bitte noch einmal versuchen.", e);
        if (e instanceof AnthropicServiceException)
            return new Failure("api", "Fehler bei Claude (" + ((AnthropicServiceException) e).statusCode() + "). Bitte später noch einmal versuchen.", e);
        if (e instanceof AnthropicIoException)
            return new Failure("network", "Keine Verbindung zu Claude. Bist du online?", e);
        return new Failure("error", "Unerwarteter Fehler: " + clip(String.valueOf(e.getMessage()), 160), e);
    }
}
