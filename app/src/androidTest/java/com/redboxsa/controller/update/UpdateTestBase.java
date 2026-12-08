package com.redboxsa.controller.update;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import okio.BufferedSink;
import okio.Okio;

/**
 * Runs inside the installed controller on a TEST locker (never a production one): real PackageManager, real installs.
 * Holds the update cycle lock so a 30-min cycle cannot run in the middle, and puts back the event log and the prefs
 * the tests touch.
 *
 * Run (one test device only; connectedAndroidTest would uninstall the controller afterwards):
 *   gradlew :app:assembleRelease :app:assembleReleaseAndroidTest
 *   adb -s SERIAL install -r app/build/outputs/apk/release/app-release.apk
 *   adb -s SERIAL install -r app/build/outputs/apk/androidTest/release/app-release-androidTest.apk
 *   adb -s SERIAL shell am instrument -w com.redboxsa.controllerapp.test/androidx.test.runner.AndroidJUnitRunner
 */
public abstract class UpdateTestBase {

    private static final String[] PREFS = {"kept_apk", "delta", "locker_install"};

    protected Context context;
    private final Map<String, Map<String, ?>> savedPrefs = new HashMap<>();
    private byte[] savedEvents;

    @Before
    public void lockAndSave() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        long until = System.currentTimeMillis() + 10 * 60 * 1000L;
        while (!Updater.BUSY.compareAndSet(false, true)) {
            if (System.currentTimeMillis() > until) throw new IllegalStateException("An update cycle runs for over 10 min");
            Thread.sleep(500);
        }
        for (String name : PREFS) {
            savedPrefs.put(name, new HashMap<>(prefs(name).getAll()));
            prefs(name).edit().clear().commit();
        }
        File events = eventsFile();
        savedEvents = events.exists() ? Okio.buffer(Okio.source(events)).readByteArray() : null;
        events.delete();
    }

    @After
    @SuppressWarnings("unchecked")
    public void restoreAndUnlock() throws IOException {
        try {
            for (String name : PREFS) {
                SharedPreferences.Editor editor = prefs(name).edit().clear();
                for (Map.Entry<String, ?> e : savedPrefs.get(name).entrySet()) {
                    Object v = e.getValue();
                    if (v instanceof String) editor.putString(e.getKey(), (String) v);
                    else if (v instanceof Integer) editor.putInt(e.getKey(), (Integer) v);
                    else if (v instanceof Long) editor.putLong(e.getKey(), (Long) v);
                    else if (v instanceof Boolean) editor.putBoolean(e.getKey(), (Boolean) v);
                    else if (v instanceof Float) editor.putFloat(e.getKey(), (Float) v);
                    else if (v instanceof Set) editor.putStringSet(e.getKey(), (Set<String>) v);
                }
                editor.commit();
            }
            File events = eventsFile();
            events.delete();
            if (savedEvents != null) write(events, savedEvents);
        } finally {
            Updater.BUSY.set(false);
        }
    }

    protected SharedPreferences prefs(String name) {
        return context.getSharedPreferences(name, Context.MODE_PRIVATE);
    }

    protected File file(String name) {
        return new File(context.getFilesDir(), name);
    }

    private File eventsFile() {
        return file("events.log");
    }

    /** "TYPE: message" of every event logged since the test started. */
    protected List<String> events() throws Exception {
        List<String> out = new ArrayList<>();
        File events = eventsFile();
        if (!events.exists()) return out;
        for (String line : Okio.buffer(Okio.source(events)).readUtf8().split("\n")) {
            if (line.trim().isEmpty()) continue;
            JSONObject json = new JSONObject(line);
            out.add(json.getString("type") + ": " + json.getString("message"));
        }
        return out;
    }

    protected String lastEvent() throws Exception {
        List<String> all = events();
        return all.isEmpty() ? "" : all.get(all.size() - 1);
    }

    protected static void write(File file, byte[] bytes) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
    }

    protected static void write(File file, String text) throws IOException {
        write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    protected static void copy(File from, File to) throws IOException {
        try (BufferedSink sink = Okio.buffer(Okio.sink(to))) {
            sink.writeAll(Okio.source(from));
        }
    }

    protected static String read(File file) throws IOException {
        return Okio.buffer(Okio.source(file)).readUtf8();
    }

    /** The locker apk installed on this test device, copied so a test can install or break it. */
    protected File lockerApkCopy(String name) throws Exception {
        File copy = file(name);
        copy(new File(context.getPackageManager().getApplicationInfo(Updater.LOCKER_PACKAGE, 0).sourceDir), copy);
        return copy;
    }
}
