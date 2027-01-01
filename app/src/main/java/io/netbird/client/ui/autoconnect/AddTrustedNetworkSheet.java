package io.netbird.client.ui.autoconnect;

import android.Manifest;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;

import java.util.regex.Pattern;

import io.netbird.client.R;
import io.netbird.client.databinding.SheetAddTrustedNetworkBinding;
import io.netbird.client.tool.autoconnect.TrustedNetwork;
import io.netbird.client.tool.autoconnect.WifiInfoProvider;
import io.netbird.client.ui.PermissionRequestState;

/**
 * Bottom sheet for entering a trusted Wi-Fi network by SSID and/or BSSID, optionally filled from the current connection. Delivers the result to the parent fragment manager under {@link #RESULT_KEY}.
 */
public class AddTrustedNetworkSheet extends BottomSheetDialogFragment {
    public static final String RESULT_KEY = "trusted_network_added";
    public static final String ARG_SSID = "ssid";
    public static final String ARG_BSSID = "bssid";

    private static final Pattern BSSID_PATTERN =
            Pattern.compile("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$");

    private SheetAddTrustedNetworkBinding binding;

    private final ActivityResultLauncher<String[]> requestLocationPermission =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), grantResults -> updateCurrentNetworkButton());

    /**
     * Inflates the layout.
     *
     * @return the root view
     */
    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        binding = SheetAddTrustedNetworkBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    /**
     * Wires the use-current-network, location-permission, cancel and save buttons.
     *
     * @param view the inflated root view
     * @param savedInstanceState previously saved state, if any
     */
    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        updateCurrentNetworkButton();
        binding.btnUseCurrentNetwork.setOnClickListener(v -> useCurrentNetwork());
        binding.btnGrantLocationPermission.setOnClickListener(v ->
                PermissionRequestState.performGrantAction(this, Manifest.permission.ACCESS_FINE_LOCATION,
                        () -> requestLocationPermission.launch(new String[]{
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION})));

        binding.btnCancel.setOnClickListener(v -> dismiss());
        binding.btnSave.setOnClickListener(v -> onSave());
    }

    /**
     * Refreshes the permission buttons, since location may have been granted in Settings while the sheet was open.
     */
    @Override
    public void onResume() {
        super.onResume();
        if (binding != null) {
            updateCurrentNetworkButton();
        }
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
     * Shows "use current network" when location permission is granted, otherwise the grant-permission button.
     */
    private void updateCurrentNetworkButton() {
        boolean hasPermission = WifiInfoProvider.hasPermission(requireContext());
        binding.btnUseCurrentNetwork.setVisibility(hasPermission ? View.VISIBLE : View.GONE);
        binding.btnGrantLocationPermission.setVisibility(hasPermission ? View.GONE : View.VISIBLE);
    }

    /**
     * Replaces both the SSID and BSSID fields from the connected Wi-Fi (clearing a field the network
     * does not report, so a stale BSSID cannot override the new SSID), or shows a toast when none can be read.
     */
    private void useCurrentNetwork() {
        WifiInfoProvider.WifiSnapshot snapshot = new WifiInfoProvider(requireContext()).currentWifi();
        if (snapshot == null) {
            Toast.makeText(requireContext(), R.string.auto_connect_wifi_not_connected, Toast.LENGTH_SHORT).show();
            return;
        }
        binding.editSsid.setText(snapshot.ssid != null ? snapshot.ssid : "");
        binding.editBssid.setText(snapshot.bssid != null ? snapshot.bssid : "");
    }

    /**
     * Validates input (at least one field; SSID at most 32 UTF-8 bytes; BSSID in aa:bb:cc:dd:ee:ff form), then posts the result and dismisses. Invalid input sets a field error and keeps the sheet open.
     */
    private void onSave() {
        // The SSID is kept exactly as typed: it may legitimately have leading or
        // trailing spaces, and the live SSID it is compared with is not trimmed.
        String ssid = binding.editSsid.getText().toString();
        String bssid = binding.editBssid.getText().toString().trim();
        boolean ssidBlank = ssid.trim().isEmpty();

        if (ssidBlank && bssid.isEmpty()) {
            binding.editSsid.setError(getString(R.string.auto_connect_error_empty_entry));
            return;
        }
        if (!ssidBlank && !TrustedNetwork.isValidSsidLength(ssid)) {
            binding.editSsid.setError(getString(R.string.auto_connect_error_invalid_ssid));
            return;
        }
        if (!bssid.isEmpty() && !BSSID_PATTERN.matcher(bssid).matches()) {
            binding.editBssid.setError(getString(R.string.auto_connect_error_invalid_bssid));
            return;
        }

        Bundle result = new Bundle();
        result.putString(ARG_SSID, ssidBlank ? null : ssid);
        result.putString(ARG_BSSID, bssid.isEmpty() ? null : bssid);
        getParentFragmentManager().setFragmentResult(RESULT_KEY, result);
        dismiss();
    }
}
