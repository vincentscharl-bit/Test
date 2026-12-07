package app.braindump;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.provider.MediaStore;
import android.view.View;
import android.webkit.ConsoleMessage;
import android.webkit.MimeTypeMap;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Zeigt die Mindmap (HTML aus den App-Assets) und verbindet sie mit den Diensten. */
public class MainActivity extends Activity {

    static final String HOST = "appassets.androidplatform.net";
    static final int RQ_FILE = 1, RQ_EXPORT = 2, RQ_IMPORT = 3, RQ_PERM = 4;

    WebView web;
    private ValueCallback<Uri[]> fileCb;
    private boolean pageReady;
    private final List<String> queue = new ArrayList<>();
    final ExecutorService bg = Executors.newSingleThreadExecutor();
    private Runnable inboxCb;
    private VoiceService.Events eventsCb;
    private RecService.Events recCb;
    private Ai.Events aiCb;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        boolean debug = (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        WebView.setWebContentsDebuggingEnabled(debug);
        web = new WebView(this);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setBackgroundColor(getColor(R.color.paper));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setTextZoom(100);
        s.setSupportZoom(false);
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());
        web.addJavascriptInterface(new Bridge(this), "Android");
        setContentView(web);
        // Alle Daten liegen in Dateien; die Seite wird immer frisch geladen.
        web.loadUrl("https://" + HOST + "/web/index.html");
        Inbox.onChange = inboxCb = () -> js("window.__native&&__native('inbox')");
        VoiceService.events = eventsCb = (type, data) -> js("window.__native&&__native(" + Store.jsonStr(type) + "," + Store.jsonStr(data) + ")");
        RecService.events = recCb = json -> js("window.__native&&__native('rec'," + Store.jsonStr(json) + ")");
        Ai.events = aiCb = json -> js("window.__native&&__native('ai'," + Store.jsonStr(json) + ")");
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
        js("window.__native&&__native('resume')");
        ListenTile.refresh(this);
    }

    @Override
    protected void onPause() {
        js("window.__native&&__native('pause')");
        web.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        // Nur die eigenen Verbindungen lösen (eine neuere Instanz könnte schon laufen)
        if (Inbox.onChange == inboxCb) Inbox.onChange = null;
        if (VoiceService.events == eventsCb) VoiceService.events = null;
        if (RecService.events == recCb) RecService.events = null;
        if (Ai.events == aiCb) Ai.events = null;
        bg.shutdown();
        web.destroy();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (!pageReady) { moveTaskToBack(true); return; }
        web.evaluateJavascript("window.__back?String(__back()):'false'", v -> {
            if (v == null || !v.contains("true")) moveTaskToBack(true);
        });
    }

    // ------------------------------------------------------------------ JS-Aufrufe

    void js(String code) {
        runOnUiThread(() -> {
            if (web == null) return;
            if (pageReady) web.evaluateJavascript(code, null);
            else queue.add(code);
        });
    }

    void pageReady() {
        runOnUiThread(() -> {
            pageReady = true;
            for (String c : queue) web.evaluateJavascript(c, null);
            queue.clear();
        });
    }

    // ------------------------------------------------------------------ Teilen, Benachrichtigungen

    private void handleIntent(Intent i) {
        if (i == null) return;
        String a = i.getAction();
        if (Intent.ACTION_SEND.equals(a) || Intent.ACTION_SEND_MULTIPLE.equals(a)) {
            List<Uri> uris = new ArrayList<>();
            if (Intent.ACTION_SEND.equals(a)) {
                Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM);
                if (u != null) uris.add(u);
            } else {
                ArrayList<Parcelable> l = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (l != null) for (Parcelable p : l) if (p instanceof Uri) uris.add((Uri) p);
            }
            if (uris.isEmpty() && i.getClipData() != null) {
                ClipData cd = i.getClipData();
                for (int k = 0; k < cd.getItemCount(); k++) if (cd.getItemAt(k).getUri() != null) uris.add(cd.getItemAt(k).getUri());
            }
            setIntent(new Intent(this, MainActivity.class));
            if (uris.isEmpty()) return;
            final long ts = System.currentTimeMillis();
            bg.execute(() -> {
                int ok = 0;
                for (Uri u : uris.subList(0, Math.min(12, uris.size()))) {
                    try { Inbox.addShared(this, u, ts); ok++; } catch (IOException | RuntimeException ignored) {}
                }
                if (ok == 0) js("window.__native&&__native('toast','Das Bild konnte nicht gelesen werden.')");
            });
            return;
        }
        String show = i.getStringExtra("show");
        if (show != null) js("window.__native&&__native('show'," + Store.jsonStr(show) + ")");
        if (i.getStringExtra("setup") != null) js("window.__native&&__native('setup')");
        i.removeExtra("show");
        i.removeExtra("setup");
    }

    // ------------------------------------------------------------------ Dateiauswahl, Sicherung

    void startExport() {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip");
        String d = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.GERMANY).format(new java.util.Date());
        i.putExtra(Intent.EXTRA_TITLE, "BrainDump-Sicherung-" + d + ".zip");
        startActivityForResult(i, RQ_EXPORT);
    }

    void startImport() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/x-zip-compressed", "application/octet-stream"});
        startActivityForResult(i, RQ_IMPORT);
    }

    @Override
    protected void onActivityResult(int rq, int res, Intent data) {
        super.onActivityResult(rq, res, data);
        if (rq == RQ_FILE) {
            ValueCallback<Uri[]> cb = fileCb;
            fileCb = null;
            if (cb == null) return;
            if (res != RESULT_OK || data == null) { cb.onReceiveValue(null); return; }
            List<Uri> l = new ArrayList<>();
            ClipData cd = data.getClipData();
            if (cd != null) for (int k = 0; k < cd.getItemCount(); k++) l.add(cd.getItemAt(k).getUri());
            else if (data.getData() != null) l.add(data.getData());
            cb.onReceiveValue(l.isEmpty() ? null : l.toArray(new Uri[0]));
        } else if (rq == RQ_EXPORT && res == RESULT_OK && data != null && data.getData() != null) {
            Uri u = data.getData();
            bg.execute(() -> {
                String msg;
                try { msg = "Sicherung gespeichert (" + Backup.export(this, u) + ")."; }
                catch (IOException | RuntimeException e) { msg = "Sicherung fehlgeschlagen: " + e.getMessage(); }
                js("window.__native&&__native('toast'," + Store.jsonStr(msg) + ")");
            });
        } else if (rq == RQ_IMPORT && res == RESULT_OK && data != null && data.getData() != null) {
            Uri u = data.getData();
            bg.execute(() -> {
                try {
                    Backup.restore(this, u);
                    VoiceService.topicsChanged();
                    // Neue URL (nicht nur #…), damit die Seite wirklich neu lädt
                    runOnUiThread(() -> { pageReady = false; web.loadUrl("https://" + HOST + "/web/index.html?restored=" + System.currentTimeMillis()); });
                } catch (IOException | RuntimeException e) {
                    js("window.__native&&__native('toast'," + Store.jsonStr("Wiederherstellen fehlgeschlagen: " + e.getMessage()) + ")");
                }
            });
        }
    }

    @Override
    public void onRequestPermissionsResult(int rq, String[] p, int[] r) {
        super.onRequestPermissionsResult(rq, p, r);
        js("window.__native&&__native('perm')");
    }

    // ------------------------------------------------------------------ WebView

    private class Chrome extends WebChromeClient {
        @Override
        public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
            if (fileCb != null) fileCb.onReceiveValue(null);
            fileCb = cb;
            boolean multi = p.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE;
            String[] acc = p.getAcceptTypes();
            boolean audio = acc != null && acc.length > 0 && acc[0] != null && acc[0].startsWith("audio");
            Intent i;
            if (!audio && Build.VERSION.SDK_INT >= 33) {
                i = new Intent(MediaStore.ACTION_PICK_IMAGES);
                if (multi) i.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 10);
            } else {
                i = new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType(audio ? "audio/*" : "image/*");
                if (multi) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            try {
                startActivityForResult(i, RQ_FILE);
            } catch (RuntimeException e) {
                fileCb = null;
                return false;
            }
            return true;
        }

        @Override
        public boolean onConsoleMessage(ConsoleMessage m) {
            if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR)
                android.util.Log.w("BrainDump", m.message() + " @" + m.lineNumber());
            return true;
        }
    }

    private class Client extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
            Uri u = r.getUrl();
            if (HOST.equals(u.getHost())) return false;
            Bridge.openExternal(MainActivity.this, u.toString());
            return true;
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
            Uri u = r.getUrl();
            if (!HOST.equals(u.getHost())) return notFound();
            String path = u.getPath() == null ? "" : u.getPath();
            try {
                if (path.startsWith("/web/")) {
                    String rel = path.substring(5);
                    if (rel.contains("..")) return notFound();
                    InputStream in = getAssets().open("web/" + rel);
                    return ok(mime(rel), in, rel.endsWith(".html") ? "no-cache" : "max-age=86400");
                }
                if (path.startsWith("/media/") || path.startsWith("/inbox/")) {
                    String name = path.substring(7);
                    if (!Store.safeName(name)) return notFound();
                    File f = new File(Store.dir(MainActivity.this, path.startsWith("/media/") ? "media" : "inbox"), name);
                    if (!f.isFile()) return notFound();
                    String range = r.getRequestHeaders() == null ? null : header(r.getRequestHeaders(), "Range");
                    if (range != null) {
                        WebResourceResponse part = partial(mime(name), f, range);
                        if (part != null) return part;
                    }
                    WebResourceResponse full = ok(mime(name), new FileInputStream(f), "max-age=31536000, immutable");
                    Map<String, String> h = new HashMap<>(full.getResponseHeaders());
                    h.put("Accept-Ranges", "bytes");
                    h.put("Content-Length", String.valueOf(f.length()));
                    full.setResponseHeaders(h);
                    return full;
                }
            } catch (IOException e) {
                return notFound();
            }
            return notFound();
        }

        @Override
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
            pageReady = false;
        }
    }

    private static WebResourceResponse ok(String mime, InputStream in, String cache) {
        WebResourceResponse r = new WebResourceResponse(mime, mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json") ? "utf-8" : null, in);
        Map<String, String> h = new HashMap<>();
        h.put("Cache-Control", cache);
        h.put("Access-Control-Allow-Origin", "https://" + HOST);
        r.setResponseHeaders(h);
        return r;
    }

    private static String header(Map<String, String> h, String name) {
        for (Map.Entry<String, String> e : h.entrySet()) if (name.equalsIgnoreCase(e.getKey())) return e.getValue();
        return null;
    }

    /** Teilantwort (206) für Range-Anfragen, damit sich Audio spulen lässt. */
    private static WebResourceResponse partial(String mime, File f, String range) throws IOException {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("bytes=(\\d*)-(\\d*)").matcher(range.trim());
        if (!m.matches()) return null;
        long len = f.length();
        long start, end;
        if (m.group(1).isEmpty()) {
            if (m.group(2).isEmpty()) return null;
            start = Math.max(0, len - Long.parseLong(m.group(2)));
            end = len - 1;
        } else {
            start = Long.parseLong(m.group(1));
            end = m.group(2).isEmpty() ? len - 1 : Math.min(len - 1, Long.parseLong(m.group(2)));
        }
        if (start >= len || end < start) return null;
        java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r");
        raf.seek(start);
        final long count = end - start + 1;
        InputStream in = new InputStream() {
            long left = count;
            @Override public int read() throws IOException {
                if (left <= 0) return -1;
                int b = raf.read();
                if (b >= 0) left--;
                return b;
            }
            @Override public int read(byte[] b, int off, int n) throws IOException {
                if (left <= 0) return -1;
                int k = raf.read(b, off, (int) Math.min(n, left));
                if (k > 0) left -= k;
                return k;
            }
            @Override public void close() throws IOException { raf.close(); }
        };
        WebResourceResponse r = new WebResourceResponse(mime, null, in);
        r.setStatusCodeAndReasonPhrase(206, "Partial Content");
        Map<String, String> h = new HashMap<>();
        h.put("Content-Range", "bytes " + start + "-" + end + "/" + len);
        h.put("Content-Length", String.valueOf(count));
        h.put("Accept-Ranges", "bytes");
        h.put("Cache-Control", "max-age=31536000, immutable");
        h.put("Access-Control-Allow-Origin", "https://" + HOST);
        r.setResponseHeaders(h);
        return r;
    }

    private static WebResourceResponse notFound() {
        WebResourceResponse r = new WebResourceResponse("text/plain", "utf-8", new java.io.ByteArrayInputStream(new byte[0]));
        r.setStatusCodeAndReasonPhrase(404, "Not Found");
        return r;
    }

    static String mime(String name) {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        if (n.endsWith(".html")) return "text/html";
        if (n.endsWith(".js")) return "text/javascript";
        if (n.endsWith(".css")) return "text/css";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".woff2")) return "font/woff2";
        if (n.endsWith(".svg")) return "image/svg+xml";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".m4a") || n.endsWith(".mp4")) return "audio/mp4";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".wav")) return "audio/wav";
        if (n.endsWith(".ogg") || n.endsWith(".opus")) return "audio/ogg";
        if (n.endsWith(".aac")) return "audio/aac";
        if (n.endsWith(".webm")) return "audio/webm";
        String ext = MimeTypeMap.getFileExtensionFromUrl(n);
        String m = ext == null ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        return m == null ? "application/octet-stream" : m;
    }
}
