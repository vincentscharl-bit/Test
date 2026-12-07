# Brain Dump – Android-App

Eine schlanke Android-App, die nur eines kann: die **Brain-Dump-Mindmap** aus „Mein Schmierzettel“ –
plus **Screenshots per Sprachbefehl**, egal ob du gerade YouTube schaust oder im Browser bist.

> „Brain Dump, Uni“ → Screenshot vom aktuellen Bildschirm landet sofort im Thema „Uni“.

Alles läuft **offline auf dem Handy**: Die Spracherkennung (Vosk) braucht kein Internet,
die App hat nicht einmal die Internet-Berechtigung. Nichts verlässt dein Gerät.

## Was die App kann

- **Mindmap** wie im Original: Themen-Wolken, Fenster mit Text/Bildern/Audio, Linien, Farben,
  Zoomen (zwei Finger), Verschieben, Reinzoomen in ein Thema, Doppeltipp = neues Fenster.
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

Tipps:
- Beim allerersten Start wird das Sprachmodell entpackt (ca. 20 Sekunden).
- Bei ausgeschaltetem Bildschirm pausiert das Zuhören automatisch (spart Akku).
- Wird ein Thema nicht erkannt (z. B. Abkürzungen), im Thema auf den Titel tippen und unter
  „Sprachbefehl“ eintragen, wie du es aussprichst (z. B. „ka i“).
- Reagiert die App zu oft bzw. zu selten: Einstellungen → Empfindlichkeit (Streng / Normal / Locker).

## Datenschutz

- Keine Internet-Berechtigung, kein Konto, keine Werbung, keine Analyse.
- Der Screenshot-Dienst (Bedienungshilfe) wird nur benutzt, um nach deinem Sprachbefehl **einen**
  Screenshot zu machen und den App-Namen/die Seitenadresse zu lesen.
- Mikrofon-Audio wird nur im Arbeitsspeicher ausgewertet und nie gespeichert.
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
| Schnelleinstellung, Benachrichtigungs-Knöpfe, Neustart | `ListenTile.java`, `Receiver.java`, `BootReceiver.java`, `StartActivity.java` |

Die Befehlserkennung arbeitet mit einer festen Grammatik (Befehle, deine Themen und rund 400 harmlose
Füllwörter). Füllwörter fangen Hintergrundgerede aus Videos ab, damit nicht jedes „Brain“ oder „Dampf“
einen Screenshot auslöst; Treffer müssen außerdem eine Mindest-Sicherheit erreichen.

## Lizenzen

- Spracherkennung: [Vosk](https://alphacephei.com/vosk/) (vosk-android, Modell `vosk-model-small-de-0.15`) – Apache-2.0
- [JNA](https://github.com/java-native-access/jna) – Apache-2.0 / LGPL-2.1
- Schriften Caveat und Patrick Hand – SIL Open Font License 1.1 (`app/src/main/assets/web/fonts/`)
