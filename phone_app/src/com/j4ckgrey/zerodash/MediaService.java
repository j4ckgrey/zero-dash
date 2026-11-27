package com.j4ckgrey.zerodash;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.service.media.MediaBrowserService;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The music apps, for the car screen. Dash (the phone-side compositor, uid shell) asks over TCP
 * 127.0.0.1:27190 (SELinux forbids shell → app unix sockets), one JSON object per line each way.
 * Any app could reach a localhost port, so the first line must be {"op":"hello","token":…} with the
 * token the service was started with (the bridge makes one and gives it to both sides).
 *   {"op":"apps"}                        → media apps that let us browse them
 *   {"op":"browse","pkg":…,"id":null}    → children of a node (null = the app's root): id, title,
 *                                          subtitle, browsable, playable, art (JPEG base64)
 *   {"op":"play","pkg":…,"id":…}         → play that item (playFromMediaId)
 *   {"op":"now"}                         → the current session: pkg, title, artist, state, position,
 *                                          duration, art key; "art":true adds the artwork
 *   {"op":"control","action":"play|pause|next|prev|seek","pkg":…,"position":ms} → to that app (play starts it if needed), else the current session
 *   {"op":"queue","pkg":…}               → that app's session queue (works for every app, even ones
 *                                          that refuse browsing): qid, title, subtitle, art
 *   {"op":"queueplay","pkg":…,"qid":…}   → jump to that queue item
 *   {"op":"calendar"}                    → today's events: title, begin, end (ms), allDay, place, color
 *   {"op":"weather"}                     → place, temp, code (WMO), day, high, low — Open-Meteo, from the
 *                                          phone's last known coarse location, cached 10 minutes
 *   {"op":"favorites"}                   → starred contacts: name, number, photo (JPEG base64)
 *   {"op":"call","number":…}             → place the call (Telecom; the phone shows its in-call UI)
 *   {"op":"parking"} / {"op":"parking","toggle":true} → started (ms, 0 = not parked)
 *   {"op":"layout"}                      → the car dashboard the user shaped (Layout.java): mode, side, widgets
 *   {"op":"setgrid","cell":…,"rows":…,"screenAspect":…} ← Dash reports a widgets cell's real grid (for the preview)
 *   {"op":"setcard","id":…,"content":{"type":…,"pkg"|"kind":…}} → the car put that into a card (swaps, sizes)
 *   {"op":"setscreen","cols":…,"rows":…} ← the car screen's tile grid: every cell is whole tiles of it
 *   {"op":"setcell","group":i,"cell":j,"content":{"type":…,"pkg":…}} → the car put that into a cell (drawer's
 *                                        "Open in"); saved, the whole new layout comes back
 * Browsing needs a real app (uid shell cannot bind other apps' services); sessions need the
 * notification access of Listener.
 *   adb shell am start-foreground-service -n com.j4ckgrey.zerodash/.MediaService --es token <random>
 */
public class MediaService extends Service {
    /** When Dash last asked something (elapsedRealtime): the app's "Car connected" chip. */
    static volatile long lastCarMs;

    private static final String TAG = "zero_dash";
    private static final int ART_PX = 192;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, MediaBrowser> browsers = new HashMap<>();
    private final java.util.concurrent.ExecutorService artPool = java.util.concurrent.Executors.newFixedThreadPool(8);
    private Thread server;
    private volatile String token;
    static final int PORT = 27190;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("car", "Car connection", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "car").setContentTitle("zero_dash")
                .setContentText("Connected to the car screen").setSmallIcon(android.R.drawable.stat_sys_data_bluetooth).build();
        startForeground(1, n);
        // the bridge's token, kept: a restart of this app (reinstall, the app opened again) serves Dash on
        if (intent != null && intent.getStringExtra("token") != null) {
            token = intent.getStringExtra("token");
            getSharedPreferences("car", MODE_PRIVATE).edit().putString("token", token).apply();
        } else if (token == null) {
            token = getSharedPreferences("car", MODE_PRIVATE).getString("token", null);
        }
        if (server == null) {
            server = new Thread(this::serve, "zero_dash-media");
            server.start();
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void serve() {
        try (java.net.ServerSocket ss = new java.net.ServerSocket(PORT, 4, java.net.InetAddress.getByName("127.0.0.1")  /* getLoopbackAddress() is ::1 on Android */)) {
            Log.i(TAG, "media service listening on " + PORT);
            for (;;) {
                java.net.Socket s = ss.accept();
                s.setTcpNoDelay(true);
                new Thread(() -> client(s), "zero_dash-client").start();
            }
        } catch (Exception e) {
            Log.e(TAG, "media service stopped", e);
        }
    }

    private void client(java.net.Socket s) {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
             OutputStream out = s.getOutputStream()) {
            String first = in.readLine();
            Log.i(TAG, "client connected");
            String want = token;
            if (first == null || want == null || !want.equals(new JSONObject(first).optString("token"))) {
                Log.w(TAG, "client without the right token");
                s.close();
                return;
            }
            out.write("{\"op\":\"hello\",\"ok\":true}\n".getBytes(StandardCharsets.UTF_8));
            for (String line; (line = in.readLine()) != null; ) {
                JSONObject req = new JSONObject(line), res;
                long t0 = android.os.SystemClock.elapsedRealtime();
                lastCarMs = t0;                                 // Dash asks every second or two while the car is on
                try {
                    res = handle(req);
                } catch (Exception e) {
                    res = new JSONObject().put("error", String.valueOf(e));
                }
                Log.i(TAG, req.optString("op") + " " + req.optString("pkg") + " " + req.optString("id") + ": "
                        + (android.os.SystemClock.elapsedRealtime() - t0) + " ms" + (res.has("error") ? " " + res.optString("error") : ""));
                res.put("op", req.optString("op"));
                out.write((res.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (Exception e) {
            Log.i(TAG, "client gone: " + e);
        }
    }

    private JSONObject handle(JSONObject req) throws Exception {
        switch (req.getString("op")) {
            case "browse": return browse(req.getString("pkg"), req.isNull("id") ? null : req.optString("id", null));
            case "play": return play(req.getString("pkg"), req.getString("id"));
            case "now": return now(req.optBoolean("art"));
            case "control": return control(req.getString("action"), req.optString("pkg", null), req.optLong("position", -1));
            case "apps": return apps();
            case "queue": return queue(req.optString("pkg", null));
            case "calendar": return calendar();
            case "favorites": return favorites();
            case "call": return call(req.getString("number"));
            case "parking": return parking(req.optBoolean("toggle"));
            case "layout": return Layout.load(this);
            case "setscreen": {                                 // the car screen's tile grid (Dash.layout)
                Layout.saveScreen(this, req.optInt("cols"), req.optInt("rows"));
                JSONObject l = Layout.load(this);            // the design follows the car's grid (square tiles)
                if (Layout.rescale(l, req.optInt("cols"), req.optInt("rows"))) Layout.save(this, l);
                return new JSONObject();
            }
            case "setcard": {                                   // the car's drawer / "Open in" on a card design
                JSONObject l = Layout.load(this);
                Layout.setCard(l, req.getString("id"), req.getJSONObject("content"));
                Layout.save(this, l);
                return Layout.load(this);
            }
            case "setcell": {
                JSONObject l = Layout.load(this);
                Layout.setCell(l, req.getInt("group"), req.getInt("cell"), req.getJSONObject("content"));
                Layout.save(this, l);
                return Layout.load(this);
            }
            case "setgrid": {                                   // one widgets cell's grid: merge it in
                JSONObject g = Layout.grid == null ? new JSONObject().put("cells", new JSONObject()) : new JSONObject(Layout.grid.toString());
                g.put("screenAspect", req.optDouble("screenAspect", 1024.0 / 480));
                g.put("screenWidthDp", req.optDouble("screenWidthDp", 1024)).put("unitDp", req.optDouble("unitDp", 116)).put("gapDp", req.optDouble("gapDp", 10));
                g.getJSONObject("cells").put(req.optString("cell", "default"),
                        new JSONObject().put("rows", req.optInt("rows")).put("cols", req.optInt("cols", 4)));
                Layout.grid = g;
                return new JSONObject();
            }
            case "weather": return weather();
            case "queueplay": return queuePlay(req.optString("pkg", null), req.getLong("qid"));
            default: throw new IllegalArgumentException("unknown op");
        }
    }

    // ---- browse -------------------------------------------------------------------------------

    private MediaBrowser browser(String pkg) throws Exception {
        MediaBrowser b = browsers.get(pkg);
        if (b != null && b.isConnected()) return b;
        ComponentName cn = null;
        for (ResolveInfo ri : getPackageManager().queryIntentServices(new Intent(MediaBrowserService.SERVICE_INTERFACE), 0)) {
            if (ri.serviceInfo.packageName.equals(pkg)) cn = new ComponentName(pkg, ri.serviceInfo.name);
        }
        if (cn == null) throw new IllegalArgumentException(pkg + " has no media browser");
        CountDownLatch done = new CountDownLatch(1);
        MediaBrowser[] holder = new MediaBrowser[1];
        ComponentName target = cn;
        main.post(() -> {
            holder[0] = new MediaBrowser(this, target, new MediaBrowser.ConnectionCallback() {
                @Override public void onConnected() { done.countDown(); }
                @Override public void onConnectionFailed() { done.countDown(); }
            }, null);
            holder[0].connect();
        });
        done.await(8, TimeUnit.SECONDS);
        if (holder[0] == null || !holder[0].isConnected()) throw new IllegalStateException(pkg + " refused us");
        browsers.put(pkg, holder[0]);
        return holder[0];
    }

    private JSONObject browse(String pkg, String id) throws Exception {
        MediaBrowser b = browser(pkg);
        String node = id == null ? b.getRoot() : id;
        CountDownLatch done = new CountDownLatch(1);
        List<MediaBrowser.MediaItem>[] result = new List[1];
        MediaBrowser.SubscriptionCallback cb = new MediaBrowser.SubscriptionCallback() {
            @Override public void onChildrenLoaded(String parent, List<MediaBrowser.MediaItem> children) { result[0] = children; done.countDown(); }
            @Override public void onError(String parent) { done.countDown(); }
        };
        main.post(() -> b.subscribe(node, cb));
        done.await(10, TimeUnit.SECONDS);
        main.post(() -> b.unsubscribe(node, cb));
        JSONArray items = new JSONArray();
        if (result[0] != null) {
            // artwork comes from the app's URIs, often over the network: fetch it in parallel
            List<java.util.concurrent.Future<String>> arts = new java.util.ArrayList<>();
            for (MediaBrowser.MediaItem it : result[0]) {
                MediaDescription d = it.getDescription();
                arts.add(artPool.submit(() -> art(d.getIconBitmap(), d.getIconUri())));
            }
            for (int i = 0; i < result[0].size(); i++) {
                MediaBrowser.MediaItem it = result[0].get(i);
                MediaDescription d = it.getDescription();
                JSONObject o = new JSONObject()
                        .put("id", it.getMediaId())
                        .put("title", str(d.getTitle()))
                        .put("subtitle", str(d.getSubtitle()))
                        .put("browsable", it.isBrowsable())
                        .put("playable", it.isPlayable());
                String art;
                try { art = arts.get(i).get(6, TimeUnit.SECONDS); } catch (Exception e) { art = null; }
                if (art != null) o.put("art", art);
                items.put(o);
            }
        }
        return new JSONObject().put("pkg", pkg).put("id", node).put("items", items).put("ok", result[0] != null);
    }

    private JSONObject play(String pkg, String id) throws Exception {
        MediaController c = controllerFor(pkg);
        if (c == null) c = new MediaController(this, browser(pkg).getSessionToken());
        c.getTransportControls().playFromMediaId(id, null);
        return new JSONObject().put("ok", true);
    }

    private JSONObject apps() throws Exception {
        JSONArray a = new JSONArray();
        for (ResolveInfo ri : getPackageManager().queryIntentServices(new Intent(MediaBrowserService.SERVICE_INTERFACE), 0)) {
            a.put(new JSONObject().put("pkg", ri.serviceInfo.packageName).put("label", ri.loadLabel(getPackageManager()).toString()));
        }
        return new JSONObject().put("apps", a);
    }

    // ---- sessions -----------------------------------------------------------------------------

    private List<MediaController> sessions() {
        return getSystemService(MediaSessionManager.class).getActiveSessions(new ComponentName(this, Listener.class));
    }

    private MediaController controllerFor(String pkg) {
        for (MediaController c : sessions()) if (c.getPackageName().equals(pkg)) return c;
        return null;
    }

    // the session the car shows: the playing one, else the most recent
    private MediaController current() {
        List<MediaController> all = sessions();
        for (MediaController c : all) {
            PlaybackState st = c.getPlaybackState();
            if (st != null && st.getState() == PlaybackState.STATE_PLAYING) return c;
        }
        return all.isEmpty() ? null : all.get(0);
    }

    private JSONObject now(boolean withArt) throws Exception {
        MediaController c = current();
        JSONObject o = new JSONObject();
        if (c == null) return o.put("none", true);
        MediaMetadata md = c.getMetadata();
        PlaybackState st = c.getPlaybackState();
        o.put("pkg", c.getPackageName());
        try {
            o.put("label", getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(c.getPackageName(), 0)).toString());
        } catch (Exception ignored) { }
        if (st != null) {
            long pos = st.getPosition();
            if (st.getState() == PlaybackState.STATE_PLAYING) pos += (long) ((android.os.SystemClock.elapsedRealtime() - st.getLastPositionUpdateTime()) * st.getPlaybackSpeed());
            o.put("state", st.getState()).put("position", pos);
        }
        if (md != null) {
            String title = md.getString(MediaMetadata.METADATA_KEY_TITLE), artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
            o.put("title", title).put("artist", artist).put("album", md.getString(MediaMetadata.METADATA_KEY_ALBUM))
                    .put("duration", md.getLong(MediaMetadata.METADATA_KEY_DURATION))
                    .put("artKey", c.getPackageName() + "|" + title + "|" + artist);
            if (withArt) {
                Bitmap bm = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (bm == null) bm = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
                String uri = md.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI);
                String art = art(bm, uri == null ? null : Uri.parse(uri));
                if (art != null) o.put("art", art);
            }
        }
        List<MediaSession.QueueItem> q = c.getQueue();
        o.put("queue", q == null ? 0 : q.size());
        return o;
    }

    private JSONObject queue(String pkg) throws Exception {
        MediaController c = pkg == null ? current() : controllerFor(pkg);
        JSONArray items = new JSONArray();
        List<MediaSession.QueueItem> q = c == null ? null : c.getQueue();
        if (q != null) {
            List<java.util.concurrent.Future<String>> arts = new java.util.ArrayList<>();
            for (MediaSession.QueueItem it : q) {
                MediaDescription d = it.getDescription();
                arts.add(artPool.submit(() -> art(d.getIconBitmap(), d.getIconUri())));
            }
            for (int i = 0; i < q.size(); i++) {
                MediaDescription d = q.get(i).getDescription();
                JSONObject o = new JSONObject().put("qid", q.get(i).getQueueId()).put("title", str(d.getTitle())).put("subtitle", str(d.getSubtitle()));
                String art;
                try { art = arts.get(i).get(6, TimeUnit.SECONDS); } catch (Exception e) { art = null; }
                if (art != null) o.put("art", art);
                items.put(o);
            }
        }
        PlaybackState st = c == null ? null : c.getPlaybackState();
        return new JSONObject().put("pkg", c == null ? "" : c.getPackageName()).put("items", items)
                .put("active", st == null ? -1 : st.getActiveQueueItemId());
    }

    private JSONObject queuePlay(String pkg, long qid) {
        MediaController c = pkg == null ? current() : controllerFor(pkg);
        if (c != null) c.getTransportControls().skipToQueueItem(qid);
        return new JSONObject();
    }

    // to the app the car's player shows; "play" with that app not running starts it (its media
    // service's session: the way Android Auto resumes an app), else the current session
    private JSONObject control(String action, String pkg, long position) throws Exception {
        MediaController c = pkg == null ? null : controllerFor(pkg);
        if (c == null && pkg != null && action.equals("play")) c = new MediaController(this, browser(pkg).getSessionToken());
        if (c == null) c = current();
        if (c == null) return new JSONObject();
        MediaController.TransportControls t = c.getTransportControls();
        switch (action) {
            case "play": t.play(); break;
            case "pause": t.pause(); break;
            case "next": t.skipToNext(); break;
            case "prev": t.skipToPrevious(); break;
            case "seek": if (position >= 0) t.seekTo(position); break;     // the car's seekbar
            default: break;
        }
        return new JSONObject();
    }

    // ---- widgets: calendar, weather -----------------------------------------------------------

    private JSONObject calendar() throws Exception {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        long start = cal.getTimeInMillis(), end = start + 24L * 3600 * 1000;
        String[] cols = {android.provider.CalendarContract.Instances.TITLE, android.provider.CalendarContract.Instances.BEGIN,
                android.provider.CalendarContract.Instances.END, android.provider.CalendarContract.Instances.ALL_DAY,
                android.provider.CalendarContract.Instances.EVENT_LOCATION, android.provider.CalendarContract.Instances.DISPLAY_COLOR};
        JSONArray events = new JSONArray();
        try (android.database.Cursor c = android.provider.CalendarContract.Instances.query(getContentResolver(), cols, start, end)) {
            while (c != null && c.moveToNext()) {
                events.put(new JSONObject().put("title", c.getString(0)).put("begin", c.getLong(1)).put("end", c.getLong(2))
                        .put("allDay", c.getInt(3) == 1).put("place", c.getString(4) == null ? "" : c.getString(4)).put("color", c.getInt(5)));
            }
        }
        return new JSONObject().put("events", events);
    }

    // nobody asked for a location lately: one rough fix (network/fused), up to 10 s
    private android.location.Location freshLocation(android.location.LocationManager lm) throws InterruptedException {
        String provider = lm.hasProvider(android.location.LocationManager.FUSED_PROVIDER)
                ? android.location.LocationManager.FUSED_PROVIDER : android.location.LocationManager.NETWORK_PROVIDER;
        CountDownLatch done = new CountDownLatch(1);
        android.location.Location[] got = new android.location.Location[1];
        lm.getCurrentLocation(provider, null, getMainExecutor(), l -> { got[0] = l; done.countDown(); });
        done.await(10, TimeUnit.SECONDS);
        return got[0];
    }

    private JSONObject favorites() throws Exception {
        JSONArray people = new JSONArray();
        String[] cols = {android.provider.ContactsContract.Contacts._ID, android.provider.ContactsContract.Contacts.DISPLAY_NAME,
                android.provider.ContactsContract.Contacts.PHOTO_THUMBNAIL_URI};
        try (android.database.Cursor c = getContentResolver().query(android.provider.ContactsContract.Contacts.CONTENT_URI, cols,
                android.provider.ContactsContract.Contacts.STARRED + "=1 AND " + android.provider.ContactsContract.Contacts.HAS_PHONE_NUMBER + "=1",
                null, android.provider.ContactsContract.Contacts.DISPLAY_NAME)) {
            while (c != null && c.moveToNext() && people.length() < 8) {
                String number = null;
                try (android.database.Cursor ph = getContentResolver().query(android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        new String[] {android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER},
                        android.provider.ContactsContract.CommonDataKinds.Phone.CONTACT_ID + "=?", new String[] {c.getString(0)}, null)) {
                    if (ph != null && ph.moveToFirst()) number = ph.getString(0);
                }
                if (number == null) continue;
                JSONObject o = new JSONObject().put("name", c.getString(1)).put("number", number);
                String photo = c.getString(2);
                String art = photo == null ? null : art(null, Uri.parse(photo));
                if (art != null) o.put("photo", art);
                people.put(o);
            }
        }
        return new JSONObject().put("people", people);
    }

    private JSONObject call(String number) {
        android.telecom.TelecomManager tm = getSystemService(android.telecom.TelecomManager.class);
        tm.placeCall(Uri.fromParts("tel", number, null), new android.os.Bundle());
        return new JSONObject();
    }

    private JSONObject parking(boolean toggle) throws Exception {
        android.content.SharedPreferences p = getSharedPreferences("car", MODE_PRIVATE);
        long started = p.getLong("parked", 0);
        if (toggle) {
            started = started == 0 ? System.currentTimeMillis() : 0;
            p.edit().putLong("parked", started).apply();
        }
        return new JSONObject().put("started", started);
    }

    private JSONObject weatherCache;
    private long weatherAt;

    private synchronized JSONObject weather() throws Exception {
        if (weatherCache != null && android.os.SystemClock.elapsedRealtime() - weatherAt < 10 * 60_000) return weatherCache;
        android.location.LocationManager lm = getSystemService(android.location.LocationManager.class);
        android.location.Location best = null;
        for (String p : lm.getAllProviders()) {
            android.location.Location l = lm.getLastKnownLocation(p);
            if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
        }
        if (best == null) best = freshLocation(lm);
        if (best == null) throw new IllegalStateException("no location yet");
        String url = String.format(java.util.Locale.ROOT, "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f"
                + "&current=temperature_2m,weather_code,is_day&daily=temperature_2m_max,temperature_2m_min&timezone=auto&forecast_days=1",
                best.getLatitude(), best.getLongitude());
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(5000);
        con.setReadTimeout(5000);
        String body;
        try (InputStream in = con.getInputStream()) { body = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
        JSONObject j = new JSONObject(body), cur = j.getJSONObject("current"), day = j.getJSONObject("daily");
        String place = "";
        try {
            List<android.location.Address> a = new android.location.Geocoder(this).getFromLocation(best.getLatitude(), best.getLongitude(), 1);
            if (a != null && !a.isEmpty()) place = a.get(0).getLocality() == null ? "" : a.get(0).getLocality();
        } catch (Exception ignored) { }
        weatherCache = new JSONObject().put("place", place).put("temp", cur.getDouble("temperature_2m")).put("code", cur.getInt("weather_code")).put("day", cur.optInt("is_day", 1) == 1)
                .put("high", day.getJSONArray("temperature_2m_max").getDouble(0)).put("low", day.getJSONArray("temperature_2m_min").getDouble(0));
        weatherAt = android.os.SystemClock.elapsedRealtime();
        return weatherCache;
    }

    // ---- artwork ------------------------------------------------------------------------------

    // a bitmap, or the app's content:// / https:// URI → small JPEG, base64
    private String art(Bitmap bm, Uri uri) {
        try {
            if (bm == null && uri != null) {
                InputStream in;
                String scheme = uri.getScheme();
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    HttpURLConnection con = (HttpURLConnection) new URL(uri.toString()).openConnection();
                    con.setConnectTimeout(4000);
                    con.setReadTimeout(4000);
                    in = con.getInputStream();
                } else {
                    in = getContentResolver().openInputStream(uri);
                }
                try (InputStream i = in) { bm = BitmapFactory.decodeStream(i); }
            }
            if (bm == null) return null;
            float k = Math.min(1f, (float) ART_PX / Math.max(bm.getWidth(), bm.getHeight()));
            Bitmap small = Bitmap.createScaledBitmap(bm, Math.max(1, Math.round(bm.getWidth() * k)), Math.max(1, Math.round(bm.getHeight() * k)), true);
            ByteArrayOutputStream jpg = new ByteArrayOutputStream();
            small.compress(Bitmap.CompressFormat.JPEG, 88, jpg);
            return Base64.encodeToString(jpg.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) {
            return null;
        }
    }

    private static String str(CharSequence s) { return s == null ? "" : s.toString(); }
}
