/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.app.Application;
import android.os.SystemClock;
import android.util.Log;

/** Here, because the clock must be in place before any component takes a reading. */
public final class MuralisApplication extends Application {
    private static final String TAG = "MuralisApp";

    @Override
    public void onCreate() {
        super.onCreate();
        KioskRuntimeState.useClock(SystemClock::elapsedRealtime);
        Popup.useClock(SystemClock::elapsedRealtime);
        // After a force-stop, which cancels every alarm, job and sticky service, the system still
        // starts this process as HOME or for the admin receiver, and that is the only way back.
        // From Android 12 only device owners may start a foreground service here.
        if (KioskDeviceAdminReceiver.isDeviceOwner(this)) {
            try {
                KioskService.start(this);
            } catch (IllegalStateException refused) {
                Log.w(TAG, "Could not start the service from the process start", refused);
            }
        }
    }
}
