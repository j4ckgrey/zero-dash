package com.j4ckgrey.zerodash;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.view.Surface;

/**
 * Hands the car screen page's Surface (CarScreenActivity) to Dash, which draws the car screen into it: a Surface
 * only crosses processes in a Binder parcel, and Dash (uid shell) can reach a provider. Only uid shell (or root)
 * with the bridge's token gets it.
 *   call("surface", extras {token}) → {surface}, or null while the page has none
 */
public class ScreenProvider extends ContentProvider {
    private static final int SHELL_UID = 2000;

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        int uid = Binder.getCallingUid();
        if (uid != SHELL_UID && uid != 0 || !"surface".equals(method)) return null;
        String token = getContext().getSharedPreferences("car", android.content.Context.MODE_PRIVATE).getString("token", null);
        if (token == null || extras == null || !token.equals(extras.getString("token"))) return null;
        Surface s = CarScreenActivity.surface;
        if (s == null || !s.isValid()) return null;
        Bundle b = new Bundle();
        b.putParcelable("surface", s);
        return b;
    }

    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
