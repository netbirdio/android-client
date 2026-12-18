package io.netbird.client.ui.home;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;
import android.widget.ImageButton;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.google.android.material.switchmaterial.SwitchMaterial;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntSupplier;

import io.netbird.client.MainActivity;
import io.netbird.client.PlatformUtils;
import io.netbird.client.R;
import io.netbird.client.ServiceAccessor;
import io.netbird.client.StateListener;
import io.netbird.client.StateListenerRegistry;
import io.netbird.client.databinding.FragmentHomeBinding;
import io.netbird.client.tool.CoalescingWorker;
import io.netbird.client.tool.Profile;
import io.netbird.client.tool.ProfileManagerWrapper;
import io.netbird.client.tool.RouteChangeListener;
import io.netbird.client.tool.files.FileDropManager;
import io.netbird.client.ui.DialogFragments;
import io.netbird.gomobile.android.NetworkArray;

public class HomeFragment extends Fragment implements StateListener, RouteChangeListener, ProfilePickerSheet.OnProfileSwitchedListener {

    private static final String LOGTAG = "HomeFragment";

    private FragmentHomeBinding binding;
    // Set only while the addresses are floating; see toggleInfoRows.
    private PopupWindow addressPopup;
    private volatile ServiceAccessor serviceAccessor;
    private StateListenerRegistry stateListenerRegistry;

    private TextView textHostname;
    private TextView textNetworkAddress;
    private TextView textIpAddress;
    private TextView textConnStatus;

    private SwitchMaterial buttonConnect;
    private volatile boolean isConnected;
    // getNetworks() and sessionExpiresAt() are JNI calls into Go; they must not run
    // on the Go callback thread that delivers the state events, nor on the main thread.
    private final CoalescingWorker engineQueries = new CoalescingWorker("nb-home-engine", this::refreshExitNodeRow);

    /**
     * Pulses the toggle while it is disabled, matching the desktop client. Held so it can
     * be cancelled: an infinite animator outlives the view it animates.
     */
    private ObjectAnimator disabledPulse;

    private enum EngineState { CONNECTING, CONNECTED, DISCONNECTING, DISCONNECTED, NO_NETWORK }

    private static final long PENDING_ACTION_TIMEOUT_MS = 7_000;

    // Desktop pulses the disabled toggle between full and half opacity on a two-second
    // cycle. REVERSE plays the fade out and back, so one leg is half that cycle.
    private static final float DISABLED_ALPHA = 0.5f;
    private static final long DISABLED_PULSE_LEG_MS = 1_000;

    // The desktop switch's FORCE_TOGGLE_DELAY_MS equivalent: a transition that
    // has been running at least this long re-enables the toggle, and a tap then
    // force-cancels it (disconnect) instead of leaving the user stuck watching
    // an endless "Connecting…". Shorter than the desktop's 7s on purpose: on
    // mobile a stuck connect is common (flaky network, abandoned SSO tab), so
    // the way out has to open quickly.
    private static final long FORCE_CANCEL_DELAY_MS = 2_000;

    // Action latch, mirroring the desktop MainConnectionStatusSwitch: while a tap
    // is in flight, engine reports that contradict its target (e.g. the transient
    // Connecting emitted during teardown before the engine-side Disconnecting
    // latch is set) don't repaint the toggle, so it can't flicker.
    private volatile EngineState lastEngineState = EngineState.DISCONNECTED;
    private volatile EngineState pendingTarget;
    private final Runnable pendingTimeout = this::expirePendingAction;
    // The manager notifies from its own executor; runOnUi brings it back.
    private final FileDropManager.TransfersListener fileDropListener =
            transfers -> runOnUi(() -> updateFileDropOfferRow(transfers));

    // Force-cancel window, armed while a transition is painted (see the desktop
    // switch's canForceCancel). While the window is closed the toggle is disabled;
    // once it opens the toggle re-enables so the transition can be aborted.
    private boolean canForceCancel;
    private boolean forceCancelArmed;
    private final Runnable forceCancelOpen = this::openForceCancelWindow;

    private static final long SESSION_ROW_REFRESH_MS = 60_000;

    private static final long MINUTE_MS = 60_000L;
    private static final long HOUR_MS = 60 * MINUTE_MS;
    private static final long DAY_MS = 24 * HOUR_MS;

    private long sessionDeadlineUnixSeconds;
    // Bumped on every deadline push so a slower background seed cannot overwrite a
    // newer value; an extend finishing during the SSO round-trip lands right at onResume.
    private volatile int sessionDeadlineVersion;
    // The management server rejected the peer, so reconnecting needs a login.
    // Outlives the engine (and the app process), so it is reported on bind as
    // well as when it happens — and it overrides the disconnected label, which
    // on its own would suggest a plain reconnect is enough.
    private volatile boolean loginRequired;
    // Keeps the banner's relative text ("in 45 minutes") fresh while visible.
    private final Runnable sessionTicker = new Runnable() {
        @Override
        public void run() {
            if (binding == null) {
                return;
            }
            updateSessionRow();
            binding.getRoot().postDelayed(this, SESSION_ROW_REFRESH_MS);
        }
    };

    @Override
    public void onAttach(@NonNull Context context) {
        super.onAttach(context);
        if (context instanceof ServiceAccessor) {
            serviceAccessor = (ServiceAccessor) context;
        } else {
            throw new RuntimeException(context + " must implement ServiceAccessor");
        }
        if(context instanceof StateListenerRegistry) {
            stateListenerRegistry = (StateListenerRegistry) context;
        } else {
            throw new RuntimeException(context + " must implement StateListenerRegistry");
        }
    }

    public View onCreateView(@NonNull LayoutInflater inflater,
                             ViewGroup container, Bundle savedInstanceState) {
        binding = FragmentHomeBinding.inflate(inflater, container, false);
        View root = binding.getRoot();

        textHostname = binding.textHostname;
        textNetworkAddress = binding.textNetworkAddress;
        textIpAddress = binding.textIpAddress;
        textConnStatus = binding.textConnectionStatus;

        buttonConnect = binding.btnConnect;

        // Toggle taps drive the connection. We use a click listener rather than a
        // checked-change listener so that programmatic state updates coming from the
        // service (connected/disconnected callbacks) don't trigger a connection switch.
        //
        // A tap has already flipped the switch by the time this runs: SwitchMaterial is a
        // CompoundButton, and CompoundButton.performClick() toggles isChecked before
        // dispatching the click. So every branch must paint the toggle through setToggle()
        // rather than only the label, otherwise the switch keeps whatever position the tap
        // gave it while the text says something else.
        buttonConnect.setOnClickListener(v -> {
            if (serviceAccessor == null) {
                // Nothing will drive the connection, so undo the tap's flip.
                setToggle(isConnected, true, isConnected
                        ? R.string.main_status_connected
                        : R.string.main_status_disconnected);
                return;
            }

            if (isTransitioning()) {
                // Mid-transition the toggle is only enabled once the force-cancel
                // window opened (desktop behavior): a tap then aborts the stuck
                // transition rather than being read from the switch position.
                if (canForceCancel) {
                    forceDisconnect();
                } else {
                    // Unreachable via touch (the toggle is disabled until the
                    // window opens); undo the tap's flip just in case.
                    boolean towardOn = pendingTarget == EngineState.CONNECTED
                            || lastEngineState == EngineState.CONNECTING;
                    paintTransition(towardOn ? EngineState.CONNECTING : EngineState.DISCONNECTING);
                }
                return;
            }

            if (isConnected) {
                // We're currently connected, so disconnect
                beginPendingAction(EngineState.DISCONNECTED);
                paintTransition(EngineState.DISCONNECTING);
                serviceAccessor.switchConnection(false);
            } else {
                // We're currently disconnected, so connect. This also clears a
                // login-required state: the engine start runs the interactive
                // SSO flow, so no separate sign-in action is needed.
                loginRequired = false;
                beginPendingAction(EngineState.CONNECTED);
                paintTransition(EngineState.CONNECTING);
                serviceAccessor.switchConnection(true);
            }
        });

        binding.btnCopyIp.setOnClickListener(v -> copyToClipboard(textIpAddress.getText()));
        binding.btnCopySecondary.setOnClickListener(v -> copyToClipboard(binding.textSecondaryValue.getText()));

        // Tapping the address summary expands/collapses the detailed info rows.
        binding.networkAddressSummary.setOnClickListener(v -> toggleInfoRows());

        binding.profileChip.setOnClickListener(v -> {
            ProfilePickerSheet sheet = new ProfilePickerSheet();
            DialogFragments.showNow(this, getChildFragmentManager(), sheet, "ProfilePickerSheet");
        });

        binding.exitNodeRow.setOnClickListener(v -> {
            ExitNodePickerSheet sheet = new ExitNodePickerSheet();
            DialogFragments.showNow(this, getChildFragmentManager(), sheet, "ExitNodePickerSheet");
        });
        binding.sessionExpiryRow.setOnClickListener(v -> {
            if (serviceAccessor != null) {
                serviceAccessor.extendSession();
            }
        });
        serviceAccessor.addRouteChangeListener(this);

        binding.fileDropOfferRow.setOnClickListener(v -> {
            if (requireActivity() instanceof MainActivity) {
                ((MainActivity) requireActivity()).openFiles();
            }
        });
        FileDropManager.get().addTransfersListener(fileDropListener);

        updateProfileChip();

        if (PlatformUtils.isAndroidTV(requireContext())) {
            root.postDelayed(() -> {
                if (buttonConnect != null && buttonConnect.isEnabled()) {
                    buttonConnect.requestFocus();
                }
            }, 200);
        }

        // Seed the disconnected state for the case where the service hasn't reported one yet
        // (cold start). Registration below replays the real state synchronously when there is
        // one, so this never reaches the screen on a re-entry into an active connection.
        setToggle(false, true, R.string.main_status_disconnected);

        stateListenerRegistry.registerServiceStateListener(this);
        return root;
    }

    @Override
    public void onResume() {
        super.onResume();
        updateProfileChip();
        // Deadline changes arrive via onSessionDeadlineChanged while resumed;
        // this seeds the value after a (re)bind or a return to the screen.
        seedSessionDeadline();
        updateSessionRow();
        if (binding != null) {
            binding.getRoot().removeCallbacks(sessionTicker);
            binding.getRoot().postDelayed(sessionTicker, SESSION_ROW_REFRESH_MS);
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        if (binding != null) {
            binding.getRoot().removeCallbacks(sessionTicker);
        }
    }

    @Override
    public void onProfileSwitched(String newActiveName) {
        updateProfileChip();
    }

    private void updateProfileChip() {
        if (binding == null) return;
        try {
            ProfileManagerWrapper profileManager = new ProfileManagerWrapper(requireContext());
            Profile activeProfile = profileManager.getActiveProfile();
            binding.profileChipText.setText(activeProfile != null ? activeProfile.getName() : "");
        } catch (Exception e) {
            Log.e(LOGTAG, "Failed to read active profile", e);
            binding.profileChipText.setText("");
        }
    }

    /**
     * Opens the addresses, inline when there is room for them and as a floating
     * panel when there is not. A short screen, a large system font or the
     * session expiry card can each leave the gap under the summary too small,
     * and the rows would be squeezed into it rather than pushing anything aside.
     */
    private void toggleInfoRows() {
        if (binding == null) return;

        if (addressPopup != null) {
            addressPopup.dismiss();
            return;
        }

        boolean expand = binding.infoRows.getVisibility() != View.VISIBLE;
        if (!expand) {
            binding.infoRows.setVisibility(View.GONE);
            rotateChevron(false);
            return;
        }

        if (infoRowsFit()) {
            binding.infoRows.setVisibility(View.VISIBLE);
        } else {
            showAddressPopup();
        }
        rotateChevron(true);
    }

    private void rotateChevron(boolean open) {
        binding.infoRowsChevron.animate().rotation(open ? 180f : 0f).setDuration(150).start();
    }

    /**
     * Whether the inline rows would fit in the gap the layout leaves them. Their
     * height is measured rather than assumed: it follows the system font size,
     * and the second row only exists when the peer has an IPv6 address.
     */
    private boolean infoRowsFit() {
        View below = binding.fileDropOfferRow.getVisibility() == View.VISIBLE
                ? binding.fileDropOfferRow
                : binding.sessionExpiryRow.getVisibility() == View.VISIBLE
                        ? binding.sessionExpiryRow
                        : binding.exitNodeRow;

        ViewGroup.MarginLayoutParams params =
                (ViewGroup.MarginLayoutParams) binding.infoRows.getLayoutParams();
        int available = below.getTop() - binding.networkAddressSummary.getBottom()
                - params.topMargin - params.bottomMargin;
        if (available <= 0) {
            return false;
        }

        int width = binding.getRoot().getWidth() - params.leftMargin - params.rightMargin;
        binding.infoRows.measure(
                View.MeasureSpec.makeMeasureSpec(Math.max(width, 0), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));

        return binding.infoRows.getMeasuredHeight() <= available;
    }

    /**
     * The same two rows, floated under the summary. Drawn over the cards below
     * rather than between them, so nothing on the screen has to move or go away
     * to make room.
     */
    private void showAddressPopup() {
        View content = LayoutInflater.from(requireContext())
                .inflate(R.layout.popup_home_addresses, (ViewGroup) binding.getRoot(), false);

        TextView ip = content.findViewById(R.id.popup_ip_value);
        ip.setText(binding.textIpAddress.getText());
        ImageButton copyIp = content.findViewById(R.id.popup_ip_copy);
        copyIp.setOnClickListener(v -> copyToClipboard(ip.getText()));

        View secondaryRow = content.findViewById(R.id.popup_secondary_row);
        boolean hasSecondary = binding.secondaryValueRow.getVisibility() == View.VISIBLE;
        secondaryRow.setVisibility(hasSecondary ? View.VISIBLE : View.GONE);
        if (hasSecondary) {
            TextView secondary = content.findViewById(R.id.popup_secondary_value);
            secondary.setText(binding.textSecondaryValue.getText());
            ImageButton copySecondary = content.findViewById(R.id.popup_secondary_copy);
            copySecondary.setOnClickListener(v -> copyToClipboard(secondary.getText()));
        }

        ViewGroup.MarginLayoutParams params =
                (ViewGroup.MarginLayoutParams) binding.infoRows.getLayoutParams();
        int width = binding.getRoot().getWidth() - params.leftMargin - params.rightMargin;

        PopupWindow popup = new PopupWindow(content, width, ViewGroup.LayoutParams.WRAP_CONTENT,
                true);
        popup.setElevation(getResources().getDimension(R.dimen.address_popup_elevation));
        popup.setOnDismissListener(() -> {
            addressPopup = null;
            if (binding != null) {
                rotateChevron(false);
            }
        });

        addressPopup = popup;
        // Anchored on the summary, and pulled back to the layout's own margin so
        // the panel lines up with the cards underneath it rather than with the
        // centred summary it hangs from.
        int offsetX = params.leftMargin - binding.networkAddressSummary.getLeft();
        popup.showAsDropDown(binding.networkAddressSummary, offsetX, params.topMargin);
    }

    private void copyToClipboard(CharSequence value) {
        Context ctx = getContext();
        if (ctx == null || value == null) return;
        String text = value.toString().trim();
        // Don't copy the empty-state placeholder.
        if (TextUtils.isEmpty(text) || getString(R.string.main_value_empty).equals(text)) {
            return;
        }
        ClipboardManager clipboard = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) return;
        clipboard.setPrimaryClip(ClipData.newPlainText("NetBird", text));
        Toast.makeText(ctx, R.string.main_copied, Toast.LENGTH_SHORT).show();
    }

    private void setToggle(boolean checked, boolean enabled, int statusResId) {
        setToggle(checked, enabled, () -> statusResId);
    }

    // The label is resolved when the paint runs on the main thread, not when it
    // is requested on the engine callback thread: a Disconnected paint queued a
    // moment before onLoginRequired flipped the flag must not overwrite
    // "Login required".
    private void setToggle(boolean checked, boolean enabled, IntSupplier statusRes) {
        Log.d(LOGTAG, "UI paint requested: status=" + statusResName(statusRes.getAsInt())
                + " toggle=" + checked + " enabled=" + enabled);
        runOnUi(() -> {
            if (buttonConnect != null) {
                // setChecked animates the thumb; on a freshly inflated view that reads as the
                // toggle sliding into place, so snap it to its final position instead. Only do
                // so when this call actually changes the state: SwitchCompat's jump ends the
                // in-flight position animator, and the tap handler runs while the tap's own
                // slide (which already put the switch in the requested state) is still playing.
                boolean changed = buttonConnect.isChecked() != checked;
                buttonConnect.setChecked(checked);
                buttonConnect.setEnabled(enabled);
                if (changed) {
                    buttonConnect.jumpDrawablesToCurrentState();
                }
                paintEnabledState(enabled);
            }
            if (textConnStatus != null) {
                textConnStatus.setText(statusRes.getAsInt());
                Log.d(LOGTAG, "UI painted: status=\"" + textConnStatus.getText() + "\"");
            }
        });
    }

    /**
     * Shows that the toggle cannot be tapped, the way the desktop client does: it fades the
     * whole switch and pulses it while disabled. The track and thumb drawables carry no
     * disabled state of their own, and useMaterialThemeColors is off, so without this the
     * switch looks identical whether or not it accepts a tap.
     */
    private void paintEnabledState(boolean enabled) {
        if (buttonConnect == null) {
            return;
        }
        if (enabled) {
            stopDisabledPulse();
            buttonConnect.setAlpha(1f);
            return;
        }
        if (disabledPulse != null && disabledPulse.isRunning()) {
            return;
        }
        // Animating alpha rather than swapping colours keeps the orange "connecting" fill
        // visible through the fade, as on desktop, where the pulse overrides the flat
        // disabled opacity for the whole transition.
        disabledPulse = ObjectAnimator.ofFloat(buttonConnect, View.ALPHA, 1f, DISABLED_ALPHA);
        disabledPulse.setDuration(DISABLED_PULSE_LEG_MS);
        disabledPulse.setRepeatCount(ValueAnimator.INFINITE);
        disabledPulse.setRepeatMode(ValueAnimator.REVERSE);
        disabledPulse.setInterpolator(new PathInterpolator(0.4f, 0f, 0.6f, 1f));
        disabledPulse.start();
    }

    private void stopDisabledPulse() {
        if (disabledPulse != null) {
            disabledPulse.cancel();
            disabledPulse = null;
        }
    }

    /**
     * Resource entry name for the status label, so the log names the string
     * without touching the fragment's context off the UI thread.
     */
    private String statusResName(int statusResId) {
        try {
            return getResources().getResourceEntryName(statusResId);
        } catch (Exception e) {
            return String.valueOf(statusResId);
        }
    }

    private void onEngineState(EngineState state) {
        Log.d(LOGTAG, "UI state received: " + state + " (previous=" + lastEngineState
                + ", pendingTarget=" + pendingTarget + ")");
        lastEngineState = state;
        isConnected = state == EngineState.CONNECTED;
        if (shouldSuppressPaint(state)) {
            Log.d(LOGTAG, "UI paint SUPPRESSED for " + state + " (pendingTarget=" + pendingTarget + ")");
            return;
        }
        applyEngineState(state);
    }

    /**
     * Decides whether an engine state report may repaint the toggle while a user
     * action is pending, and releases the latch once the action completes or
     * demonstrably fails.
     */
    private boolean shouldSuppressPaint(EngineState state) {
        EngineState target = pendingTarget;
        if (target == null) {
            return false;
        }
        if (state == target) {
            clearPendingAction();
            return false;
        }
        if (target == EngineState.DISCONNECTED) {
            // Only same-direction progress may paint while disconnecting.
            return state != EngineState.DISCONNECTING;
        }
        // target == CONNECTED
        if (state == EngineState.CONNECTING || state == EngineState.NO_NETWORK) {
            // Same-direction progress: let it paint.
            return false;
        }
        if (state == EngineState.DISCONNECTED) {
            // The connect ended disconnected, so it failed. This covers the attempt that
            // reported Connecting first as well as the one that never got that far (the
            // engine refused up front, e.g. the VPN permission was declined); in both
            // cases latching on would strand the toggle in the position the tap gave it.
            clearPendingAction();
            return false;
        }
        return true;
    }

    private void applyEngineState(EngineState state) {
        switch (state) {
            case CONNECTING:
            case NO_NETWORK:
            case DISCONNECTING:
                paintTransition(state);
                break;
            case CONNECTED:
                closeForceCancelWindow();
                setToggle(true, true, R.string.main_status_connected);
                break;
            case DISCONNECTED:
                closeForceCancelWindow();
                setToggle(false, true, () -> loginRequired
                        ? R.string.main_status_login_required
                        : R.string.main_status_disconnected);
                break;
        }
    }

    private boolean isTransitioning() {
        return pendingTarget != null
                || lastEngineState == EngineState.CONNECTING
                || lastEngineState == EngineState.NO_NETWORK
                || lastEngineState == EngineState.DISCONNECTING;
    }

    /**
     * Paints an in-flight transition. The toggle is disabled until the
     * force-cancel window opens, and enabled again afterwards so a stuck
     * transition can still be aborted (see {@link #forceDisconnect()}).
     */
    private void paintTransition(EngineState state) {
        if (state == EngineState.CONNECTING) {
            setToggle(true, canForceCancel, R.string.main_status_connecting);
        } else if (state == EngineState.NO_NETWORK) {
            setToggle(true, canForceCancel, R.string.main_status_no_network);
        } else {
            setToggle(false, canForceCancel, R.string.main_status_disconnecting);
        }
        armForceCancel();
    }

    /**
     * Aborts a transition that outlived the force-cancel delay: stop the engine,
     * whatever it was doing. Stopping also cancels a connect that is parked on
     * an interactive login the user abandoned. Restarts the force-cancel window,
     * so even a stuck disconnect keeps offering the tap again after the delay.
     */
    private void forceDisconnect() {
        closeForceCancelWindow();
        beginPendingAction(EngineState.DISCONNECTED);
        paintTransition(EngineState.DISCONNECTING);
        serviceAccessor.switchConnection(false);
    }

    private void armForceCancel() {
        if (forceCancelArmed || canForceCancel) {
            return;
        }
        View root = binding != null ? binding.getRoot() : null;
        if (root == null) {
            return;
        }
        forceCancelArmed = true;
        root.postDelayed(forceCancelOpen, FORCE_CANCEL_DELAY_MS);
    }

    private void openForceCancelWindow() {
        forceCancelArmed = false;
        if (!isTransitioning()) {
            // Settled while a suppressed repaint kept the timer alive; the
            // settled paint has already reset the toggle.
            return;
        }
        canForceCancel = true;
        if (buttonConnect != null) {
            buttonConnect.setEnabled(true);
            // The transition is still running, but the toggle now accepts a tap to abort it,
            // so it must stop looking disabled even though no state repaint follows.
            paintEnabledState(true);
        }
    }

    private void closeForceCancelWindow() {
        canForceCancel = false;
        forceCancelArmed = false;
        View root = binding != null ? binding.getRoot() : null;
        if (root != null) {
            root.removeCallbacks(forceCancelOpen);
        }
    }

    private void beginPendingAction(EngineState target) {
        pendingTarget = target;
        View root = binding != null ? binding.getRoot() : null;
        if (root != null) {
            root.removeCallbacks(pendingTimeout);
            root.postDelayed(pendingTimeout, PENDING_ACTION_TIMEOUT_MS);
        }
    }

    private void clearPendingAction() {
        pendingTarget = null;
        View root = binding != null ? binding.getRoot() : null;
        if (root != null) {
            root.removeCallbacks(pendingTimeout);
        }
    }

    private void expirePendingAction() {
        if (pendingTarget == null) {
            return;
        }
        // The engine never reached the target (e.g. the action hung or failed
        // silently); fall back to painting whatever it last reported instead of
        // staying latched forever.
        pendingTarget = null;
        applyEngineState(lastEngineState);
    }

    /**
     * Shows the incoming offers still waiting for an answer, so they are seen
     * without opening the Files view. One offer is named; several are counted.
     */
    private void updateFileDropOfferRow(List<FileDropManager.Transfer> transfers) {
        if (binding == null) {
            return;
        }
        List<FileDropManager.Transfer> pending = new ArrayList<>();
        for (FileDropManager.Transfer t : transfers) {
            if (!t.outgoing() && t.isPending()) {
                pending.add(t);
            }
        }
        if (pending.isEmpty()) {
            binding.fileDropOfferRow.setVisibility(View.GONE);
            return;
        }

        binding.fileDropOfferTitle.setText(getResources().getQuantityString(
                R.plurals.file_drop_home_offers, pending.size(), pending.size()));
        binding.fileDropOfferDetail.setText(pending.size() == 1
                ? getString(R.string.file_drop_home_offer_from, pending.get(0).peerName(),
                        pending.get(0).label(requireContext()))
                : getString(R.string.file_drop_home_review));
        binding.fileDropOfferRow.setVisibility(View.VISIBLE);
    }

    /**
     * Applies a view update immediately when we're already on the main thread, and posts it
     * otherwise. State replayed at listener-registration time arrives on the main thread before
     * the first draw, so running it inline keeps the stale layout defaults from flashing.
     */
    private void runOnUi(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
            return;
        }
        FragmentHomeBinding current = binding;
        View root = current != null ? current.getRoot() : null;
        if (root != null) {
            root.post(action);
        }
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        FileDropManager.get().removeTransfersListener(fileDropListener);
        stateListenerRegistry.unregisterServiceStateListener(this);
        if (serviceAccessor != null) {
            serviceAccessor.removeRouteChangeListener(this);
        }
        if (binding != null) {
            binding.getRoot().removeCallbacks(pendingTimeout);
            binding.getRoot().removeCallbacks(forceCancelOpen);
            binding.getRoot().removeCallbacks(sessionTicker);
        }
        if (addressPopup != null) {
            addressPopup.dismiss();
            addressPopup = null;
        }
        stopDisabledPulse();
        pendingTarget = null;
        canForceCancel = false;
        forceCancelArmed = false;
        binding = null;
        buttonConnect = null;
        textConnStatus = null;
        textHostname = null;
        textNetworkAddress = null;
        textIpAddress = null;
    }

    @Override
    public void onDetach() {
        super.onDetach();
        serviceAccessor = null;
    }

    @Override
    public void onDestroy() {
        engineQueries.shutdown();
        super.onDestroy();
    }

    @Override
    public void onEngineStarted() {

    }

    @Override
    public void onEngineStopped() {
        onEngineState(EngineState.DISCONNECTED);
        updateExitNodeRow();
    }

    @Override
    public void onRouteChanged(String routes) {
        updateExitNodeRow();
    }

    /**
     * The exit node row is always on screen; it is enabled only while connected
     * with at least one exit node shared with this peer, and dimmed otherwise.
     * The subtitle names the active exit node, if any.
     */
    private void updateExitNodeRow() {
        engineQueries.request();
    }

    private void refreshExitNodeRow() {
        ServiceAccessor accessor = serviceAccessor;
        if (accessor == null || binding == null) {
            return;
        }

        String activeName = null;
        boolean hasAny = false;
        if (isConnected) {
            NetworkArray networks = accessor.getNetworks();
            if (networks != null) {
                for (int i = 0; i < networks.size(); i++) {
                    var network = networks.get(i);
                    if (!Resource.isExitNodeAddress(network.getNetwork())) {
                        continue;
                    }
                    hasAny = true;
                    if (network.getIsSelected()) {
                        activeName = network.getName();
                    }
                }
            }
        }

        final boolean enabled = isConnected && hasAny;
        final String name = activeName;
        runOnUi(() -> {
            Context ctx = getContext();
            if (binding == null || ctx == null) {
                return;
            }
            binding.exitNodeRow.setEnabled(enabled);
            binding.exitNodeRow.setAlpha(enabled ? 1f : 0.5f);
            binding.exitNodeStatus.setText(!enabled
                    ? getString(R.string.exit_node_unavailable)
                    : name != null ? name : getString(R.string.exit_node_none));
            binding.exitNodeIcon.setColorFilter(ContextCompat.getColor(ctx,
                    name != null ? R.color.nb_orange : R.color.nb_txt_light));
        });
    }

    @Override
    public void onAddressChanged(String fqdn, String ip) {
        if (binding == null) {
            return;
        }

        // The engine packs the addresses as "IPv4\nIPv6" when an IPv6 address is
        // available (see Status.UpdateLocalPeerState); otherwise it's just the IPv4.
        String ipv4 = "";
        String ipv6 = "";
        if (!TextUtils.isEmpty(ip)) {
            String[] parts = ip.split("\n", 2);
            ipv4 = parts[0].trim();
            if (parts.length > 1) {
                ipv6 = parts[1].trim();
            }
        }

        final String fIpv4 = ipv4;
        final String fIpv6 = ipv6;
        final boolean hasIpv4 = !TextUtils.isEmpty(fIpv4);
        runOnUi(() -> {
            if (binding == null) return;
            // Emphasized line shows the hostname (fqdn); muted summary shows the IPv4 address.
            binding.textHostname.setText(fqdn);
            binding.textNetworkAddress.setText(fIpv4);
            // Primary info row shows the IPv4 address.
            binding.textIpAddress.setText(fIpv4);
            // Secondary info row shows the IPv6 address only when one is available.
            boolean hasIpv6 = !TextUtils.isEmpty(fIpv6);
            binding.textSecondaryValue.setText(hasIpv6 ? fIpv6 : "");
            binding.secondaryValueRow.setVisibility(hasIpv6 ? View.VISIBLE : View.GONE);
            // Only show the muted address summary (with chevron) when we have an address.
            // INVISIBLE, not GONE: the row keeps its slot in the packed chain so the
            // whole centered block doesn't jump up the moment an address arrives.
            binding.networkAddressSummary.setVisibility(hasIpv4 ? View.VISIBLE : View.INVISIBLE);
            // An INVISIBLE view still takes taps and focus, so mute both while it's a placeholder.
            binding.networkAddressSummary.setClickable(hasIpv4);
            binding.networkAddressSummary.setFocusable(hasIpv4);
            // Without an address there's nothing to expand: collapse the info rows and reset the chevron.
            if (!hasIpv4) {
                binding.infoRows.setVisibility(View.GONE);
                binding.infoRowsChevron.setRotation(0f);
                if (addressPopup != null) {
                    addressPopup.dismiss();
                }
            }
        });
    }

    @Override
    public void onConnected() {
        loginRequired = false;
        onEngineState(EngineState.CONNECTED);
        updateExitNodeRow();
    }

    @Override
    public void onConnecting() {
        onEngineState(EngineState.CONNECTING);
        updateExitNodeRow();
    }

    @Override
    public void onNoNetwork() {
        onEngineState(EngineState.NO_NETWORK);
        updateExitNodeRow();
    }

    @Override
    public void onDisconnected() {
        onEngineState(EngineState.DISCONNECTED);
        updateExitNodeRow();
    }

    @Override
    public void onDisconnecting() {
        onEngineState(EngineState.DISCONNECTING);
        updateExitNodeRow();
    }

    @Override
    public void onPeersListChanged(long numberOfPeers) {
        // Peer count badge moved to bottom navigation. This event also fires right
        // after the network map is applied, unlike onConnected (too early: routes not
        // yet present) and onRouteChanged (silent for the initial route set, which is
        // the notifier's baseline) — so it's what makes the exit node row appear on a
        // fresh connect. Same trigger pair the Networks tab relies on.
        updateExitNodeRow();
    }

    @Override
    public void onSessionDeadlineChanged(long expiresAtUnixSeconds) {
        sessionDeadlineVersion++;
        sessionDeadlineUnixSeconds = expiresAtUnixSeconds;
        runOnUi(this::updateSessionRow);
    }

    @Override
    public void onLoginRequired() {
        loginRequired = true;
        // Paint directly rather than via applyEngineState: this can arrive
        // while a connect attempt is still latched, and the label has to say
        // why that attempt is going to fail.
        if (lastEngineState == EngineState.DISCONNECTED) {
            setToggle(false, true, R.string.main_status_login_required);
        }
    }

    private void seedSessionDeadline() {
        ServiceAccessor accessor = serviceAccessor;
        if (accessor == null) {
            return;
        }
        int version = sessionDeadlineVersion;
        engineQueries.submit(() -> {
            long deadline = accessor.sessionExpiresAt();
            runOnUi(() -> {
                if (sessionDeadlineVersion != version) {
                    return;
                }
                sessionDeadlineUnixSeconds = deadline;
                updateSessionRow();
            });
        });
    }

    private void updateSessionRow() {
        if (binding == null) {
            return;
        }
        long deadline = sessionDeadlineUnixSeconds;
        if (deadline <= 0) {
            binding.sessionExpiryRow.setVisibility(View.GONE);
            return;
        }
        binding.sessionExpiryText.setText(formatSessionExpiry(deadline));
        binding.sessionExpiryRow.setVisibility(View.VISIBLE);
    }

    /**
     * Formats the time left before the deadline, matching the desktop tray's
     * formatSessionRemaining: units round <em>up</em>, so the figure shown is
     * never more time than the user actually has, and the sub-minute tail gets
     * its own "less than a minute" wording rather than rounding to "1 minute".
     */
    private String formatSessionExpiry(long deadlineUnixSeconds) {
        long remainingMillis = deadlineUnixSeconds * 1000L - System.currentTimeMillis();
        if (remainingMillis <= 0) {
            return getString(R.string.session_banner_expired);
        }
        if (remainingMillis < MINUTE_MS) {
            return getString(R.string.session_banner_expires_soon);
        }
        if (remainingMillis <= 59 * MINUTE_MS) {
            long minutes = ceilDiv(remainingMillis, MINUTE_MS);
            return getResources().getQuantityString(
                    R.plurals.session_banner_expires_minutes, (int) minutes, minutes);
        }
        if (remainingMillis <= 23 * HOUR_MS) {
            long hours = ceilDiv(remainingMillis, HOUR_MS);
            return getResources().getQuantityString(
                    R.plurals.session_banner_expires_hours, (int) hours, hours);
        }
        long days = ceilDiv(remainingMillis, DAY_MS);
        return getResources().getQuantityString(
                R.plurals.session_banner_expires_days, (int) days, days);
    }

    private static long ceilDiv(long value, long unit) {
        return (value + unit - 1) / unit;
    }
}
