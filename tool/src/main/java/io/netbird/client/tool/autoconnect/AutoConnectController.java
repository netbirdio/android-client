package io.netbird.client.tool.autoconnect;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import io.netbird.client.tool.networks.Constants;
import io.netbird.client.tool.networks.NetworkAvailabilityListener;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Keeps the engine's connected/disconnected state in line with the trigger rules in
 * {@link AutoConnectPreferences}, whoever started the session: a network that matches an armed
 * trigger (and is not a trusted Wi-Fi) should be connected, any other should not.
 *
 * <p>One piece of state limits that: a <em>manual override</em>. When the user connects or
 * disconnects by hand, auto-connect takes no action until the network identity changes (see
 * {@link #networkIdentity()}), the user edits a setting, or the user taps Resume. The override
 * lives in memory only, so a process restart or reboot simply applies the rules again.
 *
 * <p>Reacts to network changes (subscribed to {@code NetworkChangeDetector} alongside the
 * engine's own roaming listener) and to settings changes ({@link #onSettingsChanged()}).
 * A session that is still connecting or logging in is never disconnected; a short watch waits
 * for the connected state and applies the rules then.
 *
 * <p>Deliberately keyed off {@code onNetworkAvailable}/{@code onNetworkLost}/
 * {@code onNetworkValidated} rather than {@code onDefaultNetworkTypeChanged}:
 * once our own tunnel is up it becomes the OS-reported "default" network, and
 * Android does not reliably keep notifying the default-network callback
 * about the transport changing underneath it from then on. The plain,
 * per-network callback these three methods come from tracks Wi-Fi/mobile/
 * ethernet by their own identity regardless of which one is "default", so it
 * keeps working correctly while the VPN is active — the same signal the
 * engine's own roaming feature ({@code ConcreteNetworkAvailabilityListener})
 * already relies on for this reason.
 *
 * <p>The Wi-Fi trusted-network list is an exemption list, not an allow-list:
 * a network on it is one the user doesn't need the VPN on (e.g. home Wi-Fi),
 * so auto-connect skips it and connects on any other Wi-Fi network instead.
 */
public class AutoConnectController implements NetworkAvailabilityListener {
    private static final String LOGTAG = "AutoConnect";
    private static final int UNKNOWN_TYPE = -1;

    // Collapses a rapid burst of network events (e.g. Wi-Fi and mobile both
    // toggling during a handover) into a single evaluation once things
    // settle, rather than connecting/disconnecting on every intermediate step.
    private static final long CONNECT_DEBOUNCE_MS = 2000;
    // Ignores brief all-networks gaps during a normal handover so
    // "disconnect on no network" doesn't fire mid-switch.
    private static final long DISCONNECT_GRACE_MS = 8000;
    private static final long WATCH_INTERVAL_MS = 1000;
    private static final String WIFI_UNKNOWN = "WIFI:unknown";
    // shortcut: gives up after 30 polls (about 30 s); a connect slower than that is left to the next network event.
    private static final int WATCH_MAX_ATTEMPTS = 30;

    private final AutoConnectPreferences preferences;
    private final WifiInfoProvider wifiInfoProvider;
    private final AutoConnectHost host;
    private final Scheduler scheduler;
    // Set by dispose(): the service is going away, so nothing queued or
    // arriving later may connect or disconnect.
    private volatile boolean disposed = false;
    private final Runnable reevaluateRunnable = this::reevaluateNow;

    private final Map<Integer, Boolean> availableTypes = new ConcurrentHashMap<>();
    private final Map<Integer, Boolean> validatedTypes = new ConcurrentHashMap<>();
    private volatile boolean hasInternet = true;
    // Bumped whenever the session starts or ends, so a watch queued for an
    // earlier session can tell it is stale.
    private final AtomicInteger generation = new AtomicInteger();
    // While a disconnect waits for the engine to finish connecting, this polls
    // the engine status until it reads connected, then applies the rules.
    private volatile int watchGeneration;
    private volatile int watchAttempts;
    private final Runnable watchRunnable = this::checkAfterConnect;
    // Set while this controller itself asks the host to connect or disconnect,
    // so those calls are not mistaken for the user's own.
    private volatile boolean selfAction = false;
    // The network identity (see networkIdentity) the user connected or disconnected on, or null
    // when there is no manual override. While set, auto-connect takes no action.
    private volatile String overrideIdentity = null;
    // True while a debounced or grace-period evaluation is queued; a resync leaves it to run.
    private volatile boolean reevalPending = false;

    /**
     * @param preferences trigger settings and trusted-network list
     * @param wifiInfoProvider source of the current Wi-Fi SSID/BSSID
     * @param host the engine operations to drive
     */
    public AutoConnectController(AutoConnectPreferences preferences, WifiInfoProvider wifiInfoProvider, AutoConnectHost host) {
        this(preferences, wifiInfoProvider, host, mainThreadScheduler());
    }

    /** Delayed work on the thread evaluations run on; a seam so tests can run it by hand. */
    interface Scheduler {
        /**
         * @param task the work to run
         * @param delayMs delay in milliseconds
         */
        void postDelayed(Runnable task, long delayMs);

        /** @param task a task previously passed to {@link #postDelayed} */
        void cancel(Runnable task);
    }

    /** @return a scheduler backed by a Handler on the main looper */
    private static Scheduler mainThreadScheduler() {
        Handler handler = new Handler(Looper.getMainLooper());
        return new Scheduler() {
            @Override
            public void postDelayed(Runnable task, long delayMs) {
                handler.postDelayed(task, delayMs);
            }

            @Override
            public void cancel(Runnable task) {
                handler.removeCallbacks(task);
            }
        };
    }

    AutoConnectController(AutoConnectPreferences preferences, WifiInfoProvider wifiInfoProvider,
                          AutoConnectHost host, Scheduler scheduler) {
        this.preferences = preferences;
        this.wifiInfoProvider = wifiInfoProvider;
        this.host = host;
        this.scheduler = scheduler;
        AutoConnectStatus.setPaused(false);
    }

    /**
     * Stops all further evaluation: cancels the queued ones and makes every later callback a no-op.
     * Called when the hosting service is destroyed.
     */
    public void dispose() {
        disposed = true;
        cancelReevaluate();
        scheduler.cancel(watchRunnable);
        AutoConnectStatus.setPaused(false);
    }

    /**
     * Called when the engine reports it is connected: applies the rules once the engine status
     * reads connected (it lags the callback by a few seconds), unless a manual override holds.
     */
    public void onEngineConnected() {
        Log.d(LOGTAG, "engine connected callback: override=" + (overrideIdentity != null));
        if (disposed || overrideIdentity != null) {
            return;
        }
        startWatch(0);
    }

    /**
     * Starts (or restarts) polling the engine status for the current session.
     *
     * @param delayMs delay before the first check
     */
    private void startWatch(long delayMs) {
        watchGeneration = generation.get();
        watchAttempts = 0;
        scheduler.cancel(watchRunnable);
        scheduler.postDelayed(watchRunnable, delayMs);
    }

    /**
     * Runs until the engine status reads connected, for the same session, then applies the rules
     * once, disconnect only: it never starts a connection, so a manual stop in the meantime
     * cannot be undone by it.
     */
    private void checkAfterConnect() {
        if (disposed || watchGeneration != generation.get() || !host.isEngineRunning()) {
            Log.d(LOGTAG, "post-connect watch ended: session no longer live");
            return;
        }
        if (!host.isEngineConnected()) {
            if (++watchAttempts >= WATCH_MAX_ATTEMPTS) {
                Log.w(LOGTAG, "post-connect watch gave up: engine not connected after " + watchAttempts + " checks");
                return;
            }
            scheduler.postDelayed(watchRunnable, WATCH_INTERVAL_MS);
            return;
        }
        Log.d(LOGTAG, "post-connect evaluation: engine connected");
        apply(false, true);
    }

    /**
     * Called whenever the user edits a trigger toggle or the trusted-network list. Ends any manual
     * override and connects right away if the network now qualifies, but never disconnects: a
     * settings edit does not take a running session away.
     */
    public void onSettingsChanged() {
        Log.d(LOGTAG, "settings changed by the user, re-evaluating immediately");
        clearOverride("trigger settings changed");
        cancelReevaluate();
        apply(true, false);
    }

    /**
     * Called for a monitoring re-arm that is not a preference edit (the sync after every connect,
     * boot, a permission grant). Applies the rules in full but leaves the override alone and never
     * cancels a queued evaluation: while one is pending (debounce or no-network grace) the resync
     * does not disconnect, so that window is respected.
     */
    public void onMonitoringResync() {
        boolean disconnectNow = !reevalPending;
        Log.d(LOGTAG, "monitoring resync, applying rules (override kept, disconnect "
                + (disconnectNow ? "allowed" : "left to the queued evaluation") + ")");
        apply(true, disconnectNow);
    }

    /** Called when the user taps Resume: ends the manual override and applies the rules in full. */
    public void onResume() {
        Log.d(LOGTAG, "resume requested by the user");
        clearOverride("resumed by user");
        cancelReevaluate();
        apply(true, true);
    }

    /**
     * Called when the engine is about to be stopped. Starts a new session generation, cancels
     * the watch, and when the user is the one stopping a running engine (not this controller)
     * sets the manual override on the current network.
     */
    public void onUserStop() {
        boolean wasRunning = host.isEngineRunning();
        endSession();
        if (!selfAction && wasRunning) {
            setOverride("manual disconnect");
        }
    }

    /**
     * Called when the engine is about to be started. Starts a new session generation, and when
     * the user is the one connecting (not this controller) sets the manual override.
     */
    public void onUserStart() {
        endSession();
        if (!selfAction) {
            setOverride("manual connect");
        }
    }

    /** Starts a new session generation and cancels the post-connect watch, so work queued for the old session goes stale. */
    private void endSession() {
        generation.incrementAndGet();
        scheduler.cancel(watchRunnable);
    }

    /**
     * Called when the engine has stopped, for whatever reason: ends the session generation.
     * A queued evaluation is kept, since it may still need to reconnect.
     */
    public void onEngineStopped() {
        endSession();
    }

    /**
     * Starts the manual override on the current network identity and publishes the paused status.
     *
     * @param reason what the user did, for the log
     */
    private void setOverride(String reason) {
        overrideIdentity = networkIdentity();
        Log.i(LOGTAG, "manual override set (" + reason + ") on " + overrideIdentity);
        AutoConnectStatus.setPaused(true);
    }

    /**
     * Ends the manual override, logging why if one was active.
     *
     * @param reason why, for the log
     */
    private void clearOverride(String reason) {
        if (overrideIdentity != null) {
            Log.i(LOGTAG, "manual override cleared: " + reason);
        }
        overrideIdentity = null;
        AutoConnectStatus.setPaused(false);
    }

    /**
     * @return the current network's identity: its transport, plus the SSID for Wi-Fi (the BSSID
     *         only when the SSID is unknown, and an unreadable Wi-Fi identity counts as one fixed
     *         network), so only a real change of network differs, not validation or capability
     *         updates, or roaming between access points of the same SSID
     */
    private String networkIdentity() {
        int type = currentActiveType();
        if (type == Constants.NetworkType.WIFI) {
            WifiInfoProvider.WifiSnapshot snapshot = wifiInfoProvider == null ? null : wifiInfoProvider.currentWifi();
            if (snapshot == null) {
                return WIFI_UNKNOWN;
            }
            if (snapshot.ssid != null) {
                return "WIFI:ssid:" + snapshot.ssid;
            }
            return snapshot.bssid != null ? "WIFI:bssid:" + snapshot.bssid : WIFI_UNKNOWN;
        }
        return "type:" + type;
    }

    /**
     * @param recorded identity recorded when the override was set
     * @param current identity now
     * @return true if the user is on a different network: another transport, or a readable Wi-Fi
     *         identity of the same kind that differs. An unreadable Wi-Fi identity (location
     *         access lost or gained) says nothing, so it never counts as a change.
     */
    static boolean isDifferentNetwork(String recorded, String current) {
        if (recorded.equals(current)) {
            return false;
        }
        boolean bothWifi = recorded.startsWith("WIFI:") && current.startsWith("WIFI:");
        if (!bothWifi) {
            return true;
        }
        if (WIFI_UNKNOWN.equals(recorded) || WIFI_UNKNOWN.equals(current)) {
            return false;
        }
        return recorded.startsWith("WIFI:ssid:") == current.startsWith("WIFI:ssid:");
    }

    /** Ends the override if the network is no longer the one the user acted on. */
    private void clearOverrideIfNetworkChanged() {
        String recorded = overrideIdentity;
        if (recorded == null) {
            return;
        }
        String current = networkIdentity();
        if (WIFI_UNKNOWN.equals(recorded) && current.startsWith("WIFI:") && !WIFI_UNKNOWN.equals(current)) {
            // First readable identity after an unreadable one becomes the baseline, override kept.
            overrideIdentity = current;
            Log.d(LOGTAG, "manual override baseline set to " + current);
        } else if (isDifferentNetwork(recorded, current)) {
            clearOverride("network changed");
        }
    }

    @Override
    public void onNetworkAvailable(@Constants.NetworkType int networkType) {
        Log.d(LOGTAG, "network available: type=" + networkType);
        availableTypes.put(networkType, true);
        scheduleReevaluate(CONNECT_DEBOUNCE_MS);
    }

    /**
     * Forgets the transport (available and validated) and schedules a debounced re-evaluation.
     *
     * @param networkType one of {@link Constants.NetworkType}
     */
    @Override
    public void onNetworkLost(@Constants.NetworkType int networkType) {
        Log.d(LOGTAG, "network lost: type=" + networkType);
        availableTypes.remove(networkType);
        validatedTypes.remove(networkType);
        scheduleReevaluate(CONNECT_DEBOUNCE_MS);
    }

    /**
     * Tracks whether the transport has validated internet access (true while any
     * network of that transport is validated) and schedules a debounced re-evaluation.
     *
     * @param networkType one of {@link Constants.NetworkType}
     * @param validated true once the transport is validated, false when no network of it is
     */
    @Override
    public void onTransportValidated(@Constants.NetworkType int networkType, boolean validated) {
        Log.d(LOGTAG, "network validated: type=" + networkType + " validated=" + validated);
        if (validated) {
            validatedTypes.put(networkType, true);
        } else {
            validatedTypes.remove(networkType);
        }
        scheduleReevaluate(CONNECT_DEBOUNCE_MS);
    }

    /**
     * Only nudges a re-evaluation; see the class doc for why this signal is not trusted on its own.
     *
     * @param networkType transport of the new default network
     * @param networkHandle OS handle of the new default network
     */
    @Override
    public void onDefaultNetworkTypeChanged(@Constants.NetworkType int networkType, long networkHandle) {
        // Supplementary nudge only (e.g. a same-type AP-to-AP handover,
        // which doesn't change availableTypes/validatedTypes at all) — see
        // the class doc for why this signal alone isn't trusted once a VPN
        // is active.
        Log.d(LOGTAG, "default network changed: type=" + networkType + " handle=" + networkHandle);
        scheduleReevaluate(CONNECT_DEBOUNCE_MS);
    }

    /**
     * Stores overall internet reachability and schedules a re-evaluation, using the longer disconnect grace period when it is lost.
     *
     * @param available true if any network currently has internet
     */
    @Override
    public void onInternetAvailabilityChanged(boolean available) {
        Log.d(LOGTAG, "internet availability changed: " + available);
        hasInternet = available;
        scheduleReevaluate(available ? CONNECT_DEBOUNCE_MS : DISCONNECT_GRACE_MS);
    }

    /**
     * Replaces any pending re-evaluation with one that runs after the delay.
     *
     * @param delayMs delay in milliseconds
     */
    private void scheduleReevaluate(long delayMs) {
        if (disposed) {
            return;
        }
        cancelReevaluate();
        reevalPending = true;
        scheduler.postDelayed(reevaluateRunnable, delayMs);
    }

    /** Drops the queued evaluation, if any. */
    private void cancelReevaluate() {
        scheduler.cancel(reevaluateRunnable);
        reevalPending = false;
    }

    /** Applies the rules to the current network: connects or disconnects the engine accordingly. */
    void reevaluateNow() {
        reevalPending = false;
        apply(true, true);
    }

    /**
     * @param allowConnect false to only ever disconnect, never start a connection
     * @param allowDisconnect false to only ever connect, never disconnect (settings edits)
     */
    private void apply(boolean allowConnect, boolean allowDisconnect) {
        if (disposed || !preferences.isAnyTriggerArmed()) {
            return;
        }
        clearOverrideIfNetworkChanged();
        if (overrideIdentity != null) {
            Log.d(LOGTAG, "reevaluate: manual override holds, no action");
            return;
        }
        boolean running = host.isEngineRunning();

        if (!hasInternet) {
            boolean shouldDisconnect = preferences.isDisconnectOnNoNetworkEnabled() && running;
            Log.d(LOGTAG, "reevaluate: no internet; disconnectOnNoNetworkEnabled="
                    + preferences.isDisconnectOnNoNetworkEnabled() + " running=" + running
                    + " -> disconnect=" + shouldDisconnect);
            if (shouldDisconnect && allowDisconnect) {
                disconnectWhenConnected("no network");
            }
            return;
        }

        int currentType = currentActiveType();
        boolean matches = triggerMatches(currentType);
        Log.d(LOGTAG, "reevaluate: currentType=" + currentType + " matches=" + matches
                + " running=" + running + " available=" + availableTypes.keySet()
                + " validated=" + validatedTypes.keySet());
        if (matches && !running) {
            if (allowConnect) {
                connectIfPossible();
            }
        } else if (!matches && running && allowDisconnect) {
            disconnectWhenConnected("network no longer matches a trigger");
        }
    }

    /**
     * The transport auto-connect should act on right now: whichever is both
     * available and validated, preferring Ethernet, then Wi-Fi, then mobile
     * (matching Android's own general routing preference). Falls back to
     * merely "available" if nothing is validated yet, so evaluation doesn't
     * stall indefinitely on a network that never gets a validation signal.
     */
    private int currentActiveType() {
        int validated = bestOf(validatedTypes);
        if (validated != UNKNOWN_TYPE) {
            return validated;
        }
        return bestOf(availableTypes);
    }

    /**
     * @param types transports to choose among
     * @return the highest-preference transport present (Ethernet, Wi-Fi, mobile), or UNKNOWN_TYPE if none
     */
    private int bestOf(Map<Integer, Boolean> types) {
        if (types.containsKey(Constants.NetworkType.ETHERNET)) return Constants.NetworkType.ETHERNET;
        if (types.containsKey(Constants.NetworkType.WIFI)) return Constants.NetworkType.WIFI;
        if (types.containsKey(Constants.NetworkType.MOBILE)) return Constants.NetworkType.MOBILE;
        return UNKNOWN_TYPE;
    }

    /**
     * @param type a {@link Constants.NetworkType} value or UNKNOWN_TYPE
     * @return true if the trigger for that transport is enabled (and, for Wi-Fi, the network is not exempt)
     */
    private boolean triggerMatches(int type) {
        switch (type) {
            case Constants.NetworkType.WIFI:
                boolean wifiEnabled = preferences.isWifiTriggerEnabled();
                boolean exempt = isCurrentWifiExempt();
                Log.d(LOGTAG, "triggerMatches(WIFI): wifiTriggerEnabled=" + wifiEnabled + " exempt=" + exempt);
                return wifiEnabled && !exempt;
            case Constants.NetworkType.MOBILE:
                return preferences.isMobileTriggerEnabled();
            case Constants.NetworkType.ETHERNET:
                return preferences.isEthernetTriggerEnabled();
            default:
                return false;
        }
    }

    /**
     * Requests a connect, or notifies the user instead when VPN consent is missing.
     */
    private void connectIfPossible() {
        if (!host.hasVpnConsent()) {
            // Only an Activity can show the system VPN-consent dialog; a
            // background trigger cannot grant it itself.
            Log.w(LOGTAG, "trigger matched but VPN consent is missing; notifying instead of connecting");
            host.notifyConsentRequired();
            return;
        }
        Log.i(LOGTAG, "trigger matched, requesting connect");
        selfAction = true;
        try {
            host.requestConnect();
        } finally {
            selfAction = false;
        }
        // After requestConnect, which starts a new session generation.
        startWatch(WATCH_INTERVAL_MS);
    }

    /**
     * Disconnects only once the engine is fully connected, so a session still connecting or
     * logging in is never cancelled; in that case it waits for the connected state and applies
     * the rules then.
     *
     * @param why what made the network unsuitable, for the log
     */
    private void disconnectWhenConnected(String why) {
        if (!host.isEngineConnected()) {
            Log.d(LOGTAG, "not disconnecting yet: still connecting, will re-check once connected");
            startWatch(WATCH_INTERVAL_MS);
            return;
        }
        Log.i(LOGTAG, "network no longer satisfies auto-connect, requesting disconnect (" + why + ")");
        selfAction = true;
        try {
            host.requestDisconnect();
        } finally {
            selfAction = false;
        }
    }

    /**
     * True when the current Wi-Fi network is on the trusted (exempt) list —
     * a network the user doesn't need the VPN on, so auto-connect should
     * skip it. An empty list exempts nothing, so plain "Connect on Wi-Fi"
     * still means any Wi-Fi network.
     */
    private boolean isCurrentWifiExempt() {
        List<TrustedNetwork> exemptList = preferences.getTrustedNetworks();
        if (exemptList.isEmpty()) {
            return false;
        }
        WifiInfoProvider.WifiSnapshot snapshot = wifiInfoProvider.currentWifi();
        if (snapshot == null) {
            // Can't verify which network this is (no location permission,
            // location services off, or a masked BSSID) — default to NOT
            // exempt, i.e. connect: protecting by default is the safer
            // failure mode than silently skipping the VPN on a network we
            // can't actually identify.
            Log.w(LOGTAG, "isCurrentWifiExempt(): could not read current SSID/BSSID "
                    + "(missing ACCESS_FINE_LOCATION, location services off, or masked BSSID) — treating as not exempt");
            return false;
        }
        Log.d(LOGTAG, "isCurrentWifiExempt(): current ssid=" + snapshot.ssid + " bssid=" + snapshot.bssid
                + " against " + exemptList.size() + " trusted entr" + (exemptList.size() == 1 ? "y" : "ies"));
        for (TrustedNetwork network : exemptList) {
            if (network.matches(snapshot.ssid, snapshot.bssid)) {
                Log.d(LOGTAG, "isCurrentWifiExempt(): matched trusted entry ssid=" + network.ssid
                        + " bssid=" + network.bssid + " — exempt, will not auto-connect");
                return true;
            }
        }
        return false;
    }
}
