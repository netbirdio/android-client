package io.netbird.client.tool;


import android.annotation.SuppressLint;
import android.content.pm.PackageManager;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.OsConstants;
import android.util.Log;

import java.util.LinkedList;

import io.netbird.gomobile.android.TunAdapter;
import io.netbird.client.tool.wg.BackendException;
import io.netbird.client.tool.wg.InetNetwork;

class IFace implements TunAdapter {

    private static final String LOGTAG = "IFace";
    private final VPNService vpnService;

    public IFace(VPNService vpnService) {
        this.vpnService = vpnService;
    }

    @Override
    public long configureInterface(String address, String addressV6, long mtu, String dns, String searchDomainsString, String routesString) throws Exception {
        String[] searchDomains = toSearchDomains(searchDomainsString);
        LinkedList<Route> routes = toRoutes(routesString);

        InetNetwork addr = InetNetwork.parse(address);
        InetNetwork addrV6 = null;
        if (addressV6 != null && !addressV6.isEmpty()) {
            addrV6 = InetNetwork.parse(addressV6);
        }
        long fd = -1;
        boolean tunnelResolver = addsTunnelResolver(dns);

        try {
            fd = createTun(addr.getAddress().getHostAddress(), addr.getMask(), addrV6, (int) mtu,
                    tunnelResolver ? dns : null, searchDomains, routes);
        } catch (Exception e) {
            Log.e(LOGTAG, "failed to create tunnel", e);
        }

        // only set the currently used TUN parameters if createTun didn't throw exceptions
        if (fd != -1) {
            this.vpnService.setCurrentTUNParameters(new TUNParameters(address, addressV6, mtu, dns, searchDomainsString, routesString, tunnelResolver));
        }

        return fd;
    }

    @Override
    public boolean protectSocket(int fd) {
        vpnService.protect(fd);
        // Ignore the error to allow the app to connect to a Management server before the VPN service
        // is up and running. This is just a workaround and should be removed in the future.
        return true;
    }

    private int createTun(String ip, int prefixLength, InetNetwork addrV6, int mtu, String tunnelResolver, String[] searchDomains, LinkedList<Route> routes) throws Exception {
        VpnService.Builder builder = vpnService.getBuilder();
        builder.addAddress(ip, prefixLength);
        if (addrV6 != null) {
            builder.addAddress(addrV6.getAddress().getHostAddress(), addrV6.getMask());
            Log.d(LOGTAG, "add IPv6 address: " + addrV6.getAddress().getHostAddress() + "/" + addrV6.getMask());
        }
        builder.allowFamily(OsConstants.AF_INET);
        builder.allowFamily(OsConstants.AF_INET6);
        builder.setMtu(mtu);
        if (tunnelResolver != null) {
            builder.addDnsServer(tunnelResolver);
        }
        for (String sd : searchDomains) {
            builder.addSearchDomain(sd);
            Log.d(LOGTAG,"add search domain: "+ sd);
        }

        if (addrV6 == null && hasIPv4DefaultRoute(routes)) {
            routes.add(new Route("::/0"));
        }

        for (Route r : routes) {
            builder.addRoute(r.addr, r.prefixLength);
            Log.d(LOGTAG, "add route: "+r.addr+"/"+r.prefixLength);
        }

        applyAppFilter(builder);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            vpnService.setUnderlyingNetworks(null);
        }

        builder.setBlocking(true);
        // Another VPN app can reclaim the slot after the UI prepared us, and
        // establish() returns null for a non-owner, so take it back first.
        if (VpnService.prepare(vpnService) != null) {
            throw new BackendException(BackendException.Reason.VPN_NOT_AUTHORIZED);
        }

        try (final ParcelFileDescriptor tun = builder.establish()) {
            if (tun == null) {
                throw new BackendException(BackendException.Reason.TUN_CREATION_ERROR);
            }
            return tun.detachFd();
        }
    }

    /**
     * Decides whether the tunnel gets the resolver: not when Private DNS is
     * pinned to a hostname, in which case the OS could not reach it.
     */
    private boolean addsTunnelResolver(String dns) {
        if (dns == null || dns.isEmpty()) {
            return false;
        }

        // The engine's watcher follows the physical network, which the active
        // network stops being once the tunnel is up, and keeps the last hostname
        // through a handover.
        String privateDnsHost = vpnService.privateDnsServerName();

        // Only a Private DNS hostname keeps the resolver out. With one set
        // the OS talks TLS to that host exclusively, so a plain resolver in
        // the tunnel would only make every lookup fail. Automatic mode
        // falls back to plain DNS when a resolver has no TLS, and Off never
        // asks, so in both the tunnel resolver works.
        if (DNSWatch.shouldAddTunnelResolver(dns, privateDnsHost)) {
            Log.d(LOGTAG, "no private dns hostname is set, adding the tunnel resolver " + dns);
            return true;
        }
        Log.d(LOGTAG, "private dns hostname " + privateDnsHost
                + " is set, leaving the tunnel resolver out");
        return false;
    }

    /**
     * Narrows the tunnel to the apps the user picked.
     *
     * The selection is read here rather than passed in because the tunnel is
     * also rebuilt from VPNService without going through the Go engine, and both
     * paths must see the same stored answer. It belongs to the active profile,
     * so switching profile switches which applications the tunnel carries —
     * unless an administrator has decided it, in which case the policy's
     * selection is the one that reaches the interface.
     */
    private void applyAppFilter(VpnService.Builder builder) {
        PackageManager packageManager = vpnService.getPackageManager();
        SplitTunnelConfig.Resolution resolution = effectiveSplitTunnel()
                .resolve(vpnService.getPackageName(), packageName -> {
                    try {
                        packageManager.getApplicationInfo(packageName, 0);
                        return true;
                    } catch (PackageManager.NameNotFoundException e) {
                        return false;
                    }
                });

        boolean allow = resolution.getFilter() == SplitTunnelConfig.Filter.ALLOW;
        for (String packageName : resolution.getPackages()) {
            try {
                if (allow) {
                    builder.addAllowedApplication(packageName);
                } else {
                    builder.addDisallowedApplication(packageName);
                }
            } catch (PackageManager.NameNotFoundException ignored) {
                // Uninstalled since it was picked. Dropping the whole tunnel over a
                // stale entry would be worse than ignoring it.
            }
        }

        Log.d(LOGTAG, "app filter: " + (allow ? "allow " : "disallow ")
                + resolution.getPackages().size() + " package(s)");
    }

    /**
     * The selection a policy imposes, or the user's own when it imposes none.
     *
     * Read on every tunnel build rather than cached: the tunnel is rebuilt when
     * the policy changes, and that rebuild is the moment the new list has to take
     * effect.
     */
    private SplitTunnelConfig effectiveSplitTunnel() {
        SplitTunnelConfig managed = MDMBridge.managedSplitTunnel(vpnService);
        if (managed != null) {
            Log.d(LOGTAG, "app filter is managed by the MDM policy");
            return managed;
        }
        return new SplitTunnelStore(vpnService).load();
    }

    @SuppressLint("DefaultLocale")
    @Override
    public void updateAddr(String s) throws Exception {
    }

    private String[] toSearchDomains(String searchDomains) {
        LinkedList<String> list = new LinkedList<>();
        if(searchDomains == null) {
            return new String[0];
        }
        if(searchDomains.isEmpty()) {
            return new String[0];
        }
        return searchDomains.split(";");
    }

    // Blackhole IPv6 when the tunnel has an IPv4 default route but no IPv6
    // address on the interface, to prevent IPv6 leaks around the tunnel.
    private boolean hasIPv4DefaultRoute(LinkedList<Route> routes) {
        for (Route r : routes) {
            if ("0.0.0.0".equals(r.addr) && r.prefixLength == 0) {
                return true;
            }
        }
        return false;
    }

    private LinkedList<Route> toRoutes(String routesString) {
        LinkedList<Route> routesList = new LinkedList<>();
        if(routesString == null) {
            return routesList;
        }
        if(routesString.isEmpty()) {
            return routesList;
        }
        String[] routes = routesString.split(";");
        for(String route : routes) {
            try {
                Route r = new Route(route);
                routesList.add(r);
            } catch (Exception e) {
                Log.e(LOGTAG, "invalid route: "+ route);
            }
        }
        return routesList;
    }
}
