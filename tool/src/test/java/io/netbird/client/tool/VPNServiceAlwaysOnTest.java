package io.netbird.client.tool;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.os.Build;
import android.os.Process;

import org.junit.Test;

public class VPNServiceAlwaysOnTest {

    private static final int MY_UID = 10247;

    @Test
    public void returnsFalseWhenContextIsNull() {
        assertFalse(VPNService.isUsingAlwaysOnVPN(null));
    }

    @Test
    public void returnsFalseWhenActiveNetworkIsNotVpn() {
        assertFalse(VPNService.isOtherVpnActive(false, Build.VERSION_CODES.R, Process.INVALID_UID, MY_UID));
    }

    @Test
    public void returnsFalseWhenActiveVpnBelongsToCurrentAppOnApi30Plus() {
        assertFalse(VPNService.isOtherVpnActive(true, Build.VERSION_CODES.R, MY_UID, MY_UID));
    }

    @Test
    public void returnsTrueWhenActiveVpnBelongsToAnotherAppOnApi30Plus() {
        assertTrue(VPNService.isOtherVpnActive(true, Build.VERSION_CODES.R, Process.INVALID_UID, MY_UID));
        assertTrue(VPNService.isOtherVpnActive(true, Build.VERSION_CODES.R, MY_UID + 1, MY_UID));
    }

    @Test
    public void returnsTrueWhenActiveVpnPresentBelowApi30() {
        assertTrue(VPNService.isOtherVpnActive(true, Build.VERSION_CODES.Q, MY_UID, MY_UID));
    }
}
