package com.redboxsa.controller.update;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.net.DatagramSocket;
import java.net.InetSocketAddress;

/**
 * Turns the real Zhilai driver off and on again on a TEST locker (Android 6: disabled app, Android 11: hidden app).
 * The locker cannot open doors while it runs (a few seconds); the driver is always turned on again at the end.
 */
@RunWith(AndroidJUnit4.class)
public class DoorDriverDeviceTest extends UpdateTestBase {

    @Before
    public void driverIsInstalledAndOn() {
        String state = DoorDriver.state(context);
        assertNotEquals("this test needs the Zhilai driver installed", DoorDriver.MISSING, state);
        if (DoorDriver.OFF.equals(state)) DoorDriver.handle(context, DoorDriver.ON);
        assertEquals(DoorDriver.ON, DoorDriver.state(context));
    }

    @After
    public void driverOnAgain() {
        DoorDriver.handle(context, DoorDriver.ON);
    }

    @Test
    public void offFreesPort30000AndOnBringsTheDriverBack() throws Exception {
        JSONObject off = DoorDriver.handle(context, DoorDriver.OFF);
        assertEquals(off.toString(), DoorDriver.OFF, off.getString("state"));
        assertTrue(off.toString(), off.getBoolean("changed"));
        assertTrue(off.toString(), off.isNull("error"));

        // Same bind as the locker app's door module (no SO_REUSEADDR): fails while the driver holds the port
        try (DatagramSocket socket = new DatagramSocket(null)) {
            socket.bind(new InetSocketAddress(30000));
        }

        JSONObject again = DoorDriver.handle(context, DoorDriver.OFF);
        assertEquals(again.toString(), DoorDriver.OFF, again.getString("state"));
        assertTrue("turning off twice changes nothing: " + again, !again.getBoolean("changed"));

        JSONObject on = DoorDriver.handle(context, DoorDriver.ON);
        assertEquals(on.toString(), DoorDriver.ON, on.getString("state"));
        assertTrue(on.toString(), on.getBoolean("changed"));
    }

    @Test
    public void statusChangesNothing() throws Exception {
        JSONObject status = DoorDriver.handle(context, "status");
        assertEquals(DoorDriver.ON, status.getString("state"));
        assertTrue(status.toString(), !status.getBoolean("changed"));
    }

    @Test
    public void driverLogsAreListed() throws Exception {
        JSONObject logs = DoorDriver.logFiles(context);
        assertTrue(logs.toString(), logs.isNull("error"));
        assertTrue("no daily driver log: " + logs, logs.getJSONArray("files").length() > 0);
    }
}
