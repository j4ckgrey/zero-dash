// car_link probe: what can a third-party car player read from the phone's music apps?
//   1. active media sessions (now playing, queue) via MediaSessionManager
//   2. each media app's browse tree (what Android Auto shows) via MediaBrowser, as uid shell
//   CLASSPATH=/data/local/tmp/car_link-server-apps.jar:/data/local/tmp/car_link-probe.dex app_process / MediaProbe
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.media.MediaMetadata;
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.service.media.MediaBrowserService;

import com.genymobile.scrcpy.FakeContext;
import com.genymobile.scrcpy.Workarounds;

import java.util.List;

public final class MediaProbe {
    public static void main(String... args) throws Exception {
        Looper.prepareMainLooper();
        Workarounds.apply();
        FakeContext ctx = FakeContext.get();

        System.out.println("== active sessions");
        try {
            MediaSessionManager msm = ctx.getSystemService(MediaSessionManager.class);
            for (MediaController c : msm.getActiveSessions(null)) {
                MediaMetadata md = c.getMetadata();
                List<MediaSession.QueueItem> q = c.getQueue();
                System.out.println(c.getPackageName() + "  state=" + (c.getPlaybackState() == null ? "?" : c.getPlaybackState().getState())
                        + "  now=" + (md == null ? "-" : md.getString(MediaMetadata.METADATA_KEY_TITLE) + " / " + md.getString(MediaMetadata.METADATA_KEY_ARTIST))
                        + "  queue=" + (q == null ? "none" : q.size() + " items" + (q.isEmpty() ? "" : ", first: " + q.get(0).getDescription().getTitle())));
            }
        } catch (Throwable t) {
            System.out.println("sessions: " + t);
        }

        System.out.println("== browse trees");
        HandlerThread ht = new HandlerThread("browse");
        ht.start();
        Handler h = new Handler(ht.getLooper());
        List<ResolveInfo> services = ctx.getPackageManager().queryIntentServices(new Intent(MediaBrowserService.SERVICE_INTERFACE), 0);
        String[] wanted = {"com.google.android.apps.youtube.music", "com.aspiro.tidal", "org.jellyfin.mobile", "org.videolan.vlc", "com.adobe.reader"};
        for (ResolveInfo ri : services) {
            String pkg = ri.serviceInfo.packageName;
            if (!java.util.Arrays.asList(wanted).contains(pkg)) continue;
            ComponentName cn = new ComponentName(pkg, ri.serviceInfo.name);
            final Object done = new Object();
            final String[] result = {"timeout (no answer in 6 s)"};
            final MediaBrowser[] mb = new MediaBrowser[1];
            h.post(() -> {
                mb[0] = new MediaBrowser(ctx, cn, new MediaBrowser.ConnectionCallback() {
                    @Override public void onConnected() {
                        String root = mb[0].getRoot();
                        mb[0].subscribe(root, new MediaBrowser.SubscriptionCallback() {
                            @Override public void onChildrenLoaded(String parent, List<MediaBrowser.MediaItem> children) {
                                StringBuilder b = new StringBuilder("root '" + root + "': " + children.size() + " items");
                                for (int i = 0; i < Math.min(6, children.size()); i++) {
                                    MediaBrowser.MediaItem it = children.get(i);
                                    b.append("\n      ").append(it.isBrowsable() ? "[+] " : "[>] ").append(it.getDescription().getTitle());
                                }
                                finish(b.toString());
                            }
                            @Override public void onError(String parent) { finish("root '" + root + "': error loading children"); }
                        });
                    }
                    @Override public void onConnectionFailed() { finish("REFUSED (onGetRoot said no to us)"); }
                    @Override public void onConnectionSuspended() { finish("suspended"); }
                    void finish(String s) { synchronized (done) { result[0] = s; done.notifyAll(); } }
                }, null);
                mb[0].connect();
            });
            synchronized (done) { done.wait(6000); }
            System.out.println(pkg + ": " + result[0]);
            h.post(() -> { if (mb[0] != null) mb[0].disconnect(); });
        }
        System.exit(0);
    }
}
