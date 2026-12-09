package io.netbird.client.ui.settings;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.navigation.NavController;
import androidx.navigation.fragment.NavHostFragment;

import io.netbird.client.R;
import io.netbird.client.databinding.FragmentSettingsBinding;
import io.netbird.client.tool.MDMBridge;
import io.netbird.client.tool.MDMRestrictions;
import io.netbird.client.tool.Profile;
import io.netbird.client.tool.ProfileManagerWrapper;
import io.netbird.client.tool.autoconnect.AutoConnectPreferences;
import io.netbird.client.ui.DialogFragments;
import io.netbird.client.ui.MDMLock;
import io.netbird.client.ui.profile.ProfileEditorDialog;

/**
 * Settings hub listing rows for profiles, server, advanced options, split tunneling, auto-connect, language, troubleshooting and about, with MDM policy applied to the rows it restricts.
 */
public class SettingsFragment extends Fragment {

    private static final String LOGTAG = "NBSettingsFragment";
    private static final String DOCS_URL = "https://docs.netbird.io";

    private FragmentSettingsBinding binding;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        binding = FragmentSettingsBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    /**
     * Wires the settings rows to their destinations, including the auto-connect screen and language picker.
     *
     * @param view the inflated root view
     * @param savedInstanceState previously saved state, if any
     */
    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        NavController navController = NavHostFragment.findNavController(this);

        binding.rowProfiles.setOnClickListener(v ->
                navController.navigate(R.id.nav_profiles));

        // The management server belongs to a profile, so edit the active one
        // rather than keeping a second, differently-shaped screen for it.
        binding.rowChangeServer.setOnClickListener(v -> showActiveProfileEditor());

        binding.rowAdvanced.setOnClickListener(v ->
                navController.navigate(R.id.nav_advanced));

        binding.rowSplitTunneling.setOnClickListener(v ->
                navController.navigate(R.id.nav_split_tunneling));

        binding.rowAutoConnect.setOnClickListener(v ->
                navController.navigate(R.id.nav_auto_connect));

        binding.rowLanguage.setOnClickListener(v -> DialogFragments.showNow(
                this, getChildFragmentManager(), new LanguagePickerSheet(), "language_picker"));

        binding.rowTroubleshoot.setOnClickListener(v ->
                navController.navigate(R.id.nav_troubleshoot));

        binding.rowAbout.setOnClickListener(v ->
                navController.navigate(R.id.nav_about));

        binding.rowDocumentation.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(DOCS_URL));
            try {
                startActivity(intent);
            } catch (ActivityNotFoundException e) {
                Log.w(LOGTAG, "No browser available to open documentation URL", e);
                Toast.makeText(requireContext(),
                        getString(R.string.settings_no_browser, DOCS_URL),
                        Toast.LENGTH_LONG).show();
            }
        });

        setVersionText();

        // After the listeners above: locking a row takes its listener away.
        applyMDMPolicy();
    }

    /**
     * What an administrator has taken off this screen.
     *
     * Profiles and the advanced section go away entirely — an organisation that
     * pins one configuration has no use for a screen offering others. The server
     * row stays: it is where the user sees which server they are on, so it is
     * locked rather than hidden.
     */
    private void applyMDMPolicy() {
        MDMRestrictions restrictions = MDMBridge.restrictions(requireContext());

        if (restrictions.features.disableProfiles) {
            MDMLock.hide(binding.rowProfiles);
        }
        if (restrictions.mdm.hidesAdvancedView()) {
            MDMLock.hide(binding.rowAdvanced);
        }
        if (restrictions.mdm.managesManagementURL() || restrictions.features.disableUpdateSettings) {
            MDMLock.lock(binding.rowChangeServer);
        }
    }

    /**
     * Refreshes the profile name, language label and auto-connect status.
     */
    @Override
    public void onResume() {
        super.onResume();
        updateActiveProfileName();
        binding.currentLanguageName.setText(LanguagePickerSheet.currentLanguageLabel(requireContext()));
        updateAutoConnectStatus();
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        binding = null;
    }

    private void updateActiveProfileName() {
        if (binding == null) return;
        try {
            ProfileManagerWrapper profileManager = new ProfileManagerWrapper(requireContext());
            Profile activeProfile = profileManager.getActiveProfile();
            binding.activeProfileName.setText(activeProfile != null ? activeProfile.getName() : "");
        } catch (Exception e) {
            Log.e(LOGTAG, "Failed to read active profile", e);
            binding.activeProfileName.setText("");
        }
    }

    /**
     * Shows "active" when any auto-connect trigger is enabled, otherwise "inactive".
     */
    private void updateAutoConnectStatus() {
        if (binding == null) return;
        boolean armed = new AutoConnectPreferences(requireContext()).isAnyTriggerArmed();
        binding.autoConnectStatus.setText(armed
                ? R.string.auto_connect_status_active
                : R.string.auto_connect_status_inactive);
    }

    private void showActiveProfileEditor() {
        ProfileManagerWrapper profileManager = new ProfileManagerWrapper(requireContext());
        Profile active;
        try {
            active = profileManager.getActiveProfile();
        } catch (Exception e) {
            Log.e(LOGTAG, "Failed to read active profile", e);
            Toast.makeText(requireContext(), e.getMessage(), Toast.LENGTH_SHORT).show();
            return;
        }

        ProfileEditorDialog.showEdit(requireContext(), profileManager, active,
                saved -> updateActiveProfileName());
    }

    private void setVersionText() {
        if (binding == null) return;
        try {
            String packageName = requireContext().getPackageName();
            String versionName = requireContext().getPackageManager()
                    .getPackageInfo(packageName, 0).versionName;
            binding.versionText.setText(getString(R.string.about_version) + versionName);
        } catch (Exception e) {
            binding.versionText.setText("");
        }
    }
}
