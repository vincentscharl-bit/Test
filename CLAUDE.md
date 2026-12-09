# Brain Dump (Android)
- Bauen: `./tools/fetch-model.sh` (einmalig, lädt Vosk-Modell), dann `./gradlew assembleDebug`.
- Voraussetzung: JDK 17, Android SDK 35. `local.properties` ist gitignored.
- Das Sprachmodell (~46 MB) ist gitignored und nicht im Repo.
- API-Schlüssel nur im Android-Keystore (`Ai.java`), nie ins Repo.
- Es gibt keine Tests (`app/src/test` fehlt).
