# Nur ungenutzten Bibliothekscode entfernen (vor allem aus dem Claude-SDK),
# aber nichts umbenennen: Stacktraces bleiben lesbar und Reflection unberührt.
-dontobfuscate

# Eigener Code: komplett behalten (WebView-Schnittstelle, Dienste, Empfänger).
-keep class app.braindump.** { *; }

# Vosk und JNA greifen per JNI und Reflection auf ihre Klassen zu: unverändert lassen.
-keep class org.vosk.** { *; }
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-dontwarn java.awt.**

# Nur Annotationen bzw. optionale Teile von Bibliotheken des Claude-SDK, die es auf Android nicht gibt.
-dontwarn com.google.auto.value.**
