package io.netbird.client.tool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MDMRestrictionsTest {

    private static final String FULL = "{"
            + "\"mdm\":{"
            + "\"managementURL\":\"https://vpn.example.com:443\","
            + "\"preSharedKey\":true,"
            + "\"rosenpassEnabled\":true,"
            + "\"rosenpassPermissive\":false,"
            + "\"allowServerSSH\":false,"
            + "\"splitTunnelMode\":true,"
            + "\"splitTunnelApps\":true,"
            + "\"disableAdvancedView\":true},"
            + "\"features\":{\"disableProfiles\":true,\"disableNetworks\":false}}";

    @Test
    public void readsTheSnapshot() {
        MDMRestrictions restrictions = MDMRestrictions.decode(FULL);

        assertEquals("https://vpn.example.com:443", restrictions.mdm.managementURL);
        assertTrue(restrictions.mdm.managesManagementURL());
        assertTrue(restrictions.mdm.preSharedKey);
        assertTrue(restrictions.mdm.rosenpassEnabled);
        assertFalse(restrictions.mdm.rosenpassPermissive);
        assertTrue(restrictions.features.disableProfiles);
        assertFalse(restrictions.features.disableNetworks);
    }

    @Test
    public void triStatesTellManagedFromUnmanaged() {
        MDMRestrictions managedFalse = MDMRestrictions.decode(FULL);
        assertEquals(Boolean.FALSE, managedFalse.mdm.allowServerSSH);

        MDMRestrictions unmanaged = MDMRestrictions.decode("{\"mdm\":{}}");
        assertNull(unmanaged.mdm.allowServerSSH);
        assertNull(unmanaged.mdm.disableAdvancedView);

        MDMRestrictions explicitNull = MDMRestrictions.decode("{\"mdm\":{\"allowServerSSH\":null}}");
        assertNull(explicitNull.mdm.allowServerSSH);
    }

    @Test
    public void onlyAnExplicitTrueHidesTheAdvancedSection() {
        assertTrue(MDMRestrictions.decode(FULL).mdm.hidesAdvancedView());
        assertFalse(MDMRestrictions.decode("{\"mdm\":{\"disableAdvancedView\":false}}")
                .mdm.hidesAdvancedView());
        assertFalse(MDMRestrictions.EMPTY.mdm.hidesAdvancedView());
    }

    @Test
    public void eitherSplitTunnelKeyMeansTheSelectionIsManaged() {
        assertTrue(MDMRestrictions.decode(FULL).mdm.managesSplitTunnel());
        assertTrue(MDMRestrictions.decode("{\"mdm\":{\"splitTunnelApps\":true}}")
                .mdm.managesSplitTunnel());
        assertFalse(MDMRestrictions.EMPTY.mdm.managesSplitTunnel());
    }

    @Test
    public void missingAndUnknownKeysAreSurvivable() {
        MDMRestrictions restrictions = MDMRestrictions.decode(
                "{\"mdm\":{\"somethingNewer\":true},\"features\":{}}");

        assertFalse(restrictions.mdm.preSharedKey);
        assertFalse(restrictions.features.disableProfiles);
        assertEquals("", restrictions.mdm.managementURL);
    }

    @Test
    public void anUnreadableSnapshotManagesNothing() {
        assertFalse(MDMRestrictions.decode("not json").mdm.preSharedKey);
        assertFalse(MDMRestrictions.decode("").features.disableNetworks);
        assertFalse(MDMRestrictions.decode(null).features.disableNetworks);
    }

    @Test
    public void namesTheKeysAPolicyRefused() {
        assertEquals("rosenpassEnabled", MDMRestrictions.rejectedKeys(
                "fields managed by MDM cannot be modified: [rosenpassEnabled]"));
        assertEquals("preSharedKey, managementURL", MDMRestrictions.rejectedKeys(
                "fields managed by MDM cannot be modified: [preSharedKey, managementURL]"));
    }

    @Test
    public void aRefusalWithoutKeysIsStillARefusal() {
        assertEquals("", MDMRestrictions.rejectedKeys("fields managed by MDM cannot be modified"));
    }

    @Test
    public void anOrdinaryFailureIsNotARefusal() {
        assertNull(MDMRestrictions.rejectedKeys("permission denied: /data/config.json"));
        assertNull(MDMRestrictions.rejectedKeys(null));
    }

    @Test
    public void readsTheNetworkOverrides() {
        MDMRestrictions managed = MDMRestrictions.decode(
                "{\"mdm\":{\"disableDNS\":true,\"disableFirewall\":true,\"disableIPv6\":true}}");
        assertTrue(managed.mdm.disableDNS);
        assertTrue(managed.mdm.disableFirewall);
        assertTrue(managed.mdm.disableIPv6);

        assertFalse(MDMRestrictions.EMPTY.mdm.disableDNS);
        assertFalse(MDMRestrictions.EMPTY.mdm.disableFirewall);
        assertFalse(MDMRestrictions.EMPTY.mdm.disableIPv6);
    }

    @Test
    public void readsForceRelay() {
        assertTrue(MDMRestrictions.decode("{\"mdm\":{\"forceRelay\":true}}").mdm.forceRelay);
        assertFalse(MDMRestrictions.EMPTY.mdm.forceRelay);
    }

    @Test
    public void readsTheMLKEMKeys() {
        MDMRestrictions managed = MDMRestrictions.decode(
                "{\"mdm\":{\"mlkemEnabled\":true,\"mlkemStrict\":true,\"mlkemForcedOn\":true}}");
        assertTrue(managed.mdm.mlkemEnabled);
        assertTrue(managed.mdm.mlkemStrict);
        assertTrue(managed.mdm.mlkemForcedOn);
        assertFalse(managed.mdm.mlkemForcedOff());

        assertFalse(MDMRestrictions.EMPTY.mdm.mlkemEnabled);
        assertFalse(MDMRestrictions.EMPTY.mdm.mlkemStrict);
        assertFalse(MDMRestrictions.EMPTY.mdm.mlkemForcedOn);
    }

    @Test
    public void aManagedFeatureNotForcedOnIsForcedOff() {
        MDMRestrictions off = MDMRestrictions.decode(
                "{\"mdm\":{\"mlkemEnabled\":true,\"rosenpassEnabled\":true}}");
        assertTrue(off.mdm.mlkemForcedOff());
        assertTrue(off.mdm.rosenpassForcedOff());

        MDMRestrictions on = MDMRestrictions.decode(
                "{\"mdm\":{\"rosenpassEnabled\":true,\"rosenpassForcedOn\":true}}");
        assertTrue(on.mdm.rosenpassForcedOn);
        assertFalse(on.mdm.rosenpassForcedOff());

        assertFalse(MDMRestrictions.EMPTY.mdm.mlkemForcedOff());
        assertFalse(MDMRestrictions.EMPTY.mdm.rosenpassForcedOff());
    }

    @Test
    public void rosenpassKeepsMLKEMOffOnlyWhenMLKEMIsUnmanaged() {
        MDMRestrictions rosenpassOnly = MDMRestrictions.decode(
                "{\"mdm\":{\"rosenpassEnabled\":true,\"rosenpassForcedOn\":true}}");
        assertTrue(rosenpassOnly.mdm.rosenpassKeepsMLKEMOff());

        MDMRestrictions both = MDMRestrictions.decode(
                "{\"mdm\":{\"rosenpassEnabled\":true,\"rosenpassForcedOn\":true,"
                        + "\"mlkemEnabled\":true,\"mlkemForcedOn\":true}}");
        assertFalse("a policy forcing both on runs ML-KEM", both.mdm.rosenpassKeepsMLKEMOff());

        assertFalse(MDMRestrictions.EMPTY.mdm.rosenpassKeepsMLKEMOff());
    }
}
