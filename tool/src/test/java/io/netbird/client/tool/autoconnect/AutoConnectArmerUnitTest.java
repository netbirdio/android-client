package io.netbird.client.tool.autoconnect;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AutoConnectArmerUnitTest {

    @Test
    public void permissionStateChangeSeenOnReturnTriggersAResyncButTheFirstCheckDoesNot() {
        assertFalse(AutoConnectArmer.stateChanged(null, 0));
        assertFalse(AutoConnectArmer.stateChanged(1, 1));
        assertTrue(AutoConnectArmer.stateChanged(0, 1)); // notifications enabled in system settings
        assertTrue(AutoConnectArmer.stateChanged(1, 0));
    }
}
