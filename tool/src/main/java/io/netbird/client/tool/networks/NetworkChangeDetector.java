package io.netbird.client.tool.networks;

import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.util.Log;

import androidx.annotation.NonNull;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Watches connectivity and reports per-transport availability, validation, default-network changes and overall internet availability to every subscribed {@link NetworkAvailabilityListener}.
 */
public class NetworkChangeDetector {
    private static final String LOGTAG = NetworkChangeDetector.class.getSimpleName();
    // Transport we do not classify (e.g. bluetooth tethering); such networks
    // still count as internet connectivity.
    private static final int TYPE_UNCLASSIFIED = -1;

    private final ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    private ConnectivityManager.NetworkCallback defaultNetworkCallback;
    private final List<NetworkAvailabilityListener> listeners = new CopyOnWriteArrayList<>();
    private boolean defaultNetworkCallbackActive = false;
    private final Object networkCallbackLock = new Object();

    // Networks currently matching the registered request (internet-capable,
    // non-VPN), keyed by the Network object so onLost can be resolved even
    // though the lost network's capabilities are no longer queryable.
    private final Map<Network, Integer> availableNetworks = new ConcurrentHashMap<>();
    // Tracks the NET_CAPABILITY_VALIDATED state per Network so we only fire
    // onNetworkValidated on actual true<->false transitions, not on every
    // capabilities update Android sends us.
    private final Map<Network, Boolean> validatedNetworks = new ConcurrentHashMap<>();
    // Last aggregated validation published per transport (see notifyTransportValidation).
    private final Map<Integer, Boolean> publishedTransportValidated = new ConcurrentHashMap<>();
    private final Object internetStateLock = new Object();
    private boolean internetAvailable = true;

    /**
     * @param connectivityManager system service used to register callbacks and query capabilities
     */
    public NetworkChangeDetector(ConnectivityManager connectivityManager) {
        this.connectivityManager = connectivityManager;
        initNetworkCallback();
        initDefaultNetworkCallback();
    }

    /**
     * @param network the network to classify
     * @return a {@link Constants.NetworkType} (Wi-Fi, mobile or Ethernet), or TYPE_UNCLASSIFIED if unknown
     */
    private int classifyTransport(Network network) {
        var capabilities = connectivityManager.getNetworkCapabilities(network);
        if (capabilities == null) return TYPE_UNCLASSIFIED;

        Log.d(LOGTAG, String.format("Network %s has capabilities: %s", network, capabilities));

        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            return Constants.NetworkType.WIFI;
        }
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            return Constants.NetworkType.MOBILE;
        }
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
            return Constants.NetworkType.ETHERNET;
        }
        return TYPE_UNCLASSIFIED;
    }

    /**
     * Builds the per-network callback that tracks internet-capable networks and forwards transport availability, loss and validation changes to all listeners.
     */
    private void initNetworkCallback() {
        networkCallback = new ConnectivityManager.NetworkCallback() {
            /**
             * Tracks the network, seeds its validation state and notifies listeners of the transport (and validation, if changed).
             *
             * @param network the newly available network
             */
            @Override
            public void onAvailable(@NonNull Network network) {
                int type = classifyTransport(network);
                availableNetworks.put(network, type);

                // Seed and forward the validation state so onCapabilitiesChanged
                // can detect subsequent transitions.
                NetworkCapabilities caps = connectivityManager.getNetworkCapabilities(network);
                boolean validated = caps != null
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                Boolean wasValidated = validatedNetworks.put(network, validated);

                if (type != TYPE_UNCLASSIFIED) {
                    for (NetworkAvailabilityListener l : listeners) {
                        l.onNetworkAvailable(type);
                        if (wasValidated == null || wasValidated != validated) {
                            l.onNetworkValidated(type, validated);
                        }
                    }
                }
                notifyTransportValidation(type);
                updateInternetAvailability();
            }

            /**
             * Stops tracking the network and reports the transport as lost only if no other network of that type remains.
             *
             * @param network the lost network
             */
            @Override
            public void onLost(@NonNull Network network) {
                Integer type = availableNetworks.remove(network);
                validatedNetworks.remove(network);

                // During a same-type handover the replacement network is
                // already tracked when the old one drops; the transport
                // itself is not lost, so do not report it as such.
                if (type != null && type != TYPE_UNCLASSIFIED
                        && !availableNetworks.containsValue(type)) {
                    for (NetworkAvailabilityListener l : listeners) {
                        l.onNetworkLost(type);
                    }
                }
                if (type != null) {
                    notifyTransportValidation(type);
                }
                updateInternetAvailability();
            }

            /**
             * Notifies listeners when the network's validated state flips.
             *
             * @param network the network whose capabilities changed
             * @param networkCapabilities its new capabilities
             */
            @Override
            public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities networkCapabilities) {
                super.onCapabilitiesChanged(network, networkCapabilities);

                Log.d(LOGTAG, String.format("Network %s had their capabilities changed: %s", network, networkCapabilities));

                // Detect validation state transitions and forward them.
                // Unlike onAvailable, this fires only after Android has
                // confirmed the network actually reaches the internet.
                boolean validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                Boolean wasValidated = validatedNetworks.put(network, validated);

                Integer type = availableNetworks.get(network);
                if (type != null && type != TYPE_UNCLASSIFIED
                        && (wasValidated == null || wasValidated != validated)) {
                    for (NetworkAvailabilityListener l : listeners) {
                        l.onNetworkValidated(type, validated);
                    }
                }
                if (type != null) {
                    notifyTransportValidation(type);
                }
            }
        };
    }

    /**
     * @param types transport type per tracked network
     * @param validated validation state per tracked network
     * @param type the transport to evaluate
     * @return true if any tracked network of that transport is validated
     */
    static <N> boolean isTransportValidated(Map<N, Integer> types, Map<N, Boolean> validated, int type) {
        for (Map.Entry<N, Integer> e : types.entrySet()) {
            if (e.getValue() == type && Boolean.TRUE.equals(validated.get(e.getKey()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Publishes the transport's aggregated validation to listeners when it changes, so
     * an unvalidated replacement network cannot clear a transport that is still validated.
     *
     * @param type the transport whose tracked networks changed
     */
    private void notifyTransportValidation(int type) {
        if (type == TYPE_UNCLASSIFIED) {
            return;
        }
        boolean aggregate = isTransportValidated(availableNetworks, validatedNetworks, type);
        Boolean previous = publishedTransportValidated.put(type, aggregate);
        if (Boolean.TRUE.equals(previous) == aggregate) {
            return;
        }
        for (NetworkAvailabilityListener l : listeners) {
            l.onTransportValidated(type, aggregate);
        }
    }

    // updateInternetAvailability notifies the listener when the device
    // transitions between having some internet-capable network and none.
    //
    // Availability deliberately requires only NET_CAPABILITY_INTERNET, not
    // NET_CAPABILITY_VALIDATED: validation lands seconds after every
    // transport switch and can be revoked transiently on weak networks, so
    // gating on it would suspend the Go reconnect loops and flash NO_NETWORK
    // in the middle of exactly the handovers the fast path is built for. The
    // accepted cost is that a captive-portal network counts as internet until
    // its login completes, so the client shows Connecting there instead of
    // NO_NETWORK.
    /**
     * Notifies listeners when the device moves between having an internet-capable network and having none. Only NET_CAPABILITY_INTERNET is required, not VALIDATED, so transient validation loss during handovers is not reported as offline; a captive-portal network therefore counts as available.
     */
    private void updateInternetAvailability() {
        boolean available = !availableNetworks.isEmpty();
        synchronized (internetStateLock) {
            if (available == internetAvailable) {
                return;
            }
            internetAvailable = available;
        }
        Log.i(LOGTAG, "internet availability changed: " + available);
        for (NetworkAvailabilityListener l : listeners) {
            l.onInternetAvailabilityChanged(available);
        }
    }

    /**
     * @return true if any non-VPN internet-capable network is currently available
     */
    public boolean hasInternetConnectivity() {
        synchronized (internetStateLock) {
            return internetAvailable;
        }
    }

    // Synchronous snapshot used only for seeding: getAllNetworks() is
    // deprecated in favor of callback tracking, but the seed runs before any
    // callback can have fired and there is no other synchronous enumeration.
    /**
     * @return true if the device currently has at least one internet-capable, non-VPN network
     */
    private boolean hasNonVpnInternetNetwork() {
        for (Network network : connectivityManager.getAllNetworks()) {
            NetworkCapabilities caps = connectivityManager.getNetworkCapabilities(network);
            if (caps == null) {
                continue;
            }
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Builds the callback that reports the transport type of the default (non-VPN) network to listeners while it is active.
     */
    private void initDefaultNetworkCallback() {
        defaultNetworkCallback = new ConnectivityManager.NetworkCallback() {
            /**
             * Reports the new default network's transport (Wi-Fi, mobile or Ethernet) to listeners; ignores VPN networks and events while the callback is inactive.
             *
             * @param network the new default network
             */
            @Override
            public void onAvailable(@NonNull Network network) {
                boolean notify = false;
                int notifyType = 0;
                long notifyHandle = network.getNetworkHandle();
                synchronized (networkCallbackLock) {
                    if (!defaultNetworkCallbackActive) {
                        Log.d(LOGTAG, "ignoring onAvailable for " + network + "; default callback inactive");
                        return;
                    }
                    NetworkCapabilities caps = connectivityManager.getNetworkCapabilities(network);
                    if (caps == null) {
                        Log.w(LOGTAG, "default network " + network + " has no capabilities");
                        return;
                    }
                    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                        Log.d(LOGTAG, "default network " + network + " is a VPN; ignoring");
                        return;
                    }
                    // The default-network signal is the authoritative source of
                    // the active transport type; the per-network onAvailable/onLost
                    // pairing can miss seamless WiFi→cellular→WiFi handovers.
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        notify = true;
                        notifyType = Constants.NetworkType.WIFI;
                    } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        notify = true;
                        notifyType = Constants.NetworkType.MOBILE;
                    } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                        notify = true;
                        notifyType = Constants.NetworkType.ETHERNET;
                    }
                    Log.d(LOGTAG, "default network became " + network);
                }
                if (notify) {
                    for (NetworkAvailabilityListener l : listeners) {
                        l.onDefaultNetworkTypeChanged(notifyType, notifyHandle);
                    }
                }
            }
        };
    }

    /**
     * Seeds the internet-availability state from the current networks, then registers both network callbacks.
     */
    public void registerNetworkCallback() {
        // Seed the availability state before callbacks arrive: when the device
        // starts with no connectivity at all (e.g. airplane mode), no
        // onAvailable ever fires, so the initial value must already be correct.
        // Use the same criteria as the registered request below: our own VPN
        // network is excluded, so an up tunnel cannot mask a missing
        // underlying network.
        synchronized (internetStateLock) {
            internetAvailable = hasNonVpnInternetNetwork();
        }

        NetworkRequest.Builder builder = new NetworkRequest.Builder();
        builder.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        connectivityManager.registerNetworkCallback(builder.build(), networkCallback);
        synchronized (networkCallbackLock) {
            defaultNetworkCallbackActive = true;
            connectivityManager.registerDefaultNetworkCallback(defaultNetworkCallback);
        }
    }

    /**
     * Unregisters both callbacks (logging failures) and clears tracked network state.
     */
    public void unregisterNetworkCallback() {
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback);
        } catch (Exception e) {
            Log.e(LOGTAG, "failed to unregister network callback", e);
        }
        synchronized (networkCallbackLock) {
            defaultNetworkCallbackActive = false;
            try {
                connectivityManager.unregisterNetworkCallback(defaultNetworkCallback);
            } catch (Exception e) {
                Log.e(LOGTAG, "failed to unregister default network callback", e);
            }
        }
        availableNetworks.clear();
        validatedNetworks.clear();
        publishedTransportValidated.clear();
    }

    /**
     * Adds a listener; every registered listener receives each event.
     *
     * @param listener the listener to add
     */
    public void subscribe(NetworkAvailabilityListener listener) {
        listeners.add(listener);
    }

    /**
     * @param listener the listener to remove; no-op if not registered
     */
    public void unsubscribe(NetworkAvailabilityListener listener) {
        listeners.remove(listener);
    }
}
