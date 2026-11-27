package com.j4ckgrey.zerodash.probe;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.media.MediaMetadata;
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.os.Bundle;
import android.service.media.MediaBrowserService;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * Logs (tag ZDPROBE) what a third-party car player can read:
 *  1. active media sessions: now playing + queue (needs notification access)
 *  2. every media app's browse tree (what Android Auto shows): root + first level, or refused
 *   adb shell am start -n com.j4ckgrey.zerodash.probe/.ProbeActivity; adb logcat -s ZDPROBE
 */
public class ProbeActivity extends Activity {
    private static final String T = "ZDPROBE";
    private final List<ResolveInfo> todo = new ArrayList<>();

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Log.i(T, "== active sessions");
        try {
            MediaSessionManager msm = getSystemService(MediaSessionManager.class);
            for (MediaController c : msm.getActiveSessions(new ComponentName(this, Listener.class))) {
                MediaMetadata md = c.getMetadata();
                List<MediaSession.QueueItem> q = c.getQueue();
                StringBuilder s = new StringBuilder(c.getPackageName())
                        .append(" state=").append(c.getPlaybackState() == null ? "?" : c.getPlaybackState().getState())
                        .append(" now=").append(md == null ? "-" : md.getString(MediaMetadata.METADATA_KEY_TITLE) + " / " + md.getString(MediaMetadata.METADATA_KEY_ARTIST))
                        .append(" queue=").append(q == null ? "none" : q.size() + " items");
                if (q != null) for (int i = 0; i < Math.min(3, q.size()); i++) s.append(" | ").append(q.get(i).getDescription().getTitle());
                Log.i(T, s.toString());
            }
        } catch (Throwable t) {
            Log.i(T, "sessions: " + t);
        }
        Log.i(T, "== browse trees");
        todo.addAll(getPackageManager().queryIntentServices(new Intent(MediaBrowserService.SERVICE_INTERFACE), 0));
        next();
    }

    private void next() {
        if (todo.isEmpty()) { Log.i(T, "== done"); finish(); return; }
        ResolveInfo ri = todo.remove(0);
        String pkg = ri.serviceInfo.packageName;
        final MediaBrowser[] mb = new MediaBrowser[1];
        final boolean[] over = {false};
        Runnable done = () -> { if (over[0]) return; over[0] = true; mb[0].disconnect(); next(); };
        mb[0] = new MediaBrowser(this, new ComponentName(pkg, ri.serviceInfo.name), new MediaBrowser.ConnectionCallback() {
            @Override public void onConnected() {
                String root = mb[0].getRoot();
                mb[0].subscribe(root, new MediaBrowser.SubscriptionCallback() {
                    @Override public void onChildrenLoaded(String parent, List<MediaBrowser.MediaItem> kids) {
                        StringBuilder s = new StringBuilder(pkg + ": OPEN root='" + root + "' " + kids.size() + " items");
                        for (int i = 0; i < Math.min(8, kids.size()); i++)
                            s.append(" | ").append(kids.get(i).isBrowsable() ? "[+]" : "[>]").append(kids.get(i).getDescription().getTitle());
                        Log.i(T, s.toString());
                        done.run();
                    }
                    @Override public void onError(String parent) { Log.i(T, pkg + ": connected, root='" + root + "' but children: error"); done.run(); }
                });
            }
            @Override public void onConnectionFailed() { Log.i(T, pkg + ": REFUSED"); done.run(); }
        }, null);
        mb[0].connect();
        getWindow().getDecorView().postDelayed(() -> { if (!over[0]) Log.i(T, pkg + ": no answer in 8 s"); done.run(); }, 8000);
    }
}
