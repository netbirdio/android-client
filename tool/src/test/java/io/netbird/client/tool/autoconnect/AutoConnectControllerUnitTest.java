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
        boolean connectedOnStart = true; // false: the engine stays "connecting" after a start
        boolean consent = true;
        int connects;
        int disconnects;
        int consentNotices;
        // Stands in for VPNService's binder, which tells the controller about every start and stop.
        AutoConnectController controller;

        @Override public boolean isEngineRunning() { return running; }
        @Override public boolean isEngineConnected() { return connected; }
        @Override public boolean hasVpnConsent() { return consent; }
        @Override public void requestConnect() {
            connects++;
            controller.onUserStart();
            running = true;
            connected = connectedOnStart;
        }
        @Override public void requestDisconnect() {
            disconnects++;
            controller.onUserStop();
            running = false;
            connected = false;
            controller.onEngineStopped();
        }
        @Override public void notifyConsentRequired() { consentNotices++; }
    }

    /** Records scheduled work so tests run it by hand. */
    private static class FakeScheduler implements AutoConnectController.Scheduler {
        final java.util.List<Runnable> pending = new java.util.ArrayList<>();

        @Override public void postDelayed(Runnable task, long delayMs) { pending.add(task); }
        @Override public void cancel(Runnable task) { pending.remove(task); }

        boolean hasPending() { return !pending.isEmpty(); }

        void runPending() {
            java.util.List<Runnable> tasks = new java.util.ArrayList<>(pending);
            pending.clear();
            for (Runnable task : tasks) task.run();
        }
    }

    private static class FakeWifi extends WifiInfoProvider {
        WifiSnapshot snapshot;

        @Override
        public WifiSnapshot currentWifi() {
            return snapshot;
        }
    }

    /** Preferences with a fixed trusted list (the stub SharedPreferences cannot hold one). */
    private static class TrustedPrefs extends AutoConnectPreferences {
        TrustedPrefs(SharedPreferences prefs) { super(prefs); }

        @Override
        public java.util.List<TrustedNetwork> getTrustedNetworks() {
            return java.util.Collections.singletonList(new TrustedNetwork("Cafe", null));
        }
    }

    /** Preferences whose MDM policy flag can be flipped while the controller runs. */
    private static class PolicyPrefs extends AutoConnectPreferences {
        boolean disabled;

        PolicyPrefs(SharedPreferences prefs) { super(prefs); }

        @Override
        public boolean isDisabledByPolicy() {
            return disabled;
        }

        @Override
        public boolean isAnyTriggerArmed() {
            return !disabled && super.isAnyTriggerArmed();
        }
    }

    private static final int MOBILE = Constants.NetworkType.MOBILE;
    private static final int WIFI = Constants.NetworkType.WIFI;
    private static final int ETHERNET = Constants.NetworkType.ETHERNET;

    private FakeScheduler scheduler;
    private AutoConnectPreferences preferences;
    private FakeHost host;
    private FakeWifi wifi;
    private AutoConnectController controller;

    @Before
    public void setUp() {
        build(new AutoConnectPreferences(new MemoryPrefs()));
    }

    private void build(AutoConnectPreferences prefs) {
        preferences = prefs;
        host = new FakeHost();
        scheduler = new FakeScheduler();
        wifi = new FakeWifi();
        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Home", "AA:BB:CC:DD:EE:01");
        controller = new AutoConnectController(preferences, wifi, host, scheduler);
        host.controller = controller;
    }

    /** The device moves to a single validated network of this type; the debounce runs. */
    private void moveTo(int type) {
        controller.onNetworkLost(MOBILE);
        controller.onNetworkLost(WIFI);
        controller.onNetworkLost(ETHERNET);
        controller.onNetworkAvailable(type);
        controller.onTransportValidated(type, true);
        scheduler.runPending();
    }

    /** Same network, with the validation flap and re-announcement real devices produce. */
    private void sameNetworkEvents(int type) {
        controller.onDefaultNetworkTypeChanged(type, 1);
        controller.onTransportValidated(type, false);
        controller.onTransportValidated(type, true);
        controller.onNetworkAvailable(type);
        controller.onInternetAvailabilityChanged(true);
        scheduler.runPending();
    }

    /** Runs what the last connect queued (the post-connect watch) while the network still matches. */
    private void settle() {
        scheduler.runPending();
    }

    private void manualConnect() {
        controller.onUserStart(); // what VPNService's runEngine() does before starting
        host.running = true;
        host.connected = true;
    }

    private void manualDisconnect() {
        controller.onUserStop(); // what VPNService's stopEngine() does before stopping
        host.running = false;
        host.connected = false;
        controller.onEngineStopped();
    }

    @Test
    public void noTriggerArmedNeverConnectsOrDisconnects() {
        moveTo(MOBILE);
        assertEquals(0, host.connects);

        manualConnect();
        moveTo(WIFI);
        controller.onResume();
        controller.onMonitoringResync();
        controller.onSettingsChanged();

        assertEquals(0, host.connects);
        assertEquals(0, host.disconnects);
        assertTrue(host.running);
    }

    @Test
    public void policyDisabledNeverConnectsOrDisconnectsAndRulesApplyAgainOnceCleared() {
        PolicyPrefs policy = new PolicyPrefs(new MemoryPrefs());
        build(policy);
        policy.setMobileTriggerEnabled(true);
        policy.disabled = true;

        moveTo(MOBILE);
        controller.onSettingsChanged(); // a settings edit must not connect either
        controller.onMonitoringResync();
        assertEquals(0, host.connects);

        manualConnect();
        moveTo(WIFI); // would disconnect (Wi-Fi is not a trigger) if the rules applied
        assertEquals(0, host.disconnects);
        assertTrue(host.running);

        policy.disabled = false;
        controller.onMonitoringResync(); // what VPNService does when the policy changes
        settle();
        assertEquals(1, host.disconnects);
    }

    @Test
    public void matchingNetworkConnects() {
        preferences.setMobileTriggerEnabled(true);
        moveTo(MOBILE);
        assertEquals(1, host.connects);
        assertFalse(AutoConnectStatus.isPaused()); // an auto connect is not a manual override
    }

    @Test
    public void manualDisconnectHoldsThroughSameNetworkEvents() {
        preferences.setMobileTriggerEnabled(true);
        moveTo(MOBILE);
        manualDisconnect();
        assertTrue(AutoConnectStatus.isPaused());

        sameNetworkEvents(MOBILE);
        sameNetworkEvents(MOBILE);
        controller.reevaluateNow();

        assertEquals(1, host.connects);
        assertTrue(AutoConnectStatus.isPaused());
    }

    @Test
    public void manualConnectOnNonMatchingNetworkHoldsUntilTheNetworkChangesThenDisconnects() {
        preferences.setWifiTriggerEnabled(true);
        moveTo(MOBILE); // armed, but not for this network
        manualConnect();

        sameNetworkEvents(MOBILE);
        controller.reevaluateNow();
        assertEquals(0, host.disconnects);

        moveTo(ETHERNET); // a real change, still not matching
        assertEquals(1, host.disconnects);
        assertFalse(host.running);
    }

    @Test
    public void networkChangeToAMatchingNetworkConnectsAfterAManualDisconnect() {
        preferences.setMobileTriggerEnabled(true);
        preferences.setWifiTriggerEnabled(true);
        moveTo(MOBILE);
        manualDisconnect();

        moveTo(WIFI);

        assertEquals(2, host.connects);
        assertFalse(AutoConnectStatus.isPaused());
    }

    @Test
    public void autoDisconnectIsNotAManualOverrideSoTheNextMatchingNetworkReconnects() {
        preferences.setMobileTriggerEnabled(true);
        moveTo(MOBILE);
        moveTo(WIFI); // no longer matches: the auto-connect disconnect
        assertEquals(1, host.disconnects);
        assertFalse(AutoConnectStatus.isPaused());

        moveTo(MOBILE);
        assertEquals(2, host.connects);
    }

    @Test
    public void trustedWifiDisconnectsAnySession() {
        build(new TrustedPrefs(new MemoryPrefs()));
        preferences.setWifiTriggerEnabled(true);
        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Cafe", "AA:BB:CC:DD:EE:02");
        moveTo(MOBILE);
        manualConnect(); // started by the user, not by auto-connect

        moveTo(WIFI); // trusted Wi-Fi

        assertEquals(1, host.disconnects);
    }

    @Test
    public void settingsEditConnectsButNeverDisconnects() {
        preferences.setWifiTriggerEnabled(true);
        moveTo(MOBILE);
        manualConnect(); // non-matching network, session running
        controller.onSettingsChanged();
        assertEquals(0, host.disconnects);
        assertFalse(AutoConnectStatus.isPaused()); // the edit ended the override

        manualDisconnect();
        preferences.setMobileTriggerEnabled(true); // the network now qualifies
        controller.onSettingsChanged();
        assertEquals(1, host.connects);
    }

    @Test
    public void resumeAppliesTheRulesInFull() {
        preferences.setMobileTriggerEnabled(true);
        moveTo(MOBILE);
        manualDisconnect();
        controller.onResume();
        assertEquals(2, host.connects);
        assertFalse(AutoConnectStatus.isPaused());

        preferences.setMobileTriggerEnabled(false);
        preferences.setWifiTriggerEnabled(true);
        host.running = true;
        host.connected = true;
        controller.onResume();
        assertEquals(1, host.disconnects);
    }

    @Test
    public void aSessionStillConnectingIsNotDisconnectedUntilItIsConnected() {
        preferences.setMobileTriggerEnabled(true);
        host.connectedOnStart = false;
        moveTo(MOBILE); // connect requested, engine still connecting
        assertTrue(host.running);

        preferences.setMobileTriggerEnabled(false);
        preferences.setWifiTriggerEnabled(true);
        moveTo(ETHERNET); // matches nothing now
        assertEquals(0, host.disconnects); // still connecting

        host.connected = true;
        controller.onEngineConnected();
        scheduler.runPending();
        assertEquals(1, host.disconnects); // once connected the rules apply
    }

    @Test
    public void apRoamingWithinTheSameSsidKeepsTheOverride() {
        preferences.setWifiTriggerEnabled(true);
        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Home", "AA:BB:CC:DD:EE:01");
        moveTo(WIFI);
        manualDisconnect();

        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Home", "AA:BB:CC:DD:EE:02");
        sameNetworkEvents(WIFI);

        assertEquals(1, host.connects);
        assertTrue(AutoConnectStatus.isPaused());
    }

    @Test
    public void monitoringResyncKeepsTheOverride() {
        preferences.setMobileTriggerEnabled(true);
        moveTo(MOBILE);
        manualDisconnect();

        controller.onMonitoringResync();
        controller.onMonitoringResync();

        assertEquals(1, host.connects);
        assertTrue(AutoConnectStatus.isPaused());
    }

    @Test
    public void monitoringResyncAppliesTheRulesInFull() {
        preferences.setMobileTriggerEnabled(true);
        moveTo(MOBILE);
        // The network stopped matching without an evaluation having run yet (e.g. permission change).
        preferences.setMobileTriggerEnabled(false);
        preferences.setWifiTriggerEnabled(true);

        controller.onMonitoringResync();

        assertEquals(1, host.disconnects);
    }

    @Test
    public void resyncDuringNoNetworkGraceLeavesTheDisconnectToTheQueuedEvaluation() {
        preferences.setMobileTriggerEnabled(true);
        preferences.setDisconnectOnNoNetworkEnabled(true);
        moveTo(MOBILE);
        settle();
        controller.onInternetAvailabilityChanged(false); // queues the grace evaluation

        controller.onMonitoringResync();
        assertEquals(0, host.disconnects);
        assertTrue(scheduler.hasPending());

        scheduler.runPending();
        assertEquals(1, host.disconnects);
    }

    @Test
    public void resyncDuringDebounceLeavesTheDisconnectToTheQueuedEvaluation() {
        preferences.setMobileTriggerEnabled(true);
        moveTo(MOBILE);
        settle();
        controller.onNetworkLost(MOBILE);
        controller.onNetworkAvailable(WIFI); // queued debounce, wifi is not armed

        controller.onMonitoringResync();
        assertEquals(0, host.disconnects);

        scheduler.runPending();
        assertEquals(1, host.disconnects);
    }

    @Test
    public void locationGrantMakingATrustedSsidReadableDisconnectsViaResync() {
        build(new TrustedPrefs(new MemoryPrefs()));
        preferences.setWifiTriggerEnabled(true);
        wifi.snapshot = null; // location denied: not recognised as trusted
        moveTo(WIFI);
        assertEquals(1, host.connects);

        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Cafe", "AA:BB:CC:DD:EE:01");
        controller.onMonitoringResync();

        assertEquals(1, host.disconnects);
    }

    @Test
    public void processRestartAppliesTheRulesWithNoOverride() {
        preferences.setWifiTriggerEnabled(true);
        moveTo(MOBILE);
        manualConnect(); // override held by the old process
        AutoConnectController restarted = new AutoConnectController(preferences, wifi, host, scheduler);
        host.controller = restarted;

        restarted.onNetworkAvailable(MOBILE);
        restarted.onTransportValidated(MOBILE, true);
        restarted.reevaluateNow();

        assertEquals(1, host.disconnects);
    }

    @Test
    public void manualDisconnectOfAStoppedEngineSetsNoOverride() {
        preferences.setMobileTriggerEnabled(true);
        host.running = false;
        controller.onUserStop();
        assertFalse(AutoConnectStatus.isPaused());
    }

    @Test
    public void missingVpnConsentNotifiesInsteadOfConnecting() {
        preferences.setMobileTriggerEnabled(true);
        host.consent = false;
        moveTo(MOBILE);
        assertEquals(0, host.connects);
        assertEquals(1, host.consentNotices);
    }

    @Test
    public void disposedControllerDoesNothing() {
        preferences.setMobileTriggerEnabled(true);
        controller.dispose();
        moveTo(MOBILE);
        controller.onSettingsChanged();
        controller.onResume();
        assertEquals(0, host.connects);
    }

    @Test
    public void unknownBaselineBecomesTheFirstReadableIdentityThenADifferentOneClearsTheOverride() {
        preferences.setWifiTriggerEnabled(true);
        wifi.snapshot = null;
        moveTo(WIFI);
        manualDisconnect(); // override on an unreadable identity

        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Cafe", "AA:BB:CC:DD:EE:01");
        controller.reevaluateNow();
        assertEquals(1, host.connects); // kept, "Cafe" is the baseline

        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Office", "AA:BB:CC:DD:EE:02");
        controller.reevaluateNow();
        assertEquals(2, host.connects); // cleared
    }

    @Test
    public void knownBaselineSurvivesTheIdentityBecomingUnreadable() {
        preferences.setWifiTriggerEnabled(true);
        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Cafe", "AA:BB:CC:DD:EE:01");
        moveTo(WIFI);
        manualDisconnect();

        wifi.snapshot = null;
        controller.reevaluateNow();
        assertEquals(1, host.connects);

        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Cafe", "AA:BB:CC:DD:EE:01");
        controller.reevaluateNow();
        assertEquals(1, host.connects);

        wifi.snapshot = new WifiInfoProvider.WifiSnapshot("Office", "AA:BB:CC:DD:EE:02");
        controller.reevaluateNow();
        assertEquals(2, host.connects);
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
}
