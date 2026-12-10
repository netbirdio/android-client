package io.netbird.client.tool.autoconnect;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;

import org.junit.Before;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import io.netbird.client.tool.networks.Constants;

public class AutoConnectControllerUnitTest {

    /** Minimal in-memory SharedPreferences; only booleans and strings are used. */
    private static class MemoryPrefs implements SharedPreferences {
        final Map<String, Object> values = new HashMap<>();

        @Override public Map<String, ?> getAll() { return values; }
        @Override public String getString(String k, String d) { return (String) values.getOrDefault(k, d); }
        @Override public Set<String> getStringSet(String k, Set<String> d) { return d; }
        @Override public int getInt(String k, int d) { return d; }
        @Override public long getLong(String k, long d) { return d; }
        @Override public float getFloat(String k, float d) { return d; }
        @Override public boolean getBoolean(String k, boolean d) { return (Boolean) values.getOrDefault(k, d); }
        @Override public boolean contains(String k) { return values.containsKey(k); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }

        @Override
        public Editor edit() {
            return new Editor() {
                @Override public Editor putString(String k, String v) { values.put(k, v); return this; }
                @Override public Editor putStringSet(String k, Set<String> v) { return this; }
                @Override public Editor putInt(String k, int v) { return this; }
                @Override public Editor putLong(String k, long v) { return this; }
                @Override public Editor putFloat(String k, float v) { return this; }
                @Override public Editor putBoolean(String k, boolean v) { values.put(k, v); return this; }
                @Override public Editor remove(String k) { values.remove(k); return this; }
                @Override public Editor clear() { values.clear(); return this; }
                @Override public boolean commit() { return true; }
                @Override public void apply() { }
            };
        }
    }

    private static class FakeHost implements AutoConnectHost {
        boolean running;
        boolean connected;
        int connects;
        int disconnects;
        // Stands in for VPNService's binder, which tells the controller about every start and stop.
        AutoConnectController controller;

        @Override public boolean isEngineRunning() { return running; }
        @Override public boolean isEngineConnected() { return connected; }
        @Override public boolean hasVpnConsent() { return true; }
        @Override public void requestConnect() {
            connects++;
            if (controller != null) controller.onUserStart();
            running = true;
            connected = true;
        }
        @Override public void requestDisconnect() {
            disconnects++;
            if (controller != null) controller.onUserStop();
            running = false;
            connected = false;
        }
        @Override public void notifyConsentRequired() { }
    }

    /** Records scheduled work so tests run it by hand. */
    private static class FakeScheduler implements AutoConnectController.Scheduler {
        final java.util.List<Runnable> pending = new java.util.ArrayList<>();

        @Override public void postDelayed(Runnable task, long delayMs) { pending.add(task); }
        @Override public void cancel(Runnable task) { pending.remove(task); }

        boolean hasPending() { return !pending.isEmpty(); }
        Runnable last() { return pending.get(pending.size() - 1); }

        void runPending() {
            java.util.List<Runnable> tasks = new java.util.ArrayList<>(pending);
            pending.clear();
            for (Runnable task : tasks) task.run();
        }
    }

    private FakeScheduler scheduler;
    private AutoConnectPreferences preferences;
    private FakeHost host;
    private AutoConnectController controller;

    @Before
    public void setUp() {
        preferences = new AutoConnectPreferences(new MemoryPrefs());
        host = new FakeHost();
        // The Wi-Fi info provider is only consulted for Wi-Fi with trusted networks.
        scheduler = new FakeScheduler();
        controller = new AutoConnectController(preferences, null, host, scheduler);
        host.controller = controller;
    }

    @Test
    public void allTriggersOffNetworkEventDoesNotDisconnect() {
        host.running = true;
        host.connected = true;

        controller.onNetworkLost(Constants.NetworkType.MOBILE);
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.reevaluateNow();

        assertEquals(0, host.disconnects);
        assertTrue(host.running);
    }

    @Test
    public void manualConnectOnUnarmedNetworkTypeDoesNotDisconnect() {
        preferences.setWifiTriggerEnabled(true);
        host.running = true;
        host.connected = true;

        controller.onNetworkAvailable(Constants.NetworkType.MOBILE);
        controller.reevaluateNow();

        assertEquals(0, host.disconnects);
        assertEquals(0, host.connects);
    }

    @Test
    public void autoStartedConnectionDisconnectsWhenNetworkLeavesTrigger() {
        preferences.setMobileTriggerEnabled(true);
        controller.onNetworkAvailable(Constants.NetworkType.MOBILE);
        controller.reevaluateNow();
        assertEquals(1, host.connects);
        assertTrue(controller.ownsConnection());

        controller.onNetworkLost(Constants.NetworkType.MOBILE);
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.reevaluateNow();

        assertEquals(1, host.disconnects);
        assertFalse(controller.ownsConnection());
    }

    @Test
    public void autoStartedConnectionIsNotDisconnectedWhileStillConnecting() {
        preferences.setMobileTriggerEnabled(true);
        controller.onNetworkAvailable(Constants.NetworkType.MOBILE);
        controller.reevaluateNow();
        host.connected = false; // connecting or in the login flow

        controller.onNetworkLost(Constants.NetworkType.MOBILE);
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.reevaluateNow();

        assertEquals(0, host.disconnects);
    }

    @Test
    public void clearedOwnershipPreventsDisconnect() {
        preferences.setMobileTriggerEnabled(true);
        controller.onNetworkAvailable(Constants.NetworkType.MOBILE);
        controller.reevaluateNow();

        controller.onUserStart(); // user connected manually
        controller.onNetworkLost(Constants.NetworkType.MOBILE);
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.reevaluateNow();

        assertEquals(0, host.disconnects);
    }

    @Test
    public void disconnectDeferredWhileConnectingIsRetriedWhenEngineConnects() {
        preferences.setMobileTriggerEnabled(true);
        controller.onNetworkAvailable(Constants.NetworkType.MOBILE);
        controller.reevaluateNow();
        host.connected = false; // still connecting
        controller.onNetworkLost(Constants.NetworkType.MOBILE);
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.reevaluateNow();
        assertEquals(0, host.disconnects);

        host.connected = true;
        controller.onEngineConnected();
        scheduler.runPending();

        assertEquals(1, host.disconnects);
    }

    @Test
    public void retryAfterConnectDoesNotDisconnectManualConnection() {
        preferences.setMobileTriggerEnabled(true);
        host.running = true;
        host.connected = true;
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);

        controller.onEngineConnected();
        scheduler.runPending();

        assertEquals(0, host.disconnects);
    }

    @Test
    public void disposeCancelsPendingEvaluationAndIgnoresLaterCallbacks() {
        preferences.setMobileTriggerEnabled(true);
        controller.onNetworkAvailable(Constants.NetworkType.MOBILE);
        assertTrue(scheduler.hasPending());

        controller.dispose();
        assertFalse(scheduler.hasPending());

        controller.onNetworkAvailable(Constants.NetworkType.MOBILE);
        controller.onEngineConnected();
        controller.onSettingsChanged();
        controller.reevaluateNow();
        assertFalse(scheduler.hasPending());
        assertEquals(0, host.connects);
        assertEquals(0, host.disconnects);
    }

    @Test
    public void transportValidationUpdatesValidatedTypes() {
        preferences.setWifiTriggerEnabled(true);
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.onNetworkAvailable(Constants.NetworkType.MOBILE);
        controller.onTransportValidated(Constants.NetworkType.MOBILE, true);
        controller.reevaluateNow();
        // Only mobile is validated, so Wi-Fi (the trigger) is not the active type.
        assertEquals(0, host.connects);

        controller.onTransportValidated(Constants.NetworkType.WIFI, true);
        controller.reevaluateNow();
        assertEquals(1, host.connects);
    }

    private void startAutoSession() {
        preferences.setMobileTriggerEnabled(true);
        controller.onNetworkAvailable(Constants.NetworkType.MOBILE);
        controller.reevaluateNow();
        assertEquals(1, host.connects);
    }

    @Test
    public void manualStopDuringRetryWindowDoesNotReconnect() {
        startAutoSession();
        controller.onEngineConnected();
        Runnable retry = scheduler.last();

        // The user stops the VPN before the retry fires.
        controller.onUserStop();
        host.running = false;
        host.connected = false;
        assertFalse(scheduler.hasPending());

        // Even if the retry still ran, it is stale and must not act.
        retry.run();
        assertEquals(1, host.connects);
        assertEquals(0, host.disconnects);
    }

    @Test
    public void retryFromAnEndedSessionDoesNothing() {
        startAutoSession();
        controller.onEngineConnected();
        Runnable retry = scheduler.last();

        host.running = false;
        host.connected = false;
        controller.onEngineStopped();
        retry.run();

        assertEquals(1, host.connects);
        assertEquals(0, host.disconnects);
    }

    private void sameNetworkEvents() {
        controller.onDefaultNetworkTypeChanged(Constants.NetworkType.MOBILE, 1);
        controller.onTransportValidated(Constants.NetworkType.MOBILE, false);
        controller.onTransportValidated(Constants.NetworkType.MOBILE, true);
        controller.onNetworkAvailable(Constants.NetworkType.MOBILE);
        controller.onInternetAvailabilityChanged(true);
        scheduler.runPending();
        controller.reevaluateNow();
    }

    private void manualDisconnect() {
        controller.onUserStop(); // what VPNService's stopEngine() does before stopping
        host.running = false;
        host.connected = false;
        controller.onEngineStopped();
    }

    @Test
    public void manualDisconnectStaysDisconnectedThroughEngineStopAndSameNetworkEvents() {
        startAutoSession();

        manualDisconnect();
        sameNetworkEvents();
        sameNetworkEvents();

        assertEquals(1, host.connects);
    }

    @Test
    public void switchingNetworkEndsThePauseAndConnects() {
        startAutoSession();
        manualDisconnect();
        sameNetworkEvents();
        assertEquals(1, host.connects);

        preferences.setEthernetTriggerEnabled(true);
        controller.onNetworkAvailable(Constants.NetworkType.ETHERNET);
        controller.onTransportValidated(Constants.NetworkType.ETHERNET, true);
        controller.reevaluateNow();

        assertEquals(2, host.connects);
    }

    @Test
    public void wifiSsidChangeEndsThePauseButFlapsAndApRoamingDoNot() {
        FakeWifi wifi = new FakeWifi();
        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Cafe", "AA:BB:CC:DD:EE:01");
        controller = new AutoConnectController(preferences, wifi, host, scheduler);
        host.controller = controller;
        preferences.setWifiTriggerEnabled(true);
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.reevaluateNow();
        assertEquals(1, host.connects);

        manualDisconnect();
        controller.onTransportValidated(Constants.NetworkType.WIFI, false);
        controller.onTransportValidated(Constants.NetworkType.WIFI, true);
        controller.reevaluateNow();
        assertEquals(1, host.connects);

        // Roaming to another access point of the same SSID keeps the pause.
        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Cafe", "AA:BB:CC:DD:EE:02");
        controller.reevaluateNow();
        assertEquals(1, host.connects);

        // A different SSID is a different network.
        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Office", "AA:BB:CC:DD:EE:03");
        controller.reevaluateNow();
        assertEquals(2, host.connects);
    }

    @Test
    public void bssidIsUsedOnlyWhenSsidIsUnknown() {
        FakeWifi wifi = new FakeWifi();
        wifi.snapshot = new WifiInfoProvider.WifiSnapshot(null, "AA:BB:CC:DD:EE:01");
        controller = new AutoConnectController(preferences, wifi, host, scheduler);
        host.controller = controller;
        preferences.setWifiTriggerEnabled(true);
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.reevaluateNow();
        assertEquals(1, host.connects);

        manualDisconnect();
        controller.reevaluateNow();
        assertEquals(1, host.connects);

        wifi.snapshot = new WifiInfoProvider.WifiSnapshot(null, "AA:BB:CC:DD:EE:02");
        controller.reevaluateNow();
        assertEquals(2, host.connects);
    }

    @Test
    public void manualConnectEndsThePause() {
        startAutoSession();
        manualDisconnect();

        controller.onUserStart();
        host.running = true;
        host.connected = true;
        // The engine later stops on its own (not by the user).
        host.running = false;
        host.connected = false;
        controller.onEngineStopped();
        controller.reevaluateNow();

        assertEquals(2, host.connects);
    }

    @Test
    public void changingATriggerSettingEndsThePause() {
        startAutoSession();
        manualDisconnect();
        sameNetworkEvents();
        assertEquals(1, host.connects);

        controller.onSettingsChanged();

        assertEquals(2, host.connects);
    }

    @Test
    public void autoConnectInitiatedDisconnectDoesNotPause() {
        startAutoSession();

        // Moving to a network with no trigger: auto-connect disconnects.
        controller.onNetworkLost(Constants.NetworkType.MOBILE);
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.reevaluateNow();
        assertEquals(1, host.disconnects);

        // Back on the armed network it connects again, because that disconnect was not the user's.
        controller.onNetworkLost(Constants.NetworkType.WIFI);
        controller.onNetworkAvailable(Constants.NetworkType.MOBILE);
        controller.reevaluateNow();
        assertEquals(2, host.connects);
    }

    @Test
    public void stoppingWhileNotRunningDoesNotPause() {
        preferences.setMobileTriggerEnabled(true);
        controller.onNetworkAvailable(Constants.NetworkType.MOBILE);

        controller.onUserStop(); // nothing was running

        controller.reevaluateNow();
        assertEquals(1, host.connects);
    }

    private static class FakeWifi extends WifiInfoProvider {
        WifiSnapshot snapshot;

        @Override
        public WifiSnapshot currentWifi() {
            return snapshot;
        }
    }

    @Test
    public void autoStartedSessionKeepsOwnershipThroughItsOwnConnect() {
        startAutoSession(); // requestConnect goes through onUserStart, as VPNService.runEngine does

        assertTrue(controller.ownsConnection());
    }

    @Test
    public void checkBeforeStatusConnectedWaitsThenDisconnectsWhenItFlips() {
        startAutoSession();
        host.connected = false; // connecting
        // The network stops matching while connecting; the evaluation is skipped.
        controller.onNetworkLost(Constants.NetworkType.MOBILE);
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.reevaluateNow();
        assertEquals(0, host.disconnects);

        // The connected callback arrives, but the status still reads connecting.
        controller.onEngineConnected();
        scheduler.runPending();
        assertEquals(0, host.disconnects);
        assertTrue(scheduler.hasPending());

        host.connected = true; // the status flips
        scheduler.runPending();

        assertEquals(1, host.disconnects);
    }

    @Test
    public void statusWatchGivesUpAfterThirtyChecks() {
        startAutoSession();
        host.connected = false;

        for (int i = 0; i < 40 && scheduler.hasPending(); i++) {
            scheduler.runPending();
        }

        assertFalse(scheduler.hasPending());
        assertEquals(0, host.disconnects);
    }

    @Test
    public void joiningANonMatchingNetworkWhileConnectingDisconnectsOnceConnected() {
        // Stands in for joining a trusted Wi-Fi: the network stops matching any armed trigger.
        startAutoSession();
        host.connected = false;
        controller.onNetworkLost(Constants.NetworkType.MOBILE);
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.reevaluateNow();
        assertEquals(0, host.disconnects);

        host.connected = true;
        controller.onEngineConnected();
        scheduler.runPending();

        assertEquals(1, host.disconnects);
    }

    @Test
    public void lastTriggerDisabledWhileConnectingNeverDisconnectsAndReleasesOwnership() {
        startAutoSession();
        host.connected = false;
        preferences.setMobileTriggerEnabled(false);

        controller.onSettingsChanged();
        assertFalse(controller.ownsConnection());

        host.connected = true;
        controller.onEngineConnected();
        scheduler.runPending();
        assertEquals(0, host.disconnects);
    }

    @Test
    public void triggerChangeWhileConnectedNeverDisconnectsAndReleasesOwnership() {
        startAutoSession();
        preferences.setMobileTriggerEnabled(false);
        preferences.setWifiTriggerEnabled(true); // another trigger stays armed, but not for this network

        controller.onSettingsChanged();

        assertEquals(0, host.disconnects);
        assertFalse(controller.ownsConnection());
    }

    @Test
    public void settingsChangeThatStillMatchesKeepsOwnership() {
        startAutoSession();
        preferences.setWifiTriggerEnabled(true); // mobile stays armed

        controller.onSettingsChanged();

        assertEquals(0, host.disconnects);
        assertTrue(controller.ownsConnection());
    }

    @Test
    public void afterReleaseMovingToANonMatchingNetworkDoesNotDisconnect() {
        startAutoSession();
        preferences.setMobileTriggerEnabled(false);
        preferences.setWifiTriggerEnabled(true);
        controller.onSettingsChanged(); // released

        controller.onNetworkLost(Constants.NetworkType.MOBILE);
        controller.onNetworkAvailable(Constants.NetworkType.ETHERNET); // no trigger for it
        controller.reevaluateNow();
        controller.onNetworkLost(Constants.NetworkType.ETHERNET);
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.reevaluateNow();

        assertEquals(0, host.disconnects);
    }

    @Test
    public void settingsChangeWithNoInternetAndDisconnectOnNoNetworkDoesNotDisconnect() {
        startAutoSession();
        preferences.setDisconnectOnNoNetworkEnabled(true);
        controller.onInternetAvailabilityChanged(false);

        controller.onSettingsChanged();

        assertEquals(0, host.disconnects);
    }

    @Test
    public void monitoringResyncWhileConnectingKeepsOwnershipAndDisconnectsOnceConnected() {
        startAutoSession();
        host.connected = false; // connecting
        // The network stops matching, then the resync intent from the connect arrives.
        controller.onNetworkLost(Constants.NetworkType.MOBILE);
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);

        controller.onMonitoringResync();
        assertTrue(controller.ownsConnection());
        assertEquals(0, host.disconnects);

        host.connected = true;
        controller.onEngineConnected();
        scheduler.runPending();

        assertEquals(1, host.disconnects);
    }

    @Test
    public void userPreferenceEditStillReleasesOwnershipWhereAResyncDoesNot() {
        startAutoSession();
        preferences.setMobileTriggerEnabled(false);
        preferences.setWifiTriggerEnabled(true); // armed, but not for this network
        host.connected = false; // still connecting: the guard keeps the session

        controller.onMonitoringResync();
        assertTrue(controller.ownsConnection());
        assertEquals(0, host.disconnects);

        host.connected = true;
        controller.onSettingsChanged();
        assertFalse(controller.ownsConnection());
        assertEquals(0, host.disconnects);
    }

    @Test
    public void resyncOnAConnectedNonMatchingOwnedSessionDisconnectsAndTheAutoDisconnectReleasesOwnership() {
        startAutoSession();
        preferences.setMobileTriggerEnabled(false);
        preferences.setWifiTriggerEnabled(true); // armed, but not for this network
        assertTrue(host.connected);

        controller.onMonitoringResync();

        assertEquals(1, host.disconnects);
        assertFalse(controller.ownsConnection());
    }

    @Test
    public void monitoringResyncDoesNotEndTheManualDisconnectPause() {
        startAutoSession();
        manualDisconnect();

        controller.onMonitoringResync();

        assertEquals(1, host.connects);
    }

    @Test
    public void readableSsidThenUnreadableKeepsThePause() {
        FakeWifi wifi = new FakeWifi();
        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Cafe", "AA:BB:CC:DD:EE:01");
        controller = new AutoConnectController(preferences, wifi, host, scheduler);
        host.controller = controller;
        preferences.setWifiTriggerEnabled(true);
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.reevaluateNow();
        manualDisconnect();

        wifi.snapshot = null; // location access lost: SSID and BSSID are masked
        controller.reevaluateNow();
        assertEquals(1, host.connects);

        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Cafe", "AA:BB:CC:DD:EE:01");
        controller.reevaluateNow();
        assertEquals(1, host.connects);
    }

    @Test
    public void unreadableThenReadableSsidKeepsThePause() {
        FakeWifi wifi = new FakeWifi();
        wifi.snapshot = null;
        controller = new AutoConnectController(preferences, wifi, host, scheduler);
        host.controller = controller;
        preferences.setWifiTriggerEnabled(true);
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.reevaluateNow();
        manualDisconnect();

        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Cafe", "AA:BB:CC:DD:EE:01");
        controller.reevaluateNow();

        assertEquals(1, host.connects);
    }

    @Test
    public void isDifferentNetworkOnlyForTransportChangeOrDifferentReadableIdentity() {
        assertTrue(AutoConnectController.isDifferentNetwork("type:2", "WIFI:ssid:Cafe"));
        assertTrue(AutoConnectController.isDifferentNetwork("WIFI:ssid:Cafe", "type:2"));
        assertTrue(AutoConnectController.isDifferentNetwork("WIFI:ssid:Cafe", "WIFI:ssid:Office"));
        assertFalse(AutoConnectController.isDifferentNetwork("WIFI:ssid:Cafe", "WIFI:ssid:Cafe"));
        assertFalse(AutoConnectController.isDifferentNetwork("WIFI:ssid:Cafe", "WIFI:unknown"));
        assertFalse(AutoConnectController.isDifferentNetwork("WIFI:unknown", "WIFI:ssid:Cafe"));
        assertFalse(AutoConnectController.isDifferentNetwork("WIFI:ssid:Cafe", "WIFI:bssid:AA"));
    }

    /** Preferences with a fixed trusted list (the stub SharedPreferences cannot hold one). */
    private static class TrustedPrefs extends AutoConnectPreferences {
        TrustedPrefs(SharedPreferences prefs) { super(prefs); }

        @Override
        public java.util.List<TrustedNetwork> getTrustedNetworks() {
            return java.util.Collections.singletonList(new TrustedNetwork("Cafe", null));
        }
    }

    private FakeWifi useWifi(AutoConnectPreferences prefs) {
        FakeWifi wifi = new FakeWifi();
        preferences = prefs;
        controller = new AutoConnectController(preferences, wifi, host, scheduler);
        host.controller = controller;
        return wifi;
    }

    @Test
    public void resyncDuringNoNetworkGraceKeepsThePendingDisconnect() {
        startAutoSession();
        preferences.setDisconnectOnNoNetworkEnabled(true);
        controller.onInternetAvailabilityChanged(false); // queues the 8 s grace evaluation

        controller.onMonitoringResync();
        assertEquals(0, host.disconnects); // grace window respected
        assertTrue(scheduler.hasPending());
        assertTrue(controller.ownsConnection());

        scheduler.runPending();
        assertEquals(1, host.disconnects);
    }

    @Test
    public void resyncDuringDebounceKeepsThePendingDisconnect() {
        startAutoSession();
        controller.onNetworkLost(Constants.NetworkType.MOBILE);
        controller.onNetworkAvailable(Constants.NetworkType.WIFI); // wifi trigger is off: queued debounce

        controller.onMonitoringResync();
        assertEquals(0, host.disconnects);
        assertTrue(scheduler.hasPending());

        scheduler.runPending();
        assertEquals(1, host.disconnects);
    }

    @Test
    public void locationGrantMakingATrustedSsidReadableDisconnectsAnOwnedConnectedSession() {
        FakeWifi wifi = useWifi(new TrustedPrefs(new MemoryPrefs()));
        preferences.setWifiTriggerEnabled(true);
        wifi.snapshot = null; // location denied: SSID unreadable, so not recognised as trusted
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.reevaluateNow();
        assertEquals(1, host.connects);
        assertTrue(controller.ownsConnection());

        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Cafe", "AA:BB:CC:DD:EE:01"); // permission granted
        controller.onMonitoringResync();

        assertEquals(1, host.disconnects);
    }

    @Test
    public void resyncWithNothingChangedKeepsOwnershipAndPause() {
        startAutoSession();
        controller.onMonitoringResync();
        assertTrue(controller.ownsConnection());
        assertEquals(0, host.disconnects);

        manualDisconnect();
        controller.onMonitoringResync();
        controller.onMonitoringResync();
        assertEquals(1, host.connects); // pause still holds
    }

    @Test
    public void unknownBaselineBecomesFirstReadableIdentityThenDifferentOneClearsThePause() {
        FakeWifi wifi = useWifi(new AutoConnectPreferences(new MemoryPrefs()));
        preferences.setWifiTriggerEnabled(true);
        wifi.snapshot = null;
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.reevaluateNow();
        manualDisconnect(); // paused on an unreadable identity

        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Cafe", "AA:BB:CC:DD:EE:01");
        controller.reevaluateNow();
        assertEquals(1, host.connects); // kept, "Cafe" is now the baseline

        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Office", "AA:BB:CC:DD:EE:02");
        controller.reevaluateNow();
        assertEquals(2, host.connects); // cleared
    }

    @Test
    public void knownBaselineSurvivesTheIdentityBecomingUnreadable() {
        FakeWifi wifi = useWifi(new AutoConnectPreferences(new MemoryPrefs()));
        preferences.setWifiTriggerEnabled(true);
        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Cafe", "AA:BB:CC:DD:EE:01");
        controller.onNetworkAvailable(Constants.NetworkType.WIFI);
        controller.reevaluateNow();
        manualDisconnect();

        wifi.snapshot = null;
        controller.reevaluateNow();
        assertEquals(1, host.connects); // kept

        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Cafe", "AA:BB:CC:DD:EE:01");
        controller.reevaluateNow();
        assertEquals(1, host.connects); // baseline unchanged, still kept

        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Office", "AA:BB:CC:DD:EE:02");
        controller.reevaluateNow();
        assertEquals(2, host.connects); // a different readable SSID clears it
    }
}
