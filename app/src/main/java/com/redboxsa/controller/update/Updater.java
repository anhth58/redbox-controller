package com.redboxsa.controller.update;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;
import android.net.Uri;
import android.provider.Settings;
import android.telephony.TelephonyManager;
import android.util.Log;

import com.redboxsa.controller.BuildConfig;
import com.redboxsa.controller.common.UrlCommon;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import okio.BufferedSink;
import okio.Okio;

/**
 * One update cycle, run by {@link UpdateJobService} every 30 minutes:
 * 1. locker missing (e.g. a failed earlier update) -> reinstall it from the last verified apk, no network needed;
 * 2. update this controller when the server offers a newer one;
 * 3. update / install the locker app.
 * Cycles run one at a time on a single thread, so two installs never overlap.
 */
public final class Updater {

    public static final String TAG = "Controller";
    static final String LOCKER_PACKAGE = "com.redbox.locker";

    private static final int REINSTALL_ATTEMPTS = 3;
    private static final long REINSTALL_PAUSE_MS = 5_000;
    private static final long LAUNCH_AGAIN_AFTER_INSTALL_MS = 10_000;

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    static final AtomicBoolean BUSY = new AtomicBoolean();

    private Updater() {
    }

    /** Starts a cycle unless one is already running; {@code done} runs when it ends either way. */
    static void runAsync(Context context, Runnable done) {
        Context app = context.getApplicationContext();
        if (!BUSY.compareAndSet(false, true)) {
            Log.i(TAG, "Check already running");
            done.run();
            return;
        }
        WORKER.execute(() -> {
            try {
                runOnce(app);
            } catch (Throwable t) {
                Log.e(TAG, "Update cycle failed", t);
            } finally {
                BUSY.set(false);
                done.run();
            }
        });
    }

    public static void launchLocker(Context context) {
        Intent intent = context.getPackageManager().getLaunchIntentForPackage(LOCKER_PACKAGE);
        if (intent == null) {
            Log.w(TAG, "Locker not installed, nothing to open");
            return;
        }
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    /**
     * After an install: Android reports success a moment before its last clean-up step force-stops the package again
     * ("pkg removed"), which killed a locker opened at once (seen on Android 6: the locker stayed off screen for hours).
     * Open it now and once more after that step; a second open of a running locker only brings it to the front.
     */
    private static void launchLockerAfterInstall(Context context) throws InterruptedException {
        launchLocker(context);
        Thread.sleep(LAUNCH_AGAIN_AFTER_INSTALL_MS);
        launchLocker(context);
    }

    private static void runOnce(Context context) throws InterruptedException {
        try {
            // Before the clean-up below: an install the device did not survive keeps its apk for the night retry.
            LockerInstallGuard.checkInterruptedInstall(context);
        } catch (Exception e) {
            Log.e(TAG, "Checking for an interrupted locker install failed", e);
        }
        // Finished files left by a cycle killed mid-way (reboot, power loss). Never locker.apk / locker-backup.apk (recovery
        // copies), and never the .part files: those are resumed, so a weak SIM connection does not pay for the same bytes twice.
        for (String name : new String[]{Delta.patchFile(context.getPackageName()), Delta.patchFile(LOCKER_PACKAGE),
                "controller.apk", "locker-download.apk"}) {
            new File(context.getFilesDir(), name).delete();
        }
        File savedLocker = new File(context.getFilesDir(), "locker.apk");
        if (!isInstalled(context, LOCKER_PACKAGE) && savedLocker.exists()) {
            EventLog.add(context, "LOCKER_MISSING", "reinstalling the last locker that installed fine");
            reinstallLocker(context, savedLocker);
        }

        String uuid = deviceId(context);
        Log.i(TAG, "Check: controller " + BuildConfig.VERSION_CODE + ", uuid " + uuid + ", server " + server(context, uuid));
        try {
            // Offline, before anything that can take long: the after-boot ADB window must not outlive its 30 minutes.
            RemoteAdb.closeIfDue(context);
        } catch (Exception e) {
            Log.e(TAG, "Remote ADB step failed", e);
        }
        String error = null;
        // Each step catches everything: a failure in one never skips the locker update.
        // New features go after updateLocker(), in their own try/catch.
        try {
            updateSelf(context, uuid);
        } catch (Exception e) {
            Log.e(TAG, "Controller update check failed", e);
            error = "controller: " + e;
        }
        try {
            updateLocker(context, uuid, savedLocker);
        } catch (Exception e) {
            Log.e(TAG, "Locker update check failed", e);
            error = (error == null ? "" : error + "; ") + "locker: " + e;
        }
        try {
            // Every cycle (30 min): a locker left in the background (killed by an install, closed, covered by another app)
            // comes back on screen. Already in front, this changes nothing: its singleTop MainActivity keeps its screen.
            launchLocker(context);
        } catch (Exception e) {
            Log.e(TAG, "Bringing the locker to the front failed", e);
        }
        try {
            TimeSync.run(context);
        } catch (Exception e) {
            Log.e(TAG, "Time sync failed", e);
        }
        State.setLastCheck(context, error);
        try {
            EventLog.upload(context, uuid, State.token(context));
        } catch (Exception e) {
            Log.w(TAG, "Event log upload failed, kept for next cycle: " + e);
        }
    }

    /**
     * Token API first (locker token); the old token-less API when the locker has not handed over a token yet,
     * or the token API fails or is not deployed yet.
     */
    private static JSONObject versionApi(Context context, String uuid, String tokenPath, String oldPath, String query) throws IOException, JSONException {
        String token = State.token(context);
        if (token != null) {
            boolean rejected = false;
            try {
                JSONObject response = Http.getJson(context, server(context, uuid) + tokenPath + query, token);
                if (data(response) != null) {
                    State.setTokenRejected(context, false);
                    return response;
                }
                Log.w(TAG, "Token API answered without data, using the old API");
            } catch (IOException | JSONException e) {
                rejected = e instanceof Http.StatusException
                        && (((Http.StatusException) e).code == 401 || ((Http.StatusException) e).code == 403);
                Log.w(TAG, "Token API failed, using the old API: " + e);
            }
            State.setTokenRejected(context, rejected);
        }
        return Http.getJson(context, server(context, uuid) + oldPath + query, null);
    }

    private static void updateSelf(Context context, String uuid) throws IOException, JSONException, InterruptedException {
        JSONObject data = data(versionApi(context, uuid, UrlCommon.CONTROLLER_VERSION, UrlCommon.CHECK_FOR_SELF_UPDATE,
                "?current_version=" + BuildConfig.VERSION_CODE + "&uuid=" + Uri.encode(uuid)));
        if (data == null) return;
        State.setControllerLatest(context, data.optInt("new_version"));
        State.setServerTimeZone(context, data.optString("timezone", null));
        boolean offered = data.optInt("new_version") > BuildConfig.VERSION_CODE && approved(data);
        dropKeptApk(context, KEPT_CONTROLLER, offered ? data.optString("apk_url") : null);
        if (!offered) return;
        String apkUrl = data.getString("apk_url");
        if (Http.fetchedRecently(context, apkUrl, Http.REFETCH_AFTER_MS)) {
            Log.i(TAG, "Controller apk already fetched in the last 24 h, not again: " + apkUrl);
            return;
        }

        File apk = new File(context.getFilesDir(), "controller.apk");
        try {
            if (!useKeptApk(context, KEPT_CONTROLLER, apk) && !Delta.build(context, data, context.getPackageName(), apk)) {
                Http.download(context, apkUrl, apk);
            }
            Http.markFetched(context, apkUrl);
            PackageInfo info = verify(context, apk, context.getPackageName());
            // Guards against an endless download/install loop when the server number and the apk disagree.
            if (info.versionCode <= BuildConfig.VERSION_CODE) {
                EventLog.add(context, "CONTROLLER_UPDATE_SKIPPED", "server offers " + data.optInt("new_version")
                        + " but the apk is versionCode " + info.versionCode);
                return;
            }
            EventLog.add(context, "CONTROLLER_UPDATE", BuildConfig.VERSION_CODE + " -> " + info.versionCode);
            // On success Android kills this process here; AutoStartReceiver (MY_PACKAGE_REPLACED) restarts the job.
            Installer.install(context, apk);
            EventLog.add(context, "CONTROLLER_UPDATE_FAILED", "install refused, see INSTALL_FAILED");
            keepApk(context, KEPT_CONTROLLER, apkUrl, apk);
        } catch (IOException e) {
            EventLog.add(context, "CONTROLLER_UPDATE_FAILED", String.valueOf(e.getMessage()));
            throw e;
        } finally {
            apk.delete();
        }
    }

    @SuppressWarnings("deprecation")
    private static void updateLocker(Context context, String uuid, File savedLocker) throws IOException, JSONException, InterruptedException {
        JSONObject data = data(versionApi(context, uuid, UrlCommon.LOCKER_VERSION, UrlCommon.CHECK_FOR_UPDATE,
                "?uuid=" + Uri.encode(uuid)));
        if (data == null) return;
        State.setServerTimeZone(context, data.optString("timezone", null));

        PackageInfo installed = installedInfo(context);
        boolean newVersion = data.optInt("current_version") != data.optInt("new_version") && approved(data);
        String apkUrl = data.optString("apk_url");
        // A missing locker is retried every 2 h (a power cut between download and install must not leave it down for a day).
        long refetchAfter = installed == null ? 2 * 60 * 60 * 1000L : Http.REFETCH_AFTER_MS;
        dropKeptApk(context, KEPT_LOCKER, installed == null || newVersion ? apkUrl : null);
        if (installed != null && newVersion && LockerInstallGuard.crashedBefore(context, apkUrl)) {
            // Special case: this apk made the device restart while installing (LockerInstallGuard).
            retryAfterCrash(context, apkUrl, installed, savedLocker);
        } else if ((installed == null || newVersion) && Http.fetchedRecently(context, apkUrl, refetchAfter)) {
            Log.i(TAG, "Locker apk already fetched recently, not again: " + apkUrl);
        } else if (installed == null || newVersion) {
            File download = new File(context.getFilesDir(), "locker-download.apk");
            try {
                if (!useKeptApk(context, KEPT_LOCKER, download)
                        && (installed == null || !Delta.build(context, data, LOCKER_PACKAGE, download))) {
                    Http.download(context, data.getString("apk_url"), download);
                }
                Http.markFetched(context, apkUrl);
                PackageInfo apk = verify(context, download, LOCKER_PACKAGE);
                LockerInstallGuard.markInstalling(context, apkUrl, download, installed, apk);
                if (installed != null && sameAsInstalled(context, download)) {
                    // Server still reports an old version: reinstalling would only kill the running locker.
                    EventLog.add(context, "LOCKER_UPDATE_SKIPPED", "apk " + apk.versionName + " is already installed");
                } else {
                    EventLog.add(context, "LOCKER_UPDATE", (installed == null ? "not installed" : versionOf(installed))
                            + " -> " + versionOf(apk));
                    if (!installLocker(context, download, apk)) {
                        keepApk(context, KEPT_LOCKER, apkUrl, download);
                    } else if (!download.renameTo(savedLocker)) {
                        // Only an apk that installed fine on this device becomes the recovery copy.
                        Log.w(TAG, "Cannot save " + savedLocker);
                    }
                }
            } catch (IOException e) {
                EventLog.add(context, "LOCKER_UPDATE_FAILED", String.valueOf(e.getMessage()));
                throw e;
            } finally {
                LockerInstallGuard.clearInstalling(context);
                download.delete();
            }
        }
        if (data.optBoolean("start_app")) launchLocker(context);
    }

    /**
     * The apk made the device restart while installing: tried again only in the night window, once a night, from the
     * copy kept on the device; never after {@link LockerInstallGuard#MAX_CRASHES} crashes. The old locker keeps running.
     */
    private static void retryAfterCrash(Context context, String apkUrl, PackageInfo installed, File savedLocker)
            throws IOException, InterruptedException {
        String name = LockerInstallGuard.fileName(apkUrl);
        String wait = LockerInstallGuard.whyWait(context);
        if (wait != null) {
            Log.i(TAG, "Locker apk " + name + " " + wait);
            return;
        }
        File apk = LockerInstallGuard.pendingApk(context);
        try {
            if (!apk.isFile()) Http.download(context, apkUrl, apk);
            PackageInfo info = verify(context, apk, LOCKER_PACKAGE);
            LockerInstallGuard.markRetry(context);
            int crashes = LockerInstallGuard.crashes(context);
            EventLog.add(context, "LOCKER_INSTALL_RETRY", "Night try " + (crashes + 1) + " of " + LockerInstallGuard.MAX_CRASHES
                    + ": " + versionOf(installed) + " -> " + versionOf(info) + " (" + name + "); the device restarted during "
                    + crashes + " earlier install(s) of this apk since its last normal restart");
            LockerInstallGuard.markInstalling(context, apkUrl, apk, installed, info);
            if (installLocker(context, apk, info)) {
                LockerInstallGuard.clearCrashes(context);
                if (!apk.renameTo(savedLocker)) Log.w(TAG, "Cannot save " + savedLocker);
            } else {
                EventLog.add(context, "LOCKER_INSTALL_RETRY_FAILED", "Android refused " + name + " (see INSTALL_FAILED); "
                        + versionOf(installed) + " keeps running, next try tomorrow night");
            }
        } catch (IOException e) {
            // A broken kept copy is downloaded again for the next night.
            apk.delete();
            EventLog.add(context, "LOCKER_UPDATE_FAILED", "night try of " + name + ": " + e.getMessage());
            throw e;
        } finally {
            LockerInstallGuard.clearInstalling(context);
        }
    }

    /*
     * An apk that downloaded fine but that Android refused to install is kept, so the next try (24 h later, or 2 h for a
     * missing locker) does not pay for the same SIM data again. Kept only while the server offers the same apk_url.
     */
    static final String KEPT_LOCKER = "locker-failed.apk";
    static final String KEPT_CONTROLLER = "controller-failed.apk";

    private static String what(String keptName) {
        return KEPT_LOCKER.equals(keptName) ? "locker" : "controller";
    }

    private static SharedPreferences keptPrefs(Context context) {
        return context.getSharedPreferences("kept_apk", Context.MODE_PRIVATE);
    }

    static void keepApk(Context context, String name, String url, File apk) {
        if (!apk.renameTo(new File(context.getFilesDir(), name))) return;
        keptPrefs(context).edit().putString(name, url).commit();
        EventLog.add(context, "APK_KEPT", what(name) + ": " + LockerInstallGuard.fileName(url) + " was not installed: kept on the device,"
                + " the next try installs it without downloading it again");
    }

    /** @return true when the kept apk is now {@code target} (dropKeptApk already checked it is the offered one) */
    static boolean useKeptApk(Context context, String name, File target) {
        File kept = new File(context.getFilesDir(), name);
        String url = keptPrefs(context).getString(name, null);
        if (url == null || !kept.isFile() || !kept.renameTo(target)) return false;
        keptPrefs(context).edit().remove(name).commit();
        EventLog.add(context, "APK_KEPT_USED", what(name) + ": trying " + LockerInstallGuard.fileName(url)
                + " again from the copy kept after its failed install, no download");
        return true;
    }

    /** Deletes the kept apk unless the server still offers it ({@code offeredUrl} null: no update offered). */
    static void dropKeptApk(Context context, String name, String offeredUrl) {
        File kept = new File(context.getFilesDir(), name);
        String url = keptPrefs(context).getString(name, null);
        if (url == null) {
            kept.delete(); // nothing says which apk it is
            return;
        }
        if (url.equals(offeredUrl) && kept.isFile()) return;
        boolean deleted = kept.delete();
        keptPrefs(context).edit().remove(name).commit();
        if (deleted) EventLog.add(context, "APK_KEPT_DELETED", what(name) + ": the server now offers "
                + (offeredUrl == null ? "no update" : LockerInstallGuard.fileName(offeredUrl))
                + ": deleted the kept copy of " + LockerInstallGuard.fileName(url) + " that had failed to install");
    }

    @SuppressWarnings("deprecation")
    static String versionOf(PackageInfo info) {
        return info.versionName + " (" + info.versionCode + ")";
    }

    /** Recovery path: the locker is missing, so a plain install is all it takes. */
    private static void reinstallLocker(Context context, File apk) throws InterruptedException {
        if (installWithRetries(context, apk)) {
            EventLog.add(context, "LOCKER_REINSTALLED", "from the saved apk");
            launchLockerAfterInstall(context);
        } else {
            EventLog.add(context, "LOCKER_STILL_MISSING", "retrying from the saved apk next cycle");
        }
    }

    /**
     * Replaces the locker in place. Removes it first only for a real downgrade (Android refuses an older versionCode),
     * after copying the running apk aside so the locker can always be put back if the new one does not install.
     */
    @SuppressWarnings("deprecation")
    static boolean installLocker(Context context, File apk, PackageInfo apkInfo) throws InterruptedException, IOException {
        int status = install(context, apk);
        PackageInfo current = installedInfo(context);
        // Only Android's downgrade refusal (INCOMPATIBLE) for a lower versionCode: any other failure (no install permission,
        // storage, ...) would make the reinstall fail too, so the running locker is never removed for it.
        if (status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE && current != null && apkInfo.versionCode < current.versionCode) {
            File backup = new File(context.getFilesDir(), "locker-backup.apk");
            try {
                copy(new File(current.applicationInfo.sourceDir), backup);
                EventLog.add(context, "LOCKER_DOWNGRADE", versionOf(current) + " -> " + versionOf(apkInfo) + ": uninstalling first");
                Installer.uninstall(context, LOCKER_PACKAGE);
                if (installWithRetries(context, apk)) {
                    status = PackageInstaller.STATUS_SUCCESS;
                } else if (installWithRetries(context, backup)) {
                    EventLog.add(context, "LOCKER_RESTORED", "new locker would not install; " + versionOf(current) + " put back");
                } else {
                    EventLog.add(context, "LOCKER_STILL_MISSING", "could not restore " + versionOf(current) + "; retrying next cycle");
                }
            } finally {
                backup.delete();
            }
        }
        if (status == PackageInstaller.STATUS_SUCCESS) EventLog.add(context, "LOCKER_INSTALLED", versionOf(apkInfo));
        // Installing replaces the running locker (or brings back the old one): put it on screen again.
        launchLockerAfterInstall(context);
        return status == PackageInstaller.STATUS_SUCCESS;
    }

    private static boolean installWithRetries(Context context, File apk) throws InterruptedException {
        for (int attempt = 1; attempt <= REINSTALL_ATTEMPTS; attempt++) {
            if (attempt > 1) Thread.sleep(REINSTALL_PAUSE_MS);
            if (install(context, apk) == PackageInstaller.STATUS_SUCCESS) return true;
        }
        return false;
    }

    static PackageInfo installedInfo(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(LOCKER_PACKAGE, 0);
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    private static void copy(File from, File to) throws IOException {
        try (BufferedSink sink = Okio.buffer(Okio.sink(to))) {
            sink.writeAll(Okio.source(from));
        }
    }

    private static int install(Context context, File apk) throws InterruptedException {
        try {
            return Installer.install(context, apk);
        } catch (IOException e) {
            Log.e(TAG, "Install failed: " + apk, e);
            return PackageInstaller.STATUS_FAILURE;
        }
    }

    /** Rejects truncated files and foreign apks before anything is installed or removed. */
    @SuppressWarnings("deprecation")
    static PackageInfo verify(Context context, File apk, String expectedPackage) throws IOException {
        PackageManager pm = context.getPackageManager();
        PackageInfo archive = pm.getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNATURES);
        if (archive == null) throw new IOException("Not a valid apk: " + apk);
        if (!expectedPackage.equals(archive.packageName)) {
            throw new IOException("Expected " + expectedPackage + " but apk is " + archive.packageName);
        }
        // Locker and controller share one signing key, so this app's own signature is the reference.
        PackageInfo self;
        try {
            self = pm.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNATURES);
        } catch (PackageManager.NameNotFoundException e) {
            throw new IllegalStateException(e);
        }
        if (!Arrays.equals(self.signatures, archive.signatures)) {
            throw new IOException("Signing key of " + archive.packageName + " apk does not match");
        }
        return archive;
    }

    static boolean sameAsInstalled(Context context, File apk) {
        try {
            File installed = new File(context.getPackageManager().getApplicationInfo(LOCKER_PACKAGE, 0).sourceDir);
            return Arrays.equals(sha256(installed), sha256(apk));
        } catch (Exception e) {
            return false;
        }
    }

    static String hex(byte[] bytes) {
        StringBuilder s = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) s.append(String.format("%02x", b));
        return s.toString();
    }

    static byte[] sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            for (int n; (n = in.read(buffer)) != -1; ) digest.update(buffer, 0, n);
        }
        return digest.digest();
    }

    private static boolean isInstalled(Context context, String packageName) {
        try {
            context.getPackageManager().getPackageInfo(packageName, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private static JSONObject data(JSONObject response) {
        return response.optBoolean("state") ? response.optJSONObject("data") : null;
    }

    /** Production for every locker; dev or stage only for the test lockers (see UrlCommon.server). */
    static String server(Context context, String uuid) {
        return UrlCommon.server(uuid, State.lockerServer(context));
    }

    private static boolean approved(JSONObject data) {
        return data.optBoolean("auto_update") || data.optBoolean("approved_apk");
    }

    /**
     * No uuid saved yet and the phone permission (IMEI) not granted: MainActivity asks for it until the locker app
     * hands its uuid over. Android 6-9 only: from Android 10 the permission no longer gives the IMEI to a normal app.
     */
    public static boolean needsPhonePermission(Context context) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && savedDeviceId(context) == null
                && context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED;
    }

    /** uuid handed over by the locker app (ControllerProvider): adopted only while this controller has none saved. */
    static void setLockerDeviceId(Context context, String id) {
        if (id != null && !id.isEmpty() && savedDeviceId(context) == null) {
            prefs(context).edit().putString("uuid", id).apply();
        }
    }

    private static SharedPreferences prefs(Context context) {
        // Same file and key as the old controllers, so the server keeps recognising every locker.
        return context.getSharedPreferences("FILE", Context.MODE_PRIVATE);
    }

    static String savedDeviceId(Context context) {
        String id = prefs(context).getString("uuid", null);
        return id == null || id.isEmpty() ? null : id;
    }

    @SuppressLint({"HardwareIds", "MissingPermission"})
    static String deviceId(Context context) {
        String id = savedDeviceId(context);
        if (id != null) return id;
        // IMEI (what the locker app uses) once the permission is granted: asked by MainActivity while there is no uuid.
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            try {
                id = context.getSystemService(TelephonyManager.class).getDeviceId();
            } catch (RuntimeException ignored) {
                // No telephony or no access to identifiers: fall back to ANDROID_ID.
            }
        }
        if (id != null && !id.isEmpty()) {
            prefs(context).edit().putString("uuid", id).apply();
            return id;
        }
        // Not saved, so the locker's uuid replaces it at the locker's next sync (new locker only).
        return Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ANDROID_ID);
    }
}
