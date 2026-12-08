package com.redboxsa.controller.update;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.pm.PackageInfo;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;

/** The controller's main job: check an apk, then install the locker in place, the old one running until it is replaced. */
@RunWith(AndroidJUnit4.class)
public class LockerInstallTest extends UpdateTestBase {

    @After
    public void deleteCopies() {
        file("test-locker.apk").delete();
        file("test-controller.apk").delete();
    }

    @Test
    public void verifyAcceptsTheLockerApk() throws Exception {
        PackageInfo info = Updater.verify(context, lockerApkCopy("test-locker.apk"), Updater.LOCKER_PACKAGE);
        assertEquals(Updater.LOCKER_PACKAGE, info.packageName);
    }

    @Test
    public void verifyRejectsATruncatedApk() throws Exception {
        File apk = lockerApkCopy("test-locker.apk");
        byte[] bytes = okio.Okio.buffer(okio.Okio.source(apk)).readByteArray();
        write(apk, Arrays.copyOf(bytes, bytes.length / 2));
        try {
            Updater.verify(context, apk, Updater.LOCKER_PACKAGE);
            fail("a half apk was accepted");
        } catch (IOException expected) {
            // ok
        }
    }

    @Test
    public void verifyRejectsAnotherPackage() throws Exception {
        File apk = file("test-controller.apk");
        copy(new File(context.getApplicationInfo().sourceDir), apk);
        try {
            Updater.verify(context, apk, Updater.LOCKER_PACKAGE);
            fail("the controller apk was accepted as the locker");
        } catch (IOException expected) {
            // ok
        }
    }

    /** Real install through Android's installer (same apk again, versionCode 4 over 4): what an update does. */
    @Test
    @SuppressWarnings("deprecation")
    public void installsTheLockerInPlace() throws Exception {
        PackageInfo before = Updater.installedInfo(context);
        assertNotNull("this test needs a locker installed", before);
        File apk = lockerApkCopy("test-locker.apk");
        PackageInfo info = Updater.verify(context, apk, Updater.LOCKER_PACKAGE);

        assertTrue("install failed: " + events(), Updater.installLocker(context, apk, info));

        PackageInfo after = Updater.installedInfo(context);
        assertNotNull("the locker is gone after the install", after);
        assertEquals(before.versionCode, after.versionCode);
        assertTrue(events().toString(), events().contains("LOCKER_INSTALLED: " + Updater.versionOf(info)));
    }
}
