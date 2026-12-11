package io.netbird.client.tool.autoconnect;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

import androidx.core.content.ContextCompat;

import io.netbird.client.tool.VPNService;

/**
 * Starts or stops VPNService's background monitoring mode to match the
 * current trigger state. Called after every trigger toggle and from {@link
 * BootReceiver}, so the monitoring service is always armed exactly when at
 * least one auto-connect trigger is enabled.
 */
public final class AutoConnectArmer {
    private static final String LOGTAG = "AutoConnect";

    /**
     * Not instantiable; all members are static.
     */
    private AutoConnectArmer() {
    }

    /**
     * Starts the monitoring service when any trigger is enabled and stops it otherwise, for a
     * preference edit by the user (a trigger toggle or a trusted-network change).
     *
     * @param context any context; used to read preferences and address {@link VPNService}
     */
    public static void sync(Context context) {
        send(context, true);
    }

    /**
     * Same as {@link #sync} but for a re-arm that is not a preference edit (after a connect, a
     * permission grant): the service re-evaluates without handing a running session to the user.
     *
     * @param context any context; used to read preferences and address {@link VPNService}
     */
    public static void resync(Context context) {
        send(context, false);
    }

    /**
     * Ends a manual override (the Resume button) and applies the rules in full.
     *
     * @param context any context; used to address {@link VPNService}
     */
    public static void resume(Context context) {
        context.startService(new Intent(context, VPNService.class).setAction(VPNService.ACTION_RESUME_AUTO_CONNECT));
    }

    /**
     * @param last the permission state seen the last time the screen checked, null before the first check
     * @param now the state now
     * @return true if the screen saw the state change (e.g. while away in system settings), so it
     *         should {@link #resync}; never on the first check
     */
    public static boolean stateChanged(Integer last, int now) {
        return last != null && last != now;
    }

    private static void send(Context context, boolean userEdit) {
        AutoConnectPreferences preferences = new AutoConnectPreferences(context);
        boolean armed = preferences.isAnyTriggerArmed();
        Log.d(LOGTAG, "AutoConnectArmer.sync(): wifi=" + preferences.isWifiTriggerEnabled()
                + " mobile=" + preferences.isMobileTriggerEnabled()
                + " ethernet=" + preferences.isEthernetTriggerEnabled()
                + " noNetwork=" + preferences.isDisconnectOnNoNetworkEnabled()
                + " -> armed=" + armed);
        Intent intent = new Intent(context, VPNService.class);
        if (armed) {
            intent.setAction(VPNService.ACTION_START_MONITORING);
            intent.putExtra(VPNService.EXTRA_USER_EDIT, userEdit);
            ContextCompat.startForegroundService(context, intent);
        } else {
            intent.setAction(VPNService.ACTION_STOP_MONITORING);
            context.startService(intent);
        }
    }
}
