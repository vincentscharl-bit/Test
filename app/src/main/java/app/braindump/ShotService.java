package app.braindump;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.AccessibilityButtonController;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayDeque;
import java.util.List;

/**
 * Bedienungshilfe „Brain Dump Screenshots“: macht auf Zuruf einen Screenshot vom
 * ganzen Bildschirm (egal welche App gerade offen ist) und merkt sich die Quelle.
 */
public class ShotService extends AccessibilityService {

    static volatile ShotService I;
    private volatile String fgPkg = "";
    private final Handler main = new Handler(Looper.getMainLooper());
    private AccessibilityButtonController.AccessibilityButtonCallback btnCb;

    static final class Shot {
        Bitmap bmp;
        long t;
        String pkg = "", app = "", url = "", title = "";
    }

    interface Callback {
        void done(Shot shot, String error);
    }

    static boolean enabled(Context c) {
        String s = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (s == null) return false;
        ComponentName me = new ComponentName(c, ShotService.class);
        TextUtils.SimpleStringSplitter sp = new TextUtils.SimpleStringSplitter(':');
        sp.setString(s);
        while (sp.hasNext()) {
            ComponentName cn = ComponentName.unflattenFromString(sp.next());
            if (me.equals(cn)) return true;
        }
        return false;
    }

    static boolean running() { return I != null; }

    @Override
    protected void onServiceConnected() {
        I = this;
        applyButton(Store.prefs(this).getBoolean("a11y_button", false));
    }

    @Override
    public boolean onUnbind(Intent intent) {
        I = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        I = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e == null || e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || e.getPackageName() == null) return;
        String p = e.getPackageName().toString();
        if (p.equals("com.android.systemui") || p.equals("android") || p.contains("inputmethod") || p.contains("keyboard")) return;
        fgPkg = p;
    }

    @Override
    public void onInterrupt() {}

    /** Paket der App, die gerade im Vordergrund ist. */
    static String foreground() {
        ShotService s = I;
        return s == null ? "" : s.fgPkg;
    }

    /** Schwebender Knopf der Bedienungshilfe: Screenshot sofort, Thema danach sagen. */
    static void setButton(Context c, boolean on) {
        Store.prefs(c).edit().putBoolean("a11y_button", on).apply();
        ShotService s = I;
        if (s != null) s.main.post(() -> s.applyButton(on));
    }

    private void applyButton(boolean on) {
        AccessibilityServiceInfo info = getServiceInfo();
        if (info == null) return;
        if (on) info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_ACCESSIBILITY_BUTTON;
        else info.flags &= ~AccessibilityServiceInfo.FLAG_REQUEST_ACCESSIBILITY_BUTTON;
        setServiceInfo(info);
        AccessibilityButtonController bc = getAccessibilityButtonController();
        if (on && btnCb == null) {
            btnCb = new AccessibilityButtonController.AccessibilityButtonCallback() {
                @Override
                public void onClicked(AccessibilityButtonController controller) {
                    VoiceService.quickFromButton(ShotService.this);
                }
            };
            bc.registerAccessibilityButtonCallback(btnCb, main);
        } else if (!on && btnCb != null) {
            bc.unregisterAccessibilityButtonCallback(btnCb);
            btnCb = null;
        }
    }

    /** Screenshot machen; der Callback kommt auf dem Hauptthread. */
    static void capture(Callback cb) {
        ShotService s = I;
        if (s == null) { cb.done(null, "off"); return; }
        s.main.post(() -> s.doCapture(cb));
    }

    private void doCapture(Callback cb) {
        final Shot shot = new Shot();
        shot.t = System.currentTimeMillis();
        try {
            // Zuerst auslösen, dann die Quelle lesen: der Rückruf läuft ohnehin erst danach auf diesem Thread
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult r) {
                    HardwareBuffer hb = r.getHardwareBuffer();
                    try {
                        Bitmap hw = Bitmap.wrapHardwareBuffer(hb, r.getColorSpace());
                        if (hw == null) { cb.done(null, "fail"); return; }
                        shot.bmp = hw.copy(Bitmap.Config.ARGB_8888, false);
                        hw.recycle();
                        cb.done(shot.bmp != null ? shot : null, shot.bmp != null ? null : "fail");
                    } catch (RuntimeException e) {
                        cb.done(null, "fail");
                    } finally {
                        hb.close();
                    }
                }

                @Override
                public void onFailure(int code) {
                    String err = "fail";
                    if (code == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) err = "busy";
                    else if (Build.VERSION.SDK_INT >= 34 && code == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) err = "secure";
                    cb.done(null, err);
                }
            });
        } catch (RuntimeException e) {
            cb.done(null, "fail");
            return;
        }
        try {
            readSource(shot);
        } catch (RuntimeException ignored) {
        }
    }

    // ------------------------------------------------------------ Quelle (App, Adresse, Titel)

    private static final String[] URL_IDS = {
        ":id/url_bar", ":id/mozac_browser_toolbar_url_view", ":id/location_bar_edit_text",
        ":id/url_field", ":id/omnibarTextInput", ":id/url", ":id/search_box_text"
    };

    private void readSource(Shot s) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            List<AccessibilityWindowInfo> ws = getWindows();
            for (AccessibilityWindowInfo w : ws) {
                if (w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION && w.isActive()) { root = w.getRoot(); break; }
            }
        }
        String pkg = root != null && root.getPackageName() != null ? root.getPackageName().toString() : fgPkg;
        s.pkg = pkg == null ? "" : pkg;
        s.app = label(s.pkg);
        if (root == null) return;
        String url = "";
        for (String id : URL_IDS) {
            List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByViewId(s.pkg + id);
            if (l == null || l.isEmpty()) continue;
            CharSequence t = l.get(0).getText();
            if (t != null && t.length() > 3 && !t.toString().contains(" ")) { url = t.toString(); break; }
        }
        if (!url.isEmpty() && !url.matches("(?i)^[a-z][a-z0-9+.-]*://.*")) url = "https://" + url;
        s.url = url.length() > 600 ? url.substring(0, 600) : url;
        if (s.pkg.startsWith("com.google.android.youtube")) s.title = findYouTubeTitle(root);
    }

    private String findYouTubeTitle(AccessibilityNodeInfo root) {
        // Titel des laufenden Videos (falls sichtbar) – reine Bequemlichkeit, darf scheitern
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        int seen = 0;
        while (!q.isEmpty() && seen < 600) {
            AccessibilityNodeInfo n = q.poll();
            seen++;
            String id = n.getViewIdResourceName();
            if (id != null && (id.endsWith(":id/title") || id.endsWith(":id/video_title") || id.endsWith(":id/metadata_title"))) {
                CharSequence t = n.getText();
                if (t != null && t.length() > 2) return t.toString().length() > 200 ? t.toString().substring(0, 200) : t.toString();
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo k = n.getChild(i);
                if (k != null) q.add(k);
            }
        }
        return "";
    }

    private String label(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "";
        try {
            PackageManager pm = getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) {
            return "";
        }
    }
}
