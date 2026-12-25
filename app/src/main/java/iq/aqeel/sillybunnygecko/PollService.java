package iq.aqeel.sillybunnygecko;

import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;

/**
 * Local delivery for Neconyan DMs.
 *
 * Neconyan's server only accepts Web Push subscriptions whose
 * endpoint is a trusted HTTPS push host, so a phone-local
 * endpoint is rejected by design. The subscription handshake
 * still runs through GeckoView's WebPushDelegate (see
 * MainActivity), and actual delivery happens here: this
 * foreground service polls the local server's conversation
 * store and raises a real Android notification for every new
 * incoming message. Everything stays on the phone.
 */
public class PollService extends Service {
    static final String PREFS = "neconyan_gecko";
    static final String KEY_ENABLED = "notifications_enabled";
    static final String ACTION_STOP = "iq.aqeel.sillybunnygecko.STOP_POLL";
    static final String ACTION_CLOSE_APP = "iq.aqeel.sillybunnygecko.CLOSE_APP";
    static final String KEY_APP_OFF = "app_off_until_open";
    private static final String BASE = "http://127.0.0.1:4444";
    // Loopback poll with knownVersion: an unchanged check is one
    // tiny local request, so 4s while the screen is on costs
    // negligible CPU/battery; 15s with the screen off.
    private static final long INTERVAL_MS = 4_000;
    private static final long INTERVAL_SCREEN_OFF_MS = 15_000;

    private Thread worker;
    private volatile boolean running;
    private final Set<String> seenIds = new HashSet<>();
    private boolean baselineDone;
    private String lastStatus = "الإشعارات شغالة";
    private long knownVersion = -1;
    private String cookie;
    private String csrf;

    static boolean isEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_ENABLED, false);
    }

    static void setEnabled(Context ctx, boolean enabled) {
        ctx.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean(KEY_ENABLED, enabled).apply();
        if (enabled) start(ctx);
        else ctx.stopService(new Intent(ctx, PollService.class));
    }

    static void start(Context ctx) {
        Intent intent = new Intent(ctx, PollService.class);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent);
        else ctx.startService(intent);
    }


    private Notification serviceNotification(String text) {
        // Aqil v0.2.4 verdict: keep the service always running, but
        // make its mandatory foreground notification as invisible as
        // Android allows. No action button (his freeze button stops
        // the app), no large cat icon, no timestamp, no badge, secret
        // on the lock screen. Message notifications keep the cat.
        Notification.Builder builder = new Notification.Builder(this, Notify.CHANNEL_SERVICE)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("SillyBunny")
                .setContentText(text + batteryNote())
                .setContentIntent(Notify.openApp(this))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setBadgeIconType(Notification.BADGE_ICON_NONE)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setLocalOnly(true);
        // Silent comes from the IMPORTANCE_MIN channel (no sound/vibration).
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(
                    Notification.FOREGROUND_SERVICE_DEFERRED);
        }
        return builder.build();
    }

    private String batteryNote() {
        android.os.PowerManager pm = getSystemService(android.os.PowerManager.class);
        boolean exempt = pm != null
                && pm.isIgnoringBatteryOptimizations(getPackageName());
        return exempt ? "" : " · بدون استثناء بطارية";
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Clear any legacy app-off flag from v0.2.3.
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .remove(KEY_APP_OFF).apply();
        Notify.ensureChannels(this);
        Notification n = serviceNotification("الإشعارات شغالة");
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(1, n);
        }
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        seenIds.addAll(prefs.getStringSet("seen_message_ids", new HashSet<>()));
        baselineDone = prefs.getBoolean("poll_baseline_done", false);
        if (worker == null || !worker.isAlive()) {
            running = true;
            worker = new Thread(this::loop, "neconyan-poll");
            worker.setDaemon(true);
            worker.start();
        }
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Exiting/swiping the app must not kill notifications
        // (Pocket behaviour Aqil asked for): schedule an
        // immediate restart unless explicitly switched off.
        if (isEnabled(this)) {
            scheduleRestart(this);
        }
        super.onTaskRemoved(rootIntent);
    }

    static void scheduleRestart(Context ctx) {
        android.app.AlarmManager am =
                ctx.getSystemService(android.app.AlarmManager.class);
        if (am == null) return;
        android.app.PendingIntent pi = android.app.PendingIntent.getService(
                ctx, 11, new Intent(ctx, PollService.class),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT
                        | android.app.PendingIntent.FLAG_IMMUTABLE);
        am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + 1000, pi);
    }

    @Override
    public void onDestroy() {
        running = false;
        if (worker != null) worker.interrupt();
        if (isEnabled(this)) {
            scheduleRestart(this);
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void updateStatus(String text) {
        if (text.equals(lastStatus)) return;
        lastStatus = text;
        Notification n = serviceNotification(text);
        android.app.NotificationManager nm =
                getSystemService(android.app.NotificationManager.class);
        if (nm != null) nm.notify(1, n);
    }

    private void loop() {
        while (running) {
            try {
                pollOnce();
            } catch (Exception e) {
                // Server off or auth required: stay quiet, retry,
                // but show the state in the service notification so
                // a silent failure is visible instead of hidden.
                cookie = null;
                csrf = null;
                updateStatus("الإشعارات شغالة · الفحص يفشل: "
                        + e.getClass().getSimpleName());
            }
            try {
                android.os.PowerManager pm = getSystemService(android.os.PowerManager.class);
                Thread.sleep(pm != null && !pm.isInteractive()
                        ? INTERVAL_SCREEN_OFF_MS : INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void ensureSession() throws Exception {
        if (csrf != null) return;
        HttpURLConnection conn = (HttpURLConnection) new URL(BASE + "/csrf-token").openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);
        // cookie-session sets TWO cookies (session + session.sig);
        // sending only the first makes every POST fail CSRF (403),
        // which is why no notification ever arrived in v0.1.0.
        java.util.List<String> setCookies = conn.getHeaderFields().get("Set-Cookie");
        if (setCookies != null && !setCookies.isEmpty()) {
            StringBuilder joined = new StringBuilder();
            for (String c : setCookies) {
                if (joined.length() > 0) joined.append("; ");
                joined.append(c.split(";", 2)[0]);
            }
            cookie = joined.toString();
        }
        String body = readAll(conn);
        csrf = new JSONObject(body).optString("token", null);
        if (csrf == null) csrf = new JSONObject(body).optString("csrfToken", "");
    }

    private void pollOnce() throws Exception {
        ensureSession();
        HttpURLConnection conn = (HttpURLConnection) new URL(
                BASE + "/api/neconyan-conversation/store/get").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(8000);
        conn.setRequestProperty("Connection", "close");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        if (cookie != null) conn.setRequestProperty("Cookie", cookie);
        if (csrf != null && !csrf.isEmpty()) conn.setRequestProperty("X-CSRF-Token", csrf);
        JSONObject payload = new JSONObject();
        if (knownVersion >= 0) payload.put("knownVersion", knownVersion);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(payload.toString().getBytes(StandardCharsets.UTF_8));
        }
        if (conn.getResponseCode() != 200) {
            updateStatus("الإشعارات شغالة · الفحص رجع "
                    + conn.getResponseCode());
            cookie = null;
            csrf = null;
            return;
        }
        JSONObject response;
        try { response = new JSONObject(readAll(conn)); }
        finally { conn.disconnect(); }
        if (response.optBoolean("unchanged")) return;
        knownVersion = response.optLong("version", knownVersion);
        JSONObject store = response.optJSONObject("store");
        if (store == null) return;
        scan(store);
        baselineDone = true;
        Set<String> trimmed = seenIds.size() > 4000
                ? new HashSet<>(new java.util.ArrayList<>(seenIds)
                        .subList(seenIds.size() - 4000, seenIds.size()))
                : new HashSet<>(seenIds);
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putStringSet("seen_message_ids", trimmed)
                .putBoolean("poll_baseline_done", true)
                .apply();
        updateStatus("الإشعارات شغالة");
    }

    /** Recursively find branch objects (messages + unread). */
    private void scan(Object node) {
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONArray messages = obj.optJSONArray("messages");
            if (messages != null && obj.has("unread")) {
                int unread = obj.optInt("unread", 0);
                for (int i = 0; i < messages.length(); i++) {
                    JSONObject msg = messages.optJSONObject(i);
                    if (msg == null) continue;
                    String id = msg.optString("id", "");
                    if (id.isEmpty() || !seenIds.add(id)) continue;
                    String role = msg.optString("role", "");
                    if (!baselineDone || unread <= 0) continue;
                    if ("user".equals(role) || "system".equals(role)) continue;
                    String name = msg.optString("name", "SillyBunny");
                    String body = msg.optString("mes", "");
                    Notify.show(this, id.hashCode(),
                            "رسالة جديدة من " + name, strip(body));
                }
            }
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) scan(obj.opt(keys.next()));
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) scan(arr.opt(i));
        }
    }

    private static String strip(String text) {
        String clean = text.replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
        return clean.length() > 240 ? clean.substring(0, 240) : clean;
    }

    private static String readAll(HttpURLConnection conn) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            char[] buf = new char[8192];
            int read;
            while ((read = reader.read(buf)) > 0) sb.append(buf, 0, read);
        }
        return sb.toString();
    }
}
