package com.redboxsa.controller.update;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.File;

/** The parts of DoorDriver that need no Android: which files the locker app may read, and the log lines. */
public class DoorDriverTest {

    @Test
    public void onlyPlainDailyLogNamesAreReadable() {
        assertTrue(DoorDriver.isDailyLog("2026-12-10.txt"));
        assertFalse(DoorDriver.isDailyLog(null));
        assertFalse(DoorDriver.isDailyLog(""));
        assertFalse(DoorDriver.isDailyLog("../2026-12-10.txt"));
        assertFalse(DoorDriver.isDailyLog("2026-12-10.txt/../../data"));
        assertFalse(DoorDriver.isDailyLog("config.xml"));
        assertFalse(DoorDriver.isDailyLog("2026-12-10.log"));
        assertFalse(DoorDriver.isDailyLog("2026-1-10.txt"));
    }

    @Test
    public void logFileStaysInTheDriverLogFolder() {
        assertEquals(new File("/sdcard/zhilai", "2026-12-10.txt"), DoorDriver.logFile("2026-12-10.txt"));
    }

    @Test
    public void logFileRefusesAnyOtherPath() {
        for (String name : new String[]{"../../data/data/x/shared_prefs/a.xml", "/etc/hosts", "a.txt"}) {
            try {
                DoorDriver.logFile(name);
                fail("read allowed: " + name);
            } catch (SecurityException expected) {
                assertTrue(expected.getMessage().contains(name));
            }
        }
    }

    @Test
    public void turnedOffLineSaysThePortIsFreeAndSettingsKept() {
        String line = DoorDriver.message("off", "on", "off", "device owner, hidden app", null);
        assertEquals("Zhilai door driver turned off (device owner, hidden app) for the locker app's door module: "
                + "its process is stopped, UDP port 30000 is free; its settings are kept", line);
    }

    @Test
    public void turnedOnLineSaysWhenItStarts() {
        String line = DoorDriver.message("on", "off", "on", "system app, disabled app", null);
        assertEquals("Zhilai door driver turned on again (system app, disabled app) for the locker app: it starts on "
                + "the next door command", line);
    }

    @Test
    public void failureLineSaysWhatStays() {
        String line = DoorDriver.message("off", "on", "on", "system app, disabled app",
                "java.lang.SecurityException: no permission");
        assertEquals("Could not turn the Zhilai door driver off (system app, disabled app): "
                + "java.lang.SecurityException: no permission. It stays on (now on)", line);
    }
}
