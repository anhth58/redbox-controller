package com.redboxsa.controller.update;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * ADB over the network (port 5555) after a boot or when the controller is opened, so a technician plugs a laptop into the
 * locker's LAN instead of the IPC's fragile USB port. No extra app or screen on the IPC.
 * <ul>
 * <li>Test lockers: on, and stays on.</li>
 * <li>Android 11 locker that is not device owner yet: on for 30 minutes, counted from the last boot or opening
 * (time to run {@code dpm set-device-owner}).</li>
 * <li>Production Android 6, and Android 11 device owner: never.</li>
 * </ul>
 * A port someone else opened (by hand, or persist.adb.tcp.port) is never touched. Works because these ROMs let apps set
 * system properties (SELinux disabled on Android 6, permissive on Android 11); a stricter ROM logs ADB_OPEN_FAILED.
 */
public final class RemoteAdb {

    private static final String PORT = "5555";
    static final long OPEN_MS = 30 * 60 * 1000L;
    /** Separate from UrlCommon's test list: this one changes nothing about which server a locker uses. */
    private static final List<String> TEST_UUIDS = Arrays.asList(
            "197c54c405e513f8", "866732032337033", "703b79c09208f3da", "d01baa87f9a13f0b", "4889a2aaa2716463");

    private RemoteAdb() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("remote_adb", Context.MODE_PRIVATE);
    }

    /**
     * BOOT_COMPLETED, on a background thread. Done here and not in the update cycle: the persisted 30-minute job may run
     * before BOOT_COMPLETED and would miss the boot. Needs no network.
     */
    public static synchronized void onBoot(Context context) {
        // The reboot itself closed any earlier window (service.* properties do not survive it).
        prefs(context).edit().remove("opened_elapsed").apply();
        open(context);
    }

    /** The controller was opened (MainActivity), on a background thread: same as a boot, and restarts a 30-minute window. */
    public static synchronized void onOpened(Context context) {
        open(context);
    }

    /** Closes a 30-minute window that has run out: by its own job 30 minutes after opening, and by every cycle as a backup. */
    static synchronized void closeIfDue(Context context) {
        long openedAt = prefs(context).getLong("opened_elapsed", 0);
        long now = SystemClock.elapsedRealtime();
        if (openedAt == 0) return;
        if (now < openedAt) { // rebooted without BOOT_COMPLETED reaching us: the port is already closed
            prefs(context).edit().remove("opened_elapsed").apply();
            return;
        }
        if (now - openedAt < OPEN_MS) return;
        // "0": no TCP port, adb over USB only.
        boolean ok = setPort("0");
        prefs(context).edit().remove("opened_elapsed").apply();
        EventLog.add(context, ok ? "ADB_CLOSED" : "ADB_CLOSE_FAILED", "port " + PORT + " after " + (now - openedAt) / 60000 + " min");
    }

    private static void open(Context context) {
        String uuid = Updater.deviceId(context);
        boolean test = TEST_UUIDS.contains(uuid);
        boolean temporary = !test && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !State.isDeviceOwner(context);
        if (!test && !temporary) return;
        if (portOf("service.adb.tcp.port") > 0 || portOf("persist.adb.tcp.port") > 0) {
            long openedAt = prefs(context).getLong("opened_elapsed", 0);
            long now = SystemClock.elapsedRealtime();
            if (temporary && openedAt > 0 && now >= openedAt) {
                // Our 30-minute window is running: opening the controller again starts it over.
                prefs(context).edit().putLong("opened_elapsed", now).apply();
                UpdateJobService.closeAdbLater(context, OPEN_MS);
                Log.i(Updater.TAG, "ADB window extended by " + OPEN_MS / 60000 + " min");
            } else {
                // A test locker, or a port someone else opened (by hand, persist.adb.tcp.port): leave it as it is.
                Log.i(Updater.TAG, "ADB over the network is already on; leaving it as it is");
            }
            return;
        }
        if (!setPort(PORT)) {
            EventLog.add(context, "ADB_OPEN_FAILED", "cannot set service.adb.tcp.port (ROM does not allow it)");
            return;
        }
        if (test) {
            EventLog.add(context, "ADB_OPENED", addresses() + ", test locker: stays open");
        } else {
            prefs(context).edit().putLong("opened_elapsed", SystemClock.elapsedRealtime()).apply();
            UpdateJobService.closeAdbLater(context, OPEN_MS);
            EventLog.add(context, "ADB_OPENED", addresses() + " for " + OPEN_MS / 60000 + " min: controller is not device owner yet");
        }
    }

    /** "192.168.1.21:5555 (eth0)": the IPC gets its LAN address by DHCP, so the technician needs it from the log. */
    private static String addresses() {
        StringBuilder out = new StringBuilder();
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (nic.isLoopback() || !nic.isUp()) continue;
                for (InetAddress address : Collections.list(nic.getInetAddresses())) {
                    if (!(address instanceof Inet4Address)) continue;
                    if (out.length() > 0) out.append(", ");
                    out.append(address.getHostAddress()).append(':').append(PORT).append(" (").append(nic.getName()).append(')');
                }
            }
        } catch (SocketException e) {
            Log.w(Updater.TAG, "Cannot list network addresses", e);
        }
        return out.length() > 0 ? out.toString() : "port " + PORT;
    }

    /** Sets the adb TCP port and restarts adbd so it takes effect; true when adbd runs with the new value. */
    private static boolean setPort(String port) {
        try {
            exec("setprop", "service.adb.tcp.port", port);
            if (!port.equals(getprop("service.adb.tcp.port"))) return false;
            exec("setprop", "ctl.stop", "adbd");
            Thread.sleep(1000);
            for (int i = 0; i < 3 && !"running".equals(getprop("init.svc.adbd")); i++) {
                exec("setprop", "ctl.start", "adbd"); // never leave adbd stopped: it is also the USB way in
                Thread.sleep(1000);
            }
            return "running".equals(getprop("init.svc.adbd"));
        } catch (IOException | InterruptedException e) {
            Log.w(Updater.TAG, "ADB port change failed", e);
            return false;
        }
    }

    private static int portOf(String property) {
        try {
            return Integer.parseInt(getprop(property));
        } catch (IOException | InterruptedException | NumberFormatException e) {
            return 0;
        }
    }

    private static void exec(String... command) throws IOException, InterruptedException {
        Runtime.getRuntime().exec(command).waitFor();
    }

    private static String getprop(String name) throws IOException, InterruptedException {
        Process process = Runtime.getRuntime().exec(new String[]{"getprop", name});
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line = reader.readLine();
            process.waitFor();
            return line == null ? "" : line.trim();
        }
    }
}
