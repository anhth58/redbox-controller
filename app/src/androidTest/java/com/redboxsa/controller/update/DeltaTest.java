package com.redboxsa.controller.update;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.Arrays;

import io.sigpipe.jbsdiff.Diff;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import okio.Buffer;
import okio.Okio;

/**
 * Delta updates against a local server, with a real bsdiff patch made from the installed controller apk.
 * Every way the patch can fail must end in "download the full apk", never in a loop on the patch.
 */
@RunWith(AndroidJUnit4.class)
public class DeltaTest extends UpdateTestBase {

    /** Nothing listens there: connection refused, no byte. */
    private static final String DEAD_URL = "http://127.0.0.1:1/patch";

    private static byte[] newApk;
    private static byte[] patch;

    private MockWebServer server;
    private String pkg;
    private File target;

    @Before
    public void setUp() throws Exception {
        pkg = context.getPackageName();
        target = file("test-rebuilt.apk");
        cleanFiles();
        if (patch == null) {
            byte[] installed = Okio.buffer(Okio.source(new File(context.getApplicationInfo().sourceDir))).readByteArray();
            newApk = Arrays.copyOf(installed, installed.length + 1000);
            for (int i = 0; i < 1000; i++) newApk[installed.length + i] = (byte) i;
            newApk[100] ^= 1;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Diff.diff(installed, newApk, out);
            patch = out.toByteArray();
        }
        server = new MockWebServer();
        server.start();
    }

    @After
    public void tearDown() throws IOException {
        server.shutdown();
        cleanFiles();
    }

    private void cleanFiles() {
        File p = file(Delta.patchFile(pkg));
        for (File f : new File[]{p, new File(p + ".part"), new File(p + ".part.meta"), target}) f.delete();
    }

    private JSONObject data(String patchUrl, String patchSha) throws Exception {
        String installedSha = Updater.hex(Updater.sha256(new File(context.getApplicationInfo().sourceDir)));
        return new JSONObject()
                .put("apk_sha256", sha(newApk))
                .put("apk_size", newApk.length)
                .put("patches", new JSONArray().put(new JSONObject()
                        .put("from_sha256", installedSha)
                        .put("patch_url", patchUrl)
                        .put("patch_sha256", patchSha)
                        .put("patch_size", patch.length)));
    }

    private static String sha(byte[] bytes) throws Exception {
        return Updater.hex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Test
    public void rebuildsTheApkFromThePatch_andUnescapesAmp() throws Exception {
        server.enqueue(new MockResponse().setBody(new Buffer().write(patch)));
        String url = server.url("/patch").toString() + "?a=1&amp;b=2";

        assertTrue(events().toString(), Delta.build(context, data(url, sha(patch)), pkg, target));

        assertEquals(sha(newApk), Updater.hex(Updater.sha256(target)));
        assertEquals("/patch?a=1&b=2", server.takeRequest().getPath());
        assertFalse("the patch is deleted after use", file(Delta.patchFile(pkg)).exists());
    }

    @Test
    public void badPatchFallsBackToTheFullApk() throws Exception {
        server.enqueue(new MockResponse().setBody(new Buffer().write(patch)));
        assertFalse(Delta.build(context, data(server.url("/patch").toString(), sha(new byte[]{1})), pkg, target));
        assertFalse(target.exists());
        assertTrue(lastEvent(), lastEvent().startsWith("PATCH_FAILED") && lastEvent().contains("patch sha256 mismatch"));
    }

    @Test
    public void serverRefusingThePatchFallsBackAtOnce() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(403));
        assertFalse(Delta.build(context, data(server.url("/patch").toString(), sha(patch)), pkg, target));
        assertTrue(lastEvent(), lastEvent().startsWith("PATCH_FAILED") && lastEvent().contains("HTTP 403"));
    }

    /** Patch host blocked (DNS, TLS, firewall): before the fix this retried the patch forever. */
    @Test
    public void unreachablePatchHostFallsBackAfterThreeTries() throws Exception {
        JSONObject data = data(DEAD_URL, sha(patch));
        expectRetryLater(data);
        expectRetryLater(data);
        assertFalse("3rd try: full apk", Delta.build(context, data, pkg, target));
        assertTrue(lastEvent(), lastEvent().contains("the patch download got no byte 3 times in a row"));
        assertFalse("and the next cycles too", Delta.build(context, data, pkg, target));
    }

    /** Bytes coming in = weak network: keep resuming the patch, the count starts over. */
    @Test
    public void bytesComingInResetTheCount() throws Exception {
        JSONObject dead = data(DEAD_URL, sha(patch));
        expectRetryLater(dead);
        expectRetryLater(dead);
        byte[] big = new byte[256 * 1024];
        server.enqueue(new MockResponse().setBody(new Buffer().write(big))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));
        expectRetryLater(data(server.url("/patch").toString(), sha(patch)));
        expectRetryLater(dead);
        expectRetryLater(dead);
        assertFalse(Delta.build(context, dead, pkg, target));
    }

    /** The process killed while rebuilding (low memory) leaves the count on disk: 3 times, then the full apk. */
    @Test
    public void rebuildKilledThreeTimesFallsBack() throws Exception {
        prefs("delta").edit().putString(pkg + ".sha", sha(patch)).putInt(pkg + ".starts", 3).commit();
        assertFalse(Delta.build(context, data(server.url("/patch").toString(), sha(patch)), pkg, target));
        assertEquals("no patch download", 0, server.getRequestCount());
        assertTrue(lastEvent(), lastEvent().contains("was started 3 times and never finished"));
    }

    @Test
    public void rebuildKilledTwiceStillTriesThePatch() throws Exception {
        prefs("delta").edit().putString(pkg + ".sha", sha(patch)).putInt(pkg + ".starts", 2).commit();
        server.enqueue(new MockResponse().setBody(new Buffer().write(patch)));
        assertTrue(Delta.build(context, data(server.url("/patch").toString(), sha(patch)), pkg, target));
        assertEquals("a finished rebuild is not counted", 2, prefs("delta").getInt(pkg + ".starts", -1));
    }

    @Test
    public void aNewPatchStartsFromZero() throws Exception {
        prefs("delta").edit().putString(pkg + ".sha", "old-version-patch").putInt(pkg + ".starts", 3)
                .putInt(pkg + ".stalls", 3).commit();
        server.enqueue(new MockResponse().setBody(new Buffer().write(patch)));
        assertTrue(Delta.build(context, data(server.url("/patch").toString(), sha(patch)), pkg, target));
    }

    private void expectRetryLater(JSONObject data) throws Exception {
        try {
            Delta.build(context, data, pkg, target);
            fail("expected the patch to be retried next cycle (IOException), not a fall back yet");
        } catch (IOException expected) {
            // ok: weak network, resumes next cycle
        }
    }
}
