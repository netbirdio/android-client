package io.netbird.client.tool.autoconnect;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TrustedNetworkUnitTest {

    @Test
    public void ssidEntryMatchesSameSsidAnyAccessPoint() {
        TrustedNetwork network = new TrustedNetwork("Home", null);
        assertTrue(network.matches("Home", "AA:BB:CC:DD:EE:01"));
        assertTrue(network.matches("Home", null));
        assertFalse(network.matches("Office", "AA:BB:CC:DD:EE:01"));
        assertFalse(network.matches(null, null));
    }

    @Test
    public void bssidIsTheSoleKeyAndCaseInsensitive() {
        TrustedNetwork network = new TrustedNetwork("Home", "aa:bb:cc:dd:ee:01");
        assertTrue(network.matches("Anything", "AA:BB:CC:DD:EE:01"));
        assertFalse(network.matches("Home", "AA:BB:CC:DD:EE:02"));
        assertFalse(network.matches("Home", null));
    }

    @Test
    public void ssidWhitespaceIsPreservedAndMatchesTheLiveSsid() {
        TrustedNetwork network = new TrustedNetwork(" Home ", null);
        assertTrue(" Home ".equals(network.ssid));
        assertTrue(network.matches(" Home ", null));
    }

    @Test
    public void trimmedEntryStillMatchesPaddedLiveSsidAndViceVersa() {
        // Entries saved trimmed by older versions must keep matching.
        assertTrue(new TrustedNetwork("Home", null).matches(" Home ", null));
        assertTrue(new TrustedNetwork(" Home ", null).matches("Home", null));
        assertFalse(new TrustedNetwork("Home", null).matches("Hom e", null));
    }

    @Test
    public void blankSsidBecomesNull() {
        assertTrue(new TrustedNetwork("   ", "AA:BB:CC:DD:EE:01").ssid == null);
    }

    @Test
    public void ssidLimitIsThirtyTwoUtf8Bytes() {
        assertTrue(TrustedNetwork.isValidSsidLength("a".repeat(32)));
        assertFalse(TrustedNetwork.isValidSsidLength("a".repeat(33)));
        // 2-byte characters: 16 fit, 17 do not, though both are well under 32 characters.
        assertTrue(TrustedNetwork.isValidSsidLength("é".repeat(16)));
        assertFalse(TrustedNetwork.isValidSsidLength("é".repeat(17)));
        // 4-byte emoji: 8 fit, 9 do not.
        assertTrue(TrustedNetwork.isValidSsidLength("😀".repeat(8)));
        assertFalse(TrustedNetwork.isValidSsidLength("😀".repeat(9)));
    }
}
