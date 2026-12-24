package io.netbird.client.tool.autoconnect;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import io.netbird.client.tool.R;

/**
 * Tells the user auto-connect couldn't run because VPN consent was never
 * granted or was revoked — only an Activity can show that system dialog, so
 * a background trigger can't recover from this on its own. Rate-limited so a
 * network that keeps matching a trigger while consent is missing doesn't
 * spam the user.
 */
public final class AutoConnectConsentNotification {
    private static final String LOGTAG = "AutoConnectConsent";
    // Distinct from the other notification ids in this module (ForegroundNotification 102,
    // SessionNotification 103 and 104), which would replace or cancel this notice.
    private static final int NOTIFICATION_ID = 105;
    private static final String CHANNEL_ID = "netbird_auto_connect";
    private static final long MIN_INTERVAL_MS = 10 * 60 * 1000;

    private static volatile long lastShownAtMs = 0;

    /**
     * Not instantiable; all members are static.
     */
    private AutoConnectConsentNotification() {
    }

    /**
     * Posts the "VPN permission needed" notification, at most once per ten minutes. Tapping it opens MainActivity.
     * The ten minutes only start once a notification was actually posted, so a missing notification
     * permission does not suppress the notice after the user grants it.
     *
     * @param context any context; used to build and post the notification
     */
    public static void show(Context context) {
        showIfDue(System.currentTimeMillis(), () -> post(context));
    }

    /**
     * @param nowMs current time in milliseconds
     * @param post posts the notification and returns true only if it was posted
     * @return true if the notification was posted; the rate-limit timer starts only then
     */
    static boolean showIfDue(long nowMs, java.util.function.BooleanSupplier post) {
        if (nowMs - lastShownAtMs < MIN_INTERVAL_MS) {
            return false;
        }
        if (!post.getAsBoolean()) {
            return false;
        }
        lastShownAtMs = nowMs;
        return true;
    }

    /** For tests: forgets the last time a notification was posted. */
    static void resetRateLimit() {
        lastShownAtMs = 0;
    }

    /**
     * @param context any context
     * @return true if the notification was handed to the system, false if notifications are disabled or blocked
     */
    private static boolean post(Context context) {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            Log.w(LOGTAG, "notifications are disabled, not posting the auto-connect consent notification");
            return false;
        }

        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.auto_connect_notification_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT);
        manager.createNotificationChannel(channel);

        Intent intent = new Intent();
        intent.setClassName(context.getPackageName(), "io.netbird.client.MainActivity");
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pendingIntent = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE);

        Notification notification = new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.notification_icon_error)
                .setContentTitle(context.getString(R.string.auto_connect_consent_notification_title))
                .setContentText(context.getString(R.string.auto_connect_consent_notification_text))
                .setStyle(new NotificationCompat.BigTextStyle()
                        .bigText(context.getString(R.string.auto_connect_consent_notification_text)))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build();
        try {
            manager.notify(NOTIFICATION_ID, notification);
            return true;
        } catch (SecurityException e) {
            // POST_NOTIFICATIONS runtime permission not granted (API 33+)
            Log.w(LOGTAG, "cannot post auto-connect consent notification", e);
            return false;
        }
    }
}
