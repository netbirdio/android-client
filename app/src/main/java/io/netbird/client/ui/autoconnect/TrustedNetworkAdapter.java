package io.netbird.client.ui.autoconnect;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

import io.netbird.client.databinding.ListItemTrustedNetworkBinding;
import io.netbird.client.tool.autoconnect.TrustedNetwork;

/**
 * RecyclerView adapter listing trusted networks, each with a remove button.
 */
public class TrustedNetworkAdapter extends RecyclerView.Adapter<TrustedNetworkAdapter.NetworkViewHolder> {

    /**
     * Callback for the remove button.
     */
    public interface OnRemoveListener {
        /**
         * @param network the entry the user asked to remove
         */
        void onRemove(TrustedNetwork network);
    }

    private final List<TrustedNetwork> networks = new ArrayList<>();
    private final OnRemoveListener removeListener;

    /**
     * @param initial networks to show initially
     * @param removeListener called when a row's remove button is tapped
     */
    public TrustedNetworkAdapter(List<TrustedNetwork> initial, OnRemoveListener removeListener) {
        this.removeListener = removeListener;
        networks.addAll(initial);
    }

    /**
     * Replaces the displayed networks and refreshes the list.
     *
     * @param updated the new full list
     */
    public void submitList(List<TrustedNetwork> updated) {
        networks.clear();
        networks.addAll(updated);
        notifyDataSetChanged();
    }

    /**
     * @return a holder for a newly inflated row
     */
    @NonNull
    @Override
    public NetworkViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        ListItemTrustedNetworkBinding binding = ListItemTrustedNetworkBinding.inflate(
                LayoutInflater.from(parent.getContext()), parent, false);
        return new NetworkViewHolder(binding, removeListener);
    }

    /**
     * Binds the network at the position to the holder.
     */
    @Override
    public void onBindViewHolder(@NonNull NetworkViewHolder holder, int position) {
        holder.bind(networks.get(position));
    }

    /**
     * @return the number of networks shown
     */
    @Override
    public int getItemCount() {
        return networks.size();
    }

    /**
     * Holds the views of one trusted-network row.
     */
    static class NetworkViewHolder extends RecyclerView.ViewHolder {
        private final ListItemTrustedNetworkBinding binding;
        private final OnRemoveListener removeListener;

        /**
         * @param binding the row binding
         * @param removeListener called when the remove button is tapped
         */
        NetworkViewHolder(ListItemTrustedNetworkBinding binding, OnRemoveListener removeListener) {
            super(binding.getRoot());
            this.binding = binding;
            this.removeListener = removeListener;
        }

        /**
         * Shows the SSID (or BSSID if there is none) as the title and the BSSID as a subtitle when both exist.
         *
         * @param network the entry to display
         */
        void bind(TrustedNetwork network) {
            String primary = network.ssid != null ? network.ssid : network.bssid;
            binding.textNetworkPrimary.setText(primary);

            if (network.ssid != null && network.bssid != null) {
                binding.textNetworkSecondary.setText(network.bssid);
                binding.textNetworkSecondary.setVisibility(View.VISIBLE);
            } else {
                binding.textNetworkSecondary.setVisibility(View.GONE);
            }

            binding.btnRemoveNetwork.setOnClickListener(v -> removeListener.onRemove(network));
        }
    }
}
