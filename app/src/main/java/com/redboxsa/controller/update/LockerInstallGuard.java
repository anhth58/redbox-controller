package com.redboxsa.controller.update;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/**
 * Special case only: a locker install the device does not survive (seen on an i.MX6 IPC that froze or restarted twice
 * while Android was compiling the new locker apk). The normal flow only sets and clears the "installing" mark below.
 *
 * - Around every locker install an "installing" mark is kept on disk (commit: it must survive a power cut).
 * - The mark still there at the next cycle means the install died with the device: the crash is counted, the apk kept,
 *   and the same apk is tried again only between 04:00 and 06:00, once a night; after 3 crashes it is not tried again
 *   until the device restarts for another reason (weekly reboot, power cut), which resets the count to 0.
 * - The old locker keeps running meanwhile: Android keeps the installed app when an update dies half-way.
 * - A different apk from the server starts over with the normal flow.
 * Every step is an EventLog event, so the server sees what happened on which locker and why.
 */
final class LockerInstallGuard {

    static final int MAX_CRASHES = 3;
    private static final int NIGHT_FROM_HOUR = 4;
    private static final int NIGHT_TO_HOUR = 6;
    /** One try a night: a crash at 04:10 reboots the device inside the window, and the 04:30 cycle must not try again. */
    private static final long MIN_GAP_MS = 12 * 60 * 60 * 1000L;
    private static final long BOOT_TIME_TOLERANCE_MS = 10 * 60 * 1000L;

    private LockerInstallGuard() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("locker_install", Context.MODE_PRIVATE);
    }

    /** Where an apk that crashed the device waits for its night retry. Not touched by the leftover clean-up. */
    static File pendingApk(Context context) {
        return new File(context.getFilesDir(), "locker-pending.apk");
    }

    /** Right before the install starts (after the apk is verified). */
    static void markInstalling(Context context, String apkUrl, File apk, PackageInfo installed, PackageInfo apkInfo) {
        try {
            markInstallingOrThrow(context, apkUrl, apk, installed, apkInfo);
        } catch (RuntimeException e) {
            // Called by the normal install flow: a problem here must never stop a normal install.
            Log.e(Updater.TAG, "Cannot mark the locker install", e);
        }
    }

    private static void markInstallingOrThrow(Context context, String apkUrl, File apk, PackageInfo installed, PackageInfo apkInfo) {
        prefs(context).edit()
                .putString("installing_url", apkUrl)
                .putString("installing_file", apk.getName())
                .putString("installing_from", installed == null ? "none" : Updater.versionOf(installed))
                .putString("installing_to", Updater.versionOf(apkInfo))
                .putLong("installing_at", System.currentTimeMillis())
                .putLong("installing_uptime", SystemClock.elapsedRealtime())
                .commit();
    }

    /** The installer answered (or the cycle ended): no longer in the middle of an install. */
    static void clearInstalling(Context context) {
        try {
            prefs(context).edit()
                    .remove("installing_url").remove("installing_file").remove("installing_from").remove("installing_to")
                    .remove("installing_at").remove("installing_uptime")
                    .commit();
        } catch (RuntimeException e) {
            Log.e(Updater.TAG, "Cannot clear the locker install mark", e);
        }
    }

    /**
     * First thing in a cycle, before leftover downloads are deleted: an "installing" mark still there means the last
     * install never got its answer. Logs what happened and, when the device restarted, counts the crash.
     * A restart for any other reason resets the count (see {@link #resetCrashesAfterRestart}).
     */
    static void checkInterruptedInstall(Context context) {
        boolean crashedNow = handleInstallMark(context);
        resetCrashesAfterRestart(context, crashedNow);
    }

    /**
     * A restart that was not a crash during an install (weekly reboot, power cut, someone switching the locker off and on)
     * gives the apk its {@link #MAX_CRASHES} night tries again. Restart = uptime lower than the last cycle saw; the wall
     * clock is not used for this, TimeSync may move it.
     */
    private static void resetCrashesAfterRestart(Context context, boolean crashedNow) {
        SharedPreferences prefs = prefs(context);
        String url = prefs.getString("crash_url", null);
        if (url == null) return;
        long uptime = SystemClock.elapsedRealtime();
        long seen = prefs.getLong("crash_seen_uptime", -1);
        int crashes = prefs.getInt("crash_count", 0);
        SharedPreferences.Editor editor = prefs.edit().putLong("crash_seen_uptime", uptime);
        if (!crashedNow && seen >= 0 && uptime < seen && crashes > 0) {
            editor.putInt("crash_count", 0);
            PackageInfo installed = Updater.installedInfo(context);
            EventLog.add(context, "LOCKER_INSTALL_CRASHES_RESET", "The device restarted, not during an install: the "
                    + crashes + " crash(es) while installing locker " + prefs.getString("crash_to", "?") + " (" + fileName(url)
                    + ") are reset to 0 of " + MAX_CRASHES + ". "
                    + (installed == null ? "No locker is installed now." : "Locker " + Updater.versionOf(installed) + " keeps running.")
                    + " Next try between " + NIGHT_FROM_HOUR + ":00 and " + NIGHT_TO_HOUR + ":00"
                    + (pendingApk(context).isFile() ? ", with the apk kept on the device." : ", downloading the apk again."));
        }
        editor.commit();
    }

    /** @return true when the mark showed that the device restarted during an install (a crash was counted). */
    private static boolean handleInstallMark(Context context) {
        SharedPreferences prefs = prefs(context);
        String url = prefs.getString("installing_url", null);
        if (url == null) return false;
        File apk = new File(context.getFilesDir(), prefs.getString("installing_file", ""));
        String from = prefs.getString("installing_from", "?");
        String to = prefs.getString("installing_to", "?");
        long at = prefs.getLong("installing_at", 0);
        long uptime = prefs.getLong("installing_uptime", 0);
        clearInstalling(context);

        long bootThen = at - uptime;
        long bootNow = System.currentTimeMillis() - SystemClock.elapsedRealtime();
        boolean restarted = SystemClock.elapsedRealtime() < uptime || Math.abs(bootNow - bootThen) > BOOT_TIME_TOLERANCE_MS;
        String what = "locker " + to + " (" + fileName(url) + ", started " + time(at) + ")";
        PackageInfo installed = Updater.installedInfo(context);

        if (apk.isFile() && installed != null && Updater.sameAsInstalled(context, apk)) {
            EventLog.add(context, "LOCKER_INSTALLED", to + ": the install of " + fileName(url) + " had finished before "
                    + (restarted ? "the device restarted" : "the controller stopped"));
            if (url.equals(prefs.getString("crash_url", null))) clearCrashes(context);
            // Same as a normal success: the apk that installed fine becomes the recovery copy.
            if (!apk.renameTo(new File(context.getFilesDir(), "locker.apk"))) apk.delete();
            return false;
        }
        String now = installed == null
                ? "No locker is installed now; the missing-locker recovery reinstalls one."
                : "Locker " + Updater.versionOf(installed) + " is still installed and keeps running.";
        if (!restarted) {
            // Only this app's process died (the device kept running): not the crash case, normal retry rules apply.
            EventLog.add(context, "LOCKER_INSTALL_INTERRUPTED", "The install of " + what
                    + " got no answer: the controller was stopped, the device did not restart. " + now);
            return false;
        }

        int crashes = url.equals(prefs.getString("crash_url", null)) ? prefs.getInt("crash_count", 0) + 1 : 1;
        prefs.edit().putString("crash_url", url).putString("crash_to", to).putInt("crash_count", crashes)
                .putLong("crash_last_try", at).commit();
        File pending = pendingApk(context);
        if (crashes >= MAX_CRASHES) {
            apk.delete();
            pending.delete();
            EventLog.add(context, "LOCKER_INSTALL_GAVE_UP", "The device restarted during the install of " + what
                    + ": crash " + crashes + " of " + MAX_CRASHES + ". This apk is not installed again until the device"
                    + " restarts for another reason or the server offers a different apk. " + now);
            return true;
        }
        boolean kept = apk.equals(pending) ? apk.isFile() : apk.isFile() && (!pending.exists() || pending.delete()) && apk.renameTo(pending);
        if (!kept) apk.delete();
        EventLog.add(context, "LOCKER_INSTALL_CRASHED", "The device restarted during the install of " + what
                + ": crash " + crashes + " of " + MAX_CRASHES + ". " + now + " Next try between "
                + NIGHT_FROM_HOUR + ":00 and " + NIGHT_TO_HOUR + ":00, at least 12 h after this one, "
                + (kept ? "with the apk kept on the device." : "downloading the apk again."));
        return true;
    }

    /**
     * Whether this apk is the special case: it made the device restart before. A different apk offered by the server
     * clears the old crashes (logged), and the normal flow takes it.
     */
    static boolean crashedBefore(Context context, String apkUrl) {
        try {
            return crashedBeforeOrThrow(context, apkUrl);
        } catch (RuntimeException e) {
            // Called on the normal flow's path: on any problem, the normal flow takes the apk.
            Log.e(Updater.TAG, "Cannot read the locker install crashes", e);
            return false;
        }
    }

    private static boolean crashedBeforeOrThrow(Context context, String apkUrl) {
        SharedPreferences prefs = prefs(context);
        String crashUrl = prefs.getString("crash_url", null);
        if (crashUrl == null) return false;
        if (crashUrl.equals(apkUrl)) return true;
        EventLog.add(context, "LOCKER_INSTALL_CRASHES_CLEARED", "The server now offers " + fileName(apkUrl) + ": the "
                + prefs.getInt("crash_count", 0) + " device restart(s) during the install of " + fileName(crashUrl)
                + " are forgotten and the new apk is installed the normal way.");
        clearCrashes(context);
        pendingApk(context).delete();
        return false;
    }

    static int crashes(Context context) {
        return prefs(context).getInt("crash_count", 0);
    }

    /** @return why the apk that crashed the device must not be tried now, or null when this cycle may try it. */
    static String whyWait(Context context) {
        int crashes = crashes(context);
        if (crashes >= MAX_CRASHES) {
            return "made the device restart " + crashes + " times while installing: not installed again until the device restarts for another reason, the current locker keeps running";
        }
        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        if (hour < NIGHT_FROM_HOUR || hour >= NIGHT_TO_HOUR) {
            return "made the device restart while installing (crash " + crashes + " of " + MAX_CRASHES
                    + "): waiting for " + NIGHT_FROM_HOUR + ":00-" + NIGHT_TO_HOUR + ":00 to try again";
        }
        long last = prefs(context).getLong("crash_last_try", 0);
        long since = System.currentTimeMillis() - last;
        if (since >= 0 && since < MIN_GAP_MS) {
            return "already tried at " + time(last) + " (crash " + crashes + " of " + MAX_CRASHES + "): next try tomorrow night";
        }
        return null;
    }

    /** A night retry starts now (kept on disk before the install, so a crash during it is not tried again tonight). */
    static void markRetry(Context context) {
        prefs(context).edit().putLong("crash_last_try", System.currentTimeMillis()).commit();
    }

    static void clearCrashes(Context context) {
        prefs(context).edit().remove("crash_url").remove("crash_to").remove("crash_count").remove("crash_last_try")
                .remove("crash_seen_uptime").commit();
    }

    static String fileName(String apkUrl) {
        try {
            String name = Uri.parse(apkUrl).getQueryParameter("filename");
            if (name != null && !name.isEmpty()) return name;
        } catch (RuntimeException ignored) {
            // Not a URL with a filename parameter: show it whole.
        }
        return apkUrl;
    }

    private static String time(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(ms));
    }
}
