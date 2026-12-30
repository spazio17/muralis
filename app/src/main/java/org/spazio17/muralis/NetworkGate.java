/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * NET_CAPABILITY_INTERNET, never NET_CAPABILITY_VALIDATED: a dashboard on a network without
 * internet would never validate.
 */
final class NetworkGate {
    private static final String TAG = "MuralisNetwork";

    static final long MAX_WAIT_MS = 60_000L;

    private final ConnectivityManager connectivity;
    private final Handler handler;
    private final Runnable work;
    private final String label;
    private ConnectivityManager.NetworkCallback callback;
    private boolean spent;

    private NetworkGate(ConnectivityManager connectivity, Handler handler, Runnable work,
            String label) {
        this.connectivity = connectivity;
        this.handler = handler;
        this.work = work;
        this.label = label;
    }

    static boolean isOnline(Context context) {
        ConnectivityManager connectivity = context.getSystemService(ConnectivityManager.class);
        return connectivity != null && hasUsableNetwork(connectivity);
    }

    private static boolean hasUsableNetwork(ConnectivityManager connectivity) {
        Network active = connectivity.getActiveNetwork();
        if (active == null) {
            return false;
        }
        NetworkCapabilities capabilities = connectivity.getNetworkCapabilities(active);
        return capabilities != null
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    static NetworkGate whenOnline(Context context, Handler handler, String label, Runnable work) {
        ConnectivityManager connectivity = context.getSystemService(ConnectivityManager.class);
        NetworkGate gate = new NetworkGate(connectivity, handler, work, label);
        if (connectivity == null || hasUsableNetwork(connectivity)) {
            gate.fire(connectivity == null ? "no ConnectivityManager" : "network already up");
            return gate;
        }
        Log.i(TAG, label + " is waiting for a network");
        gate.callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                gate.fire("network became available");
            }
        };
        try {
            connectivity.registerDefaultNetworkCallback(gate.callback);
        } catch (RuntimeException refused) {
            // Thrown when too many callbacks are registered.
            Log.w(TAG, "Could not watch for a network, continuing without waiting", refused);
            gate.callback = null;
            gate.fire("could not watch for a network");
            return gate;
        }
        handler.postDelayed(gate.timeout, MAX_WAIT_MS);
        return gate;
    }

    private final Runnable timeout = () -> fire("gave up waiting after " + MAX_WAIT_MS + "ms");

    private void fire(String reason) {
        onHandlerThread(() -> {
            if (spent) {
                return;
            }
            spent = true;
            release();
            Log.i(TAG, label + " starting: " + reason);
            work.run();
        });
    }

    boolean isPending() {
        return !spent;
    }

    void cancel() {
        onHandlerThread(() -> {
            if (spent) {
                return;
            }
            spent = true;
            release();
        });
    }

    private void onHandlerThread(Runnable action) {
        if (Looper.myLooper() == handler.getLooper()) {
            action.run();
        } else {
            handler.post(action);
        }
    }

    private void release() {
        handler.removeCallbacks(timeout);
        if (callback != null && connectivity != null) {
            try {
                connectivity.unregisterNetworkCallback(callback);
            } catch (IllegalArgumentException alreadyGone) {
            }
            callback = null;
        }
    }
}
