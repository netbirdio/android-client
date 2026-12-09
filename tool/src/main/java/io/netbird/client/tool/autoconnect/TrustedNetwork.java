package io.netbird.client.tool.autoconnect;

import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * A manually-entered Wi-Fi network the user trusts enough not to need the
 * VPN on (e.g. home or office Wi-Fi) — auto-connect treats it as exempt
 * rather than as something to connect on. At least one of ssid/bssid is
 * always non-null. When bssid is present it is the sole match key (a
 * specific access point); otherwise ssid is matched, which allows any access
 * point broadcasting that network name.
 */
public final class TrustedNetwork {
    private static final String KEY_SSID = "ssid";
    private static final String KEY_BSSID = "bssid";
    private static final int MAX_SSID_BYTES = 32;

    @Nullable
    public final String ssid;
    @Nullable
    public final String bssid;

    /**
     * Creates a trusted network; ssid is kept as entered (blank becomes null, since an SSID may legitimately have leading or trailing spaces) and bssid is trimmed and upper-cased.
     *
     * @param ssid network name, or null to match by bssid only
     * @param bssid access point address, or null to match by ssid only
     */
    public TrustedNetwork(@Nullable String ssid, @Nullable String bssid) {
        this.ssid = normalize(ssid);
        this.bssid = bssid == null ? null : bssid.trim().toUpperCase();
    }

    /**
     * @return value unchanged, or null when it is null or blank
     */
    @Nullable
    private static String normalize(@Nullable String value) {
        if (value == null || value.trim().isEmpty()) return null;
        return value;
    }

    /**
     * @param ssid a network name
     * @return true if it fits the 32-byte (UTF-8) limit an SSID has; a character count cannot enforce this
     */
    public static boolean isValidSsidLength(String ssid) {
        return ssid.getBytes(StandardCharsets.UTF_8).length <= MAX_SSID_BYTES;
    }

    /**
     * Tests whether the currently connected Wi-Fi is this trusted network. A bssid, when set, is the only key compared (case-insensitive); otherwise the ssid must match exactly or after trimming both (so entries saved trimmed by older versions still match).
     *
     * @param currentSsid SSID of the connected network, may be null
     * @param currentBssid BSSID of the connected access point, may be null
     * @return true if the current network is covered by this entry
     */
    public boolean matches(@Nullable String currentSsid, @Nullable String currentBssid) {
        if (bssid != null) {
            return bssid.equalsIgnoreCase(currentBssid);
        }
        if (ssid == null || currentSsid == null) {
            return false;
        }
        return ssid.equals(currentSsid) || ssid.trim().equals(currentSsid.trim());
    }

    /**
     * Serializes this entry, omitting null fields.
     *
     * @return JSON object with optional "ssid" and "bssid" keys
     * @throws JSONException if a value cannot be stored
     */
    public JSONObject toJson() throws JSONException {
        JSONObject json = new JSONObject();
        // Omit null fields rather than writing JSONObject.NULL, so
        // optString(key, null) round-trips them cleanly on read.
        if (ssid != null) json.put(KEY_SSID, ssid);
        if (bssid != null) json.put(KEY_BSSID, bssid);
        return json;
    }

    /**
     * Rebuilds an entry written by {@link #toJson()}; absent keys become null.
     *
     * @param json object with optional "ssid" and "bssid" keys
     * @return the parsed entry
     */
    public static TrustedNetwork fromJson(JSONObject json) {
        return new TrustedNetwork(json.optString(KEY_SSID, null), json.optString(KEY_BSSID, null));
    }

    /**
     * Two entries are equal when both ssid and bssid are equal.
     */
    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof TrustedNetwork)) return false;
        TrustedNetwork other = (TrustedNetwork) o;
        return Objects.equals(ssid, other.ssid) && Objects.equals(bssid, other.bssid);
    }

    /**
     * Hash consistent with {@link #equals(Object)}.
     */
    @Override
    public int hashCode() {
        return Objects.hash(ssid, bssid);
    }
}
