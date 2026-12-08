package com.redboxsa.controller.activities;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

import com.redboxsa.controller.n62.N62;
import com.redboxsa.controller.n62.N62Activity;
import com.redboxsa.controller.update.RemoteAdb;
import com.redboxsa.controller.update.UpdateJobService;
import com.redboxsa.controller.update.Updater;

/**
 * Opened at boot and by the locker app. Has no UI: it makes sure the background job exists,
 * asks for a check right now, and gives the screen back to the locker.
 * While there is no uuid yet it first asks for the phone permission (IMEI = the uuid the locker app uses).
 */
public class MainActivity extends Activity {

    private static final int REQUEST_PHONE_STATE = 1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (N62.isN62()) {
            // Payment terminal: its own screen and flow (n62 package); nothing below runs there.
            startActivity(new Intent(this, N62Activity.class));
            finish();
            return;
        }
        if (Updater.needsPhonePermission(this)) {
            requestPermissions(new String[]{Manifest.permission.READ_PHONE_STATE}, REQUEST_PHONE_STATE);
        } else {
            start();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        // Granted or not: the uuid falls back to ANDROID_ID when refused, and the popup comes back next time.
        start();
    }

    private void start() {
        UpdateJobService.schedule(this);
        UpdateJobService.runNow(this);
        // ADB over the network for the technician (RemoteAdb); off the main thread, it restarts adbd.
        Context app = getApplicationContext();
        new Thread(() -> RemoteAdb.onOpened(app)).start();
        Updater.launchLocker(this);
        finish();
    }
}
