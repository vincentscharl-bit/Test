package app.braindump;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Eingangskorb zwischen den Hintergrund-Diensten und der Mindmap-Oberfläche.
 * Screenshots landen hier als <id>.jpg + <id>.json; die Oberfläche holt sie ab
 * und setzt sie ins richtige Thema.
 */
final class Inbox {
    private Inbox() {}

    static final int MAX_SIDE = 2000;
    /** Wird aufgerufen, wenn sich der Eingangskorb ändert (die App aktualisiert sich dann sofort). */
    static volatile Runnable onChange;

    private static File dir(Context c) { return Store.dir(c, "inbox"); }

    static Bitmap fit(Bitmap src, int maxSide) {
        int w = src.getWidth(), h = src.getHeight();
        float k = Math.min(1f, maxSide / (float) Math.max(w, h));
        if (k >= 1f) return src;
        return Bitmap.createScaledBitmap(src, Math.max(1, Math.round(w * k)), Math.max(1, Math.round(h * k)), true);
    }

    /** Speichert einen Screenshot; meta enthält Thema, Quelle usw. Gibt die id zurück. */
    static synchronized String addShot(Context c, Bitmap bmp, JSONObject meta) throws IOException {
        String id = meta.optString("id", "");
        if (!Store.safeName(id)) id = Store.newId();
        Bitmap b = fit(bmp, MAX_SIDE);
        File img = new File(dir(c), id + ".jpg");
        try (FileOutputStream out = new FileOutputStream(img)) {
            if (!b.compress(Bitmap.CompressFormat.JPEG, 82, out)) throw new IOException("compress");
        }
        try {
            meta.put("id", id);
            meta.put("file", id + ".jpg");
            meta.put("w", b.getWidth());
            meta.put("h", b.getHeight());
            if (!meta.has("ts")) meta.put("ts", System.currentTimeMillis());
            if (!meta.has("kind")) meta.put("kind", "voice");
        } catch (JSONException e) {
            throw new IOException(e);
        }
        if (b != bmp) b.recycle();
        Store.writeText(new File(dir(c), id + ".json"), meta.toString());
        changed();
        return id;
    }

    /** Ein Bild, das über „Teilen“ an die App geschickt wurde. */
    static String addShared(Context c, Uri uri, long ts) throws IOException {
        ImageDecoder.Source src = ImageDecoder.createSource(c.getContentResolver(), uri);
        Bitmap bmp = ImageDecoder.decodeBitmap(src, (dec, info, s) -> {
            int w = info.getSize().getWidth(), h = info.getSize().getHeight();
            float k = Math.min(1f, MAX_SIDE / (float) Math.max(w, h));
            if (k < 1f) dec.setTargetSize(Math.max(1, Math.round(w * k)), Math.max(1, Math.round(h * k)));
            dec.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
        });
        JSONObject m = new JSONObject();
        try {
            m.put("kind", "share");
            m.put("ts", ts);
        } catch (JSONException e) {
            throw new IOException(e);
        }
        Bitmap flat = bmp;
        if (bmp.hasAlpha()) {
            // Durchsichtiges (z. B. PNG) auf Weiß legen, sonst wird es im JPEG schwarz
            flat = Bitmap.createBitmap(bmp.getWidth(), bmp.getHeight(), Bitmap.Config.ARGB_8888);
            android.graphics.Canvas cv = new android.graphics.Canvas(flat);
            cv.drawColor(android.graphics.Color.WHITE);
            cv.drawBitmap(bmp, 0, 0, null);
            bmp.recycle();
        }
        try {
            return addShot(c, flat, m);
        } finally {
            flat.recycle();
        }
    }

    static synchronized String listJson(Context c) {
        File[] fs = dir(c).listFiles((d, n) -> n.endsWith(".json"));
        List<JSONObject> out = new ArrayList<>();
        if (fs != null) {
            for (File f : fs) {
                String s = Store.readText(f);
                if (s == null) continue;
                try {
                    JSONObject o = new JSONObject(s);
                    if (new File(dir(c), o.optString("file")).isFile()) out.add(o);
                    else f.delete();
                } catch (JSONException e) {
                    f.delete();
                }
            }
        }
        out.sort((a, b) -> Long.compare(a.optLong("ts"), b.optLong("ts")));
        JSONArray arr = new JSONArray();
        for (JSONObject o : out) arr.put(o);
        return arr.toString();
    }

    static synchronized boolean has(Context c, String id) {
        return Store.safeName(id) && new File(dir(c), id + ".json").isFile();
    }

    /** Verschiebt das Bild in die Mediensammlung; gibt den neuen Dateinamen zurück ("" wenn weg). */
    static synchronized String claim(Context c, String id) {
        if (!Store.safeName(id)) return "";
        File img = new File(dir(c), id + ".jpg");
        File js = new File(dir(c), id + ".json");
        if (!img.isFile()) { js.delete(); return ""; }
        String name = "s" + id + ".jpg";
        File dst = new File(Store.dir(c, "media"), name);
        if (!img.renameTo(dst)) return "";
        js.delete();
        return name;
    }

    static synchronized void drop(Context c, String id) {
        if (!Store.safeName(id)) return;
        new File(dir(c), id + ".jpg").delete();
        new File(dir(c), id + ".json").delete();
        changed();
    }

    /** Rückgängig aus der Benachrichtigung. */
    static synchronized void undo(Context c, String id) {
        if (!Store.safeName(id)) return;
        if (has(c, id)) { drop(c, id); return; }
        SharedPreferences p = Store.prefs(c);
        Set<String> s = new HashSet<>(p.getStringSet("undo", new HashSet<>()));
        s.add(id);
        p.edit().putStringSet("undo", s).apply();
        changed();
    }

    static synchronized String takeUndos(Context c) {
        SharedPreferences p = Store.prefs(c);
        Set<String> s = p.getStringSet("undo", new HashSet<>());
        JSONArray arr = new JSONArray();
        for (String x : s) arr.put(x);
        if (!s.isEmpty()) p.edit().remove("undo").apply();
        return arr.toString();
    }

    static synchronized void clearAll(Context c) {
        Store.deleteTree(dir(c));
        Store.prefs(c).edit().remove("undo").apply();
    }

    static List<String> ids(Context c) {
        String[] n = dir(c).list((d, x) -> x.endsWith(".json"));
        List<String> out = new ArrayList<>();
        if (n != null) for (String x : Arrays.asList(n)) out.add(x.substring(0, x.length() - 5));
        return out;
    }

    private static void changed() {
        Runnable r = onChange;
        if (r != null) r.run();
    }
}
