package io.netbird.client.ui.autoconnect;

import android.Manifest;
import android.os.Build;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;

import java.util.List;

import io.netbird.client.R;
import io.netbird.client.databinding.FragmentAutoConnectWifiBinding;
import io.netbird.client.tool.autoconnect.AutoConnectArmer;
import io.netbird.client.tool.autoconnect.AutoConnectPreferences;
import io.netbird.client.tool.autoconnect.TrustedNetwork;
import io.netbird.client.tool.autoconnect.WifiInfoProvider;
import io.netbird.client.ui.PermissionRequestState;

/**
 * Manages the trusted (exempt) Wi-Fi network list and the location permissions needed to identify the current network.
 */
public class AutoConnectWiFiFragment extends Fragment {

    private FragmentAutoConnectWifiBinding binding;
    private AutoConnectPreferences preferences;
    private TrustedNetworkAdapter adapter;
    // Location permission state at the last check (0 none, 1 foreground, 2 background-capable);
    // null until the first check, so opening the screen never syncs by itself.
    private Integer lastLocationState = null;

    private final ActivityResultLauncher<String[]> requestLocationPermissions =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), grantResults -> {
                updateLocationPermissionBanner();
                lastLocationState = locationState();
                AutoConnectArmer.resync(requireContext());
            });

    private final ActivityResultLauncher<String> requestBackgroundLocationPermission =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                updateLocationPermissionBanner();
                lastLocationState = locationState();
                AutoConnectArmer.resync(requireContext());
            });

    /**
     * Inflates the layout.
     *
     * @return the root view
     */
    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        binding = FragmentAutoConnectWifiBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    /**
     * Sets up the list and add button, and saves networks returned by {@link AddTrustedNetworkSheet}.
     *
     * @param view the inflated root view
     * @param savedInstanceState previously saved state, if any
     */
    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        preferences = new AutoConnectPreferences(requireContext());
        adapter = new TrustedNetworkAdapter(preferences.getTrustedNetworks(), this::onRemoveNetwork);
        binding.recyclerTrustedNetworks.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.recyclerTrustedNetworks.setAdapter(adapter);
        refreshList();

        binding.btnAddTrustedNetwork.setOnClickListener(v ->
                new AddTrustedNetworkSheet().show(getChildFragmentManager(), "add_trusted_network"));
        applyPolicyLock();

        getChildFragmentManager().setFragmentResultListener(
                AddTrustedNetworkSheet.RESULT_KEY, this, (requestKey, bundle) -> {
                    TrustedNetwork network = new TrustedNetwork(
                            bundle.getString(AddTrustedNetworkSheet.ARG_SSID),
                            bundle.getString(AddTrustedNetworkSheet.ARG_BSSID));
                    preferences.addTrustedNetwork(network);
                    refreshList();
                    AutoConnectArmer.sync(requireContext());
                });
    }

    /**
     * Reloads the list and the location banner, since permissions may have changed in Settings.
     * If the location permission state changed since the last check, re-syncs monitoring so
     * trusted networks are re-evaluated with the new access; it does nothing when unchanged.
     */
    @Override
    public void onResume() {
        super.onResume();
        if (preferences != null) {
            applyPolicyLock();
            refreshList();
            updateLocationPermissionBanner();
            int state = locationState();
            boolean changed = lastLocationState != null && lastLocationState != state;
            lastLocationState = state;
            if (changed) {
                AutoConnectArmer.resync(requireContext());
            }
        }
    }

    /**
     * @return 0 without location access, 1 with foreground access, 2 when also usable from the background
     */
    private int locationState() {
        if (!WifiInfoProvider.hasPermission(requireContext())) {
            return 0;
        }
        return WifiInfoProvider.hasBackgroundCapablePermission(requireContext()) ? 2 : 1;
    }

    /**
     * Releases the view binding.
     */
    @Override
    public void onDestroyView() {
        super.onDestroyView();
        binding = null;
    }

    /**
     * Two-step flow: first ACCESS_FINE_LOCATION (a normal one-shot grant),
     * then — only once that's granted, and only on Android 10+ where the
     * distinction exists — ACCESS_BACKGROUND_LOCATION, which Android
     * requires as a separate, later request and which is what actually
     * shows "Allow all the time" as an option. Auto-connect evaluates
     * trusted networks from VPNService in the background, so foreground-only
     * ("while using the app") access gets revoked exactly when it's needed.
     */
    private void updateLocationPermissionBanner() {
        if (!WifiInfoProvider.hasPermission(requireContext())) {
            showLocationBanner(R.string.auto_connect_location_permission_warning,
                    R.string.auto_connect_grant_location_permission,
                    () -> PermissionRequestState.performGrantAction(this, Manifest.permission.ACCESS_FINE_LOCATION,
                            () -> requestLocationPermissions.launch(new String[]{
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION})));
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                && !WifiInfoProvider.hasBackgroundCapablePermission(requireContext())) {
            showLocationBanner(R.string.auto_connect_background_location_warning,
                    R.string.auto_connect_allow_always,
                    () -> PermissionRequestState.performGrantAction(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION,
                            () -> requestBackgroundLocationPermission.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)));
        } else {
            binding.locationPermissionBanner.setVisibility(View.GONE);
        }
    }

    /**
     * @param textRes warning text resource
     * @param buttonRes grant button label resource
     * @param onGrantClicked action run when the button is tapped
     */
    private void showLocationBanner(int textRes, int buttonRes, Runnable onGrantClicked) {
        binding.locationPermissionBanner.setVisibility(View.VISIBLE);
        binding.locationPermissionBannerText.setText(textRes);
        binding.btnBannerGrantLocation.setText(buttonRes);
        binding.btnBannerGrantLocation.setOnClickListener(v -> onGrantClicked.run());
    }

    /**
     * Deletes the network, refreshes the list and re-syncs monitoring.
     *
     * @param network the entry to remove
     */
    private void onRemoveNetwork(TrustedNetwork network) {
        if (preferences.isDisabledByPolicy()) {
            return;
        }
        preferences.removeTrustedNetwork(network);
        refreshList();
        AutoConnectArmer.sync(requireContext());
    }

    /**
     * While the organization has disabled auto-connect the list stays visible but can't be edited:
     * the add button is disabled and the rows are dimmed (removal is refused in {@link #onRemoveNetwork}).
     */
    private void applyPolicyLock() {
        boolean enabled = !preferences.isDisabledByPolicy();
        binding.btnAddTrustedNetwork.setEnabled(enabled);
        binding.recyclerTrustedNetworks.setAlpha(enabled ? 1f : 0.5f);
    }

    /**
     * Reloads the stored networks into the adapter and toggles the empty-state view.
     */
    private void refreshList() {
        List<TrustedNetwork> networks = preferences.getTrustedNetworks();
        adapter.submitList(networks);
        binding.emptyTrustedNetworks.setVisibility(networks.isEmpty() ? View.VISIBLE : View.GONE);
        binding.recyclerTrustedNetworks.setVisibility(networks.isEmpty() ? View.GONE : View.VISIBLE);
    }
}
