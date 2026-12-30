/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.util.Arrays;
import java.util.Collections;

public final class ProvisioningTest {
    public static void main(String[] args) {
        testClassification();
        testAdviceIgnoresSourceWhenProvisioned();
        testAdviceDependsOnSourceWhenNotProvisioned();
        testFullyManagedOffered();
        System.out.println("ProvisioningTest passed");
    }

    private static void testFullyManagedOffered() {
        // Android 10 and 11 send no list: the mode is Muralis's to pick.
        require(Provisioning.fullyManagedOffered(null), "no list offers every mode");
        require(Provisioning.fullyManagedOffered(Collections.emptyList()),
                "an empty list offers every mode");
        // From Android 12 a QR enrolment offers the work profile (2) and fully managed (1).
        require(Provisioning.fullyManagedOffered(Arrays.asList(2, 1)),
                "a QR enrolment's list offers fully managed");
        require(Provisioning.fullyManagedOffered(Arrays.asList(1)),
                "fully managed alone is offered");
        require(!Provisioning.fullyManagedOffered(Arrays.asList(2)),
                "a work profile alone is not a kiosk");
        require(!Provisioning.fullyManagedOffered(Arrays.asList(2, 3)),
                "the two work profile modes are not a kiosk");
    }

    private static void testClassification() {
        require(Provisioning.classify("com.android.vending") == Provisioning.InstallSource.PLAY_STORE,
                "Play Store installer must classify as PLAY_STORE");

        // A sideloaded APK has no recorded installer; Android uses both spellings.
        require(Provisioning.classify(null) == Provisioning.InstallSource.SIDELOADED,
                "a null installer is a sideload");
        require(Provisioning.classify("") == Provisioning.InstallSource.SIDELOADED,
                "an empty installer is a sideload");
        require(Provisioning.classify("   ") == Provisioning.InstallSource.SIDELOADED,
                "a blank installer is a sideload");

        require(Provisioning.classify(" com.android.vending ")
                        == Provisioning.InstallSource.PLAY_STORE,
                "a padded Play installer name must still match");

        require(Provisioning.classify("com.huawei.appmarket")
                        == Provisioning.InstallSource.OTHER_INSTALLER,
                "a vendor store is OTHER_INSTALLER");
    }

    private static void testAdviceIgnoresSourceWhenProvisioned() {
        for (Provisioning.InstallSource source : Provisioning.InstallSource.values()) {
            require(Provisioning.adviceFor(source, true) == Provisioning.Advice.NONE,
                    "device owner must produce no advice, source=" + source);
        }
        require(Provisioning.adviceForInstaller("com.android.vending", true) == Provisioning.Advice.NONE,
                "device owner via Play must produce no advice");
    }

    private static void testAdviceDependsOnSourceWhenNotProvisioned() {
        require(Provisioning.adviceForInstaller("com.android.vending", false)
                        == Provisioning.Advice.PLAY_INSTALL_NOT_PROVISIONED,
                "an unprovisioned Play install needs the reset-and-enrol advice");

        require(Provisioning.adviceForInstaller(null, false)
                        == Provisioning.Advice.SIDELOAD_NOT_PROVISIONED,
                "an unprovisioned sideload needs the adb advice");
        require(Provisioning.adviceForInstaller("com.huawei.appmarket", false)
                        == Provisioning.Advice.SIDELOAD_NOT_PROVISIONED,
                "an unprovisioned vendor-store install needs the adb advice");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
