package app.braindump;

import android.content.Context;
import android.net.Uri;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Sicherung als ZIP: state.json + media/… (zum Umziehen auf ein neues Handy). */
final class Backup {
    private Backup() {}

    static String export(Context c, Uri uri) throws IOException {
        String state = Store.readText(Store.stateFile(c));
        if (state == null) throw new IOException("Noch nichts gespeichert");
        int files = 0;
        try (OutputStream os = c.getContentResolver().openOutputStream(uri, "w");
             ZipOutputStream z = new ZipOutputStream(os)) {
            if (os == null) throw new IOException("Datei nicht beschreibbar");
            JSONObject man = new JSONObject();
            try {
                man.put("app", "braindump");
                man.put("v", 1);
                man.put("ts", System.currentTimeMillis());
            } catch (Exception ignored) {
            }
            put(z, "manifest.json", man.toString().getBytes(StandardCharsets.UTF_8));
            put(z, "state.json", state.getBytes(StandardCharsets.UTF_8));
            File[] media = Store.dir(c, "media").listFiles();
            if (media != null) for (File f : media) {
                if (!f.isFile() || !Store.safeName(f.getName())) continue;
                z.putNextEntry(new ZipEntry("media/" + f.getName()));
                try (InputStream in = new FileInputStream(f)) { Store.copy(in, z); }
                z.closeEntry();
                files++;
            }
        }
        return files == 1 ? "1 Bild/Datei" : files + " Bilder/Dateien";
    }

    private static void put(ZipOutputStream z, String name, byte[] data) throws IOException {
        z.putNextEntry(new ZipEntry(name));
        z.write(data);
        z.closeEntry();
    }

    static void restore(Context c, Uri uri) throws IOException {
        File tmp = new File(c.getFilesDir(), "import_tmp");
        Store.deleteTree(tmp);
        File tmpMedia = new File(tmp, "media");
        tmpMedia.mkdirs();
        boolean man = false;
        String state = null;
        try (InputStream is = c.getContentResolver().openInputStream(uri);
             ZipInputStream z = new ZipInputStream(is)) {
            if (is == null) throw new IOException("Datei nicht lesbar");
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                String n = e.getName();
                if (e.isDirectory()) continue;
                if (n.equals("manifest.json")) {
                    JSONObject o = new JSONObject(new String(Store.readBytes(z), StandardCharsets.UTF_8));
                    man = "braindump".equals(o.optString("app"));
                } else if (n.equals("state.json")) {
                    state = new String(Store.readBytes(z), StandardCharsets.UTF_8);
                    new JSONObject(state); // muss gültiges JSON sein
                } else if (n.startsWith("media/") && Store.safeName(n.substring(6))) {
                    try (FileOutputStream fo = new FileOutputStream(new File(tmpMedia, n.substring(6)))) { Store.copy(z, fo); }
                }
            }
        } catch (org.json.JSONException e) {
            Store.deleteTree(tmp);
            throw new IOException("Die Sicherung ist beschädigt");
        }
        if (!man || state == null) {
            Store.deleteTree(tmp);
            throw new IOException("Das ist keine Brain-Dump-Sicherung");
        }
        File media = new File(c.getFilesDir(), "media");
        File old = new File(c.getFilesDir(), "media_old");
        Store.deleteTree(old);
        if (media.exists() && !media.renameTo(old)) throw new IOException("Konnte alte Daten nicht verschieben");
        if (!tmpMedia.renameTo(media)) { old.renameTo(media); throw new IOException("Konnte Bilder nicht übernehmen"); }
        Store.writeText(Store.stateFile(c), state);
        Store.deleteTree(old);
        Store.deleteTree(tmp);
    }
}
