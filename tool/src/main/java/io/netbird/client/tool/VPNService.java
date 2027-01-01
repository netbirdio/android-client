package io.netbird.client.tool;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.VpnService;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import androidx.annotation.Nullable;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import io.netbird.client.tool.networks.ConcreteNetworkAvailabilityListener;
import io.netbird.client.tool.networks.NetworkChangeDetector;
import io.netbird.client.tool.files.ContentFileSource;
import io.netbird.client.tool.files.FileDropManager;
import io.netbird.client.tool.files.MediaStoreFileDropSink;
import io.netbird.client.tool.files.FileDropNotification;
import io.netbird.gomobile.android.Android;
import io.netbird.gomobile.android.ConnectionListener;
import io.netbird.gomobile.android.ErrListener;
import io.netbird.gomobile.android.FileDrop;
import io.netbird.gomobile.android.NetworkArray;
import io.netbird.gomobile.android.PeerInfoArray;
import io.netbird.gomobile.android.SSHClient;
import io.netbird.gomobile.android.TunSettings;
import io.netbird.gomobile.android.URLOpener;


public class VPNService extends android.net.VpnService {
    private final static String LOGTAG = "service";
    public static final String INTENT_ACTION_START = "io.netbird.client.intent.action.START_SERVICE";
    public static final String ACTION_STOP_ENGINE = "io.netbird.client.intent.action.STOP_ENGINE";
    // Launches MainActivity to run the interactive session-extend flow; set
    // on the persistent notification's "Extend session" action.
    public static final String ACTION_EXTEND_SESSION = "io.netbird.client.intent.action.EXTEND_SESSION";
    // Announces that a changed MDM policy has been applied, so a bound UI can
    // say so and re-read what it is now allowed to show.
    public static final String ACTION_MDM_POLICY_APPLIED = "io.netbird.client.intent.action.MDM_POLICY_APPLIED";
    private static final String INTENT_ALWAYS_ON_START = "android.net.VpnService";
    // Run-loop status labels, as returned by EngineRunner.status(); they come
    // from internal.StatusType on the Go side.
    private static final String STATUS_CONNECTED = "Connected";
    private static final String STATUS_CONNECTING = "Connecting";
    private static final String STATUS_NEEDS_LOGIN = "NeedsLogin";
    private static final String STATUS_SESSION_EXPIRED = "SessionExpired";
    private static final String STATUS_LOGIN_FAILED = "LoginFailed";
    private final IBinder myBinder = new MyLocalBinder();
    private EngineRunner engineRunner;
    private ForegroundNotification fgNotification;
    private SessionNotification sessionNotification;
    private SessionMonitor sessionMonitor;
    private FileDropNotification fileDropNotification;
    private FileDropManager.HandleFactory fileDropHandleFactory;
    private FileDropManager.TransfersListener fileDropTransfersListener;
    // Last notified state per transfer, so a poll that changed nothing does not
    // re-post a notification and re-alert the user.
    private final Map<String, Long> fileDropNotifiedStates = new ConcurrentHashMap<>();
    // Guards the first transfer list, which is the persisted history rather
    // than anything that just happened. See onFileDropTransfers.
    private final AtomicBoolean fileDropHistorySeeded = new AtomicBoolean();
    private ProfileManagerWrapper profileManager;
    // Written by IFace on the engine's thread, read on the TUN creator thread.
    private volatile TUNParameters currentTUNParameters;
    // Guards the first write of currentTUNParameters together with the flag,
    // so a renewal that finds no tunnel yet is neither lost nor left waiting.
    private final Object tunParametersLock = new Object();
    private boolean tunRenewalDeferred;
    private NetworkChangeNotifier notifier;

    private RouteChangeListener listener;

    private NetworkChangeDetector networkChangeDetector;
    private ConcreteNetworkAvailabilityListener networkAvailabilityListener;
    private NetworkSwitchNotifier networkSwitchNotifier;
    private android.content.BroadcastReceiver stopEngineReceiver;
    private android.content.BroadcastReceiver mdmPolicyReceiver;
    private ScreenOnNotifier screenOnNotifier;

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(LOGTAG, "onCreate");

        tunCreator.setPriority(Thread.MAX_PRIORITY);
        tunCreator.start();

        var versionName = Version.getVersionName(this);
        var tunAdapter = new IFace(this);
        var iFaceDiscover = new IFaceDiscover();

        listener = this::queueTUNRenewal;

        notifier = new NetworkChangeNotifier(this);
        notifier.addRouteChangeListener(listener);

        Preferences preferences = new Preferences(this);

        // Create profile manager for managing profiles
        profileManager = new ProfileManagerWrapper(this);

        // Create foreground notification before initializing engine
        fgNotification = new ForegroundNotification(this);

        engineRunner = new EngineRunner(this, notifier, tunAdapter, iFaceDiscover, versionName,
                preferences.isTraceLogEnabled(), Version.isDebuggable(this), profileManager);

        // Only a trigger: recreateTUN rebuilds when the resolver decision differs
        // from the one the current tunnel was built with.
        engineRunner.setPrivateDnsObserver(() -> queueTUNRenewal(false));

        // Session tracking lives here, in the service — the Android analogue
        // of the desktop daemon — so warnings and the expired notification
        // work even when no UI is bound (always-on VPN, boot start).
        // Must be wired before addServiceStateListener below: registration
        // fires an immediate onStopped/onStarted, which touches the monitor.
        sessionNotification = new SessionNotification(this);
        sessionMonitor = new SessionMonitor(engineRunner::status, engineRunner::sessionExpiresAt);
        engineRunner.setSessionMonitor(sessionMonitor);
        sessionMonitor.addListener(sessionEventListener);
        engineRunner.addOnConnectedObserver(() -> sessionNotification.cancelExpired());

        // Drive the status-bar icon from the tunnel's own phase rather than
        // the engine start/stop edges, so "connecting" is visible while the
        // core is still bringing the tunnel up.
        engineRunner.addConnectionObserver(connectionObserver);

        engineRunner.addServiceStateListener(serviceStateListener);

        // File drop is wired to the service rather than to an activity so an
        // incoming offer still raises its consent prompt, and the answer still
        // reaches Go, with no UI bound.
        fileDropNotification = new FileDropNotification(this);
        fileDropHandleFactory = () -> {
            try {
                return engineRunner.fileDrop();
            } catch (Exception e) {
                Log.e(LOGTAG, "failed to open file drop", e);
                return null;
            }
        };
        FileDropManager.get().setHandleFactory(fileDropHandleFactory);
        FileDropManager.get().setOfferListener(fileDropNotification::showOffer);
        fileDropTransfersListener = this::onFileDropTransfers;
        FileDropManager.get().addTransfersListener(fileDropTransfersListener);
        // A process killed mid-transfer leaves staged copies on both sides
        // behind; nothing else will ever claim them.
        ContentFileSource.clearStaging(this);
        new MediaStoreFileDropSink(this).clearPartials();

        // Create network availability listener after the engine runner so we
        // can gate notifications on the engine actually being up; this avoids
        // acting on Android's initial onAvailable burst during cold start.
        networkAvailabilityListener = new ConcreteNetworkAvailabilityListener(
                engineRunner::isRunning, engineRunner::setNetworkAvailable);

        networkSwitchNotifier = new NetworkSwitchNotifier(engineRunner);
        networkAvailabilityListener.subscribe(networkSwitchNotifier);

        networkChangeDetector = new NetworkChangeDetector(
                (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE));
        networkChangeDetector.subscribe(networkAvailabilityListener);
        networkChangeDetector.registerNetworkCallback();
        // Push the initial connectivity state into the Go client: transition
        // events alone would leave it stuck at the online default when the
        // service starts while the device has no network (e.g. airplane mode).
        engineRunner.setNetworkAvailable(networkChangeDetector.hasInternetConnectivity());

        // Register broadcast receiver for stopping engine (e.g., during profile switch)
        stopEngineReceiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (ACTION_STOP_ENGINE.equals(intent.getAction())) {
                    Log.d(LOGTAG, "Received stop engine broadcast");
                    if (engineRunner != null) {
                        engineRunner.stop();
                    }
                }
            }
        };
        android.content.IntentFilter filter = new android.content.IntentFilter(ACTION_STOP_ENGINE);
        androidx.core.content.ContextCompat.registerReceiver(
                this,
                stopEngineReceiver,
                filter,
                Context.RECEIVER_NOT_EXPORTED
        );

        // The OS reports a changed managed configuration only to a registered
        // receiver, and only while the process is alive. This is the process that
        // owns the engine, so it is the one that can act on it; a policy that
        // changes while nothing runs is picked up when the engine next starts and
        // when a screen next reads the snapshot.
        mdmPolicyReceiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                onManagedConfigurationChanged();
            }
        };
        androidx.core.content.ContextCompat.registerReceiver(
                this,
                mdmPolicyReceiver,
                new android.content.IntentFilter(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED),
                Context.RECEIVER_NOT_EXPORTED
        );

        screenOnNotifier = new ScreenOnNotifier(this);
        screenOnNotifier.register();
    }

    /**
     * Applies a changed managed configuration.
     *
     * Whether anything actually changed is the Go side's answer: the broadcast
     * fires on every push, and dropping the tunnel because an administrator
     * re-saved an unchanged configuration would be a disconnection the user
     * cannot explain.
     */
    private void onManagedConfigurationChanged() {
        if (engineRunner == null || !engineRunner.hasMDMPolicyChanged()) {
            Log.d(LOGTAG, "managed configuration pushed, nothing changed");
            return;
        }
        Log.d(LOGTAG, "managed configuration changed, applying the new policy");
        MDMBridge.refresh(this);

        Intent applied = new Intent(ACTION_MDM_POLICY_APPLIED);
        applied.setPackage(getPackageName());
        sendBroadcast(applied);

        // Rebuilds the tunnel with it, which is also what applies a changed
        // application filter. A no-op while the engine is down.
        //
        // The engine does not report itself stopped in between, so the service
        // stays in the foreground across the restart: dropping out and promoting
        // again would be a startForeground from the background, which Android 12
        // and later can refuse outright. Only the wording changes, and only while
        // there is a tunnel to say it about.
        if (engineRunner.isRunning()) {
            fgNotification.setState(ForegroundNotification.State.CONNECTING);
        }
        engineRunner.restart();
    }

    @Override
    public int onStartCommand(@Nullable final Intent intent, final int flags, final int startId) {
        Log.d(LOGTAG, "onStartCommand");
        if (intent == null) {
            return START_NOT_STICKY;
        }

        if (INTENT_ALWAYS_ON_START.equals(intent.getAction())) {
            // CONNECTING is only a safe assumption when the run below actually
            // starts the engine; on a re-delivery over a running engine no
            // event would follow to correct it, so read the state instead.
            fgNotification.setState(engineRunner.isRunning()
                    ? currentState()
                    : ForegroundNotification.State.CONNECTING);
            fgNotification.startForeground();
            engineRunner.runWithoutAuth();
        }
        if (INTENT_ACTION_START.equals(intent.getAction())) {
            // The quick settings tile sends this via startForegroundService,
            // which obliges us to call startForeground promptly. It arrives
            // whether or not the engine is about to connect, so take the state
            // from the engine: the Go core only re-emits onConnected on an
            // actual change, and assuming CONNECTING here would stick until
            // then.
            fgNotification.setState(currentState());
            fgNotification.startForeground();
        }
        return super.onStartCommand(intent, flags, startId);
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return myBinder;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        Log.d(LOGTAG, "unbind from activity");
        if (!engineRunner.isRunning()) {
            stopSelf();
        }
        return false; // false means do not call onRebind
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        Log.d(LOGTAG, "onDestroy");

        // Unregister broadcast receiver
        if (stopEngineReceiver != null) {
            try {
                unregisterReceiver(stopEngineReceiver);
            } catch (IllegalArgumentException e) {
                Log.w(LOGTAG, "Receiver not registered", e);
            }
        }

        if (fileDropTransfersListener != null) {
            FileDropManager.get().removeTransfersListener(fileDropTransfersListener);
            fileDropTransfersListener = null;
        }
        if (fileDropHandleFactory != null) {
            FileDropManager.get().setOfferListener(null);
            FileDropManager.get().clearHandleFactory(fileDropHandleFactory);
            fileDropHandleFactory = null;
        }

        if (mdmPolicyReceiver != null) {
            try {
                unregisterReceiver(mdmPolicyReceiver);
            } catch (IllegalArgumentException e) {
                Log.w(LOGTAG, "MDM receiver not registered", e);
            }
        }

        if (screenOnNotifier != null) {
            screenOnNotifier.unregister();
        }

        networkAvailabilityListener.unsubscribe();
        networkChangeDetector.unsubscribe();
        networkChangeDetector.unregisterNetworkCallback();

        sessionMonitor.shutdown();
        engineRunner.stop();
        stopForeground(true);

        if (this.notifier != null) {
            this.notifier.removeRouteChangeListener(listener);
        }

        tunCreator.getHandler().getLooper().quitSafely();
    }

    /**
     * Mirrors running and finished transfers into notifications. Offers are left
     * to the offer listener, which posts the consent prompt with its actions.
     */
    private void onFileDropTransfers(List<FileDropManager.Transfer> transfers) {
        // The first non-empty list to arrive is the stored history, every entry
        // of which finished long ago. Recording it without notifying is what
        // keeps a restart from replaying an outcome for each past transfer.
        // Empty lists are skipped: registering a listener replays the manager's
        // current list, which is empty until the first read from Go lands.
        boolean seeding = !transfers.isEmpty()
                && fileDropHistorySeeded.compareAndSet(false, true);

        for (FileDropManager.Transfer transfer : transfers) {
            if (!transfer.isRunning() && !transfer.isTerminal()) {
                continue;
            }

            Long last = fileDropNotifiedStates.put(transfer.id(), transfer.state());

            if (transfer.isRunning()) {
                // Shown even while seeding: a transfer still moving when the
                // app restarted deserves its bar back. Re-posted on every
                // update, with setOnlyAlertOnce keeping it quiet, because the
                // bar would otherwise sit frozen at its last value.
                fileDropNotification.showProgress(transfer);
            } else if (!seeding && (last == null || last.longValue() != transfer.state())) {
                fileDropNotification.showOutcome(transfer);
            }
        }

        fileDropNotifiedStates.keySet().removeIf(id -> {
            for (FileDropManager.Transfer t : transfers) {
                if (t.id().equals(id)) {
                    return false;
                }
            }
            return true;
        });
    }

    @Override
    public void onRevoke() {
        Log.d(LOGTAG, "VPN permission on revoke");
        if (engineRunner != null) {
            engineRunner.stop();
            stopForeground(true);
        }
    }

    public Builder getBuilder() {
        return new Builder();
    }

    public class MyLocalBinder extends Binder {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code == IBinder.LAST_CALL_TRANSACTION) {
                onRevoke();
                return true;
            }
            return false;
        }

        public Intent prepareVpnIntent(Activity context) {
            return VpnService.prepare(context);
        }

        public void runEngine(URLOpener urlOpener, boolean isAndroidTV) {
            fgNotification.setState(ForegroundNotification.State.CONNECTING);
            fgNotification.startForeground();
            sessionNotification.cancelExpired();
            engineRunner.run(urlOpener, isAndroidTV);
        }

        public void stopEngine() {
            engineRunner.stop();
        }

        public boolean isRunning() {
            return engineRunner.isRunning();
        }

        // Called on every activity bind. The notification may only be
        // re-posted while the service is already in the foreground: with the
        // engine stopped the service is not foreground, and a startForeground
        // from a bind-only, background-started service is rejected on
        // Android 12+ just like a background startService would be.
        public void refreshForegroundState() {
            fgNotification.setState(currentState());
            fgNotification.refreshIfActive();
        }

        public PeerInfoArray peersInfo() {
            return engineRunner.peersInfo();
        }

        @Nullable
        public NetworkArray networks() {
            return engineRunner.networks();
        }

        public void setConnectionStateListener(ConnectionListener listener) {
            engineRunner.setConnectionListener(listener);
        }

        public void removeConnectionStateListener() {
            engineRunner.removeStatusListener();
        }

        public void addServiceStateListener(ServiceStateListener serviceStateListener) {
            engineRunner.addServiceStateListener(serviceStateListener);
        }

        public void removeServiceStateListener(ServiceStateListener serviceStateListener) {
            engineRunner.removeServiceStateListener(serviceStateListener);
        }

        public void addSessionEventListener(SessionEventListener listener) {
            sessionMonitor.addListener(listener);
        }

        public void removeSessionEventListener(SessionEventListener listener) {
            sessionMonitor.removeListener(listener);
        }

        public void extendAuthSession(URLOpener urlOpener, boolean isAndroidTV, ErrListener resultListener) {
            engineRunner.extendAuthSession(urlOpener, isAndroidTV, resultListener);
        }

        public void cancelExtendAuthSession() {
            engineRunner.cancelExtendAuthSession();
        }

        /** SSO session deadline as unix seconds, or 0 when none is known. */
        public long sessionExpiresAt() {
            return engineRunner.sessionExpiresAt();
        }

        /** True while reconnecting requires an interactive login. */
        public boolean isLoginRequired() {
            return sessionMonitor.isLoginRequired();
        }

        public void addRouteChangeListener(RouteChangeListener listener) {
            if (VPNService.this.notifier != null) {
                VPNService.this.notifier.addRouteChangeListener(listener);
            }
        }

        public void removeRouteChangeListener(RouteChangeListener listener) {
            if (VPNService.this.notifier != null) {
                VPNService.this.notifier.removeRouteChangeListener(listener);
            }
        }

        public String debugBundle(boolean anonymize, String anonymizeLevel) throws Exception {
            return engineRunner.debugBundle(anonymize, anonymizeLevel);
        }

        public String debugBundleFile(boolean anonymize, String anonymizeLevel) throws Exception {
            return engineRunner.debugBundleFile(anonymize, anonymizeLevel);
        }

        /**
         * Rebuilds the tunnel so a split tunnelling change takes hold without
         * asking the user to disconnect. A no-op while the engine is down: the
         * new selection is read when the tunnel is next created.
         */
        public void applySplitTunneling() {
            queueTUNRenewal(true);
        }

        public void selectRoute(String route) throws Exception {
            engineRunner.selectRoute(route);
        }

        public void deselectRoute(String route) throws Exception {
            engineRunner.deselectRoute(route);
        }

        public SSHClient newSSHClient() {
            // An SSH session dials through the tunnel, so a client is worthless
            // until the engine runs. Refusing one here surfaces the problem where
            // the user asked to connect, rather than inside the terminal.
            if (!engineRunner.isRunning()) {
                return null;
            }
            return engineRunner.newSSHClient();
        }

        /**
         * File drop handle of the active profile. Deliberately not gated on the
         * engine: the transfer history and the receiving policy are readable
         * while disconnected, and a send attempt reports the missing tunnel
         * itself.
         */
        public FileDrop fileDrop() throws Exception {
            return engineRunner.fileDrop();
        }
    }

    public static boolean isUsingAlwaysOnVPN(Context context) {
        ConnectivityManager connectivityManager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network[] networks = connectivityManager.getAllNetworks();
        for (Network network : networks) {
            NetworkCapabilities networkCapabilities = connectivityManager.getNetworkCapabilities(network);

            if (networkCapabilities != null
                    && networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    && (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                    || networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_FOREGROUND))) {

                return true;
            }
        }
        return false;
    }

    private final SessionEventListener sessionEventListener = new SessionEventListener() {
        @Override
        public void onSessionExpired() {
            sessionNotification.showExpired();
        }

        @Override
        public void onSessionDeadlineChanged(long expiresAtUnixSeconds) {
            fgNotification.updateSessionDeadline(expiresAtUnixSeconds);
            SessionWarningScheduler.schedule(VPNService.this, expiresAtUnixSeconds, activeProfileId());
        }
    };

    private String activeProfileId() {
        try {
            return profileManager.getActiveProfile().getID();
        } catch (IllegalStateException e) {
            return "";
        }
    }

    /**
     * The icon state implied by the engine's current status label, for the
     * moments we have to paint the notification without an event to react to
     * (re-entering the foreground). Mirrors the desktop tray's iconForState()
     * priority: login trouble first, then the connection phase.
     */
    private ForegroundNotification.State currentState() {
        String status = engineRunner.status();
        if (STATUS_NEEDS_LOGIN.equals(status)
                || STATUS_SESSION_EXPIRED.equals(status)
                || STATUS_LOGIN_FAILED.equals(status)) {
            return ForegroundNotification.State.NEEDS_LOGIN;
        }
        if (STATUS_CONNECTED.equals(status)) {
            return ForegroundNotification.State.CONNECTED;
        }
        if (STATUS_CONNECTING.equals(status)) {
            // The Go status label is never "NoNetwork" — the notifier only
            // overlays it on Connecting while the OS reports no network
            // (peer/notifier.go effectiveState), so apply the same rule here.
            return networkChangeDetector.hasInternetConnectivity()
                    ? ForegroundNotification.State.CONNECTING
                    : ForegroundNotification.State.NO_NETWORK;
        }
        // Idle — the run loop is not running (never started, or stopped) —
        // and anything the Go side may add later.
        return ForegroundNotification.State.DISCONNECTED;
    }

    /**
     * Mirrors the tunnel's connection phase onto the status-bar icon. The
     * engine start/stop edges below are too coarse for this: the engine is
     * "started" long before the tunnel is actually up.
     */
    private final ConnectionListener connectionObserver = new ConnectionListener() {
        @Override
        public void onStateChanged(long state) {
            // Same split as MainActivity's listener: the legacy per-state
            // callbacks below drive the ordinary states, and only NoNetwork —
            // which arrives exclusively here — is handled from the state code.
            if (state == Android.ClientStateNoNetwork) {
                fgNotification.setState(ForegroundNotification.State.NO_NETWORK);
            }
        }

        @Override
        public void onConnecting() {
            fgNotification.setState(ForegroundNotification.State.CONNECTING);
        }

        @Override
        public void onConnected() {
            fgNotification.setState(ForegroundNotification.State.CONNECTED);
        }

        @Override
        public void onDisconnecting() {
        }

        @Override
        public void onDisconnected() {
            fgNotification.setState(ForegroundNotification.State.DISCONNECTED);
        }

        @Override
        public void onAddressChanged(String fqdn, String ip) {
        }

        @Override
        public void onPeersListChanged(long count) {
        }
    };

    public ServiceStateListener serviceStateListener = new ServiceStateListener() {
        @Override
        public void onStarted() {
            sessionMonitor.onStateChanged();
        }

        @Override
        public void onStopped() {
            // Set before tearing the notification down: stopForeground can
            // leave the notification on screen briefly (and does leave it when
            // the service keeps running for a rebind), so it must not linger
            // showing the connected icon.
            //
            // An expired session stops the engine right after onError, so keep
            // the login prompt instead of overwriting it with a plain
            // "Disconnected" — the Go side latches NeedsLogin until an actual
            // login or extend clears it, so this stays true across the stop.
            fgNotification.setState(sessionMonitor.isLoginRequired()
                    ? ForegroundNotification.State.NEEDS_LOGIN
                    : ForegroundNotification.State.DISCONNECTED);
            fgNotification.stopForeground();
            sessionMonitor.onStateChanged();
            SessionWarningScheduler.cancelAll(VPNService.this);
        }

        @Override
        public void onError(String msg) {
            // An expired session surfaces here first (the run loop gives up
            // with PermissionDenied), so sample the status right away instead
            // of waiting for the monitor's next tick.
            sessionMonitor.onStateChanged();
            // Same split the desktop tray makes: the NeedsLogin status label
            // means the user has to sign in, which is worth saying outright.
            // Anything else is a generic engine failure.
            fgNotification.setState(sessionMonitor.isLoginRequired()
                    ? ForegroundNotification.State.NEEDS_LOGIN
                    : ForegroundNotification.State.ERROR);
            fgNotification.stopForeground();
        }
    };

    private final TUNCreatorLooperThread tunCreator = new TUNCreatorLooperThread(this::recreateTUN);

    private void queueTUNRenewal(String ignoredPayload) {
        queueTUNRenewal(false);
    }

    private void queueTUNRenewal(boolean force) {
        Handler handler = tunCreator.getHandler();
        var message = handler.obtainMessage(TUNCreatorLooperThread.MSG_RENEW_TUN);
        message.arg1 = force ? TUNCreatorLooperThread.ARG_FORCE : 0;
        boolean isQueued = handler.sendMessage(message);

        Log.d(LOGTAG, String.format("is TUN renewal queued? %b (forced: %b)", isQueued, force));
    }

    private void recreateTUN(boolean force) {
        if (!engineRunner.isRunning()) return;
        if (deferRenewalUntilFirstTUN()) return;

        // Pull the latest settings from the engine; the notification is only
        // a trigger and carries no state.
        TunSettings settings = engineRunner.getTunSettings();
        if (settings == null) return;

        String routes = settings.getRoutes();
        String searchDomains = settings.getSearchDomains();
        // Read currentTUNParameters again here, not from a copy taken earlier: while
        // an engine starts, getTunSettings waits for it, and the field then holds
        // the tunnel that start built rather than the previous run's.
        boolean resolverChanged = currentTUNParameters.tunnelResolverAdded
                != DNSWatch.shouldAddTunnelResolver(currentTUNParameters.dns, privateDnsServerName());
        // A changed app filter leaves routes and search domains untouched, so the
        // usual guard would skip the very rebuild that applies it.
        if (!force && !resolverChanged && !currentTUNParameters.didChange(routes, searchDomains)) {
            return;
        }
        if (resolverChanged) {
            Log.d(LOGTAG, "private dns changed the tunnel resolver decision, rebuilding the tunnel");
        }

        var iface = new IFace(VPNService.this);
        try {
            int fd = (int)iface.configureInterface(
                    currentTUNParameters.address,
                    currentTUNParameters.addressV6,
                    currentTUNParameters.mtu,
                    currentTUNParameters.dns,
                    searchDomains,
                    routes);

            if (fd != -1) {
                this.protect(fd);
                this.engineRunner.renewTUN(fd);
            }
        } catch (Exception e) {
            Log.e(LOGTAG, "failed to recreate tunnel after settings changed", e);
        }
    }

    /**
     * True while no tunnel has been built, when there is nothing to rebuild.
     * The request is kept: the build in progress may have read its settings
     * before the change that asked for this one, and nothing else would bring
     * that tunnel up to date.
     */
    private boolean deferRenewalUntilFirstTUN() {
        synchronized (tunParametersLock) {
            if (currentTUNParameters != null) {
                return false;
            }
            tunRenewalDeferred = true;
            return true;
        }
    }

    public void setCurrentTUNParameters(TUNParameters currentTUNParameters) {
        boolean renew;
        synchronized (tunParametersLock) {
            this.currentTUNParameters = currentTUNParameters;
            renew = tunRenewalDeferred;
            tunRenewalDeferred = false;
        }
        if (renew) {
            // Not forced: the renewal compares the tunnel just built with the
            // current settings and rebuilds only when they differ.
            Log.d(LOGTAG, "running the TUN renewal asked for before the first tunnel");
            queueTUNRenewal(false);
        }
    }

    /** The Private DNS hostname a tunnel build decides on, or null unless strict mode is on. */
    String privateDnsServerName() {
        return engineRunner.privateDnsServerName();
    }
}
