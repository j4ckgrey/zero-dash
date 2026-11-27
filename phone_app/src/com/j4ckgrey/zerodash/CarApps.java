package com.j4ckgrey.zerodash;

import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.XmlResourceParser;
import android.graphics.drawable.Drawable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The apps made for the car (they declare Android Auto support), as the car's drawer lists them:
 * the same rules as server/apps/Apps.java (automotive_app_desc + Car App Library categories).
 * The editor offers these for the panes.
 */
final class CarApps {
    static final class App {
        final String label, pkg, kind;
        final Drawable icon;
        App(String label, String pkg, String kind, Drawable icon) { this.label = label; this.pkg = pkg; this.kind = kind; this.icon = icon; }
    }

    static List<App> load(PackageManager pm) {
        Map<String, TreeSet<String>> cats = new HashMap<>();
        for (ResolveInfo ri : pm.queryIntentServices(new Intent("androidx.car.app.CarAppService"), PackageManager.GET_RESOLVED_FILTER)) {
            TreeSet<String> set = cats.computeIfAbsent(ri.serviceInfo.packageName, k -> new TreeSet<>());
            IntentFilter f = ri.filter;
            if (f == null || f.categoriesIterator() == null) continue;
            for (Iterator<String> it = f.categoriesIterator(); it.hasNext(); ) {
                String c = it.next();
                set.add(c.substring(c.lastIndexOf('.') + 1).toLowerCase());
            }
        }
        List<App> apps = new ArrayList<>();
        for (ApplicationInfo info : pm.getInstalledApplications(PackageManager.GET_META_DATA)) {
            if (!info.enabled || pm.getLaunchIntentForPackage(info.packageName) == null) continue;
            String kind = kind(uses(pm, info), cats.get(info.packageName));
            if (kind == null) continue;
            apps.add(new App(pm.getApplicationLabel(info).toString(), info.packageName, kind, pm.getApplicationIcon(info)));
        }
        apps.sort((a, b) -> a.label.compareToIgnoreCase(b.label));
        return apps;
    }

    private static String kind(TreeSet<String> uses, TreeSet<String> cats) {
        if (cats == null) cats = new TreeSet<>();
        if (uses.contains("service")) return null;
        if (cats.contains("navigation") || uses.contains("projection")) return "navigation";
        if (uses.contains("media")) return "media";
        if (cats.contains("messaging") || cats.contains("calling") || uses.contains("sms") || uses.contains("notification")) return "messaging";
        if (uses.contains("template") || !cats.isEmpty()) return "other";
        return null;
    }

    private static TreeSet<String> uses(PackageManager pm, ApplicationInfo info) {
        TreeSet<String> uses = new TreeSet<>();
        try {
            int res = info.metaData == null ? 0 : info.metaData.getInt("com.google.android.gms.car.application");
            if (res == 0) return uses;
            XmlResourceParser x = pm.getResourcesForApplication(info).getXml(res);
            for (int e = x.getEventType(); e != XmlResourceParser.END_DOCUMENT; e = x.next()) {
                if (e == XmlResourceParser.START_TAG && "uses".equals(x.getName())) {
                    String n = x.getAttributeValue(null, "name");
                    if (n != null) uses.add(n);
                }
            }
            x.close();
        } catch (Throwable ignored) {
            // unreadable: not declared
        }
        return uses;
    }
}
