package io.netbird.client.tool.autoconnect;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import io.netbird.client.tool.MDMBridge;

import java.util.ArrayList;
import java.util.List;

/**
 * Auto-connect trigger state and the manually-entered trusted-network list.
 * These are pure Android/OS-level settings (network transport type, Wi-Fi
 * SSID/BSSID) with no equivalent in the Go engine's own config, so — unlike
 * Rosenpass/DNS/routes, which persist through the gomobile Preferences
 * binding into the engine's config.json — they live in a dedicated
 * SharedPreferences file, following the same pattern as {@link
 * io.netbird.client.tool.Preferences}.
 */
public class AutoConnectPreferences {
    private static final String LOGTAG = "AutoConnectPreferences";
    private static final String PREFS = "netbird_auto_connect";

    private static final String KEY_WIFI = "wifiEnabled";
    private static final String KEY_MOBILE = "mobileEnabled";
    private static final String KEY_ETHERNET = "ethernetEnabled";
    private static final String KEY_NO_NETWORK = "disconnectOnNoNetworkEnabled";
    private static final String KEY_TRUSTED_NETWORKS = "trustedNetworksJson";

    private final SharedPreferences sharedPref;
    // Null in unit tests, where the policy is stubbed by overriding isDisabledByPolicy().
    private final Context context;

    /** For tests: backs the preferences with the given store instead of the app's file. */
    AutoConnectPreferences(SharedPreferences sharedPref) {
        this.sharedPref = sharedPref;
        this.context = null;
    }

    /**
     * @param context any context; opens the private auto-connect preferences file
     */
    public AutoConnectPreferences(Context context) {
        this.context = context.getApplicationContext();
        sharedPref = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /**
     * @return true when the organisation's managed configuration sets {@code disableAutoConnect};
     *         false when it does not, or when the policy cannot be read (a failed read never locks the user out)
     */
    public boolean isDisabledByPolicy() {
        return context != null && MDMBridge.restrictions(context).mdm.disableAutoConnect;
    }

    /**
     * @return true if connecting on untrusted Wi-Fi is enabled (default false)
     */
    public boolean isWifiTriggerEnabled() {
        return sharedPref.getBoolean(KEY_WIFI, false);
    }

    /**
     * @param enabled whether to connect on untrusted Wi-Fi
     */
    public void setWifiTriggerEnabled(boolean enabled) {
        sharedPref.edit().putBoolean(KEY_WIFI, enabled).apply();
    }

    /**
     * @return true if connecting on mobile data is enabled (default false)
     */
    public boolean isMobileTriggerEnabled() {
        return sharedPref.getBoolean(KEY_MOBILE, false);
    }

    /**
     * @param enabled whether to connect on mobile data
     */
    public void setMobileTriggerEnabled(boolean enabled) {
        sharedPref.edit().putBoolean(KEY_MOBILE, enabled).apply();
    }

    /**
     * @return true if connecting on Ethernet is enabled (default false)
     */
    public boolean isEthernetTriggerEnabled() {
        return sharedPref.getBoolean(KEY_ETHERNET, false);
    }

    /**
     * @param enabled whether to connect on Ethernet
     */
    public void setEthernetTriggerEnabled(boolean enabled) {
        sharedPref.edit().putBoolean(KEY_ETHERNET, enabled).apply();
    }

    /**
     * @return true if the VPN is disconnected when no network is available (default false)
     */
    public boolean isDisconnectOnNoNetworkEnabled() {
        return sharedPref.getBoolean(KEY_NO_NETWORK, false);
    }

    /**
     * @param enabled whether to disconnect when offline
     */
    public void setDisconnectOnNoNetworkEnabled(boolean enabled) {
        sharedPref.edit().putBoolean(KEY_NO_NETWORK, enabled).apply();
    }

    /**
     * @return true if at least one trigger is enabled and the organisation has not disabled auto-connect,
     *         i.e. background monitoring is needed; the stored trigger settings are kept either way
     */
    public boolean isAnyTriggerArmed() {
        return !isDisabledByPolicy() && (isWifiTriggerEnabled() || isMobileTriggerEnabled()
                || isEthernetTriggerEnabled() || isDisconnectOnNoNetworkEnabled());
    }

    /**
     * @return a mutable copy of the stored trusted networks; empty if none or if the stored JSON is unreadable
     */
    public List<TrustedNetwork> getTrustedNetworks() {
        List<TrustedNetwork> result = new ArrayList<>();
        String raw = sharedPref.getString(KEY_TRUSTED_NETWORKS, "[]");
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                result.add(TrustedNetwork.fromJson(array.getJSONObject(i)));
            }
        } catch (JSONException e) {
            Log.e(LOGTAG, "failed to parse trusted networks", e);
        }
        return result;
    }

    /**
     * Appends the network unless an equal entry is already stored.
     *
     * @param network the entry to add
     */
    public void addTrustedNetwork(TrustedNetwork network) {
        List<TrustedNetwork> networks = getTrustedNetworks();
        if (networks.contains(network)) {
            return;
        }
        networks.add(network);
        saveTrustedNetworks(networks);
    }

    /**
     * Removes the network if present.
     *
     * @param network the entry to remove
     */
    public void removeTrustedNetwork(TrustedNetwork network) {
        List<TrustedNetwork> networks = getTrustedNetworks();
        if (networks.remove(network)) {
            saveTrustedNetworks(networks);
        }
    }

    /**
     * Persists the list as JSON; leaves the stored value untouched if serialization fails.
     *
     * @param networks the full list to store
     */
    private void saveTrustedNetworks(List<TrustedNetwork> networks) {
        JSONArray array = new JSONArray();
        try {
            for (TrustedNetwork network : networks) {
                array.put(network.toJson());
            }
        } catch (JSONException e) {
            Log.e(LOGTAG, "failed to serialize trusted networks", e);
            return;
        }
        sharedPref.edit().putString(KEY_TRUSTED_NETWORKS, array.toString()).apply();
    }
}
