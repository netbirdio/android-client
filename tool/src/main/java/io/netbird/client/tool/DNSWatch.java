package io.netbird.client.tool;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

import io.netbird.gomobile.android.DNSList;


public class DNSWatch {
    private static final String LOGTAG = "DNSWatch";
    // A network that comes back, e.g. after airplane mode, first reports no
    // hostname and the real one up to a few seconds later. Clearing it on the
    // first report would put the resolver into a strict mode tunnel meanwhile.
    private static final long PRIVATE_DNS_CLEAR_DELAY_MS = 5000;
    private final ConnectivityManager connectivityManager;
    private DNSList dnsServers;
    // Read without the lock: onNewDNSList holds it while calling into Go, and
    // a tunnel build must not wait on that.
    private volatile String privateDnsServerName;
    private volatile Runnable privateDnsChangeListener;
    private final Object privateDnsLock = new Object();
    private final Handler handler = new Handler(Looper.getMainLooper());
    // Guarded by privateDnsLock. A new generation invalidates a scheduled clear.
    private boolean privateDnsClearPending;
    private int privateDnsGeneration;
    private DNSChangeListener listener;


    DNSWatch(Context context) {
        connectivityManager = context.getSystemService(ConnectivityManager.class);
        dnsServers  = readActiveDns();
        privateDnsServerName = readPrivateDnsServerName();
    }

    public synchronized DNSList dnsServers() {
        return dnsServers;
    }

    /**
     * The Private DNS hostname of the physical network, or null unless strict
     * mode is on. Keeps the last value seen while no physical network exists.
     */
    public String privateDnsServerName() {
        return privateDnsServerName;
    }

    /**
     * False when Private DNS is set to a hostname. The OS then sends every
     * query over TLS to that host and refuses plain DNS, so a resolver in the
     * tunnel could not be reached at all. In Automatic mode the OS probes a
     * resolver for TLS and falls back to plain DNS when the probe fails, which
     * keeps the tunnel resolver usable, so the name is null in that mode.
     */
    static boolean shouldAddTunnelResolver(String privateDnsServerName) {
        return privateDnsServerName == null || privateDnsServerName.isEmpty();
    }

    /** Whether a tunnel build adds the resolver at dns, given the Private DNS hostname. */
    static boolean shouldAddTunnelResolver(String dns, String privateDnsServerName) {
        if (dns == null || dns.isEmpty()) {
            return false;
        }
        return shouldAddTunnelResolver(privateDnsServerName);
    }

    /**
     * Runs outside the watcher's lock when the Private DNS hostname of the
     * physical network changes: at once when a hostname appears, and only after
     * PRIVATE_DNS_CLEAR_DELAY_MS when it disappears. Fires only while the DNS
     * change listener is registered.
     */
    public void setPrivateDnsChangeListener(Runnable listener) {
        this.privateDnsChangeListener = listener;
    }

    synchronized public void setDNSChangeListener(DNSChangeListener listener) {
        this.listener = listener;
        registerNetworkCallback();
    }

    synchronized public void removeDNSChangeListener() {
        // prevent "NetworkCallback was not registered" exception
        if(this.listener == null) {
            return;
        }
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback);
        } catch (Exception e) {
            Log.e(LOGTAG, "failed to unregister network callback", e);
        }
        this.listener = null;
        cancelPrivateDnsClear();
    }

    private DNSList readActiveDns() {
        Network activeNetwork = connectivityManager.getActiveNetwork();
        if(activeNetwork == null) {
            return new DNSList();
        }
        LinkProperties props = connectivityManager.getLinkProperties(activeNetwork);
        if(props == null) {
            return new DNSList();
        }

        List<InetAddress>  list = extendWithFallbackDNS(props.getDnsServers());
        return toDnsList(list);
    }

    /**
     * Reads the hostname from a physical network rather than the active one:
     * once the tunnel is up, the active network of this app is the tunnel, which
     * does not reliably carry it. The setting is device-wide, so any physical
     * network gives the same answer.
     */
    private String readPrivateDnsServerName() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return null;
        }

        // getAllNetworks() is deprecated in favor of callbacks, but this read has
        // to answer before any callback can have fired.
        for (Network network : connectivityManager.getAllNetworks()) {
            NetworkCapabilities caps = connectivityManager.getNetworkCapabilities(network);
            if (caps == null
                    || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                continue;
            }
            LinkProperties props = connectivityManager.getLinkProperties(network);
            if (props == null) {
                continue;
            }
            String name = props.getPrivateDnsServerName();
            if (name != null && !name.isEmpty()) {
                return name;
            }
        }
        return null;
    }

    private void registerNetworkCallback() {
        // No transport filter, so the callback covers the same networks as the
        // initial hostname read, Bluetooth and USB tethering included.
        NetworkRequest networkRequest = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
        connectivityManager.requestNetwork(networkRequest, networkCallback);
    }

    private synchronized void onNewDNSList(LinkProperties linkProperties) {
        List<InetAddress>  newDNSList = extendWithFallbackDNS(linkProperties.getDnsServers());

        if(newDNSList.size() != dnsServers.size()) {
            DNSList dnsList = toDnsList(newDNSList);
            try {
                notifyDnsWatcher(dnsList);
                dnsServers = dnsList;
            } catch (Exception e) {
               Log.e(LOGTAG, "failed to update dns servers", e);
            }
            return;
        }

        for(int i=0; i < newDNSList.size(); i++) {
            try {
                if (!newDNSList.get(i).getHostAddress().equals(dnsServers.get(i))) {
                    DNSList dnsList = toDnsList(newDNSList);
                    notifyDnsWatcher(dnsList);
                    dnsServers = dnsList;
                    return;
                }
            } catch (Exception e) {
                Log.e(LOGTAG, "failed to update dns servers", e);
                return;
            }
        }
    }

    private void onNewPrivateDnsServerName(LinkProperties linkProperties) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return;
        }

        String name = linkProperties.getPrivateDnsServerName();
        if (name == null || name.isEmpty()) {
            schedulePrivateDnsClear();
            return;
        }

        boolean changed;
        synchronized (privateDnsLock) {
            privateDnsClearPending = false;
            privateDnsGeneration++;
            changed = !name.equals(privateDnsServerName);
            privateDnsServerName = name;
        }
        if (changed) {
            Log.d(LOGTAG, "private dns hostname changed: " + name);
            notifyPrivateDnsChanged();
        }
    }

    private void schedulePrivateDnsClear() {
        int generation;
        synchronized (privateDnsLock) {
            if (privateDnsServerName == null || privateDnsClearPending) {
                return;
            }
            privateDnsClearPending = true;
            generation = ++privateDnsGeneration;
        }
        Log.d(LOGTAG, "private dns hostname is gone, clearing it unless it returns");
        handler.postDelayed(() -> clearPrivateDnsServerName(generation), PRIVATE_DNS_CLEAR_DELAY_MS);
    }

    private void clearPrivateDnsServerName(int generation) {
        synchronized (privateDnsLock) {
            if (!privateDnsClearPending || generation != privateDnsGeneration) {
                return;
            }
            privateDnsClearPending = false;
            privateDnsServerName = null;
        }
        Log.d(LOGTAG, "private dns hostname changed: null");
        notifyPrivateDnsChanged();
    }

    private void cancelPrivateDnsClear() {
        boolean wasPending;
        synchronized (privateDnsLock) {
            wasPending = privateDnsClearPending;
            privateDnsClearPending = false;
            privateDnsGeneration++;
        }
        if (wasPending) {
            Log.d(LOGTAG, "private dns hostname kept, the clear is dropped");
        }
    }

    private void notifyPrivateDnsChanged() {
        Runnable localListener = privateDnsChangeListener;
        if (localListener != null) {
            localListener.run();
        }
    }

    private List<InetAddress> extendWithFallbackDNS(List<InetAddress> dnsServers) {
        List<InetAddress> modifiableDnsServers = new ArrayList<>(dnsServers);

        if (dnsServers.isEmpty()) {
            return modifiableDnsServers;
        }

        if (!dnsServers.get(0).isLinkLocalAddress()) {
            return modifiableDnsServers;
        }

        try {
            InetAddress addr = InetAddress.getByName("1.1.1.1");
            modifiableDnsServers.add(0, addr);
        } catch (UnknownHostException e) {}
        return modifiableDnsServers;
    }

    private void notifyDnsWatcher(DNSList dnsServers) throws Exception {
        listener.onChanged(dnsServers);
    }

    private DNSList toDnsList(List<InetAddress> newDNSList) {
        DNSList dnsList = new DNSList();
        for(InetAddress addr : newDNSList) {
            try {
                dnsList.add(addr.getHostAddress());
            } catch (Exception e) {
                Log.e(LOGTAG, "failed to add DNS address: " + addr.getHostAddress(), e);
            }
        }
        return dnsList;
    }

    private final ConnectivityManager.NetworkCallback networkCallback = new ConnectivityManager.NetworkCallback() {

        @Override
        public void onAvailable(@NonNull Network network) {
            super.onAvailable(network);
            // The request follows one network at a time and reports no loss on a
            // handover. A clear the previous network scheduled must not run
            // against this one: its own first report comes next and starts a
            // full delay if it carries no hostname either.
            cancelPrivateDnsClear();
        }

        @Override
        public void onLost(@NonNull Network network) {
            super.onLost(network);
            // No network is left to confirm the hostname is gone, so it stays.
            cancelPrivateDnsClear();
        }

        @Override
        public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities networkCapabilities) {
            super.onCapabilitiesChanged(network, networkCapabilities);
        }

        @Override
        public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
            Log.d(LOGTAG, "onLinkPropertiesChanged: "+linkProperties.getDnsServers());
            onNewDNSList(linkProperties);
            onNewPrivateDnsServerName(linkProperties);
        }
    };
}
