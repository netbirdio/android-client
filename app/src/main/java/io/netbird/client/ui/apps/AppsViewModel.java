package io.netbird.client.ui.apps;

import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;

/**
 * Carries a request to show the Files half of the Apps screen from the
 * activity, which only knows the bottom navigation, to the fragment that owns
 * the switch. Activity scoped, so the request survives until the fragment is
 * there to take it.
 */
public class AppsViewModel extends ViewModel {

    private final MutableLiveData<Boolean> filesRequested = new MutableLiveData<>(false);

    public LiveData<Boolean> filesRequested() {
        return filesRequested;
    }

    public void requestFiles() {
        filesRequested.setValue(true);
    }

    /** Marks the request handled, so a recreated view does not act on it again. */
    public void consumeFilesRequest() {
        filesRequested.setValue(false);
    }
}
