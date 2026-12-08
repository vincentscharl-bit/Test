# Brain Dump – Android-App

Eine schlanke Android-App für die **Brain-Dump-Mindmap** aus „Mein Schmierzettel“ –
plus **Screenshots per Sprachbefehl**, egal ob du gerade YouTube schaust oder im Browser bist,
**Sprachaufnahmen direkt im Fenster** und auf Wunsch **Stichpunkte** und **Deep Dives** mit Claude.

> „Brain Dump, Uni“ → Screenshot vom aktuellen Bildschirm landet sofort im Thema „Uni“.

Spracherkennung und Mitschrift laufen **offline auf dem Handy** (Vosk). Ins Internet geht die App nur,
wenn du „Stichpunkte“ oder „Deep Dive“ antippst – mit deinem eigenen Claude-API-Schlüssel und nur zu
`api.anthropic.com`. Ohne Schlüssel bleibt alles auf dem Gerät.

## Was die App kann

- **Mindmap** wie im Original: Themen-Wolken, Fenster mit Text/Bildern/Audio, Linien, Farben,
  Zoomen (zwei Finger), Verschieben, Reinzoomen in ein Thema, Doppeltipp = neues Fenster.
- **Audio im Fenster aufnehmen**: Fenster öffnen → „Aufnehmen“. Die App schreibt live mit (offline),
  auch wenn du zwischendurch in eine andere App wechselst (Benachrichtigung mit „Stopp & speichern“).
  Vorhandene Audiodateien lassen sich nachträglich abschreiben („Nur abschreiben“).
- **Stichpunkte**: Aus einer Aufnahme macht Claude kurze, prägnante Stichpunkte; sie landen direkt
  unter der Aufnahme im Fenster. Das Transkript bleibt aufklappbar und lässt sich korrigieren.
- **Deep Dive** zu jedem Thema (Überbegriff) und jedem Fenster: Claude sucht im Netz nach Artikeln,
  Videos, Reddit-Diskussionen und Studien, liest die besten Treffer und baut ein Dossier –
  Überblick, „Fang hier an“, das Wichtigste mit Quellen-Nummern, Begriffe, Zeitleiste, worin sich die
  Quellen einig sind und wo nicht, was nur eine Quelle bringt, offene Fragen und ein **Quellen-Check**
  (Infogehalt, Überschneidung, ob die Quelle wirklich gefunden wurde). Läuft im Hintergrund weiter.
  „Aktualisieren“ sucht erneut und markiert, was **neu** ist; „Als Fenster ablegen“ legt das Dossier
  in die Mindmap. Das Dossier-Symbol am Thema/Fenster öffnet es wieder.
- **Sprachbefehle** (auch im Hintergrund, über jeder App):
  - „**Brain Dump, Uni**“ → Screenshot direkt ins Thema „Uni“
  - „**Brain Dump**“ … *Piep, das Video pausiert kurz* … „**Uni**“ → erst Screenshot, dann Thema sagen
    („**Eingang**“ = Sammelstelle, „**Abbrechen**“ = verwerfen)
  - „**Brain Dump, neues Thema Anatomie**“ → legt das Thema an und den Screenshot hinein
- Nach jedem Screenshot: Benachrichtigung mit Vorschau und **Rückgängig**.
- Beim Browser wird die angezeigte Seitenadresse gespeichert (je nach Browser oft nur die Domain; „Seite öffnen“),
  bei YouTube wenn möglich der Videotitel.
- **Teilen → „In den Brain Dump“** aus Galerie oder anderen Apps, danach Thema antippen.
- Optional: schwebender Bedienungshilfe-Knopf für Screenshots ohne Stimme.
- Schnelleinstellungs-Kachel „Brain Dump hört zu“ zum schnellen An/Aus.
- **Sicherung** als ZIP-Datei speichern und wiederherstellen.

## Installieren (Android 11 oder neuer)

1. `BrainDump.apk` aufs Handy laden und öffnen. Android fragt einmalig, ob du Apps aus dieser Quelle
   installieren willst → erlauben.
2. App öffnen – die Einrichtung startet von selbst:
   1. **Mikrofon erlauben**
   2. **Screenshot-Dienst einschalten**: Bedienungshilfen → „Brain Dump Screenshots“ → an.
      Ist der Schalter **ausgegraut** („Eingeschränkte Einstellung“)? Dann:
      *Einstellungen → Apps → Brain Dump → ⋮ (oben rechts) → „Eingeschränkte Einstellungen zulassen“*,
      danach nochmal versuchen. (Das macht Android bei allen Apps, die nicht aus dem Play Store kommen.)
   3. **Benachrichtigungen erlauben**
   4. Optional: **Akku nicht einschränken**, damit Android das Zuhören nicht beendet.
3. Oben auf „**Zuhören**“ schalten. Fertig.

**Update von einer älteren Version:** einfach drüberinstallieren – deine Mindmap bleibt erhalten.

Tipps:
- Beim allerersten Start wird das Sprachmodell entpackt (ca. 20 Sekunden).
- Bei ausgeschaltetem Bildschirm pausiert das Zuhören automatisch (spart Akku).
- Wird ein Thema nicht erkannt (z. B. Abkürzungen), im Thema auf den Titel tippen und unter
  „Sprachbefehl“ eintragen, wie du es aussprichst (z. B. „ka i“).
- Reagiert die App zu oft bzw. zu selten: Einstellungen → Empfindlichkeit (Streng / Normal / Locker).

## Claude einrichten (für Stichpunkte und Deep Dive)

1. Auf [console.anthropic.com](https://console.anthropic.com/settings/keys) anmelden (eigenes Konto,
   getrennt von claude.ai und vom Claude-Abo), Guthaben aufladen und unter **API Keys** einen
   Schlüssel erstellen.
2. In der App: **Einstellungen → Claude** → Schlüssel einfügen → „Speichern“. Die App testet die
   Verbindung gleich mit.
3. Fertig. Ab Werk schreibt **Opus 5.5** die Stichpunkte (beste Qualität, kostet nur Cents) und
   **Haiku 5.5** macht den Deep Dive (am günstigsten). Beides lässt sich in den Einstellungen getrennt
   ändern, das Modell für den Deep Dive auch beim Start für einen einzelnen Lauf; dort wählst du
   auch den Umfang (kompakt oder gründlich).

Ungefähre Kosten pro Lauf (bezahlt wird nach Verbrauch über die Console; nach jedem Deep Dive steht
die geschätzte Summe im Dossier):

| Modell | Stichpunkte | Deep Dive kompakt | Deep Dive gründlich |
|---|---|---|---|
| Opus 5.5 (beste Qualität; ab Werk für Stichpunkte) | 1–5 ct | 0,30–0,80 $ | 0,50–1,50 $ |
| Sonnet 5.5 | 1–2 ct | 0,20–0,45 $ | 0,30–0,80 $ |
| Haiku 5.5 (am günstigsten; ab Werk für den Deep Dive) | unter 0,1 ct | 0,08–0,12 $ | 0,12–0,20 $ |

Lehnen Opus oder Sonnet eine Anfrage aus Sicherheitsgründen ab (selten, etwa bei manchen Biologie-
oder IT-Sicherheitsthemen), springt automatisch ein anderes Claude-Modell ein. Das steht dann beim
Ergebnis („Hier ist … eingesprungen“). Bei Haiku gibt es das nicht: Lehnt Haiku einen Deep Dive ab,
bietet die App „Mit Opus 5.5 nochmal“ an.

**Ohne Schlüssel** geht es auch: „An Claude-App“ schickt den Text samt fertiger Anweisung an die
Claude-App, „Kopieren“ legt beides in die Zwischenablage – dann läuft es über dein Claude-Abo statt
über die API.

## Datenschutz

- Kein Konto, keine Werbung, keine Analyse.
- Internet nur für Stichpunkte und Deep Dive, und nur zu `api.anthropic.com`. Dabei geht Text an
  Anthropic: für Stichpunkte das Transkript, für den Deep Dive das Thema und – wenn eingeschaltet –
  der Text der Fenster als Kontext. Audio, Bilder und Screenshots verlassen das Handy nicht.
- Der API-Schlüssel liegt verschlüsselt (Android-Keystore) nur auf deinem Handy.
- Der Screenshot-Dienst (Bedienungshilfe) wird nur benutzt, um nach deinem Sprachbefehl **einen**
  Screenshot zu machen und den App-Namen/die Seitenadresse zu lesen.
- Für Sprachbefehle wird das Mikrofon nur im Arbeitsspeicher ausgewertet und nie gespeichert.
  Aufnahmen, die du selbst im Fenster startest, werden als Audiodatei im App-Speicher abgelegt.
- Daten liegen im privaten App-Speicher; Android-Cloud-Backup ist ausgeschaltet –
  sichere selbst über „Sicherung speichern“.

## Selbst bauen

Voraussetzungen: JDK 17, Android SDK (Plattform 35, Build-Tools 35).

```sh
./tools/fetch-model.sh          # lädt das Sprachmodell (~46 MB, Apache-2.0) und prüft die Prüfsumme
./gradlew assembleDebug         # → app/build/outputs/apk/debug/app-debug.apk
```

Für eine signierte Release-Version eine Datei `keystore.properties` (wird nicht eingecheckt) anlegen:

```properties
storeFile=/pfad/zu/deinem/schluessel.jks
storePassword=…
keyAlias=…
keyPassword=…
```

und `./gradlew assembleRelease` ausführen. Updates lassen sich nur mit demselben Schlüssel über eine
installierte Version drüberinstallieren.

Optional: Eine Datei `app/src/main/assets/web/seed.json` (`{"v":1,"n":[…Knoten…]}`, nicht eingecheckt)
wird beim allerersten Start als Inhalt übernommen – praktisch, um eine bestehende Mindmap mitzunehmen.

## Aufbau

| Teil | Datei |
|---|---|
| Mindmap-Oberfläche (HTML/JS, läuft im WebView) | `app/src/main/assets/web/index.html` |
| WebView, Teilen, Dateiauswahl, Sicherung | `MainActivity.java`, `Bridge.java`, `Backup.java` |
| Zuhören (Vordergrunddienst, Vosk, Ablauf der Befehle) | `VoiceService.java`, `Detector.java`, `Asr.java` |
| Screenshot + Quelle (Bedienungshilfe) | `ShotService.java` |
| Übergabe Dienste → Mindmap | `Inbox.java` |
| Aufnahme im Fenster (Vordergrunddienst, AAC, Live-Mitschrift) | `RecService.java`, `AacWriter.java` |
| Mitschrift vorhandener Audiodateien | `Transcriber.java` |
| Claude: Stichpunkte, Deep Dive mit Websuche, Kostenschätzung | `Claude.java` |
| Aufträge im Hintergrund, API-Schlüssel im Keystore | `Ai.java` |
| Schnelleinstellung, Benachrichtigungs-Knöpfe, Neustart | `ListenTile.java`, `Receiver.java`, `BootReceiver.java`, `StartActivity.java` |

Die Befehlserkennung arbeitet mit einer festen Grammatik (Befehle, deine Themen und rund 400 harmlose
Füllwörter). Füllwörter fangen Hintergrundgerede aus Videos ab, damit nicht jedes „Brain“ oder „Dampf“
einen Screenshot auslöst; Treffer müssen außerdem eine Mindest-Sicherheit erreichen.

## Lizenzen

- Spracherkennung: [Vosk](https://alphacephei.com/vosk/) (vosk-android, Modell `vosk-model-small-de-0.15`) – Apache-2.0
- [JNA](https://github.com/java-native-access/jna) – Apache-2.0 / LGPL-2.1
- [Anthropic Java SDK](https://github.com/anthropics/anthropic-sdk-java) mit OkHttp, Okio, Jackson und
  Kotlin-Standardbibliothek – Apache-2.0
- Schriften Caveat und Patrick Hand – SIL Open Font License 1.1 (`app/src/main/assets/web/fonts/`)
