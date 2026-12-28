package com.gathin.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.UserManager;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Toast;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Sends the remote's Home button to this launcher on remotes that emit KEYCODE_ALL_APPS for Home
 * (Xiaomi sticks and boxes). Android TV 9 routes that key only to the system-image launcher, so once
 * the stock launcher is disabled the button does nothing. Every other key passes through untouched.
 *
 * With stock_home_redirect set, it also sends the stock launcher's home screen back here, for firmware that turns
 * that launcher on again after it was disabled (XGIMI's xrmservice does, on its own remote keys), or that cannot be
 * disabled at all, and a short press of Home opens this launcher even when the stock home is already on screen.
 *
 * With power_on_home set, a Live TV window (live_tv_package) that the firmware opens by itself at power-on is sent
 * back here too, until the first key press after boot or after the screen turns on (Changhong / Homwee boards).
 * With power_on_home_always set, Home comes up at every power-on whatever is in front, for TVs that resume their
 * last source: a Philips back on an HDMI input sends no window event until the input has a picture.
 *
 * With home_long_press_home set, it takes every Home press, so one held past the long-press timeout opens this launcher
 * instead of Android's ALL_APPS action, which nothing answers once the stock launcher is disabled (Philips TPM191E).
 * An app_keys hold entry for Home (hold:KEYCODE_HOME:notifications) then runs on a held press, and a tap still opens Home
 * (or runs Home's own tap entry, when app_keys has one).
 *
 * Enable over adb:
 *   settings put secure enabled_accessibility_services com.gathin.tvhome/.HomeKeyService
 *   settings put secure accessibility_enabled 1
 */
public class HomeKeyService extends AccessibilityService {

    /** restore_key_services was on when the config was read: this helper is noted for ServiceRepair. */
    private boolean repairRecord;
    /** Remote buttons that should open Settings (config.xml, settings_key_scancodes and settings_key_keycodes). */
    private int[] settingsScancodes = new int[0];
    private int[] settingsKeycodes = new int[0];
    private boolean settingsPanel;
    private boolean settingsClearTask;
    /** consume_volume_keys: Volume Up/Down go to VolumeKeys instead of on to the firmware. */
    private boolean consumeVolumeKeys;
    /** app_keys, the same maps InputKeyService reads, for setups that run only this service. */
    private Map<Integer, String> appKeys = Collections.emptyMap();
    private Map<Integer, String> appScancodes = Collections.emptyMap();
    private Map<Integer, String> holdAppKeys = Collections.emptyMap();
    private Map<Integer, String> holdAppScancodes = Collections.emptyMap();

    /** Waits for the user to unlock when Android binds this service at boot; null once the config is read. */
    private BroadcastReceiver unlockReceiver;
    /** stock_home_redirect: the screen coming back on (standby wake sends no BOOT_COMPLETED on some
     *  firmware, this Vidda build included) is treated as a power-on, and the launcher comes up.
     *  Distinct from screenOnReceiver, which only re-arms power_on_home's post-wake window. */
    private BroadcastReceiver wakeReceiver;
    /** The last SCREEN_ON we acted on, to ignore flickers (elapsedRealtime). */
    private long lastWakeUp;
    /** One fight at a time: a wake fight while a boot fight still runs joins it instead. */
    private boolean fighting;
    /** The volume panel this helper draws over whatever app is on top (the stock home drew one,
     *  and is disabled): a system overlay window, shown for two seconds after the volume moves. */
    private BroadcastReceiver volumeChanged;
    /** The real (middleware) volume TvAudio last wrote; the Android stream is only the trigger. */
    private int realVolume = 10;
    /** The stream value the last VOLUME_CHANGED carried, for the press direction. */
    private int lastStream = -1;
    /** The stream values behind the panel gate and the jump detector (both -1 = no event yet). */
    private int panelStream = -1;
    private int shownStream = -1;
    /** til_volume_bridge is on: re-apply the stream index to the middleware on every volume change. */
    private boolean tilBridge;
    private WindowManager windows;
    private LinearLayout volumePanel;
    private ProgressBar volumeBar;
    private TextView volumeValue;
    private final Runnable hideVolumePanel = () -> {
        if (windows != null && volumePanel != null && volumePanel.getWindowToken() != null) {
            try {
                windows.removeView(volumePanel);
            } catch (RuntimeException alreadyGone) {
            }
        }
    };
    /** The stock launcher's HOME activities (stock_home_redirect), disabled ones included. */
    private final Set<String> stockHome = new HashSet<>();
    /** Categories a vendor home may declare instead of CATEGORY_HOME; Coocaa OS uses the last two (#1351). */
    static final String[] STOCK_HOME_CATEGORIES = {
            Intent.CATEGORY_HOME,
            "android.intent.category.HOME.CC",
            "android.intent.category.HOME.CC_MAIN",
    };
    /** stock_home_redirect, the stock launcher's package. */
    private String stockHomePackage = "";
    /** Until this uptime a stock home window is one opened on purpose (voice search results), not a revived home. */
    private long stockDeepLinkUntil;
    /** power_on_home: the Live TV package to send back to Home, empty when off; armed until this uptime or a key. */
    private String powerOnLiveTv = "";
    private long powerOnUntil;
    /** home_long_press_home: this service takes every Home press, held ones included. */
    private boolean homeLongPressHome;
    /** app_keys "front:" entries; the package in front goes to RemoteKeys.frontPackage, for both helpers. */
    private Map<Integer, String> frontAppKeys = Collections.emptyMap();
    private Map<Integer, String> frontAppScancodes = Collections.emptyMap();
    /** power_on_home_always: Home at every power-on, not only over Live TV. */
    private boolean powerOnAlways;
    /** power_on_home: re-arms after the screen turns on; null unless the key is on. */
    private BroadcastReceiver screenOnReceiver;
    /** Stops key filtering while a game controller is connected or after a volume change; null unless gamepad_passthrough or volume_pauses_filter, and key_filter, or before the unlock. */
    private GamepadPassthrough gamepads;
    /** Screen-off receiver while guard_off_in_standby is set; null otherwise. */
    private BroadcastReceiver standbyExit;
    /** disableSelf is how this service leaves for standby, not the user turning it off. */
    private boolean steppingOut;
    /** The bound helper, so the opt-in broadcast can arm it without waiting for a new connection. */
    static HomeKeyService running;
    /** true: Restart row opens com.android.tv.settings About page instead of GLOBAL_ACTION_POWER_DIALOG (#4932). */
    static boolean powerMenuViaSettings;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        running = this;
        note("service connected, unlocked=" + getSystemService(UserManager.class).isUserUnlocked());
        settingsScancodes = getResources().getIntArray(R.array.settings_key_scancodes);
        // The service is directBootAware: Android 11 skips a service that is not while the user is still
        // locked at boot, writes accessibility_enabled=0 and, on TCL G03 firmware, never binds it after the
        // unlock. Config.load reads credential-protected storage, so wait for the unlock before reading it.
        UserManager users = getSystemService(UserManager.class);
        if (users.isUserUnlocked()) {
            loadConfig();
            return;
        }
        note("waiting for the user unlock");
        unlockReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                note("user unlocked");
                stopWaitingForUnlock();
                loadConfig();
            }
        };
        registerReceiver(unlockReceiver, new IntentFilter(Intent.ACTION_USER_UNLOCKED));
        // The unlock may have happened between the check and the registration.
        if (users.isUserUnlocked()) {
            stopWaitingForUnlock();
            loadConfig();
        }
    }

    private void stopWaitingForUnlock() {
        if (unlockReceiver == null) return;
        unregisterReceiver(unlockReceiver);
        unlockReceiver = null;
    }

    /** The opt-in broadcast: arm this binding now, or drop the receiver if the opt-in was turned off. */
    static void applyStandbyOptIn() {
        HomeKeyService service = running;
        if (service == null) return;
        if (GuardKeep.offInStandby(service)) service.armStandbyExit();
        else service.disarmStandbyExit();
    }

    @Override
    public void onDestroy() {
        if (running == this) running = null;
        handler.removeCallbacks(recheckRedirect);
        handler.removeCallbacks(stockHomeBack);
        RemoteKeys.frontPackage = "";
        RemoteKeys.release(this);
        stopWaitingForUnlock();
        if (screenOnReceiver != null) {
            unregisterReceiver(screenOnReceiver);
            screenOnReceiver = null;
        }
        if (wakeReceiver != null) {
            unregisterReceiver(wakeReceiver);
            wakeReceiver = null;
        }
        if (standbyExit != null) {
            try {
                unregisterReceiver(standbyExit);
            } catch (RuntimeException ignored) {
            }
            standbyExit = null;
        }
        if (volumeChanged != null) {
            unregisterReceiver(volumeChanged);
            volumeChanged = null;
        }
        handler.removeCallbacks(hideVolumePanel);
        hideVolumePanel.run();
        if (gamepads != null) gamepads.stop();
        if (consumeVolumeKeys) VolumeKeys.stop();
        super.onDestroy();
    }

    /** Some TCL boards never wake from the remote while this helper stays bound with the screen off. */
    private void armStandbyExit() {
        if (standbyExit != null || !GuardKeep.offInStandby(this)) return;
        standbyExit = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (!Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) return;
                leaveForStandby();
            }
        };
        registerReceiver(standbyExit, new IntentFilter(Intent.ACTION_SCREEN_OFF));
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null && !power.isInteractive()) leaveForStandby();
    }

    private void disarmStandbyExit() {
        if (standbyExit == null) return;
        try {
            unregisterReceiver(standbyExit);
        } catch (RuntimeException ignored) {
        }
        standbyExit = null;
    }

    private void leaveForStandby() {
        steppingOut = true;
        GuardKeep.stepOut(this);
    }

    private void loadConfig() {
        note("loadConfig");
        // Keycodes and the panel choice can also come from a theme; theme.sh restarts this service.
        Config config = Config.load(this);
        // restore_key_services: note that this helper runs, so Home can put it back after a force stop. Here, not
        // in onServiceConnected: the note is in credential-protected storage too, readable only after the unlock.
        repairRecord = config.restoreKeyServices;
        if (repairRecord) ServiceRepair.connected(this, getClass());
        settingsKeycodes = config.settingsKeycodes;
        settingsPanel = config.settingsKeyPanel;
        settingsClearTask = config.settingsKeyClearTask;
        consumeVolumeKeys = config.consumeVolumeKeys;
        appKeys = RemoteKeys.parseAppKeys(config.appKeys);
        appScancodes = RemoteKeys.parseAppScancodes(config.appKeys);
        RemoteKeys.applyKeyFilter(this, config.keyFilter);
        homeLongPressHome = config.homeLongPressHome;
        frontAppKeys = RemoteKeys.parseFrontAppKeys(config.appKeys);
        frontAppScancodes = RemoteKeys.parseFrontAppScancodes(config.appKeys);
        boolean watchFront = !frontAppKeys.isEmpty() || !frontAppScancodes.isEmpty();
        stockHome.clear();
        stockHomePackage = config.stockHomeRedirect;
        if (!config.stockHomeRedirect.isEmpty()) {
            // Coocaa OS declares its home under HOME.CC / HOME.CC_MAIN and never under CATEGORY_HOME, so a
            // CATEGORY_HOME-only lookup comes back empty and the whole redirect silently does nothing (#1351).
            for (String category : STOCK_HOME_CATEGORIES) {
                Intent home = new Intent(Intent.ACTION_MAIN).addCategory(category).setPackage(config.stockHomeRedirect);
                for (ResolveInfo ri : getPackageManager().queryIntentActivities(home, PackageManager.MATCH_DISABLED_COMPONENTS)) {
                    stockHome.add(ri.activityInfo.name);
                }
            }
            // The activity the firmware actually shows at boot may declare no home category at all; on Coocaa
            // it is named only by persist.service.homepage.cls, paired with persist.service.homepage.pkg
            // (#1351). Add it only when that package is the stock package: the class itself
            // (com.coocaa.homepage.vast.HomePageActivity) does not start with the stock package
            // (com.tianci.movieplatform), so a class-prefix check would miss it.
            String bootHome = bootHomeActivity(
                    systemProperty("persist.service.homepage.pkg"),
                    systemProperty("persist.service.homepage.cls"),
                    config.stockHomeRedirect);
            if (!bootHome.isEmpty()) stockHome.add(bootHome);
        }
        // power_on_home, off by default. Not with boot_to_live_tv, or with Live TV picked as the Open on start app:
        // those open Live TV on purpose at boot.
        String openOnStart = config.openOnStartChoice
                ? getSharedPreferences(Config.SETTINGS_NAME, MODE_PRIVATE).getString(OpenOnStart.KEY, "") : "";
        powerOnLiveTv = config.powerOnHome && !config.bootToLiveTv && !config.liveTvPackage.equals(openOnStart)
                ? config.liveTvPackage : "";
        powerOnAlways = config.powerOnHomeAlways && !config.bootToLiveTv && openOnStart.isEmpty();
        if (!powerOnLiveTv.isEmpty() || powerOnAlways) {
            armPowerOnHome();
        } else if (screenOnReceiver != null) {
            unregisterReceiver(screenOnReceiver);
            screenOnReceiver = null;
            powerOnUntil = 0;
        }
        // home_key_service.xml subscribes to no events, so the redirects ask for window changes only when one is on.
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null && (!stockHome.isEmpty() || !powerOnLiveTv.isEmpty() || watchFront)) {
            info.eventTypes |= AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
            // setServiceInfo() rewrites flags and drops the XML's flagRequestFilterKeyEvents, so a
            // key_filter build that also uses a window-watching redirect loses key filtering (gear/app
            // keys stop reaching the helper). Re-assert the filter flag here when key_filter is on.
            if (config.keyFilter) info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            setServiceInfo(info);
        }
        if (!stockHome.isEmpty() || !powerOnLiveTv.isEmpty()) probeAtBoot();
        if (!stockHome.isEmpty() && wakeReceiver == null) {
            wakeReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    // A flicker inside the minute is not the TV being switched on.
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastWakeUp < 60_000L) return;
                    lastWakeUp = now;
                    // The firmware re-launches the stock home at every wake too (this set's power
                    // button is a standby, not a reboot), so the wake fights like a boot does.
                    if (fighting) {
                        note("screen on during a fight: continuing it");
                        return;
                    }
                    note("screen on: taking the screen back");
                    fightForHome(now + 180_000L);
                }
            };
            registerReceiver(wakeReceiver, new IntentFilter(Intent.ACTION_SCREEN_ON));
        }
        // volume_panel (bool, default on when absent): the overlay mirror of the stream volume.
        // Off while the TVMW write path is wedged (2026-11-11/12): the bar moved but the sound did not.
        int bridgeId = getResources().getIdentifier("til_volume_bridge", "bool", getPackageName());
        tilBridge = bridgeId != 0 && getResources().getBoolean(bridgeId);
        int panelId = getResources().getIdentifier("volume_panel", "bool", getPackageName());
        boolean showVolumePanel = panelId == 0 || getResources().getBoolean(panelId);
        // The receiver carries the til bridge too, so it registers for either switch.
        if ((showVolumePanel || tilBridge) && !stockHome.isEmpty() && volumeChanged == null) {
            volumeChanged = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
                            != AudioManager.STREAM_MUSIC) return;
                    int stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1);
                    // The key→middleware write path is wedged on this set (2026-11-11/12): the
                    // stream index moves on every press, TVMW's TIL volume does not. til_volume_
                    // bridge re-applies the stream value to the middleware through TvAudio's live
                    // native option; on healthy firmware the keypress already wrote it, so this
                    // is a no-op.
                    lastStream = stream;
                    if (tilBridge && stream >= 0) {
                        int til = TvAudio.tilVolume();
                        if (til >= 0 && til != stream && TvAudio.setTilVolume(stream)) {
                            note("til bridge: middleware " + til + " -> " + stream);
                        } else if (til >= 0 && til != stream) {
                            note("til bridge FAILED: middleware " + til + " stream " + stream);
                        }
                    }
                    // The vendor broadcasts VOLUME_CHANGED with an unchanged value too (periodic
                    // polls); re-showing the panel on those kept it on screen for ever.
                    if (stream >= 0 && stream != panelStream) {
                        if (shownStream >= 0 && Math.abs(stream - shownStream) > 2) {
                            note("vol jump: " + shownStream + " -> " + stream);
                        }
                        panelStream = stream;
                        showVolumePanel();
                    }
                    shownStream = stream;
                }
            };
            registerReceiver(volumeChanged, new IntentFilter("android.media.VOLUME_CHANGED_ACTION"));
        }
        if (!stockHome.isEmpty()) bindConfigurationService();
        // til_volume_bridge boot resync: the middleware comes up at the bridge's startup_volume
        // while the stream index holds what the remote last set; drag the middleware to the stream
        // value so the next press cannot jump.
        if (tilBridge && !stockHome.isEmpty()) {
            AudioManager audio = getSystemService(AudioManager.class);
            int stream = audio != null ? audio.getStreamVolume(AudioManager.STREAM_MUSIC) : -1;
            int til = TvAudio.tilVolume();
            if (stream >= 0 && til >= 0 && til != stream && TvAudio.setTilVolume(stream)) {
                note("til bridge boot: middleware " + til + " -> " + stream);
            }
        }
        if (!stockHome.isEmpty()) bringUpAfterBoot();
        if (!stockHome.isEmpty()) stayForeground();
        armStandbyExit();
        holdAppKeys = RemoteKeys.parseHoldAppKeys(config.appKeys);
        holdAppScancodes = RemoteKeys.parseHoldAppScancodes(config.appKeys);
        // gamepad_passthrough and volume_pauses_filter, off by default.
        if (gamepads == null) gamepads = GamepadPassthrough.start(this, config);
    }

    /** A tap's target: the "front:" entry while the button's own app is already in front, else the usual one. */
    private String inFront(Map<Integer, String> keys, Map<Integer, String> front, int code) {
        return RemoteKeys.tap(keys.get(code), front.get(code));
    }

    private boolean isSettingsScancode(KeyEvent event) {
        for (int code : settingsScancodes) if (event.getScanCode() == code) return true;
        return false;
    }

    /**
     * stock_home_redirect: this firmware's BOOT_COMPLETED is not delivered to this app on a cold
     * power cycle (only after an adb reboot), and SCREEN_ON races the service binding, so this
     * binding itself — the one event that has happened at every boot so far — brings the launcher
     * up over the stock home. The clock tells a boot-side bind from a mid-session rebind:
     * BOOT_COUNT reads -1 at a cold boot's earliest bind (the setting is not ready yet), so it is
     * no use here; a bind within five minutes of power-on can only be the boot's own.
     *
     * A cold boot's enforcement lasts longer than a warm one's relaunch storm (measured: past
     * three minutes), so each launch is verified half a minute later: if MainActivity is still
     * the resumed activity the stock home has given up and the fight ends; if it was covered
     * again, the next round starts. foughtUntil caps the fight for slow boots, and the win is
     * never second-guessed: a launcher the user then left for an app is not pulled back.
     */
    private void bringUpAfterBoot() {
        if (SystemClock.elapsedRealtime() > 300_000L) {
            note("bind past the boot window, no takeover");
            return;
        }
        note("boot-side bind, takeover");
        fightForHome(SystemClock.elapsedRealtime() + 600_000L);
    }

    /** How long after a launch the stock home gets to cover it before the launch counts as a win. */
    private static final long WIN_CHECK_MS = 30_000L;
    /** While the relaunch storm is at its worst (the first minutes of a fight), rounds come this
     *  fast instead, so the launcher is covered for seconds at a time rather than half a minute. */
    private static final long FAST_CHECK_MS = 10_000L;
    /** How long into a fight the fast rounds run. */
    private static final long FAST_PHASE_MS = 180_000L;

    /**
     * stock_home_redirect: this firmware's standby cleaner force-stops background apps, which also
     * takes this service off the enabled list, so nothing of this app survives a standby to fight
     * for the screen at the wake. A foreground service is what standby cleaners generally leave
     * alone: the helper holds the screen-wake receiver and the fight alive across a standby.
     */
    private void stayForeground() {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm.getNotificationChannel("helper") == null) {
                nm.createNotificationChannel(new NotificationChannel("helper",
                        getString(R.string.home_key_name), NotificationManager.IMPORTANCE_MIN));
            }
            startForeground(2, new Notification.Builder(this, "helper")
                    .setContentTitle(getString(R.string.home_key_name))
                    .setSmallIcon(android.R.drawable.ic_menu_view)
                    .build());
        } catch (RuntimeException cannotGoForeground) {
            note("foreground: " + cannotGoForeground);
        }
    }

    /** This set's audible volume lives in the vendor bridge's exported ConfigurationService;
     *  a kept-open binding lets the volume keys (whose Android-side mirror still moves) drive
     *  the real volume through TvAudio instead. */
    private void bindConfigurationService() {
        Intent configuration = new Intent()
                .setClassName("com.jamdeo.tv.service", "com.jamdeo.tv.service.ConfigurationService");
        try {
            bindService(configuration, new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder service) {
                    TvAudio.connected(service);
                    int volume = TvAudio.getVolume();
                    note("ConfigurationService bound, getVolume=" + volume);
                    if (volume >= 0) realVolume = volume;
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    TvAudio.connected(null);
                }
            }, BIND_AUTO_CREATE);
        } catch (RuntimeException bindFailed) {
            note("ConfigurationService bind failed: " + bindFailed);
        }
    }

    /**
     * The takeover's rounds, where logcat has already rotated by the time anyone looks: also
     * appended to a file next to this app's data, takeover.log. Null (or an unwritable file)
     * before the user unlock just leaves logcat.
     */
    private void note(String what) {
        Log.i("HomeKeySvc", what);
        try {
            File dir = getExternalFilesDir(null);
            if (dir == null) return;
            try (FileWriter w = new FileWriter(new File(dir, "takeover.log"), true)) {
                w.write(SystemClock.elapsedRealtime() / 1000L + "s " + what + "\n");
            }
        } catch (IOException unwritable) {
        }
    }

    /** Shows the volume panel, whatever app is on top: this set's firmware routes the physical
     *  volume keys straight to the audio service, so the panel follows the volume broadcast. */
    private void showVolumePanel() {
        AudioManager audio = getSystemService(AudioManager.class);
        if (audio == null) return;
        if (!Settings.canDrawOverlays(this)) {
            note("volume panel: no overlay permission");
            return;
        }
        if (windows == null) windows = getSystemService(WindowManager.class);
        if (windows == null) return;
        int volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        if (volumePanel == null) addVolumePanel(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        // The middleware's TIL value is the volume the set actually plays at; the stream index is
        // only the mirror the keys move (they diverged while the write path was wedged).
        int til = tilBridge ? TvAudio.tilVolume() : -1;
        int shown = til >= 0 ? til : (TvAudio.available() ? realVolume : volume);
        volumeBar.setProgress(shown);
        volumeValue.setText(String.valueOf(shown));
        if (volumePanel.getWindowToken() == null) {
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.y = getResources().getDisplayMetrics().heightPixels / 20;
            try {
                windows.addView(volumePanel, lp);
            } catch (RuntimeException cannotAdd) {
                note("volume panel: " + cannotAdd);
                volumePanel = null;
                return;
            }
        }
        handler.removeCallbacks(hideVolumePanel);
        handler.postDelayed(hideVolumePanel, 2000);
    }

    /** "音量 [========  ] 25" on a rounded, mostly transparent dark panel. */
    private void addVolumePanel(int maxVolume) {
        int dp = (int) getResources().getDisplayMetrics().density;
        volumePanel = new LinearLayout(this);
        volumePanel.setOrientation(LinearLayout.HORIZONTAL);
        volumePanel.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable panelBack = new GradientDrawable();
        panelBack.setColor(0xB3101826);
        panelBack.setCornerRadius(12 * dp);
        volumePanel.setBackground(panelBack);
        volumePanel.setPadding(22 * dp, 8 * dp, 22 * dp, 8 * dp);

        TextView label = new TextView(this);
        label.setText("音量");
        label.setTextColor(0xB3FFFFFF);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        volumePanel.addView(label);

        volumeBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        volumeBar.setMax(maxVolume);
        GradientDrawable track = new GradientDrawable();
        track.setColor(0x40FFFFFF);
        track.setCornerRadius(4 * dp);
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(0xFFFFFFFF);
        fill.setCornerRadius(4 * dp);
        ClipDrawable level = new ClipDrawable(fill, Gravity.LEFT, ClipDrawable.HORIZONTAL);
        LayerDrawable progress = new LayerDrawable(new Drawable[]{track, level});
        progress.setId(0, android.R.id.background);
        progress.setId(1, android.R.id.progress);
        volumeBar.setProgressDrawable(progress);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                getResources().getDisplayMetrics().widthPixels / 4, 8 * dp);
        barLp.leftMargin = 16 * dp;
        barLp.rightMargin = 16 * dp;
        barLp.gravity = Gravity.CENTER_VERTICAL;
        volumePanel.addView(volumeBar, barLp);

        volumeValue = new TextView(this);
        volumeValue.setTextColor(0xFFFFFFFF);
        volumeValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        volumeValue.setMinEms(2);
        volumeValue.setGravity(Gravity.CENTER);
        volumePanel.addView(volumeValue);
    }

    private void fightForHome(long foughtUntil) {
        fightRound(foughtUntil, SystemClock.elapsedRealtime(), 0);
    }

    /** The fight's one launch: true when it went out. */
    private boolean startHomeIntent() {
        try {
            // The HOME category makes the remote's Home key resolve back here afterwards (a plain
            // explicit start leaves the stock launcher's task the one Home goes to on this set).
            startActivity(new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .setPackage(getPackageName())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED));
            note("takeover: launched MainActivity");
            return true;
        } catch (RuntimeException startFailed) {
            note("takeover: launch failed: " + startFailed);
            return false;
        }
    }

    /** Whether the stock home could legally be covering the screen. Disabled (this TV's endgame,
     *  vod since 2026-11-05), nothing but an app the user opened can be in front of the launcher,
     *  and fighting that only throws the user out of it (VidHub, kicked back to Home every ten
     *  seconds through a wake fight, 2026-11-16). The fight then stands down after its first
     *  launch. Refused starts (the clamp state) keep fighting regardless of this. */
    private boolean stockHomeEnabled() {
        if (stockHomePackage.isEmpty()) return false;
        try {
            int state = getPackageManager().getApplicationEnabledSetting(stockHomePackage);
            return state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    && state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER;
        } catch (IllegalArgumentException gone) {
            return false;
        }
    }

    /**
     * One round: launch, check later, re-fight while covered. Rounds come every FAST_CHECK_MS for
     * the first FAST_PHASE_MS of the fight (the stock home's relaunches are still thick there, and
     * a short hold proves little), then every WIN_CHECK_MS; a win in the fast phase needs two
     * consecutive holds so a re-cover between the checks cannot end the fight early. A round whose
     * start was refused keeps trying to the cap — repeated starts are what lifted the clamp once
     * (2026-11-12). A round whose start succeeded stops fighting as soon as the stock home is out
     * of the picture: whatever covers the launcher then belongs to the user.
     */
    private void fightRound(long foughtUntil, long fightStart, int holds) {
        fighting = true;
        final boolean launched = startHomeIntent();
        boolean fast = SystemClock.elapsedRealtime() - fightStart < FAST_PHASE_MS;
        handler.postDelayed(() -> {
            if (MainActivity.resumed) {
                int held = holds + 1;
                if (!fast || held >= 2) {
                    fighting = false;
                    note("takeover: held the screen, done");
                } else {
                    fightRound(foughtUntil, fightStart, held);
                }
            } else if (!launched) {
                if (SystemClock.elapsedRealtime() < foughtUntil) {
                    note("takeover: start refused, next round");
                    fightRound(foughtUntil, fightStart, 0);
                } else {
                    fighting = false;
                    note("takeover: gave up at the cap");
                }
            } else if (!stockHomeEnabled()) {
                fighting = false;
                note("takeover: covered by a user app, stock home disabled, standing down");
            } else if (SystemClock.elapsedRealtime() < foughtUntil) {
                note("takeover: covered again, next round");
                fightRound(foughtUntil, fightStart, 0);
            } else {
                fighting = false;
                note("takeover: gave up at the cap");
            }
        }, fast ? FAST_CHECK_MS : WIN_CHECK_MS);
    }

    private boolean isSettingsKey(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_SETTINGS) return true;
        if (isSettingsScancode(event)) return true;
        for (int code : settingsKeycodes) if (event.getKeyCode() == code) return true;
        return false;
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        // power_on_home: the first key after power-on hands the TV to the user (power and wake keys don't count).
        if (powerOnUntil != 0 && event.getAction() == KeyEvent.ACTION_DOWN
                && event.getKeyCode() != KeyEvent.KEYCODE_POWER && event.getKeyCode() != KeyEvent.KEYCODE_WAKEUP) {
            powerOnUntil = 0;
        }
        if (consumeVolumeKeys && VolumeKeys.handle(this, event)) return true;
        // A scancode entry is more specific than any keycode, so it goes first.
        if (RemoteKeys.handle(this, event, inFront(appScancodes, frontAppScancodes, event.getScanCode()),
                holdAppScancodes.get(event.getScanCode()))) return true;
        // A keycode app_keys entry with a tap target wins over the Settings keycodes (InputKeyService opens it too, and
        // RemoteKeys answers a press once), but not over a button named in settings_key_scancodes. A hold-only entry
        // leaves the tap to Settings and still runs its hold, and with home_long_press_home one on Home leaves the tap to Home.
        boolean settingsKey = isSettingsKey(event);
        String tap = inFront(appKeys, frontAppKeys, event.getKeyCode());
        String hold = holdAppKeys.get(event.getKeyCode());
        boolean homeHold = holdOnlyHome(homeLongPressHome, event.getKeyCode(), tap, hold);
        if (!homeHold && (!settingsKey || (tap != null && !isSettingsScancode(event)))
                && RemoteKeys.handle(this, event, tap, hold)) {
            return true;
        }
        // The stock launcher handled the remote's Settings button; with it disabled the button does nothing.
        if (settingsKey) {
            RemoteKeys.handle(this, event, null, hold);
            boolean held = hold != null && event.getEventTime() - event.getDownTime() >= RemoteKeys.HOLD_MS;
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled() && !held) {
                Intent open = settingsPanel ? new Intent(this, QuickSettingsActivity.class)
                        : SystemSettings.intent(this, Settings.ACTION_SETTINGS);
                // settings_key_clear_task: on MediaTek boards KEYCODE_SETTINGS is also a global key that opens Display &
                // Sound in the Settings task before this helper sees it; cleared, Back from Settings goes Home, not there.
                if (settingsClearTask && !settingsPanel) open.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);
                try {
                    startActivity(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (ActivityNotFoundException | SecurityException unavailable) {
                    Toast.makeText(this, R.string.not_available, Toast.LENGTH_SHORT).show();
                }
            }
            return true;
        }
        // home_long_press_home: Android never sees the Home key, so a held press cannot turn into ALL_APPS. A hold-only
        // app_keys entry runs on a held press instead (the system's panel, say), and a tap opens Home as before. Which
        // of the two a press was is RemoteKeys' answer: the event's own down time can be another key's, and an UP sent
        // before HOLD_MS can arrive after the hold ran.
        if (homeLongPressHome && event.getKeyCode() == KeyEvent.KEYCODE_HOME) {
            if (homeHold) {
                RemoteKeys.handle(this, event, null, hold);
                if (RemoteKeys.held(event)) return true;
            }
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) openHome();
            return true;
        }
        if (event.getKeyCode() == KeyEvent.KEYCODE_HOME && !stockHome.isEmpty()) {
            redirectHomeKey(event);
            return false;
        }
        if (event.getKeyCode() != KeyEvent.KEYCODE_ALL_APPS) return false;
        if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) openHome();
        return true;
    }

    /** Unbound by Android: the user turned the helper off, so Home doesn't put it back (ServiceRepair). */
    @Override
    public boolean onUnbind(Intent intent) {
        RemoteKeys.release(this);
        if (repairRecord && !steppingOut) ServiceRepair.disconnected(this, getClass());
        return super.onUnbind(intent);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        // app_keys "front:" entries: only activities count, so a toast or the volume bar doesn't change the app in front.
        if ((!frontAppKeys.isEmpty() || !frontAppScancodes.isEmpty())
                && event.getPackageName() != null && event.getClassName() != null) {
            try {
                ComponentName window = new ComponentName(event.getPackageName().toString(), event.getClassName().toString());
                getPackageManager().getActivityInfo(window, 0);
                RemoteKeys.frontPackage = window.getPackageName();
            } catch (PackageManager.NameNotFoundException notAnActivity) {
                // a dialog, panel or overlay: the app under it is still in front
            }
        }
        // power_on_home: the firmware opened Live TV by itself at power-on, before anyone pressed a key.
        if (powerOnRedirect(powerOnLiveTv, event.getPackageName(), SystemClock.elapsedRealtime(), powerOnUntil)) {
            openHome();
            return;
        }
        // stock_home_redirect: the firmware turned the stock launcher back on and its home screen came up.
        CharSequence pkg = event.getPackageName(), cls = event.getClassName();
        if (stockHome.isEmpty() || pkg == null || cls == null) return;
        long now = SystemClock.elapsedRealtime();
        String window = pkg.toString();
        if (stockHome.contains(cls.toString()) || isStockHomeAlias(pkg, cls)) {
            // Google TV shows voice search results in launcherx's HomeActivity, reached through the Assistant and
            // launcherx's own LauncherDeepLink; sending that back here lost the results. Such a window stays.
            boolean onPurpose = deepLinked(now, stockDeepLinkUntil);
            // launcherx reports HomeActivity two or three times as the results page settles; the whole burst stays,
            // and a later one (Home pressed on the results page) is sent back as usual.
            if (onPurpose) stockDeepLinkUntil = Math.min(stockDeepLinkUntil, now + DEEP_LINK_BURST_MS);
            handler.removeCallbacks(stockHomeBack);
            if (onPurpose) {
                // The results page is what the person asked for: no second look either.
                otherWindowSinceRedirect = true;
            } else {
                // Not at once: the Assistant can bring the stock home up a few ms before the app it was asked to
                // open (YouTube), and Home started then would cover that app. Another app's screen in between
                // cancels it.
                handler.postDelayed(stockHomeBack, STOCK_HOME_DELAY_MS);
            }
        } else if (opensStockHome(window, cls.toString(), stockHomePackage)
                && (ASSISTANT_PACKAGE.equals(window) || isActivity(pkg, cls))) {
            stockDeepLinkUntil = now + DEEP_LINK_WINDOW_MS;
            handler.removeCallbacks(stockHomeBack);
            otherWindowSinceRedirect = true;
        } else if (!isOwnHome(pkg, cls) && !isStockHomePanel(pkg, cls)) {
            // Any other window (an app, a panel, the quick panel): the person moved on, so no second look.
            otherWindowSinceRedirect = true;
            // Only another app's screen cancels a pending redirect. Panels closing do not: TV Settings sends a
            // window event for its last pane about 100 ms after the stock home is already up.
            if (!stockHomePackage.equals(window) && isActivity(pkg, cls)) handler.removeCallbacks(stockHomeBack);
        }
    }

    /** stock_home_redirect after STOCK_HOME_DELAY_MS, unless another app's screen came up meanwhile. */
    private final Runnable stockHomeBack = this::redirectFromStockHome;
    static final long STOCK_HOME_DELAY_MS = 150L;
    /** The Google TV Assistant (voice search), which hands its results to the stock launcher. */
    static final String ASSISTANT_PACKAGE = "com.google.android.katniss";
    /** How long after the Assistant or a stock launcher deep link its home window still counts as opened on purpose. */
    static final long DEEP_LINK_WINDOW_MS = 5_000L;
    /** After the first stock home window opened on purpose, how long its repeats still count as the same opening. */
    static final long DEEP_LINK_BURST_MS = 1_500L;

    /** Google TV's stock launcher, the one whose boot-mode DispatchActivity starts on wake. */
    static final String LAUNCHERX_PACKAGE = "com.google.android.apps.tv.launcherx";

    /**
     * A window from the Assistant, or from the stock launcher on its way to a deep link (voice search results).
     * Only launcherx is narrowed to its gateway classes; other stock homes keep the package check, since their
     * deep-link classes are named differently (Fire OS 8: ...deeplink.activity.SearchResultsDeepLinkActivityDI).
     */
    static boolean opensStockHome(String pkg, String cls, String stockHomePackage) {
        if (ASSISTANT_PACKAGE.equals(pkg)) return true;
        if (!stockHomePackage.equals(pkg)) return false;
        return !LAUNCHERX_PACKAGE.equals(pkg) || isStockDeepLink(cls);
    }

    /**
     * launcherx's deep-link gateway activities: its activity aliases (LauncherDeepLink and siblings) and their
     * target com.google.apps.tiktok.nav.gateway.GatewayActivity. Its boot-mode DispatchActivity is not one: it
     * starts on SCREEN_OFF and on power wake, and counting it as an on-purpose deep link kept the home screen it
     * opens on wake from being sent back here.
     */
    static boolean isStockDeepLink(String cls) {
        return cls != null && (cls.endsWith("DeepLink") || cls.startsWith("com.google.apps.tiktok.nav.gateway."));
    }

    static boolean deepLinked(long now, long deepLinkUntil) {
        return now < deepLinkUntil;
    }

    private boolean isActivity(CharSequence pkg, CharSequence cls) {
        try {
            getPackageManager().getActivityInfo(new ComponentName(pkg.toString(), cls.toString()), 0);
            return true;
        } catch (PackageManager.NameNotFoundException notAnActivity) {
            return false;
        }
    }

    /** A view or dialog of the stock launcher, not one of its activities: its home screen is still what is in front. */
    private boolean isStockHomePanel(CharSequence pkg, CharSequence cls) {
        return pkg != null && cls != null && stockHomePackage.contentEquals(pkg) && !isActivity(pkg, cls);
    }

    /**
     * Hisense JuUI 9 (Android 11) shows its stock home in a silo window whose class name is not the declared HOME
     * activity: the window reports com.ju.homepage.launcher.LauncherActivity while com.jamdeo.tv.vod declares
     * com.ju.main.launcher.LauncherActivity in its manifest (same simple class name; the reported class is not an
     * activity of the package, so getActivityInfo throws NameNotFoundException). Such a window counts as the
     * stock home too.
     */
    private boolean isStockHomeAlias(CharSequence pkg, CharSequence cls) {
        if (pkg == null || cls == null || !stockHomePackage.contentEquals(pkg)) return false;
        return stockHomeAlias(pkg.toString(), cls.toString(), stockHomePackage, stockHome, isActivity(pkg, cls));
    }

    /**
     * The pure half of isStockHomeAlias: a window of the stock home package whose class is not in stockHome and
     * not an activity of the package (declaredActivity), but has the simple class name of one of stockHome.
     */
    static boolean stockHomeAlias(String pkg, String cls, String stockHomePackage, Set<String> stockHome,
            boolean declaredActivity) {
        if (stockHome.isEmpty() || !stockHomePackage.equals(pkg)) return false;
        if (stockHome.contains(cls) || declaredActivity) return false;
        String simple = cls.substring(cls.lastIndexOf('.') + 1);
        for (String stock : stockHome) {
            if (simple.equals(stock.substring(stock.lastIndexOf('.') + 1))) return true;
        }
        return false;
    }

    private boolean isOwnHome(CharSequence pkg, CharSequence cls) {
        return pkg != null && cls != null && getPackageName().contentEquals(pkg)
                && MainActivity.class.getName().contentEquals(cls);
    }

    /** stock_home_redirect: how long after a redirect the helper looks again, and how many times at most. */
    static final long REDIRECT_RECHECK_MS = 1200L;
    static final int REDIRECT_RECHECKS = 2;
    private int rechecksLeft;
    private boolean otherWindowSinceRedirect;
    private final Runnable recheckRedirect = this::recheckRedirect;

    /** stock_home_redirect: open this launcher, then look again shortly after. Google TV's launcherx restarts its
     *  own home screen when it has been in the background for a while ("Background timeout reached, starting home
     *  intent"), a few milliseconds after the Home key brought it up; that start can land just after the redirect
     *  and before this launcher's window is active, and then no window event comes for it (Sony XR-55X90K). */
    private void redirectFromStockHome() {
        if (running != this) return; // the Home key's delayed post, after onDestroy
        otherWindowSinceRedirect = false;
        rechecksLeft = REDIRECT_RECHECKS;
        openHome();
        handler.removeCallbacks(recheckRedirect);
        handler.postDelayed(recheckRedirect, REDIRECT_RECHECK_MS);
    }

    private void recheckRedirect() {
        if (!redirectAgain(MainActivity.inFront, otherWindowSinceRedirect, rechecksLeft)) return;
        rechecksLeft--;
        openHome();
        handler.postDelayed(recheckRedirect, REDIRECT_RECHECK_MS);
    }

    /** Again only while Home is not in front and nothing but the stock home or Home itself came up meanwhile. */
    static boolean redirectAgain(boolean homeInFront, boolean otherWindowSince, int rechecksLeft) {
        return !homeInFront && !otherWindowSince && rechecksLeft > 0;
    }

    /** How long power_on_home stays armed after the screen turns on without a reboot. */
    static final long SCREEN_ON_WINDOW_MS = 60 * 1000L;

    /** power_on_home: armed for the boot window (if this bind is part of the boot) and after every screen-on. */
    private void armPowerOnHome() {
        if (SystemClock.elapsedRealtime() < BOOT_WINDOW_MS) {
            powerOnUntil = BOOT_WINDOW_MS;
            if (powerOnAlways) handler.postDelayed(this::homeAtPowerOn, POWER_ON_ALWAYS_DELAY_MS);
        }
        if (screenOnReceiver != null) return;
        screenOnReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                powerOnUntil = SystemClock.elapsedRealtime() + SCREEN_ON_WINDOW_MS;
                if (powerOnAlways) handler.postDelayed(HomeKeyService.this::homeAtPowerOn, POWER_ON_ALWAYS_DELAY_MS);
            }
        };
        registerReceiver(screenOnReceiver, new IntentFilter(Intent.ACTION_SCREEN_ON));
    }

    /** power_on_home_always: after the firmware has brought its last source back (Philips: within 0.5 s). */
    static final long POWER_ON_ALWAYS_DELAY_MS = 800L;

    /** power_on_home_always: Home, unless a key was pressed since the screen came on (the user has the TV). */
    private void homeAtPowerOn() {
        if (stillArmed(SystemClock.elapsedRealtime(), powerOnUntil)) openHome();
    }

    static boolean stillArmed(long now, long armedUntil) {
        return now < armedUntil;
    }

    /** power_on_home: a key on Home hands the TV to the user too. With key_filter false this service sees no keys,
     *  so an input picked from the Inputs menu was sent back to Home until the window ran out. */
    static void keyOnHome() {
        HomeKeyService service = running;
        if (service == null) return;
        service.powerOnUntil = 0;
        // Home has the keys, so the redirect worked; what the key opens may send its window event late (an HDMI input).
        service.handler.removeCallbacks(service.recheckRedirect);
    }

    /** The settings menu offers Restart only while this helper is bound: it opens the system power menu. */
    static boolean canOpenPowerMenu() {
        return running != null;
    }

    /** The system power menu (Restart, and Power off where the firmware has it); the TV asks before it acts.
     *  On firmware where GLOBAL_ACTION_POWER_DIALOG crashes SystemUI (e.g. SHIELD Android TV 11, #4932),
     *  power_menu_via_settings opens com.android.tv.settings About page instead. */
    static void openPowerMenu() {
        HomeKeyService service = running;
        if (service == null) return;
        if (powerMenuViaSettings) {
            try {
                service.startActivity(new Intent()
                        .setClassName("com.android.tv.settings", "com.android.tv.settings.about.AboutActivity")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (ActivityNotFoundException ignored) {
                service.performGlobalAction(GLOBAL_ACTION_POWER_DIALOG);
            }
        } else {
            service.performGlobalAction(GLOBAL_ACTION_POWER_DIALOG);
        }
    }

    static boolean powerOnRedirect(String liveTv, CharSequence pkg, long now, long armedUntil) {
        return !liveTv.isEmpty() && pkg != null && liveTv.contentEquals(pkg) && now < armedUntil;
    }

    /** How long after boot the first bind still counts as "at boot" for probeAtBoot. */
    static final long BOOT_WINDOW_MS = 3 * 60 * 1000L;

    /** stock_home_redirect at boot: the stock home is often on screen before Android binds this service, so no
     *  window event for it arrives (#1116). Once per boot, open ProbeActivity: when it closes, whatever was in
     *  front comes back and sends a window event, and onAccessibilityEvent covers it only if it is the stock home.
     *  An HDMI input or an app that the TV resumed at boot is left alone. */
    private void probeAtBoot() {
        int boot = Settings.Global.getInt(getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        SharedPreferences prefs = getSharedPreferences("boot", MODE_PRIVATE);
        if (!firstBindAfterBoot(boot, prefs.getInt("probe_boot", -1), SystemClock.elapsedRealtime())) return;
        prefs.edit().putInt("probe_boot", boot).apply();
        try {
            startActivity(new Intent(this, ProbeActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
        } catch (ActivityNotFoundException | SecurityException ignored) {
        }
    }

    static boolean firstBindAfterBoot(int boot, int lastBoot, long uptimeMs) {
        return boot >= 0 && boot != lastBoot && uptimeMs < BOOT_WINDOW_MS;
    }

    /** The boot home activity named by the firmware's persist.service.homepage pair, or "" when it names
     *  none for this stock package. The package property is the check, not the class prefix: a vendor
     *  home class need not live under its package (Coocaa: com.coocaa.homepage.vast.HomePageActivity vs
     *  com.tianci.movieplatform, #1351). */
    static String bootHomeActivity(String homepagePkg, String homepageCls, String stockPackage) {
        if (homepagePkg == null || homepageCls == null || stockPackage == null) return "";
        if (homepagePkg.isEmpty() || homepageCls.isEmpty()) return "";
        return homepagePkg.equals(stockPackage) ? homepageCls : "";
    }

    /** android.os.SystemProperties is hidden but readable; empty when this firmware refuses it. */
    private static String systemProperty(String key) {
        try {
            Object value = Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class).invoke(null, key);
            return value == null ? "" : value.toString();
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return "";
        }
    }

    /** Lets the system see the key, so a long press still does what the firmware gives it. */
    private static final long HOME_KEY_DELAY_MS = 250;
    private final Handler handler = new Handler(Looper.getMainLooper());

    /** stock_home_redirect on the Home key: when the stock home is already on screen (it came up at boot, before
     *  Android bound this service), Home brings it up again with no window change, so the redirect above never
     *  fires and the TV stays on the stock home until another app opens (#1116). A short press opens this
     *  launcher shortly after the system has handled the key; a long press (Google TV's quick settings) is left
     *  alone. Held time, not repeats: key repeats are made after accessibility filtering, so none arrive here. */
    private void redirectHomeKey(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()
                && isShortPress(event.getDownTime(), event.getEventTime(), ViewConfiguration.getLongPressTimeout())) {
            handler.postDelayed(this::redirectFromStockHome, HOME_KEY_DELAY_MS);
        }
    }

    static boolean isShortPress(long downTime, long upTime, long longPressTimeout) {
        return upTime - downTime < longPressTimeout;
    }

    /**
     * home_long_press_home with an app_keys hold entry on Home and no tap entry, as "hold:KEYCODE_HOME:notifications":
     * this helper keeps the tap, so it still opens Home, as a hold-only entry on the Settings key leaves the tap to
     * Settings. Without the switch, or with a tap entry, the press is RemoteKeys' own.
     */
    static boolean holdOnlyHome(boolean homeLongPressHome, int keyCode, String tap, String hold) {
        return homeLongPressHome && keyCode == KeyEvent.KEYCODE_HOME && tap == null && hold != null;
    }

    private void openHome() {
        Intent open = stockHomeStays() ? new Intent(this, MainActivity.class)
                : new Intent(Intent.ACTION_MAIN).setPackage(getPackageName());
        startActivity(open.addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED));
    }

    /** stock_home_redirect while Android's Home is still the stock launcher (launcherx on Google TV outranks this
     *  one). A Home intent would then put this launcher in the home task and make it the home process, and from
     *  Android 10 the stock launcher, no longer exempt from the limits on background activity starts, can't open
     *  apps for the remote's YouTube and Netflix buttons (#1274). openHome starts it like an app instead:
     *  CATEGORY_HOME without ACTION_MAIN is not a Home intent, but still sends MainActivity back to the first tile.
     *  A MainActivity already in the home task, as the install scripts' first start leaves it, is reused as it is
     *  until that task goes (a restart or a reinstall). With this launcher or Android's chooser as Home, openHome
     *  keeps the Home intent. */
    private boolean stockHomeStays() {
        if (stockHome.isEmpty() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false;
        ResolveInfo home = getPackageManager().resolveActivity(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY);
        return home != null && stockHomePackage.equals(home.activityInfo.packageName);
    }

    @Override
    public void onInterrupt() {
    }
}
