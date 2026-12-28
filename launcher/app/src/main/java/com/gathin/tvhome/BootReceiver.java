package com.gathin.tvhome;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

/**
 * Starts this launcher after boot, on firmware that starts the stock launcher's home itself and
 * whose accessibility services never deliver window events or keys to a third-party app. This
 * Vidda build (AT963, 07.02.70.02) relaunches com.jamdeo.tv.vod's home from uid 1000 up to about
 * twenty times in the first half minute after a cold boot, so one start is buried under that
 * storm: MainActivity is brought up repeatedly until well past it, and the Home task then reuses
 * this launcher for as long as the TV stays on.
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "BootRcv";
    /** First start, past most of the stock home's relaunch storm. */
    static final long FIRST_DELAY_MS = 20_000L;
    /** Spacing of the retries that outlast the storm. */
    static final long RETRY_DELAY_MS = 15_000L;
    /** Stop retrying this long after boot, however late BOOT_COMPLETED itself arrived. */
    static final long BOOT_WINDOW_MS = 120_000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        // Once per boot: BOOT_COUNT moves at every real reboot.
        int boot = Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        SharedPreferences prefs = context.getSharedPreferences("boot", Context.MODE_PRIVATE);
        if (boot < 0 || boot == prefs.getInt("receiver_boot", -1)) return;
        prefs.edit().putInt("receiver_boot", boot).apply();
        long deadline = SystemClock.elapsedRealtime() + BOOT_WINDOW_MS;
        Log.i(TAG, "boot " + boot + ": bringing the launcher up over the stock home");
        // The bound HomeKeyService keeps the process alive across the waits.
        Handler handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                bringUp(context, handler, deadline);
            }
        }, FIRST_DELAY_MS);
    }

    private void bringUp(Context context, Handler handler, long deadline) {
        boolean started = false;
        try {
            // The HOME category makes the remote's Home key resolve back here afterwards (a plain
            // explicit start leaves the stock launcher's task the one Home goes to on this set).
            context.startActivity(new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .setPackage(context.getPackageName())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED));
            started = true;
            Log.i(TAG, "started MainActivity");
        } catch (RuntimeException startFailed) {
            Log.i(TAG, "start failed: " + startFailed);
        }
        // One success ends the boot: with the stock home disabled, whatever comes next is an app
        // the user opened, and a retry would throw them out of it. A refused start (the clamp
        // state) keeps the retries going to the window.
        if (!started && SystemClock.elapsedRealtime() + RETRY_DELAY_MS < deadline) {
            handler.postDelayed(() -> bringUp(context, handler, deadline), RETRY_DELAY_MS);
        }
    }
}
