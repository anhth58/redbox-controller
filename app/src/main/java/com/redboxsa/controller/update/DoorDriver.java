package com.redboxsa.controller.update;

import android.Manifest;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import com.redboxsa.controller.DeviceOwnerReceiver;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Turns the Zhilai door driver off and on for the locker app (ControllerProvider, method "door_driver"), so the
 * locker app's own door module can take UDP port 30000. The driver keeps the port while its process lives; both ways
 * of turning it off stop that process and keep it from starting again (also after a reboot), and both keep the
 * driver's data and settings, so turning it on again brings it back exactly as it was.
 * <ul>
 * <li>Android 11 (device owner): DevicePolicyManager.setApplicationHidden.</li>
 * <li>Android 6 (privileged system app, platform key): PackageManager.setApplicationEnabledSetting, which needs
 * CHANGE_COMPONENT_ENABLED_STATE.</li>
 * </ul>
 * Also hands the driver's daily logs to the locker app (Android 11: the locker app cannot read them itself).
 */
public final class DoorDriver {

    public static final String PACKAGE = "com.zhilai.commondriver";
    /** The driver's daily logs, e.g. /sdcard/zhilai/2026-12-10.txt. */
    static final String LOG_DIR = "/sdcard/zhilai";
    private static final Pattern DAILY_LOG = Pattern.compile("\\d{4}-\\d{2}-\\d{2}\\.txt");

    static final String ON = "on";
    static final String OFF = "off";
    static final String MISSING = "missing";

    private DoorDriver() {
    }

    /**
     * Runs "on", "off" or "status" and returns {"state": "on|off|missing", "changed": bool, "how": "...",
     * "error": "..."}. Never throws: a failure is in "error" and "state" is what the driver is now.
     */
    static synchronized JSONObject handle(Context context, String action) {
        String error = null;
        boolean changed = false;
        String before = state(context);
        try {
            if (OFF.equals(action) && ON.equals(before)) {
                changed = turn(context, false);
                if (!changed) error = "Android refused to turn the driver off";
            } else if (ON.equals(action) && OFF.equals(before)) {
                changed = turn(context, true);
                if (!changed) error = "Android refused to turn the driver on";
            } else if (!ON.equals(action) && !OFF.equals(action) && !"status".equals(action)) {
                error = "unknown action " + action;
            }
        } catch (RuntimeException e) {
            // SecurityException: not device owner (Android 11) or no CHANGE_COMPONENT_ENABLED_STATE (Android 6)
            error = e.toString();
        }
        String after = state(context);
        if (changed || error != null) {
            EventLog.add(context, "DOOR_DRIVER", message(action, before, after, how(context), error));
        }
        try {
            return new JSONObject()
                    .put("state", after)
                    .put("changed", changed)
                    .put("how", how(context))
                    .put("error", error == null ? JSONObject.NULL : error);
        } catch (JSONException e) {
            // Cannot happen with these values; the locker treats a missing answer as "not supported"
            return new JSONObject();
        }
    }

    static String message(String action, String before, String after, String how, String error) {
        if (error == null) {
            return OFF.equals(after)
                    ? "Zhilai door driver turned off (" + how + ") for the locker app's door module: its process is "
                    + "stopped, UDP port 30000 is free; its settings are kept"
                    : "Zhilai door driver turned on again (" + how + ") for the locker app: it starts on the next "
                    + "door command";
        }
        return "Could not turn the Zhilai door driver " + action + " (" + how + "): " + error + ". It stays "
                + before + " (now " + after + ")";
    }

    /** "on", "off" or "missing" (not installed). */
    static String state(Context context) {
        PackageManager pm = context.getPackageManager();
        try {
            // Hidden apps count as not installed unless asked for explicitly
            //noinspection deprecation
            pm.getApplicationInfo(PACKAGE, PackageManager.GET_UNINSTALLED_PACKAGES);
        } catch (PackageManager.NameNotFoundException e) {
            return MISSING;
        }
        if (State.isDeviceOwner(context) && dpm(context).isApplicationHidden(admin(context), PACKAGE)) return OFF;
        int setting = pm.getApplicationEnabledSetting(PACKAGE);
        boolean disabled = setting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                || setting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER;
        return disabled ? OFF : ON;
    }

    private static String how(Context context) {
        return State.isDeviceOwner(context) ? "device owner, hidden app" : "system app, disabled app";
    }

    private static boolean turn(Context context, boolean on) {
        if (State.isDeviceOwner(context)) {
            DevicePolicyManager dpm = dpm(context);
            dpm.setApplicationHidden(admin(context), PACKAGE, !on);
            if (on && OFF.equals(state(context))) {
                // Also disabled some other way: enable it too when allowed, or "on" would not run it
                try {
                    context.getPackageManager().setApplicationEnabledSetting(PACKAGE,
                            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, 0);
                } catch (SecurityException e) {
                    // Not platform-signed on Android 11: the state check below reports it
                }
            }
            return on == ON.equals(state(context));
        }
        // flags 0 (no DONT_KILL_APP): Android stops the driver's process, which frees its UDP port
        context.getPackageManager().setApplicationEnabledSetting(PACKAGE, on
                ? PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                : PackageManager.COMPONENT_ENABLED_STATE_DISABLED, 0);
        return on == ON.equals(state(context));
    }

    /**
     * Daily driver log files this controller can read, oldest first, or an error. On Android 11 the device owner
     * grants itself READ_EXTERNAL_STORAGE first (silent, no popup).
     */
    static JSONObject logFiles(Context context) {
        String error = null;
        List<String> names = new ArrayList<>();
        try {
            grantStorage(context);
            String[] all = new File(LOG_DIR).list();
            if (all == null) {
                error = LOG_DIR + " missing or not readable (storage permission "
                        + (canReadStorage(context) ? "granted" : "not granted") + ")";
            } else {
                for (String name : all) if (isDailyLog(name)) names.add(name);
                Collections.sort(names);
            }
        } catch (RuntimeException e) {
            error = e.toString();
        }
        try {
            return new JSONObject()
                    .put("files", new org.json.JSONArray(names))
                    .put("error", error == null ? JSONObject.NULL : error);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    /** Only a plain daily log name: never a path, so the locker app cannot read anything else. */
    static boolean isDailyLog(String name) {
        return name != null && DAILY_LOG.matcher(name).matches();
    }

    static File logFile(String name) {
        if (!isDailyLog(name)) throw new SecurityException("Not a driver daily log: " + name);
        return new File(LOG_DIR, name);
    }

    private static void grantStorage(Context context) {
        if (canReadStorage(context) || !State.isDeviceOwner(context)) return;
        boolean ok = dpm(context).setPermissionGrantState(admin(context), context.getPackageName(),
                Manifest.permission.READ_EXTERNAL_STORAGE, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED);
        EventLog.add(context, "DOOR_DRIVER", ok
                ? "Granted itself storage read (device owner, no popup) to hand the driver logs to the locker app"
                : "Could not grant itself storage read: the locker app cannot get the driver logs on this IPC");
    }

    private static boolean canReadStorage(Context context) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static DevicePolicyManager dpm(Context context) {
        return context.getSystemService(DevicePolicyManager.class);
    }

    private static ComponentName admin(Context context) {
        return new ComponentName(context, DeviceOwnerReceiver.class);
    }
}
