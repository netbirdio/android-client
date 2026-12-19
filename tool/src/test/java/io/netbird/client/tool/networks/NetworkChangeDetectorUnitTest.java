package io.netbird.client.tool.networks;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

public class NetworkChangeDetectorUnitTest {
    private final Map<String, Integer> types = new HashMap<>();
    private final Map<String, Boolean> validated = new HashMap<>();

    private void track(String network, int type, boolean isValidated) {
        types.put(network, type);
        validated.put(network, isValidated);
    }

    @Test
    public void unvalidatedReplacementDoesNotClearAValidatedTransport() {
        track("wifiA", Constants.NetworkType.WIFI, true);
        track("wifiB", Constants.NetworkType.WIFI, false);
        assertTrue(NetworkChangeDetector.isTransportValidated(types, validated, Constants.NetworkType.WIFI));
    }

    @Test
    public void transportIsUnvalidatedOnceNoNetworkOfItIsValidated() {
        track("wifiA", Constants.NetworkType.WIFI, true);
        track("wifiB", Constants.NetworkType.WIFI, false);
        types.remove("wifiA");
        validated.remove("wifiA");
        assertFalse(NetworkChangeDetector.isTransportValidated(types, validated, Constants.NetworkType.WIFI));
    }

    @Test
    public void otherTransportsDoNotCountTowardsTheTransport() {
        track("cell", Constants.NetworkType.MOBILE, true);
        assertFalse(NetworkChangeDetector.isTransportValidated(types, validated, Constants.NetworkType.WIFI));
        assertTrue(NetworkChangeDetector.isTransportValidated(types, validated, Constants.NetworkType.MOBILE));
    }

    @Test
    public void networkWithoutAValidationEntryIsNotValidated() {
        types.put("wifiA", Constants.NetworkType.WIFI);
        assertFalse(NetworkChangeDetector.isTransportValidated(types, validated, Constants.NetworkType.WIFI));
    }
}
