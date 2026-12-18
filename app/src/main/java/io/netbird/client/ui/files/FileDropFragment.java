package io.netbird.client.ui.files;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.format.DateFormat;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButton;

import java.io.File;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.netbird.client.R;
import io.netbird.client.ServiceAccessor;
import io.netbird.client.databinding.FragmentFileDropBinding;
import io.netbird.client.databinding.ListItemFileDayHeaderBinding;
import io.netbird.client.databinding.ListItemFileOfferBinding;
import io.netbird.client.databinding.ListItemFileTransferBinding;
import io.netbird.client.tool.files.FileDropManager;
import io.netbird.gomobile.android.Android;
import io.netbird.gomobile.android.PeerInfo;
import io.netbird.gomobile.android.PeerInfoArray;

/**
 * The Files screen: offers awaiting consent pinned to the top, then the transfer
 * log grouped by day, newest first. The receiving policy is not here; it lives
 * under Settings, so this screen stays a log.
 */
public class FileDropFragment extends Fragment implements SendPickerSheet.Listener {

    private static final int TYPE_OFFER = 0;
    private static final int TYPE_DAY = 1;
    private static final int TYPE_TRANSFER = 2;

    private FragmentFileDropBinding binding;
    private final TransfersAdapter adapter = new TransfersAdapter();
    private List<FileDropManager.Transfer> allTransfers = new ArrayList<>();
    private String query = "";
    // The peer a "Send again" of files is for, carried across the file picker.
    private String retryPeer;
    // The peer list is a JNI call that can block while the engine starts.
    private final ExecutorService peerLookup = Executors.newSingleThreadExecutor();

    // The manager notifies from its own executor, so every update is posted
    // back to the view before it touches the adapter.
    private final FileDropManager.TransfersListener transfersListener =
            transfers -> onUiThread(() -> onTransfers(transfers));

    private final ActivityResultLauncher<String[]> filePicker = registerForActivityResult(
            new ActivityResultContracts.OpenMultipleDocuments(), this::onFilesPicked);

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = FragmentFileDropBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        binding.transfersRecycler.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.transfersRecycler.setAdapter(adapter);

        binding.searchView.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                query = s.toString().trim().toLowerCase(Locale.getDefault());
                render();
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        binding.sendFab.setOnClickListener(v ->
                new SendPickerSheet().show(getChildFragmentManager(), "send_picker"));

        FileDropManager.get().addTransfersListener(transfersListener);

        // The list is only readable through the bound service, which may have
        // arrived after the manager last published.
        FileDropManager.get().refresh();
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        FileDropManager.get().removeTransfersListener(transfersListener);
        binding = null;
    }

    @Override
    public void onPickFile() {
        filePicker.launch(new String[]{"*/*"});
    }

    /**
     * Hands files picked in-app to the same peer-picking screen the system
     * share sheet uses, so both entry points share one send path. The SAF
     * grant belongs to this app as a whole, so the activity can read the
     * uris without the share sheet's per-intent permission grants.
     */
    private void onFilesPicked(List<Uri> uris) {
        String peer = retryPeer;
        retryPeer = null;
        if (uris == null || uris.isEmpty()) {
            return;
        }
        Intent intent = new Intent(requireContext(), ShareTargetActivity.class);
        intent.setAction(Intent.ACTION_SEND_MULTIPLE);
        intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, new ArrayList<>(uris));
        if (peer != null) {
            intent.putExtra(ShareTargetActivity.EXTRA_PRESET_SEARCH, peer);
        }
        startActivity(intent);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        peerLookup.shutdownNow();
    }

    /**
     * Repeats a send that did not complete. A text goes again as it was; files
     * cannot be read back, as the share grant is gone, so they are picked again
     * with the peer already filled in.
     */
    private void sendAgain(FileDropManager.Transfer transfer) {
        if (!transfer.isText()) {
            retryPeer = transfer.peerName();
            filePicker.launch(new String[]{"*/*"});
            return;
        }

        Context app = requireContext().getApplicationContext();
        ServiceAccessor accessor = requireActivity() instanceof ServiceAccessor
                ? (ServiceAccessor) requireActivity() : null;
        if (accessor == null) {
            Toast.makeText(app, R.string.file_drop_peer_unavailable, Toast.LENGTH_SHORT).show();
            return;
        }

        peerLookup.execute(() -> {
            String ip = peerIp(accessor.getPeersList(), transfer.peerKey());
            if (ip == null) {
                onUiThread(() -> Toast.makeText(app, R.string.file_drop_peer_unavailable,
                        Toast.LENGTH_SHORT).show());
                return;
            }
            FileDropManager.get().sendText(transfer.text(), transfer.secret(),
                    transfer.peerKey(), transfer.peerName(), ip, (ok, error) -> {
                        if (!ok) {
                            onUiThread(() -> Toast.makeText(app, error, Toast.LENGTH_LONG).show());
                        }
                    });
        });
    }

    private void onTransfers(List<FileDropManager.Transfer> transfers) {
        allTransfers = transfers;
        render();
    }

    private void render() {
        if (binding == null) {
            return;
        }
        List<FileDropManager.Transfer> shown = filtered(allTransfers);
        adapter.submit(buildRows(shown));
        binding.emptyView.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
        binding.emptyView.setText(query.isEmpty()
                ? R.string.file_drop_empty
                : R.string.file_drop_no_results);
    }

    /** Matches the file names and the peer, the same fields the desktop searches. */
    private List<FileDropManager.Transfer> filtered(List<FileDropManager.Transfer> transfers) {
        if (query.isEmpty()) {
            return transfers;
        }

        List<FileDropManager.Transfer> out = new ArrayList<>();
        for (FileDropManager.Transfer t : transfers) {
            if (matches(t)) {
                out.add(t);
            }
        }
        return out;
    }

    private boolean matches(FileDropManager.Transfer transfer) {
        Locale locale = Locale.getDefault();
        if (transfer.peerName().toLowerCase(locale).contains(query)) {
            return true;
        }
        if (transfer.isText() && !transfer.secret()
                && transfer.text().toLowerCase(locale).contains(query)) {
            return true;
        }
        for (String name : transfer.entries()) {
            if (name.toLowerCase(locale).contains(query)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Flattens the transfer log into display rows: pending incoming offers
     * first, then the rest under a header per day.
     */
    private List<Row> buildRows(List<FileDropManager.Transfer> transfers) {
        List<Row> rows = new ArrayList<>();

        for (FileDropManager.Transfer transfer : transfers) {
            if (isAnswerable(transfer)) {
                rows.add(Row.offer(transfer));
            }
        }

        String currentDay = null;
        for (FileDropManager.Transfer transfer : transfers) {
            if (isAnswerable(transfer)) {
                continue;
            }
            String day = dayLabel(transfer.createdAtMillis());
            if (!day.equals(currentDay)) {
                rows.add(Row.day(day));
                currentDay = day;
            }
            rows.add(Row.transfer(transfer));
        }
        return rows;
    }

    private static boolean isAnswerable(FileDropManager.Transfer transfer) {
        return transfer.isPending() && !transfer.outgoing();
    }

    private static boolean canSendAgain(FileDropManager.Transfer transfer) {
        if (!transfer.outgoing()) {
            return false;
        }
        long state = transfer.state();
        boolean unfinished = state == Android.FileDropStateDeclined
                || state == Android.FileDropStateExpired
                || state == Android.FileDropStateCancelled
                || state == Android.FileDropStateFailed;
        if (!unfinished) {
            return false;
        }
        return !transfer.isText() || !transfer.text().isEmpty();
    }

    private static String peerIp(PeerInfoArray peers, String peerKey) {
        if (peers == null) {
            return null;
        }
        for (int i = 0; i < peers.size(); i++) {
            PeerInfo peer = peers.get(i);
            if (peer != null && peerKey.equals(peer.getPubKey()) && !peer.getIP().isEmpty()) {
                return peer.getIP();
            }
        }
        return null;
    }

    private String dayLabel(long millis) {
        if (millis <= 0) {
            return getString(R.string.file_drop_group_earlier);
        }

        Calendar day = Calendar.getInstance();
        day.setTimeInMillis(millis);
        Calendar today = Calendar.getInstance();

        if (isSameDay(day, today)) {
            return getString(R.string.file_drop_group_today);
        }
        today.add(Calendar.DAY_OF_YEAR, -1);
        if (isSameDay(day, today)) {
            return getString(R.string.file_drop_group_yesterday);
        }
        return DateFormat.getMediumDateFormat(requireContext()).format(new Date(millis));
    }

    private static boolean isSameDay(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
                && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }

    private String timeLabel(long millis) {
        if (millis <= 0) {
            return "";
        }
        return DateFormat.getTimeFormat(requireContext()).format(new Date(millis));
    }

    private void report(boolean ok, @Nullable String error) {
        if (ok) {
            return;
        }
        onUiThread(() -> {
            if (binding != null) {
                Toast.makeText(requireContext(), error, Toast.LENGTH_LONG).show();
            }
        });
    }

    /**
     * Opens a received file. A delivered entry in shared storage is already a
     * content Uri any app can read; a plain path is one this app owns alone, so
     * it needs a FileProvider grant to leave the app at all.
     */
    private void open(FileDropManager.Transfer transfer) {
        if (transfer.deliveredPaths().isEmpty()) {
            return;
        }

        try {
            Uri uri = readableUri(transfer.deliveredPaths().get(0));

            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, requireContext().getContentResolver().getType(uri));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(intent, getString(R.string.file_drop_open)));
        } catch (Exception e) {
            Toast.makeText(requireContext(), e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private Uri readableUri(String delivered) {
        if (delivered.startsWith(ContentResolver.SCHEME_CONTENT + ":")) {
            return Uri.parse(delivered);
        }
        return FileProvider.getUriForFile(requireContext(),
                requireContext().getPackageName() + ".fileprovider", new File(delivered));
    }

    private String outcomeLabel(FileDropManager.Transfer transfer) {
        if (transfer.isUnreachable()) {
            return getString(R.string.file_drop_state_unreachable);
        }

        long state = transfer.state();
        if (state == Android.FileDropStateTransferring) {
            return progressLabel(transfer);
        }
        if (state == Android.FileDropStatePending) {
            return getString(R.string.file_drop_state_pending);
        }
        if (state == Android.FileDropStateCompleted) {
            return getString(transfer.outgoing()
                    ? R.string.file_drop_state_sent
                    : R.string.file_drop_state_received);
        }
        if (state == Android.FileDropStateDeclined) {
            return getString(R.string.file_drop_state_declined);
        }
        if (state == Android.FileDropStateExpired) {
            return getString(R.string.file_drop_state_expired);
        }
        if (state == Android.FileDropStateCancelled) {
            return getString(R.string.file_drop_state_cancelled);
        }
        return getString(R.string.file_drop_state_failed);
    }

    private String progressLabel(FileDropManager.Transfer transfer) {
        if (transfer.totalSize() <= 0) {
            return getString(R.string.file_drop_state_transferring);
        }
        int percent = (int) (transfer.transferred() * 100 / transfer.totalSize());
        return getString(transfer.outgoing()
                ? R.string.file_drop_state_progress
                : R.string.file_drop_state_progress_incoming, percent);
    }

    /**
     * The outcome column has its own legend, separate from the icon's: green is
     * a transfer that arrived, either way round, red is one the far side refused
     * or that broke, grey is everything else. A transfer in flight is grey too,
     * the progress bar already says it is moving.
     */
    private int outcomeColor(FileDropManager.Transfer transfer) {
        long state = transfer.state();
        int color = R.color.nb_txt_light;
        if (transfer.isUnreachable()
                || state == Android.FileDropStateDeclined
                || state == Android.FileDropStateFailed) {
            color = R.color.nb_danger;
        } else if (state == Android.FileDropStateCompleted) {
            color = R.color.nb_latency_good;
        }
        return ContextCompat.getColor(requireContext(), color);
    }

    /**
     * A text snippet reads as a quote; a file carries its arrow on the document,
     * the same three glyphs the desktop and iOS rows use.
     */
    private static int kindIcon(FileDropManager.Transfer transfer) {
        if (transfer.isText() && transfer.secret()) {
            return R.drawable.ic_file_drop_secret;
        }
        if (transfer.isText()) {
            return R.drawable.ic_file_drop_text;
        }
        return transfer.outgoing() ? R.drawable.ic_file_drop_up : R.drawable.ic_file_drop_down;
    }

    /** Manager callbacks come off its executor; view work has to go back. */
    private void onUiThread(Runnable action) {
        View root = getView();
        if (root != null) {
            root.post(action);
        }
    }

    private static final class Row {
        final int type;
        final FileDropManager.Transfer transfer;
        final String label;

        private Row(int type, FileDropManager.Transfer transfer, String label) {
            this.type = type;
            this.transfer = transfer;
            this.label = label;
        }

        static Row offer(FileDropManager.Transfer transfer) {
            return new Row(TYPE_OFFER, transfer, null);
        }

        static Row day(String label) {
            return new Row(TYPE_DAY, null, label);
        }

        static Row transfer(FileDropManager.Transfer transfer) {
            return new Row(TYPE_TRANSFER, transfer, null);
        }
    }

    private final class TransfersAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

        private final List<Row> rows = new ArrayList<>();

        void submit(List<Row> next) {
            rows.clear();
            rows.addAll(next);
            notifyDataSetChanged();
        }

        @Override
        public int getItemViewType(int position) {
            return rows.get(position).type;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            LayoutInflater inflater = LayoutInflater.from(parent.getContext());
            switch (viewType) {
                case TYPE_OFFER:
                    return new OfferViewHolder(
                            ListItemFileOfferBinding.inflate(inflater, parent, false));
                case TYPE_DAY:
                    return new DayViewHolder(
                            ListItemFileDayHeaderBinding.inflate(inflater, parent, false));
                default:
                    return new TransferViewHolder(
                            ListItemFileTransferBinding.inflate(inflater, parent, false));
            }
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            Row row = rows.get(position);
            if (holder instanceof OfferViewHolder) {
                ((OfferViewHolder) holder).bind(row.transfer);
            } else if (holder instanceof DayViewHolder) {
                ((DayViewHolder) holder).bind(row.label);
            } else {
                ((TransferViewHolder) holder).bind(row.transfer);
            }
        }

        @Override
        public int getItemCount() {
            return rows.size();
        }
    }

    private final class DayViewHolder extends RecyclerView.ViewHolder {

        private final ListItemFileDayHeaderBinding binding;

        DayViewHolder(ListItemFileDayHeaderBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }

        void bind(String label) {
            binding.dayLabel.setText(label);
        }
    }

    private final class OfferViewHolder extends RecyclerView.ViewHolder {

        private final ListItemFileOfferBinding binding;

        OfferViewHolder(ListItemFileOfferBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }

        void bind(FileDropManager.Transfer transfer) {
            binding.offerLabel.setText(transfer.isText()
                    ? title(transfer)
                    : getString(R.string.file_drop_offer_label,
                            title(transfer), sizeLabel(transfer)));
            binding.offerSubtitle.setText(
                    getString(R.string.file_drop_offer_subtitle, transfer.peerName()));

            binding.offerAccept.setOnClickListener(v ->
                    FileDropManager.get().accept(transfer.id(), FileDropFragment.this::report));
            binding.offerDecline.setOnClickListener(v ->
                    FileDropManager.get().decline(transfer.id(), FileDropFragment.this::report));
        }
    }

    private final class TransferViewHolder extends RecyclerView.ViewHolder {

        private final ListItemFileTransferBinding binding;

        TransferViewHolder(ListItemFileTransferBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }

        void bind(FileDropManager.Transfer transfer) {
            binding.transferDirection.setImageResource(kindIcon(transfer));
            binding.transferDirection.setColorFilter(ContextCompat.getColor(requireContext(),
                    transfer.outgoing() ? R.color.nb_orange : R.color.nb_latency_good));

            binding.transferLabel.setText(title(transfer));
            binding.transferPeer.setText(getString(transfer.outgoing()
                            ? R.string.file_drop_direction_sent
                            : R.string.file_drop_direction_received,
                    transfer.peerName()));
            binding.transferMeta.setText(meta(transfer));

            // A received snippet is worth copying, not opening, so its row
            // trades the outcome label for a clipboard icon.
            boolean copyable = transfer.isText() && !transfer.outgoing()
                    && !transfer.text().isEmpty();
            binding.transferStatus.setVisibility(copyable ? View.GONE : View.VISIBLE);
            binding.transferCopy.setVisibility(copyable ? View.VISIBLE : View.GONE);
            if (copyable) {
                binding.transferCopy.setOnClickListener(v -> copy(transfer));
            } else {
                binding.transferStatus.setText(outcomeLabel(transfer));
                binding.transferStatus.setTextColor(outcomeColor(transfer));
            }

            boolean retryable = canSendAgain(transfer);
            binding.transferRetry.setVisibility(retryable ? View.VISIBLE : View.GONE);
            binding.transferRetry.setOnClickListener(retryable ? v -> sendAgain(transfer) : null);

            // The bar only says how far along a live transfer is; a finished one
            // has its outcome in the status slot and needs nothing else.
            boolean moving = transfer.isRunning() && transfer.totalSize() > 0;
            binding.transferProgress.setVisibility(moving ? View.VISIBLE : View.GONE);
            if (moving) {
                binding.transferProgress.setProgress(
                        (int) (transfer.transferred() * 100 / transfer.totalSize()));
            }

            boolean openable = !transfer.outgoing()
                    && transfer.state() == Android.FileDropStateCompleted
                    && !transfer.deliveredPaths().isEmpty();
            boolean readable = transfer.isText() && !transfer.text().isEmpty();
            if (openable) {
                binding.getRoot().setOnClickListener(v -> open(transfer));
            } else if (readable) {
                binding.getRoot().setOnClickListener(v -> showText(transfer));
            } else {
                binding.getRoot().setOnClickListener(null);
            }
            binding.getRoot().setClickable(openable || readable);

            binding.getRoot().setOnLongClickListener(v -> {
                confirmStopOrDelete(transfer);
                return true;
            });
        }

        /**
         * "14:32 · 214 MB", with the file count in front of the size when the
         * transfer is a set of files. A text snippet has no size worth stating.
         */
        private String meta(FileDropManager.Transfer transfer) {
            String time = timeLabel(transfer.createdAtMillis());
            if (transfer.isText()) {
                return time;
            }
            String size = sizeLabel(transfer);
            return time.isEmpty() ? size : time + " · " + size;
        }
    }

    /**
     * Long press does one thing at a time: it stops a transfer that is still
     * running, and removes one that has finished. Stopping something and
     * dropping its record are separate decisions, so a running transfer takes
     * two presses to disappear and the first one is never destructive.
     */
    private void confirmStopOrDelete(FileDropManager.Transfer transfer) {
        if (transfer.isTerminal()) {
            confirm(title(transfer), R.string.file_drop_delete_confirm, R.string.file_drop_delete,
                    () -> FileDropManager.get().delete(transfer.id()));
            return;
        }
        confirm(title(transfer), R.string.file_drop_stop_confirm, R.string.file_drop_stop,
                () -> FileDropManager.get().cancel(transfer.id()));
    }

    /** Puts one question with one answer in front of the user. */
    @SuppressLint("InflateParams")
    private void confirm(String title, int message, int action, Runnable onConfirm) {
        View view = LayoutInflater.from(requireContext())
                .inflate(R.layout.dialog_simple_edit_text, null);

        ((TextView) view.findViewById(R.id.text_title_dialog)).setText(title);
        ((TextView) view.findViewById(R.id.text_label_dialog)).setText(message);
        view.findViewById(R.id.edit_text_dialog).setVisibility(View.GONE);

        AlertDialog dialog = new AlertDialog.Builder(requireContext(), R.style.AlertDialogTheme)
                .setView(view)
                .create();

        MaterialButton confirm = view.findViewById(R.id.btn_ok_dialog);
        confirm.setText(action);
        confirm.setOnClickListener(v -> {
            onConfirm.run();
            dialog.dismiss();
        });
        view.findViewById(R.id.btn_cancel_dialog).setOnClickListener(v -> dialog.dismiss());

        dialog.show();
    }

    private void copy(FileDropManager.Transfer transfer) {
        ClipboardManager clipboard =
                (ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("", transfer.text()));
        Toast.makeText(requireContext(), R.string.file_drop_copied, Toast.LENGTH_SHORT).show();
    }

    /**
     * Shows a text in full, which the one-line row title cannot. A secret one
     * opens masked and is shown only on request, as on the desktop.
     */
    @SuppressLint("InflateParams")
    private void showText(FileDropManager.Transfer transfer) {
        View view = LayoutInflater.from(requireContext())
                .inflate(R.layout.dialog_file_drop_text, null);

        ((TextView) view.findViewById(R.id.text_drop_title)).setText(transfer.secret()
                ? R.string.file_drop_secret_title
                : R.string.file_drop_text_dialog_title);
        ((TextView) view.findViewById(R.id.text_drop_peer)).setText(getString(transfer.outgoing()
                        ? R.string.file_drop_direction_sent
                        : R.string.file_drop_direction_received,
                transfer.peerName()));

        TextView body = view.findViewById(R.id.text_drop_body);
        MaterialButton toggle = view.findViewById(R.id.btn_drop_reveal);
        boolean[] shown = {!transfer.secret()};
        Runnable paint = () -> {
            body.setText(shown[0] ? transfer.text() : getString(R.string.file_drop_secret_mask));
            body.setTextIsSelectable(shown[0]);
            toggle.setText(shown[0] ? R.string.file_drop_hide : R.string.file_drop_show);
        };
        toggle.setVisibility(transfer.secret() ? View.VISIBLE : View.GONE);
        toggle.setOnClickListener(v -> {
            shown[0] = !shown[0];
            paint.run();
        });
        paint.run();

        AlertDialog dialog = new AlertDialog.Builder(requireContext(), R.style.AlertDialogTheme)
                .setView(view)
                .create();
        view.findViewById(R.id.btn_drop_copy).setOnClickListener(v -> copy(transfer));
        view.findViewById(R.id.btn_drop_close).setOnClickListener(v -> dialog.dismiss());
        dialog.show();
    }

    /**
     * A text snippet reads as the quoted text, a secret one as a placeholder;
     * files read as their top-level names.
     */
    private String title(FileDropManager.Transfer transfer) {
        if (transfer.isText()) {
            if (transfer.isSecretGone()) {
                return getString(R.string.file_drop_secret_unavailable);
            }
            if (transfer.secret()) {
                return getString(R.string.file_drop_secret_title);
            }
            return getString(R.string.file_drop_text_title, transfer.text());
        }
        String names = String.join(", ", transfer.entries());
        long more = transfer.entryCount() - transfer.entries().size();
        if (more > 0) {
            return getString(R.string.file_drop_title_more, names, more);
        }
        return names;
    }

    /** "214 MB", with the file count in front when the transfer is a set of files. */
    private String sizeLabel(FileDropManager.Transfer transfer) {
        String size = formatSize(transfer.totalSize());
        if (!Android.FileDropKindFiles.equals(transfer.kind())) {
            return size;
        }
        int count = (int) transfer.fileCount();
        return getResources().getQuantityString(R.plurals.file_drop_file_count, count, count)
                + " · " + size;
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        String[] units = {"KB", "MB", "GB", "TB"};
        double size = bytes;
        int unit = -1;
        do {
            size /= 1024;
            unit++;
        } while (size >= 1024 && unit < units.length - 1);

        if (size >= 10) {
            return String.format("%.0f %s", size, units[unit]);
        }
        return String.format("%.1f %s", size, units[unit]);
    }
}
