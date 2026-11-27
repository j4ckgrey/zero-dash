// car_link app list — runs on the phone as uid shell (app_process) on top of the scrcpy
// server's classes, which already know how to get a usable Context as shell (FakeContext).
//
// Prints one JSON array to stdout: every launchable app with its label and a 96 px PNG icon
// (base64), sorted by label, plus what it declares for Android Auto ("car"): the manifest's
// automotive_app_desc (<uses name="media|sms|notification|template|video"/>) and the Car App
// Library service categories (navigation, poi, iot, messaging, calling, charging, parking, weather).
// Only apps with a car "kind" are printed (navigation, media, messaging, other): while driving the
// launcher must not offer arbitrary phone apps. The bridge runs it once and serves it to the client.
//
//   CLASSPATH=/data/local/tmp/car_link-server-apps.jar:/data/local/tmp/car_link-apps.dex \
//       app_process / Apps
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.ResolveInfo;
import android.content.res.XmlResourceParser;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Looper;
import android.util.Base64;

import com.genymobile.scrcpy.FakeContext;
import com.genymobile.scrcpy.Workarounds;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

public final class Apps {
    private static final int ICON = 96;

    public static void main(String... args) throws Exception {
        Looper.prepareMainLooper();
        Workarounds.apply();
        StringBuilder out = new StringBuilder("[");
        for (CarApp a : carApps(FakeContext.get().getPackageManager(), ICON)) {
            if (out.length() > 1) out.append(',');
            out.append("{\"label\":").append(json(a.label))
               .append(",\"package\":").append(json(a.pkg))
               .append(",\"icon\":").append(a.icon == null ? "null" : json(png(a.icon)))
               .append(",\"kind\":").append(json(a.kind)).append('}');
        }
        System.out.println(out.append(']'));
    }

    /** One launchable app that declares Android Auto support (Dash's drawer uses these too). */
    static final class CarApp {
        final String label, pkg, kind;
        final Bitmap icon;
        CarApp(String label, String pkg, String kind, Bitmap icon) { this.label = label; this.pkg = pkg; this.kind = kind; this.icon = icon; }
    }

    /** Every launchable car app, sorted by label, icons rendered at {@code iconPx}. */
    static List<CarApp> carApps(PackageManager pm, int iconPx) {
        Map<String, TreeSet<String>> carCategories = carAppCategories(pm);
        List<CarApp> apps = new ArrayList<>();
        for (ApplicationInfo info : pm.getInstalledApplications(PackageManager.GET_META_DATA)) {
            if (!info.enabled || pm.getLaunchIntentForPackage(info.packageName) == null) continue;
            String kind = kind(carUses(pm, info), carCategories.get(info.packageName));
            if (kind == null) continue;
            apps.add(new CarApp(pm.getApplicationLabel(info).toString(), info.packageName, kind, icon(pm, info, iconPx)));
        }
        apps.sort((a, b) -> a.label.compareToIgnoreCase(b.label));
        return apps;
    }

    // Car App Library apps: a service for androidx.car.app.CarAppService, its intent filter's
    // categories say what kind (androidx.car.app.category.NAVIGATION → "navigation")
    private static Map<String, TreeSet<String>> carAppCategories(PackageManager pm) {
        Map<String, TreeSet<String>> out = new HashMap<>();
        List<ResolveInfo> list = pm.queryIntentServices(new Intent("androidx.car.app.CarAppService"), PackageManager.GET_RESOLVED_FILTER);
        for (ResolveInfo ri : list) {
            TreeSet<String> cats = out.computeIfAbsent(ri.serviceInfo.packageName, k -> new TreeSet<>());
            IntentFilter f = ri.filter;
            if (f == null || f.categoriesIterator() == null) continue;
            for (Iterator<String> it = f.categoriesIterator(); it.hasNext(); ) {
                String c = it.next();
                int dot = c.lastIndexOf('.');
                cats.add(c.substring(dot + 1).toLowerCase());
            }
        }
        return out;
    }

    // What the launcher groups the app under, or null: not a car app (or only a background
    // service, like Play Store / Assistant). Google Maps has no Car App service: it uses Google's
    // private "projection", which (without a "service") marks a navigation app.
    private static String kind(TreeSet<String> uses, TreeSet<String> cats) {
        if (cats == null) cats = new TreeSet<>();
        if (uses.contains("service")) return null;      // Google's own integrations (Assistant, Play Store)
        if (cats.contains("navigation") || uses.contains("projection")) return "navigation";
        if (uses.contains("media")) return "media";
        if (cats.contains("messaging") || cats.contains("calling") || uses.contains("sms") || uses.contains("notification")) return "messaging";
        if (uses.contains("template") || !cats.isEmpty()) return "other";
        return null;
    }

    // the <uses name="…"/> entries of the app's automotive_app_desc
    private static TreeSet<String> carUses(PackageManager pm, ApplicationInfo info) {
        TreeSet<String> uses = new TreeSet<>();
        try {
            int res = info.metaData == null ? 0 : info.metaData.getInt("com.google.android.gms.car.application");
            if (res != 0) {
                XmlResourceParser x = pm.getResourcesForApplication(info).getXml(res);
                for (int e = x.getEventType(); e != XmlResourceParser.END_DOCUMENT; e = x.next()) {
                    if (e == XmlResourceParser.START_TAG && "uses".equals(x.getName())) {
                        String name = x.getAttributeValue(null, "name");
                        if (name != null) uses.add(name);
                    }
                }
                x.close();
            }
        } catch (Throwable t) {
            // unreadable resources: treat as not declared
        }
        return uses;
    }

    static Bitmap icon(PackageManager pm, ApplicationInfo info, int px) {
        try {
            Drawable d = pm.getApplicationIcon(info);
            Bitmap b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            d.setBounds(0, 0, px, px);
            d.draw(c);
            return b;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String png(Bitmap b) {
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.PNG, 100, png);
        return Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP);
    }

    private static String json(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char ch : s.toCharArray()) {
            if (ch == '"' || ch == '\\') b.append('\\').append(ch);
            else if (ch < 0x20) b.append(String.format("\\u%04x", (int) ch));
            else b.append(ch);
        }
        return b.append('"').toString();
    }
}
