package io.netbird.client.tool.autoconnect;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

public class AutoConnectConsentNotificationUnitTest {
    private static final long NOW = 100_000_000L;
    private static final long TEN_MINUTES = 10 * 60 * 1000L;

    @Before
    public void setUp() {
        AutoConnectConsentNotification.resetRateLimit();
    }

    @Test
    public void failedPostDoesNotStartTheRateLimit() {
        // Notification permission missing: nothing was shown...
        assertFalse(AutoConnectConsentNotification.showIfDue(NOW, () -> false));
        // ...so once it is granted the very next attempt must still post.
        assertTrue(AutoConnectConsentNotification.showIfDue(NOW + 1, () -> true));
    }

    @Test
    public void successfulPostRateLimitsForTenMinutes() {
        assertTrue(AutoConnectConsentNotification.showIfDue(NOW, () -> true));
        assertFalse(AutoConnectConsentNotification.showIfDue(NOW + TEN_MINUTES - 1, () -> true));
        assertTrue(AutoConnectConsentNotification.showIfDue(NOW + TEN_MINUTES, () -> true));
    }

    @Test
    public void rateLimitedAttemptDoesNotTryToPost() {
        assertTrue(AutoConnectConsentNotification.showIfDue(NOW, () -> true));
        assertFalse(AutoConnectConsentNotification.showIfDue(NOW + 1, () -> {
            throw new AssertionError("must not post while rate limited");
        }));
    }
}
