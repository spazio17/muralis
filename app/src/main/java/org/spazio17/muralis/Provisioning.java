/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.util.List;

/**
 * Android accepts a device owner only on a device with no accounts, during its setup or over adb
 * after a reset.
 */
final class Provisioning {

    static final String PLAY_STORE_PACKAGE = "com.android.vending";

    enum InstallSource {
        PLAY_STORE,
        SIDELOADED,
        OTHER_INSTALLER,
    }

    enum Advice {
        NONE,
        PLAY_INSTALL_NOT_PROVISIONED,
        SIDELOAD_NOT_PROVISIONED,
    }

    /**
     * DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE. A work profile has neither lock
     * task nor HOME.
     */
    static final int MODE_FULLY_MANAGED_DEVICE = 1;

    private Provisioning() {
    }

    /** Android 10 and 11 send no list, which leaves the choice to Muralis. */
    static boolean fullyManagedOffered(List<Integer> allowedModes) {
        return allowedModes == null || allowedModes.isEmpty()
                || allowedModes.contains(MODE_FULLY_MANAGED_DEVICE);
    }

    static InstallSource classify(String installerPackageName) {
        if (installerPackageName == null || installerPackageName.trim().isEmpty()) {
            return InstallSource.SIDELOADED;
        }
        if (PLAY_STORE_PACKAGE.equals(installerPackageName.trim())) {
            return InstallSource.PLAY_STORE;
        }
        return InstallSource.OTHER_INSTALLER;
    }

    static Advice adviceFor(InstallSource source, boolean deviceOwner) {
        if (deviceOwner) {
            return Advice.NONE;
        }
        if (source == InstallSource.PLAY_STORE) {
            return Advice.PLAY_INSTALL_NOT_PROVISIONED;
        }
        return Advice.SIDELOAD_NOT_PROVISIONED;
    }

    static Advice adviceForInstaller(String installerPackageName, boolean deviceOwner) {
        return adviceFor(classify(installerPackageName), deviceOwner);
    }
}
