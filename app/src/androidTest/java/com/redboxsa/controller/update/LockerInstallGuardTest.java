package com.redboxsa.controller.update;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.pm.PackageInfo;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;

/**
 * The device restarting during a locker install. A restart is faked by saving an uptime higher than the real one
 * (the device cannot be rebooted inside a test).
 */
@RunWith(AndroidJUnit4.class)
public class LockerInstallGuardTest extends UpdateTestBase {

    private static final String URL = "https://example.com/download?filename=locker-new.apk";
    private static final String OTHER_URL = "https://example.com/download?filename=locker-newer.apk";

    private PackageInfo installed;
    private File download;
    private File savedLocker;
    private File savedLockerBackup;

    @Before
    public void setUp() throws Exception {
        installed = Updater.installedInfo(context);
        assertNotNull("this test needs a locker installed", installed);
        download = file("locker-download.apk");
        savedLocker = file("locker.apk");
        savedLockerBackup = file("test-locker-backup.apk");
        if (savedLocker.exists()) copy(savedLocker, savedLockerBackup);
        LockerInstallGuard.pendingApk(context).delete();
    }

    @After
    public void tearDown() throws Exception {
        download.delete();
        LockerInstallGuard.pendingApk(context).delete();
        if (savedLockerBackup.exists()) {
            copy(savedLockerBackup, savedLocker);
            savedLockerBackup.delete();
        } else {
            savedLocker.delete(); // there was none before the test
        }
    }

    /** Starts an install of a (fake) new apk and leaves its mark, as a device that dies mid-install does. */
    private void installStarted(boolean deviceRestarts) throws Exception {
        write(download, "new locker apk");
        LockerInstallGuard.markInstalling(context, URL, download, installed, installed);
        if (deviceRestarts) {
            prefs("locker_install").edit()
                    .putLong("installing_uptime", SystemClock.elapsedRealtime() + 60 * 60 * 1000L).commit();
        }
    }

    @Test
    public void noMarkNothingHappens() throws Exception {
        LockerInstallGuard.checkInterruptedInstall(context);
        assertTrue(events().isEmpty());
        assertFalse(LockerInstallGuard.crashedBefore(context, URL));
    }

    @Test
    public void controllerStoppedWithoutRestartIsNotACrash() throws Exception {
        installStarted(false);
        LockerInstallGuard.checkInterruptedInstall(context);
        assertTrue(lastEvent(), lastEvent().startsWith("LOCKER_INSTALL_INTERRUPTED"));
        assertEquals(0, LockerInstallGuard.crashes(context));
        assertFalse("normal flow keeps the apk", LockerInstallGuard.crashedBefore(context, URL));
    }

    @Test
    public void restartDuringInstallIsCountedAndTheApkKept() throws Exception {
        installStarted(true);
        LockerInstallGuard.checkInterruptedInstall(context);

        assertEquals(1, LockerInstallGuard.crashes(context));
        assertTrue(lastEvent(), lastEvent().startsWith("LOCKER_INSTALL_CRASHED") && lastEvent().contains("crash 1 of 3"));
        assertTrue(lastEvent(), lastEvent().contains("keeps running"));
        assertTrue("apk kept for the night try", LockerInstallGuard.pendingApk(context).isFile());
        assertTrue(LockerInstallGuard.crashedBefore(context, URL));
        assertNotNull("never again the same day", LockerInstallGuard.whyWait(context));
    }

    @Test
    public void threeRestartsGiveUp() throws Exception {
        for (int i = 0; i < 3; i++) {
            installStarted(true);
            LockerInstallGuard.checkInterruptedInstall(context);
        }
        assertEquals(3, LockerInstallGuard.crashes(context));
        assertTrue(lastEvent(), lastEvent().startsWith("LOCKER_INSTALL_GAVE_UP"));
        assertFalse(LockerInstallGuard.pendingApk(context).exists());
        assertTrue(LockerInstallGuard.whyWait(context), LockerInstallGuard.whyWait(context).contains("3 times"));
    }

    @Test
    public void anotherApkFromTheServerGoesBackToTheNormalFlow() throws Exception {
        installStarted(true);
        LockerInstallGuard.checkInterruptedInstall(context);

        assertFalse(LockerInstallGuard.crashedBefore(context, OTHER_URL));
        assertEquals(0, LockerInstallGuard.crashes(context));
        assertFalse(LockerInstallGuard.pendingApk(context).exists());
        assertTrue(lastEvent(), lastEvent().startsWith("LOCKER_INSTALL_CRASHES_CLEARED"));
    }

    @Test
    public void aNormalRestartResetsTheCount() throws Exception {
        installStarted(true);
        LockerInstallGuard.checkInterruptedInstall(context);
        // A later restart that is not an install: the uptime is lower than the one the last cycle saw.
        prefs("locker_install").edit()
                .putLong("crash_seen_uptime", SystemClock.elapsedRealtime() + 60 * 60 * 1000L).commit();
        LockerInstallGuard.checkInterruptedInstall(context);

        assertEquals(0, LockerInstallGuard.crashes(context));
        assertTrue(lastEvent(), lastEvent().startsWith("LOCKER_INSTALL_CRASHES_RESET"));
        assertTrue("still the special case (night try)", LockerInstallGuard.crashedBefore(context, URL));
    }

    @Test
    public void noRestartNoReset() throws Exception {
        installStarted(true);
        LockerInstallGuard.checkInterruptedInstall(context);
        LockerInstallGuard.checkInterruptedInstall(context);
        assertEquals(1, LockerInstallGuard.crashes(context));
    }

    @Test
    public void installThatFinishedBeforeTheRestartIsASuccess() throws Exception {
        lockerApkCopy("locker-download.apk"); // the apk now installed
        LockerInstallGuard.markInstalling(context, URL, download, installed, installed);
        prefs("locker_install").edit()
                .putLong("installing_uptime", SystemClock.elapsedRealtime() + 60 * 60 * 1000L).commit();
        LockerInstallGuard.checkInterruptedInstall(context);

        assertTrue(lastEvent(), lastEvent().startsWith("LOCKER_INSTALLED") && lastEvent().contains("had finished"));
        assertEquals(0, LockerInstallGuard.crashes(context));
        assertTrue("becomes the recovery copy", savedLocker.isFile());
        assertNull(prefs("locker_install").getString("installing_url", null));
    }
}
