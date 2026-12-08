package com.redboxsa.controller.update;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

import io.sigpipe.jbsdiff.Patch;
import okio.BufferedSource;
import okio.Okio;

/**
 * Delta update: rebuilds the new apk from the installed one and a bsdiff patch listed by the version API:
 * "apk_sha256", "apk_size", "patches": [{"from_sha256", "patch_url", "patch_sha256", "patch_size"}].
 * A bad or missing patch means "no patch": the caller downloads the full apk_url exactly as before.
 */
final class Delta {

    /** Patch download with no byte, or rebuild killed: after this many, the full apk instead. */
    private static final int MAX_TRIES = 3;

    private Delta() {
    }

    /** One per package: the controller and locker patches must not drop each other's partial bytes. */
    static String patchFile(String packageName) {
        return packageName + ".patch";
    }

    /**
     * @return true when {@code target} holds the new apk with the sha256 the server announced
     * @throws IOException the patch download broke (weak network): it resumes next cycle, and the full apk is not
     *                     started now, which would cost far more data
     */
    static boolean build(Context context, JSONObject data, String packageName, File target) throws IOException {
        File installed = installedApk(context, packageName);
        JSONObject match = installed == null ? null : matchingPatch(context, data, packageName, installed);
        if (match == null) return false;

        SharedPreferences prefs = context.getSharedPreferences("delta", Context.MODE_PRIVATE);
        String sha = match.optString("patch_sha256");
        int stalls = count(prefs, packageName, sha, ".stalls");
        int starts = count(prefs, packageName, sha, ".starts");
        if (starts >= MAX_TRIES) {
            EventLog.add(context, "PATCH_FAILED", packageName + ": rebuilding the apk from this patch was started " + starts
                    + " times and never finished (the app was killed, most likely out of memory); downloading the full apk");
            return false;
        }
        if (stalls >= MAX_TRIES) {
            EventLog.add(context, "PATCH_FAILED", packageName + ": the patch download got no byte " + stalls
                    + " times in a row; downloading the full apk");
            return false;
        }

        File patch = new File(context.getFilesDir(), patchFile(packageName));
        File part = new File(patch.getPath() + ".part");
        long partBefore = part.length();
        try {
            // Some APIs send the url HTML-escaped.
            Http.download(context, match.optString("patch_url").replace("&amp;", "&"), patch);
            setCount(prefs, packageName, sha, ".stalls", 0);
        } catch (Http.StatusException | IllegalArgumentException e) { // refused by the server, or a malformed patch_url
            EventLog.add(context, "PATCH_FAILED", packageName + ": " + e + "; downloading the full apk");
            return false;
        } catch (IOException e) {
            // Bytes came in: a weak network, resume next cycle. No byte right after the version API answered: the patch host
            // is likely blocked or down (DNS, TLS, firewall), and without this the full apk would never be tried.
            boolean progress = part.length() > 0 && part.length() != partBefore;
            int n = progress ? 0 : stalls + 1;
            setCount(prefs, packageName, sha, ".stalls", n);
            if (n < MAX_TRIES) throw e;
            EventLog.add(context, "PATCH_FAILED", packageName + ": the patch download got no byte " + n
                    + " times in a row (" + e + "); downloading the full apk");
            return false;
        }
        try {
            if (!Updater.hex(Updater.sha256(patch)).equalsIgnoreCase(sha)) {
                throw new IOException("patch sha256 mismatch");
            }
            // Counted on disk before the rebuild: a process killed during it (low memory) skips the finally below.
            setCount(prefs, packageName, sha, ".starts", starts + 1);
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(target))) {
                Patch.patch(readAll(installed), readAll(patch), out);
            } finally {
                setCount(prefs, packageName, sha, ".starts", starts);
            }
            if (!Updater.hex(Updater.sha256(target)).equalsIgnoreCase(data.optString("apk_sha256"))) {
                throw new IOException("rebuilt apk sha256 mismatch");
            }
            Log.i(Updater.TAG, packageName + ": rebuilt from a " + patch.length() + " byte patch");
            return true;
        } catch (Throwable t) {
            // Includes OutOfMemoryError while patching: the full download still works.
            target.delete();
            EventLog.add(context, "PATCH_FAILED", packageName + ": " + t + "; downloading the full apk");
            return false;
        } finally {
            patch.delete();
        }
    }

    /** @return the installed base.apk, or null when it cannot be patched (not installed, split apks) */
    private static File installedApk(Context context, String packageName) {
        try {
            ApplicationInfo app = context.getPackageManager().getApplicationInfo(packageName, 0);
            // Patches are made against base.apk only.
            return app.splitSourceDirs != null && app.splitSourceDirs.length > 0 ? null : new File(app.sourceDir);
        } catch (Exception e) {
            return null;
        }
    }

    /** @return the patch made from the installed apk, or null: then the full apk is downloaded */
    private static JSONObject matchingPatch(Context context, JSONObject data, String packageName, File installed) {
        JSONArray patches = data.optJSONArray("patches");
        if (patches == null || patches.length() == 0 || data.optString("apk_sha256", "").isEmpty()) return null;
        try {
            String installedSha = Updater.hex(Updater.sha256(installed));
            for (int i = 0; i < patches.length(); i++) {
                JSONObject p = patches.optJSONObject(i);
                if (p == null || p.optString("patch_url").isEmpty()
                        || !installedSha.equalsIgnoreCase(p.optString("from_sha256"))) continue;
                if (context.getFilesDir().getUsableSpace() < 2 * data.optLong("apk_size", installed.length())) {
                    throw new IOException("not enough free storage");
                }
                return p;
            }
            return null;
        } catch (Exception e) {
            EventLog.add(context, "PATCH_FAILED", packageName + ": " + e + "; downloading the full apk");
            return null;
        }
    }

    /** Counts belong to one patch per package: a different patch (new version) starts from 0. */
    private static int count(SharedPreferences prefs, String packageName, String sha, String what) {
        return sha.equals(prefs.getString(packageName + ".sha", null)) ? prefs.getInt(packageName + what, 0) : 0;
    }

    private static void setCount(SharedPreferences prefs, String packageName, String sha, String what, int n) {
        SharedPreferences.Editor editor = prefs.edit();
        if (!sha.equals(prefs.getString(packageName + ".sha", null))) {
            editor.putString(packageName + ".sha", sha).remove(packageName + ".stalls").remove(packageName + ".starts");
        }
        editor.putInt(packageName + what, n).commit();
    }

    private static byte[] readAll(File file) throws IOException {
        try (BufferedSource source = Okio.buffer(Okio.source(file))) {
            return source.readByteArray();
        }
    }
}
