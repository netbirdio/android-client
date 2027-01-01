package io.netbird.client.ui.autoconnect;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationManagerCompat;
import androidx.fragment.app.Fragment;
import androidx.navigation.NavController;
import androidx.navigation.fragment.NavHostFragment;

import com.google.android.material.switchmaterial.SwitchMaterial;

import java.util.function.Consumer;

import io.netbird.client.R;
import io.netbird.client.databinding.FragmentAutoConnectBinding;
import io.netbird.client.tool.autoconnect.AutoConnectArmer;
import io.netbird.client.tool.autoconnect.AutoConnectPreferences;
import io.netbird.client.tool.autoconnect.AutoConnectStatus;
import io.netbird.client.ui.PermissionRequestState;

/**
 * Auto-connect hub screen: toggles for Wi-Fi, mobile data, Ethernet and disconnect-on-no-network, plus banners for the battery-optimization and notification permissions.
 */
public class AutoConnectFragment extends Fragment {

    private FragmentAutoConnectBinding binding;
    private AutoConnectPreferences preferences;
    // Notification state (0 off, 1 on) at the last check; null until the first, so opening the
    // screen never resyncs by itself. Catches a change made in system settings while away.
    private Integer lastNotificationState = null;
    private final AutoConnectStatus.Listener statusListener = () -> {
        if (binding != null) {
            binding.getRoot().post(this::updateStatus);
        }
    };

    private final ActivityResultLauncher<String> requestNotificationPermission =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                updateNotificationPermissionBanner();
                lastNotificationState = notificationState();
                if (granted) {
                    // Any notification VPNService tried to post while this
                    // permission was missing was silently suppressed, not
                    // queued — re-arming re-posts it now that we actually can
                    // show it, instead of waiting for the next network event.
                    AutoConnectArmer.resync(requireContext());
                }
            });

    /**
     * Inflates the layout.
     *
     * @return the root view
     */
    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        binding = FragmentAutoConnectBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    /**
     * Binds the toggles to {@link AutoConnectPreferences} and wires the banner buttons.
     *
     * @param view the inflated root view
     * @param savedInstanceState previously saved state, if any
     */
    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        preferences = new AutoConnectPreferences(requireContext());
        NavController navController = NavHostFragment.findNavController(this);

        binding.layoutConnectOnWifi.setOnClickListener(v ->
                navController.navigate(R.id.nav_auto_connect_wifi));
        binding.switchConnectOnWifi.setChecked(preferences.isWifiTriggerEnabled());
        binding.switchConnectOnWifi.setOnCheckedChangeListener((buttonView, isChecked) -> {
            preferences.setWifiTriggerEnabled(isChecked);
            AutoConnectArmer.sync(requireContext());
            updatePermissionBanners();
        });

        configureRow(binding.layoutConnectOnMobileData, binding.switchConnectOnMobileData,
                preferences.isMobileTriggerEnabled(), preferences::setMobileTriggerEnabled);
        configureRow(binding.layoutConnectOnEthernet, binding.switchConnectOnEthernet,
                preferences.isEthernetTriggerEnabled(), preferences::setEthernetTriggerEnabled);
        configureRow(binding.layoutDisconnectOnNoNetwork, binding.switchDisconnectOnNoNetwork,
                preferences.isDisconnectOnNoNetworkEnabled(), preferences::setDisconnectOnNoNetworkEnabled);

        binding.btnAutoConnectResume.setOnClickListener(v -> AutoConnectArmer.resume(requireContext()));

        binding.btnBannerIgnoreBatteryOptimizations.setOnClickListener(v -> {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + requireContext().getPackageName()));
            startActivity(intent);
        });

        binding.btnBannerEnableNotifications.setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && !PermissionRequestState.isPermanentlyDenied(this, Manifest.permission.POST_NOTIFICATIONS)) {
                PermissionRequestState.markRequested(requireContext(), Manifest.permission.POST_NOTIFICATIONS);
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS);
            } else {
                // Pre-13 there's no runtime permission to request at all, and
                // on 13+ a permanent denial means the system dialog won't
                // appear again — either way, Settings is the only fix left.
                Intent intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                intent.putExtra(Settings.EXTRA_APP_PACKAGE, requireContext().getPackageName());
                startActivity(intent);
            }
        });
    }

    /**
     * Refreshes the Wi-Fi switch and permission banners, which may have changed while away.
     */
    @Override
    public void onResume() {
        super.onResume();
        // The Wi-Fi master switch can also change from the trusted-network
        // sub-screen's own back navigation state, so refresh on return.
        if (binding != null && preferences != null) {
            binding.switchConnectOnWifi.setChecked(preferences.isWifiTriggerEnabled());
            updatePermissionBanners();
            AutoConnectStatus.addListener(statusListener);
            int state = notificationState();
            boolean changed = AutoConnectArmer.stateChanged(lastNotificationState, state);
            lastNotificationState = state;
            if (changed) {
                // Same as the runtime-permission callback: re-posts a consent notification that
                // was suppressed while notifications were off.
                AutoConnectArmer.resync(requireContext());
            }
        }
    }

    /**
     * Stops listening for status changes while the screen is not showing.
     */
    @Override
    public void onPause() {
        super.onPause();
        AutoConnectStatus.removeListener(statusListener);
    }

    /**
     * Shows "Disabled by your organization" (triggers locked, no Resume) under an MDM policy, Off
     * when no trigger is armed, Paused (with Resume) while a manual override holds auto-connect
     * off, otherwise Active.
     */
    private void updateStatus() {
        if (binding == null || preferences == null) {
            return;
        }
        boolean disabled = preferences.isDisabledByPolicy();
        boolean armed = preferences.isAnyTriggerArmed();
        boolean paused = armed && AutoConnectStatus.isPaused();
        binding.autoConnectStateText.setText(disabled ? R.string.auto_connect_state_disabled_by_org
                : !armed ? R.string.auto_connect_state_off
                : paused ? R.string.auto_connect_state_paused : R.string.auto_connect_status_active);
        binding.btnAutoConnectResume.setVisibility(paused ? View.VISIBLE : View.GONE);
        lockTriggers(!disabled);
    }

    /**
     * Enables or disables (dimmed, not hidden) the four trigger rows and their switches; a
     * disabled row ignores taps, so the click listeners stay in place for when the policy is lifted.
     *
     * @param enabled false while the organization has disabled auto-connect
     */
    private void lockTriggers(boolean enabled) {
        View[] rows = {binding.layoutConnectOnWifi, binding.layoutConnectOnMobileData,
                binding.layoutConnectOnEthernet, binding.layoutDisconnectOnNoNetwork};
        View[] switches = {binding.switchConnectOnWifi, binding.switchConnectOnMobileData,
                binding.switchConnectOnEthernet, binding.switchDisconnectOnNoNetwork};
        for (View v : rows) {
            v.setEnabled(enabled);
            v.setAlpha(enabled ? 1f : 0.5f);
        }
        for (View v : switches) {
            v.setEnabled(enabled);
        }
    }

    /** @return 1 if notifications are enabled for the app, otherwise 0 */
    private int notificationState() {
        return NotificationManagerCompat.from(requireContext()).areNotificationsEnabled() ? 1 : 0;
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
     * Refreshes both the battery-optimization and notification banners.
     */
    private void updatePermissionBanners() {
        updateBatteryOptimizationBanner();
        updateNotificationPermissionBanner();
        updateStatus();
    }

    /**
     * Only shown once auto-connect actually has something to keep alive for
     * (at least one trigger armed) — battery exemption is irrelevant, and
     * shouldn't be asked for, before then.
     */
    private void updateBatteryOptimizationBanner() {
        PowerManager powerManager = (PowerManager) requireContext().getSystemService(Context.POWER_SERVICE);
        boolean unrestricted = powerManager != null
                && powerManager.isIgnoringBatteryOptimizations(requireContext().getPackageName());
        boolean shouldShow = preferences.isAnyTriggerArmed() && !unrestricted;
        binding.batteryOptimizationBanner.setVisibility(shouldShow ? View.VISIBLE : View.GONE);
    }

    /**
     * Without this, the MONITORING foreground-service notification (and the
     * ordinary connected/disconnected one) silently fails to display at all
     * — the service still runs, the user just never sees it.
     */
    private void updateNotificationPermissionBanner() {
        boolean enabled = NotificationManagerCompat.from(requireContext()).areNotificationsEnabled();
        boolean shouldShow = preferences.isAnyTriggerArmed() && !enabled;
        binding.notificationPermissionBanner.setVisibility(shouldShow ? View.VISIBLE : View.GONE);
    }

    /**
     * Wires a row whose switch is visual only (clickable="false" in the
     * layout) — the whole row is the touch target, matching the rest of the
     * hub's rows, and the switch is updated programmatically to reflect it.
     */
    private void configureRow(LinearLayout row, SwitchMaterial switchView, boolean initiallyChecked,
                               Consumer<Boolean> onChanged) {
        switchView.setChecked(initiallyChecked);
        row.setOnClickListener(v -> {
            boolean newValue = !switchView.isChecked();
            switchView.setChecked(newValue);
            onChanged.accept(newValue);
            AutoConnectArmer.sync(requireContext());
            updatePermissionBanners();
        });
    }
}
