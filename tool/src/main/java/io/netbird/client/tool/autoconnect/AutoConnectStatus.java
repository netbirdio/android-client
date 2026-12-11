package io.netbird.client.tool.autoconnect;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * In-memory flag telling the UI and the foreground notification whether auto-connect is paused by
 * a manual override. Set by {@link AutoConnectController}; like the override itself it is gone on a
 * process restart.
 */
public final class AutoConnectStatus {
    /** Called, on whichever thread changed the flag, when it changes. */
    public interface Listener {
        void onPausedChanged();
    }

    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile boolean paused = false;

    private AutoConnectStatus() {
    }

    /** @return true while a manual override holds auto-connect off until the network changes */
    public static boolean isPaused() {
        return paused;
    }

    static void setPaused(boolean value) {
        if (paused != value) {
            paused = value;
            for (Listener listener : LISTENERS) {
                listener.onPausedChanged();
            }
        }
    }

    /** @param listener notified when {@link #isPaused()} changes */
    public static void addListener(Listener listener) {
        LISTENERS.add(listener);
    }

    /** @param listener a listener added earlier */
    public static void removeListener(Listener listener) {
        LISTENERS.remove(listener);
    }
}
