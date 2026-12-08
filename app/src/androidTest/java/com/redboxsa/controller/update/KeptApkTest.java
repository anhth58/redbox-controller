package com.redboxsa.controller.update;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;

/** An apk that did not install is kept while the server offers the same url, so the next try costs no SIM data. */
@RunWith(AndroidJUnit4.class)
public class KeptApkTest extends UpdateTestBase {

    private static final String URL_A = "https://example.com/locker/download?filename=locker-a.apk&token=" + longToken();
    private static final String URL_B = "https://example.com/locker/download?filename=locker-b.apk";

    private File kept;
    private File download;

    private static String longToken() {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 50; i++) s.append("0123456789");
        return s.toString();
    }

    @org.junit.Before
    public void files() {
        kept = file(Updater.KEPT_LOCKER);
        download = file("test-download.apk");
        kept.delete();
        download.delete();
    }

    @After
    public void deleteFiles() {
        kept.delete();
        download.delete();
    }

    private void keepA() throws Exception {
        write(download, "apk A");
        Updater.keepApk(context, Updater.KEPT_LOCKER, URL_A, download);
    }

    @Test
    public void failedApkIsKeptAndUsedForTheSameUrl() throws Exception {
        keepA();
        assertFalse(download.exists());
        assertTrue(kept.isFile());
        assertTrue(lastEvent(), lastEvent().startsWith("APK_KEPT: locker: locker-a.apk was not installed"));
        assertFalse("the long url must not be logged", lastEvent().contains("token="));

        Updater.dropKeptApk(context, Updater.KEPT_LOCKER, URL_A); // still offered: stays
        assertTrue(kept.isFile());

        assertTrue(Updater.useKeptApk(context, Updater.KEPT_LOCKER, download));
        assertEquals("apk A", read(download));
        assertFalse(kept.exists());
        assertTrue(lastEvent(), lastEvent().startsWith("APK_KEPT_USED: locker: trying locker-a.apk again"));

        assertFalse("used once only", Updater.useKeptApk(context, Updater.KEPT_LOCKER, file("test-other.apk")));
    }

    @Test
    public void anotherApkFromTheServerDeletesTheKeptOne() throws Exception {
        keepA();
        Updater.dropKeptApk(context, Updater.KEPT_LOCKER, URL_B);
        assertFalse(kept.exists());
        assertEquals("APK_KEPT_DELETED: locker: the server now offers locker-b.apk: deleted the kept copy of locker-a.apk"
                + " that had failed to install", lastEvent());
        assertFalse(Updater.useKeptApk(context, Updater.KEPT_LOCKER, download));
    }

    @Test
    public void noUpdateFromTheServerDeletesTheKeptOne() throws Exception {
        keepA();
        Updater.dropKeptApk(context, Updater.KEPT_LOCKER, null);
        assertFalse(kept.exists());
        assertTrue(lastEvent(), lastEvent().startsWith("APK_KEPT_DELETED: locker: the server now offers no update"));
    }

    @Test
    public void nothingKeptLogsNothing() throws Exception {
        Updater.dropKeptApk(context, Updater.KEPT_LOCKER, URL_A);
        assertFalse(Updater.useKeptApk(context, Updater.KEPT_LOCKER, download));
        assertTrue(events().isEmpty());
    }

    @Test
    public void controllerAndLockerCopiesAreSeparate() throws Exception {
        keepA();
        Updater.dropKeptApk(context, Updater.KEPT_CONTROLLER, null);
        assertTrue("the controller check must not touch the locker copy", kept.isFile());
    }
}
