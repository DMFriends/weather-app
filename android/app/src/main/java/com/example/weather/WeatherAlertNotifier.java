package com.example.weather;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Posts notifications for WeatherAPI alerts after native forecast refresh (e.g.
 * swipe-dismiss on the ongoing weather notification). Dedup strings match TS ({@link #dedupKey}). Each post
 * uses a sequential notification id in the reserved band so postings do not replace each other in-batch.
 */
public final class WeatherAlertNotifier {

    private static final String TAG = "WeatherAlertNotifier";

    /**
     * Neither channel is IMPORTANCE_HIGH, so alerts never pop up over the screen as heads-up
     * notifications: they only appear in the status bar and notification shade. Android does not let
     * an app change a channel's importance after creation, so each sound setting has its own channel.
     */
    static final String CHANNEL_ID_SILENT = "weather_alerts_silent";
    static final String CHANNEL_ID_SOUND = "weather_alerts_sound";
    /** IMPORTANCE_HIGH channel used by older builds. Deleted so its heads-up behaviour cannot return. */
    private static final String LEGACY_CHANNEL_ID = "weather_alerts";

    private static final String PREFS = "weather_native_notification";
    private static final String KEY_PENDING_JSON = "pending_alerts_json";
    private static final String KEY_ALERTS_PAGE_OPENED = "alerts_page_opened";
    private static final String KEY_ALERTS_ENABLED = "alert_notifications_enabled";
    private static final String KEY_ALERTS_SOUND = "alert_notifications_sound";

    private static final int ALERT_NOTIFICATION_ID_BASE = 80_000;
    private static final int ALERT_NOTIFICATION_ID_RANGE = 9_000;

    private static String alertNotificationTag(int id) {
        return "weather_alert_" + id;
    }

    private static final Pattern WS = Pattern.compile("\\s+");

    private WeatherAlertNotifier() {}

    /** Clears any OS alert notifications in the app's reserved id band (Capacitor + native). */
    public static void cancelAllScheduledAlertNotifications(Context context) {
        cancelAlertNotificationsFrom(context, ALERT_NOTIFICATION_ID_BASE);
    }

    /**
     * Cancels the posted alert notifications with an id from {@code firstStaleId} to the end of the
     * band. It reads the app's active notifications instead of cancelling every id in the band,
     * because one binder call per id blocks the calling thread for seconds.
     */
    private static void cancelAlertNotificationsFrom(Context context, int firstStaleId) {
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        StatusBarNotification[] active;
        try {
            active = nm.getActiveNotifications();
        } catch (Exception e) {
            Log.w(TAG, "getActiveNotifications failed", e);
            return;
        }
        for (StatusBarNotification sbn : active) {
            int id = sbn.getId();
            if (id >= firstStaleId && id < ALERT_NOTIFICATION_ID_BASE + ALERT_NOTIFICATION_ID_RANGE) {
                nm.cancel(sbn.getTag(), id);
            }
        }
    }

    public static void ensureChannels(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        nm.deleteNotificationChannel(LEGACY_CHANNEL_ID);

        NotificationChannel silent =
            new NotificationChannel(
                CHANNEL_ID_SILENT,
                "Weather alerts (silent)",
                NotificationManager.IMPORTANCE_LOW
            );
        silent.setDescription("Severe weather alerts, shown in the notification shade without sound.");
        nm.createNotificationChannel(silent);

        NotificationChannel sound =
            new NotificationChannel(
                CHANNEL_ID_SOUND,
                "Weather alerts",
                NotificationManager.IMPORTANCE_DEFAULT
            );
        sound.setDescription("Severe weather alerts, shown in the notification shade with sound.");
        sound.enableVibration(true);
        nm.createNotificationChannel(sound);
    }

    public static boolean areAlertsEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ALERTS_ENABLED, true);
    }

    private static boolean isSoundEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ALERTS_SOUND, true);
    }

    /**
     * Saved from the alerts page. Stored here, not only in JS, because {@link WeatherSyncWorker}
     * posts alerts while the WebView is not running. Turning alerts off also removes posted ones.
     *
     * <p>The settings live on the alerts page, so opening it to change them would otherwise always
     * suppress the exit announcement ({@link #markAlertsPageOpened}). A settings change clears that
     * flag, so leaving the app posts the current alerts with the new settings.
     */
    public static void setPreferences(Context context, boolean enabled, boolean sound) {
        Context app = context.getApplicationContext();
        prefs(app).edit().putBoolean(KEY_ALERTS_ENABLED, enabled).putBoolean(KEY_ALERTS_SOUND, sound).apply();
        clearAlertsPageOpened(app);
        if (!enabled) {
            clearPending(app);
            cancelAllScheduledAlertNotifications(app);
            WeatherAlertDedupStorage.saveMapJson(app, "{}");
        }
    }

    /**
     * Parses {@code alerts} from {@code forecast.json}: clears prior alert notifications in the app id
     * band, posts current non-expired alerts, persists dedup map for tap routing.
     *
     * <p>While the app is in the foreground the alerts are stashed instead of posted, and
     * {@link #postPendingIfAny} releases them when the user leaves. That handoff lives here rather
     * than in JS because Android pauses the WebView on background — a JS-side flush scheduled at
     * that moment may simply never run.
     *
     * @return false if nothing was posted, so the caller leaves its "already pushed" bookkeeping
     *     alone and retries later.
     */
    public static boolean scheduleFromForecastRoot(Context context, JSONObject root) {
        if (!areAlertsEnabled(context)) {
            // True so callers record the set as handled instead of retrying it.
            return true;
        }

        // Don't stack alert notifications on top of the "Updating…" spinner. Dedup state and the
        // currently posted alerts are deliberately left untouched so the next sync re-posts these.
        if (WeatherNotificationHelper.isUpdatingNotificationPosted(context)) {
            Log.i(TAG, "refresh in flight; stashing alerts for later");
            stashPending(context, root);
            return false;
        }

        // Enforced here as well as in JS: this also runs from a Worker/Receiver (e.g. swiping the
        // weather notification while the app is open), which never passes through the JS gate.
        if (WeatherNotificationHelper.isAppForeground(context)) {
            Log.i(TAG, "app in foreground; stashing alerts until the user leaves");
            stashPending(context, root);
            return false;
        }
        try {
            scheduleFromForecastRootInner(context, root);
            clearPending(context);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "scheduleFromForecastRoot failed", e);
            return false;
        }
    }

    private static void stashPending(Context context, JSONObject root) {
        prefs(context).edit().putString(KEY_PENDING_JSON, root.toString()).apply();
    }

    private static void clearPending(Context context) {
        prefs(context).edit().remove(KEY_PENDING_JSON).apply();
    }

    /**
     * Records that the user opened /alerts during this foreground session. Reading the alerts in the
     * app means nothing is announced on the way out — deliberately a plain session flag rather than
     * a per-alert-set comparison, since the background sync worker stashes without any identifier
     * and its view of an alert set can differ from the page's for the same underlying alerts.
     */
    public static void markAlertsPageOpened(Context context) {
        prefs(context).edit().putBoolean(KEY_ALERTS_PAGE_OPENED, true).apply();
    }

    /** Starts a fresh foreground session; the user has not read anything in it yet. */
    public static void clearAlertsPageOpened(Context context) {
        prefs(context).edit().putBoolean(KEY_ALERTS_PAGE_OPENED, false).apply();
    }

    /**
     * Posts anything stashed while the app was in front. Called from {@link MainActivity#onStop},
     * i.e. once the app is genuinely no longer visible.
     */
    public static void postPendingIfAny(Context context) {
        Context app = context.getApplicationContext();
        SharedPreferences prefs = prefs(app);

        boolean readInApp = prefs.getBoolean(KEY_ALERTS_PAGE_OPENED, false);
        // Consumed here rather than only on the next onStart, so this suppresses just this exit —
        // alerts a later background sync turns up while the app stays closed still notify.
        clearAlertsPageOpened(app);

        String json = prefs.getString(KEY_PENDING_JSON, null);
        if (json == null || json.isEmpty()) return;
        clearPending(app);
        if (!areAlertsEnabled(app)) return;

        if (readInApp) {
            Log.i(TAG, "user opened /alerts this session; not notifying on exit");
            return;
        }

        try {
            scheduleFromForecastRootInner(app, new JSONObject(json));
        } catch (Exception e) {
            Log.e(TAG, "postPendingIfAny failed", e);
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static void scheduleFromForecastRootInner(Context context, JSONObject root) throws JSONException {
        Context app = context.getApplicationContext();

        JSONObject locObj = root.optJSONObject("location");
        if (locObj != null) {
            double lat = locObj.optDouble("lat", Double.NaN);
            double lon = locObj.optDouble("lon", Double.NaN);
            if (!Double.isNaN(lat) && !Double.isNaN(lon)) {
                WeatherAlertDedupStorage.maybeClearDedupForLocation(app, lat, lon);
            }
        }

        // Every refresh reposts all active alerts. Alerts announced before are reposted without sound.
        JSONObject previouslyNotified =
            WeatherAlertDedupStorage.pruneExpiredNotifiedMap(
                WeatherAlertDedupStorage.loadMapJson(app),
                System.currentTimeMillis()
            );

        JSONObject alertsWrap = root.optJSONObject("alerts");
        JSONArray alerts = coerceAlertsArray(alertsWrap);
        if (alerts == null || alerts.length() == 0) {
            cancelAllScheduledAlertNotifications(app);
            WeatherAlertDedupStorage.saveMapJson(app, "{}");
            return;
        }

        NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            WeatherAlertDedupStorage.saveMapJson(app, "{}");
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !nm.areNotificationsEnabled()) {
            Log.w(TAG, "Notifications disabled; skip alert scheduling");
            cancelAllScheduledAlertNotifications(app);
            WeatherAlertDedupStorage.saveMapJson(app, "{}");
            return;
        }

        ensureChannels(app);
        boolean sound = isSoundEnabled(app);

        long now = System.currentTimeMillis();
        JSONObject notified = new JSONObject();

        /** One id per posted alert this refresh — avoids hash collisions replacing another notify in-batch. */
        int notifySlot = 0;

        for (int i = 0; i < alerts.length(); i++) {
            JSONObject a = alerts.optJSONObject(i);
            if (a == null) continue;

            String key = dedupKey(a);
            if (key.replace("|", "").trim().isEmpty()) continue;

            long expiresMs = parseExpiresMs(a.optString("expires", ""));
            if (expiresMs < now) continue;

            if (!WeatherAlertLocationFilter.isAlertRelevantToLocation(a, locObj)) {
                continue;
            }

            if (notifySlot >= ALERT_NOTIFICATION_ID_RANGE) {
                Log.w(TAG, "Alert notification id band full; skipping remaining alerts");
                break;
            }

            notified.put(key, expiresMs);

            int id = ALERT_NOTIFICATION_ID_BASE + notifySlot;
            notifySlot++;

            String title = firstNonEmpty(a.optString("event", ""), a.optString("headline", ""), "Weather alert");
            String body = buildBody(a);

            Intent tap = new Intent(app, WeatherAlertTapReceiver.class);
            tap.putExtra(WeatherAlertTapReceiver.EXTRA_ALERT_KEY, key);

            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
            PendingIntent tapPi = PendingIntent.getBroadcast(app, id, tap, piFlags);

            // Priority only applies below Android 8, where there are no channels. PRIORITY_HIGH or
            // CATEGORY_ALARM would make the alert pop up over the screen.
            NotificationCompat.Builder b =
                new NotificationCompat.Builder(app, sound ? CHANNEL_ID_SOUND : CHANNEL_ID_SILENT)
                    .setSmallIcon(R.drawable.ic_stat_weather_rain)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                    .setContentIntent(tapPi)
                    .setAutoCancel(true)
                    .setPriority(sound ? NotificationCompat.PRIORITY_DEFAULT : NotificationCompat.PRIORITY_LOW)
                    .setSilent(!sound || previouslyNotified.has(key))
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC);

            // Same tag and id as the previous post, so this replaces it in place. Cancelling first would
            // make the alerts disappear from the shade and then come back.
            nm.notify(alertNotificationTag(id), id, b.build());
            Log.i(TAG, "Scheduled alert notification id=" + id + " key.len=" + key.length());
        }

        // Removes the alerts from the previous post that are not in this one.
        cancelAlertNotificationsFrom(app, ALERT_NOTIFICATION_ID_BASE + notifySlot);
        WeatherAlertDedupStorage.saveMapJson(app, notified.toString());
    }

    /**
     * WeatherAPI returns {@code alerts.alert} as either one JSON object or an array of objects.
     * {@link JSONArray#optJSONArray} misses the single-object form.
     */
    private static JSONArray coerceAlertsArray(JSONObject alertsWrap) {
        if (alertsWrap == null) return null;
        Object raw = alertsWrap.opt("alert");
        if (raw == null) return null;
        if (raw instanceof JSONArray) return (JSONArray) raw;
        if (raw instanceof JSONObject) {
            JSONArray arr = new JSONArray();
            arr.put((JSONObject) raw);
            return arr;
        }
        return null;
    }

    /** Sorted key\u000bvalue segments — must stay aligned with TS {@code alertCanonicalKvString}. */
    private static String alertCanonicalKvString(JSONObject a) {
        ArrayList<String> keys = new ArrayList<>();
        for (Iterator<String> it = a.keys(); it.hasNext(); ) {
            keys.add(it.next());
        }
        Collections.sort(keys);
        StringBuilder sb = new StringBuilder();
        for (String k : keys) {
            Object v = a.opt(k);
            String vs;
            if (v == null || v == JSONObject.NULL) {
                vs = "";
            } else if (v instanceof String) {
                vs = (String) v;
            } else {
                vs = String.valueOf(v);
            }
            sb.append(k).append('\u000b').append(vs).append('\u000c');
        }
        return sb.toString();
    }

    /** Unsigned DJB2 hex — matches TS {@code djb2UnsignedHex}. */
    private static String djb2RawHex(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        int h = 5381;
        for (int i = 0; i < raw.length(); i++) {
            h = ((h * 33) ^ raw.charAt(i)) | 0;
        }
        long uh = (long) h & 0xffffffffL;
        return Long.toHexString(uh);
    }

    static String dedupKey(JSONObject a) {
        String payloadFp = djb2RawHex(alertCanonicalKvString(a));
        return trim(a.optString("effective", ""))
            + "|"
            + trim(a.optString("expires", ""))
            + "|"
            + trim(a.optString("event", ""))
            + "|"
            + payloadFp;
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String firstNonEmpty(String... parts) {
        for (String p : parts) {
            if (!TextUtils.isEmpty(p)) return p;
        }
        return "Weather alert";
    }

    private static String buildBody(JSONObject a) {
        String headline = trim(a.optString("headline", ""));
        if (!headline.isEmpty()) return headline;
        String desc = trim(a.optString("desc", ""));
        if (!desc.isEmpty()) {
            String oneLine = WS.matcher(desc.trim()).replaceAll(" ");
            return oneLine.length() > 200 ? oneLine.substring(0, 197) + "…" : oneLine;
        }
        String areas = trim(a.optString("areas", ""));
        if (!areas.isEmpty()) return areas;
        return "Tap to view details.";
    }

    /** mirrors TS parseExpires — ISO-ish strings from WeatherAPI */
    private static long parseExpiresMs(String expiresRaw) {
        if (expiresRaw == null || expiresRaw.trim().isEmpty()) {
            return System.currentTimeMillis() + 24L * 3600 * 1000;
        }
        String s = expiresRaw.trim();
        String[] patterns =
            new String[] {
                "yyyy-MM-dd'T'HH:mm:ssXXX",
                "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                "yyyy-MM-dd HH:mm:ss XXX",
                "yyyy-MM-dd HH:mm:ss z",
            };
        for (String p : patterns) {
            try {
                SimpleDateFormat sdf = new SimpleDateFormat(p, Locale.US);
                sdf.setLenient(true);
                return sdf.parse(s).getTime();
            } catch (ParseException ignored) {
            }
        }
        return System.currentTimeMillis() + 24L * 3600 * 1000;
    }
}
