package io.netbird.client.tool.networks;

import androidx.annotation.IntDef;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;


/**
 * Shared constants for network-change tracking.
 */
public class Constants {
    /**
     * Transport categories reported by {@link NetworkChangeDetector}.
     */
    @IntDef(value = {NetworkType.NONE, NetworkType.WIFI, NetworkType.MOBILE, NetworkType.ETHERNET})
    @Retention(RetentionPolicy.SOURCE)
    public @interface NetworkType {
        int NONE = 0;
        int WIFI = 1;
        int MOBILE = 2;
        int ETHERNET = 3;
    }
}