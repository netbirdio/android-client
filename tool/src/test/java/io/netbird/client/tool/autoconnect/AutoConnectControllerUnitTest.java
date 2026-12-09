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

        @Override public boolean isEngineRunning() { return running; }
        @Override public boolean isEngineConnected() { return connected; }
        @Override public boolean hasVpnConsent() { return true; }
        @Override public void requestConnect() { connects++; running = true; connected = true; }
        @Override public void requestDisconnect() { disconnects++; running = false; connected = false; }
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

        controller.clearOwnership(); // user connected or stopped manually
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
        host.running = false;
        host.connected = false;
        controller.clearOwnership();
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

    @Test
    public void disablingLastTriggerWhileConnectingDefersTheDisconnect() {
        startAutoSession();
        host.connected = false; // connecting or in the login flow
        preferences.setMobileTriggerEnabled(false);

        controller.onAutoConnectDisabled();
        assertEquals(0, host.disconnects);

        host.connected = true;
        controller.onEngineConnected();
        scheduler.runPending();

        assertEquals(1, host.disconnects);
    }

    @Test
    public void disablingLastTriggerWhileConnectedDisconnectsAtOnce() {
        startAutoSession();
        preferences.setMobileTriggerEnabled(false);

        controller.onAutoConnectDisabled();

        assertEquals(1, host.disconnects);
    }

    @Test
    public void disablingLastTriggerLeavesAManualConnectionAlone() {
        host.running = true;
        host.connected = true;

        controller.onAutoConnectDisabled();

        assertEquals(0, host.disconnects);
    }

    @Test
    public void reenablingATriggerCancelsTheDeferredDisconnect() {
        startAutoSession();
        host.connected = false;
        controller.onAutoConnectDisabled();

        preferences.setMobileTriggerEnabled(true);
        controller.onSettingsChanged();
        host.connected = true;
        controller.onEngineConnected();
        scheduler.runPending();

        assertEquals(0, host.disconnects);
    }
}
