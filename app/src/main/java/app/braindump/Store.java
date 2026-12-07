package app.braindump;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/** Kleine Datei-Helfer: alles liegt im privaten App-Speicher. */
final class Store {
    private Store() {}

    static final String PREFS = "bd";
    private static final SecureRandom RND = new SecureRandom();

    static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static File dir(Context c, String name) {
        File d = new File(c.getFilesDir(), name);
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    static File stateFile(Context c) { return new File(c.getFilesDir(), "state.json"); }

    static String newId() {
        String t = Long.toString(System.currentTimeMillis(), 36);
        StringBuilder sb = new StringBuilder(t);
        String abc = "abcdefghijklmnopqrstuvwxyz0123456789";
        for (int i = 0; i < 6; i++) sb.append(abc.charAt(RND.nextInt(abc.length())));
        return sb.toString();
    }

    /** Nur harmlose Dateinamen (keine Pfade). */
    static boolean safeName(String n) {
        return n != null && n.matches("[A-Za-z0-9_-]{1,80}(\\.[a-z0-9]{1,5})?");
    }

    static byte[] readBytes(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[64 * 1024];
        int n;
        while ((n = in.read(b)) > 0) bo.write(b, 0, n);
        return bo.toByteArray();
    }

    static String readText(File f) {
        if (!f.isFile()) return null;
        try (InputStream in = new FileInputStream(f)) {
            return new String(readBytes(in), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    static void writeAtomic(File f, byte[] data) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.getFD().sync();
        }
        if (!tmp.renameTo(f)) {
            // renameTo ersetzt auf Android vorhandene Dateien; falls nicht: löschen und erneut
            f.delete();
            if (!tmp.renameTo(f)) throw new IOException("rename failed");
        }
    }

    static void writeText(File f, String s) throws IOException {
        writeAtomic(f, s.getBytes(StandardCharsets.UTF_8));
    }

    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] b = new byte[64 * 1024];
        int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
    }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }

    static String jsonStr(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch); // Umlaute roh lassen: Vosk ignoriert Unicode-Escapes
            }
        }
        return sb.append('"').toString();
    }
}
