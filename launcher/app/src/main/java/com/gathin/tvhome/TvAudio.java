package com.gathin.tvhome;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;

/**
 * This set's audible volume lives in the TV middleware behind the vendor bridge's exported
 * ConfigurationService (com.jamdeo.tv.service), as configuration 0x0E000002: the framework's
 * com.jamdeo.tv.AudioManager.setVolume(int) writes exactly that. These raw binder calls
 * replicate it (disassembled from the set's own framework, 2026-11-06): the interface is
 * IConfigurationRemoteService, setConfig is transaction 8 and getConfig is 7, and the
 * ConfigValue parcel for an int is [1 (present), 1 (type int), value].
 */
final class TvAudio {
    private static final String DESCRIPTOR = "com.jamdeo.tv.service.IConfigurationRemoteService";
    private static final int KEY_VOLUME = 0x0E000002;
    private static final int CODE_GET = 7;
    private static final int CODE_SET = 8;

    /** The bridge's binder once HomeKeyService has bound ConfigurationService; null before. */
    private static IBinder bridge;

    private TvAudio() {
    }

    static void connected(IBinder service) {
        bridge = service;
    }

    static boolean available() {
        return bridge != null;
    }

    /** One-shot probe of the vendor's generic TV-method invoker for a volume setter; each result
     *  goes to the caller as "name=code" lines (0 would mean the method exists and ran). */
    static String probeTvMethods() {
        try {
            Class<?> valueClass = Class.forName("com.jamdeo.tv.common.ConfigValue");
            Object buffer = valueClass.getConstructor(byte[].class)
                    .newInstance(new byte[2048]);
            Class<?> tvNative = Class.forName("com.jamdeo.tv.service.handlers.TvNative");
            java.lang.reflect.Method invoke = tvNative
                    .getMethod("config_invokeTvMethod_native",
                            String.class, String.class, valueClass);
            StringBuilder out = new StringBuilder();
            for (String name : new String[]{"hsTVgetVolume", "hsTVGetVolume",
                    "hsTVgetCurVolume", "hsTVgetCurSrcVolume", "hsTVgetSpeakerVolume"}) {
                Object fresh = valueClass.getConstructor(byte[].class)
                        .newInstance(new byte[2048]);
                int ret = (Integer) invoke.invoke(null, name, "{}", fresh);
                Object response = valueClass.getMethod("getStringValue").invoke(fresh);
                out.append(name).append('=').append(ret).append(" resp=")
                        .append(response).append(" | ");
            }
            return out.toString();
        } catch (Exception failed) {
            return "probe failed: " + failed;
        }
    }

    /** The middleware volume, or -1 when the call fails. */
    static int getVolume() {
        if (bridge == null) return -1;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(0);
            data.writeInt(KEY_VOLUME);
            data.writeInt(0);
            bridge.transact(CODE_GET, data, reply, 0);
            reply.readException();
            if (reply.readInt() == 0) return -1;   // null ConfigValue
            int type = reply.readInt();
            if (type != 1) return -1;              // not an int config: unexpected
            return reply.readInt();
        } catch (Exception failed) {
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** One volume write into the TV middleware; null on success, the failure otherwise.
     *  First tried through the framework's own TvNative (flow.jar is on the boot classpath, so
     *  its JNI write is reachable by reflection); the binder route is the fallback. */
    static String setVolume(int volume) {
        String reflected = setVolumeNative(volume);
        if (reflected == null) return null;
        String bound = setVolumeBinder(volume);
        return bound == null ? null : "native: " + reflected + " / binder: " + bound;
    }

    /** com.jamdeo.tv.service.handlers.TvNative.config_setOption_native(src, key, new ConfigValue(v));
     *  the TV middleware keeps volume per input source, so the source the write names is tried
     *  from a few known values (0 general, 13 the app source the set logs) until one takes. */
    private static String setVolumeNative(int volume) {
        try {
            Class<?> valueClass = Class.forName("com.jamdeo.tv.common.ConfigValue");
            Object value = valueClass.getConstructor(int.class).newInstance(volume);
            Class<?> tvNative = Class.forName("com.jamdeo.tv.service.handlers.TvNative");
            java.lang.reflect.Method set = tvNative
                    .getMethod("config_setOption_native", int.class, int.class, valueClass);
            StringBuilder rejected = new StringBuilder();
            for (int src : new int[]{0, 13, 1, 2, 3, 4, 5}) {
                int ret = (Integer) set.invoke(null, src, KEY_VOLUME, value);
                if (ret == 0) return null;
                rejected.append(src).append("->").append(ret).append(' ');
            }
            return "native rejected " + rejected;
        } catch (Exception failed) {
            return String.valueOf(failed);
        }
    }

    private static String setVolumeBinder(int volume) {
        if (bridge == null) return "no bridge";
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(0);
            data.writeInt(KEY_VOLUME);
            data.writeInt(1);                      // ConfigValue present
            data.writeInt(1);                      // ConfigValue type: int
            data.writeInt(volume);
            bridge.transact(CODE_SET, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0 ? null : "server returned false";
        } catch (Exception failed) {
            return String.valueOf(failed);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /**
     * One bounded reset probe (2026-11-15). The wedge: the volume option is missing from the TV
     * middleware's native option table, so every write bounces. The bridge's resetConfig (its
     * transaction 6, disassembled 2026-11-15) clears the bridge's pref cache and runs the native
     * factory_resetConfig_native(type) the server itself calls; type 3 is the user reset
     * ("doUserReset"), and 0 (factory, renames the TV) and 2 (protected clear) are never sent.
     * Also probed: transaction 4, checkAllConfigOptionsLoaded, and the same native reset through
     * flow.jar's boot-classpath JNI. Read/write of the volume key before and after tell whether
     * the option table came back. Results go to logcat and, through the caller's context, the
     * durable takeover.log.
     */
    static void probeReset(Context ctx, int resetType) {
        StringBuilder out = new StringBuilder("resetprobe: ");
        out.append("getBefore=").append(getVolume());
        out.append(" optsLoaded=").append(rawTransact(CODE_OPTIONS_LOADED, new int[0]));
        out.append(" reset").append(resetType).append("binder=")
                .append(rawTransact(CODE_RESET, new int[]{resetType}));
        out.append(" getAfterBinder=").append(getVolume());
        out.append(" native").append(resetType).append('=').append(factoryResetNative(resetType));
        out.append(" getAfterNative=").append(getVolume());
        String write = setVolumeBinder(10);            // same value 10 the wedge froze at
        out.append(" set10=").append(write == null ? "ok" : write);
        out.append(" set10native=").append(setVolumeNative(10));
        out.append(" getFinal=").append(getVolume());
        Log.i("HomeKeySvc", out.toString());
        logLine(ctx, out.toString());
    }

    /**
     * Audio-service probe (2026-11-15): the wedge blocks the ConfigurationService option path, but
     * the exported AudioService (com.jamdeo.tv.service/.AudioService, IAudioRemoteService) writes
     * TVMW directly — its mute flag demonstrably took during the 11-06 wedge. Method→code map is
     * the AIDL declaration order from the disassembly (code = index + 1): 1 changeArcVolume(I)Z,
     * 8 getMaxVolume()I, 10 getMinVolume()I, 11 getMuteFlag()Z, 13 getStartUpVolume()I,
     * 24 setStartUpVolume(I)Z. Reads first, one deliberate write of 14 (the wedge froze at 10),
     * read-back, then the mute flag again to confirm nothing got muted by accident. No other
     * codes are touched. The result goes to logcat and takeover.log.
     */
    static void probeAudio(Context ctx, int startupVolume) {
        Intent intent = new Intent()
                .setClassName("com.jamdeo.tv.service", "com.jamdeo.tv.service.AudioService");
        boolean bound;
        ServiceConnection connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                StringBuilder out = new StringBuilder("audioprobe: ");
                out.append("max=").append(audioCall(service, CODE_AUDIO_MAX_VOLUME));
                out.append(" min=").append(audioCall(service, CODE_AUDIO_MIN_VOLUME));
                out.append(" mute=").append(audioCall(service, CODE_AUDIO_GET_MUTE));
                out.append(" setStartup").append(startupVolume).append('=')
                        .append(audioCall(service, CODE_AUDIO_SET_STARTUP, startupVolume));
                out.append(" startupAfter=").append(audioCall(service, CODE_AUDIO_GET_STARTUP));
                out.append(" muteAfter=").append(audioCall(service, CODE_AUDIO_GET_MUTE));
                Log.i("HomeKeySvc", out.toString());
                logLine(ctx, out.toString());
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
            }
        };
        try {
            bound = ctx.bindService(intent, connection, Context.BIND_AUTO_CREATE);
        } catch (Exception failed) {
            Log.i("HomeKeySvc", "audioprobe bind failed: " + failed);
            logLine(ctx, "audioprobe bind failed: " + failed);
            return;
        }
        if (!bound) {
            Log.i("HomeKeySvc", "audioprobe bind returned false");
            logLine(ctx, "audioprobe bind returned false");
        }
    }

    /**
     * Native TIL-volume probe (2026-11-15). The bridge's own boot-time volume apply
     * (BaseService.setStartUpVolume, disassembled) writes TvNative.config_setOption_native
     * (currentInputSource, 0x0200000E, new ConfigValue(value)) and reads it back with
     * config_getOption_native — the error string beside the call names the option TIL_VOLUME,
     * the tilwrapper audio-HAL layer whose reads never died. This is a different key from the
     * dead 0x0E000002 config path. get/set through that key at src 13 (apps) and 0.
     */
    static void probeNativeVolume(Context ctx, int value) {
        StringBuilder out = new StringBuilder("nativevol: ");
        out.append("getBefore=").append(nativeGetVolume(13));
        out.append(" setSrc13=").append(nativeSetVolume(13, value));
        out.append(" getAfter13=").append(nativeGetVolume(13));
        out.append(" setSrc0=").append(nativeSetVolume(0, value));
        out.append(" getAfter0=").append(nativeGetVolume(0));
        Log.i("HomeKeySvc", out.toString());
        logLine(ctx, out.toString());
    }

    private static final int KEY_TIL_VOLUME = 0x0200000E;

    /**
     * The middleware's live TIL volume, the same 0-100 scale as the stream index, through
     * flow.jar's boot-classpath JNI; -1 on any failure. Proven read and write on 2026-11-15
     * (the write of 0 muted the set, 12 changed the level) while every ConfigurationService
     * write path bounced off the unregistered 0x0E000002 option.
     */
    static int tilVolume() {
        try {
            Object value = configValue(-1);
            Integer ret = (Integer) tvNativeMethod("config_getOption_native")
                    .invoke(null, 13, KEY_TIL_VOLUME, value);
            return ret != null && ret == 0 ? configInt(value) : -1;
        } catch (Exception failed) {
            return -1;
        }
    }

    /** Writes the middleware's live TIL volume at the app input source; true when it took. */
    static boolean setTilVolume(int volume) {
        if (volume < 0 || volume > 100) return false;
        try {
            Integer ret = (Integer) tvNativeMethod("config_setOption_native")
                    .invoke(null, 13, KEY_TIL_VOLUME, configValue(volume));
            return ret != null && ret == 0;
        } catch (Exception failed) {
            return false;
        }
    }

    private static Object configValue(int value) throws Exception {
        return Class.forName("com.jamdeo.tv.common.ConfigValue")
                .getConstructor(int.class).newInstance(value);
    }

    private static int configInt(Object value) throws Exception {
        return (Integer) value.getClass().getMethod("getIntValue").invoke(value);
    }

    private static java.lang.reflect.Method tvNativeMethod(String name) throws Exception {
        return Class.forName("com.jamdeo.tv.service.handlers.TvNative")
                .getMethod(name, int.class, int.class,
                        Class.forName("com.jamdeo.tv.common.ConfigValue"));
    }

    /** config_getOption_native(src, key, value): ret plus the value the option now holds. */
    private static String nativeGetVolume(int src) {
        try {
            Class<?> valueClass = Class.forName("com.jamdeo.tv.common.ConfigValue");
            Object value = valueClass.getConstructor(int.class).newInstance(-1);
            java.lang.reflect.Method get = Class
                    .forName("com.jamdeo.tv.service.handlers.TvNative")
                    .getMethod("config_getOption_native", int.class, int.class, valueClass);
            int ret = (Integer) get.invoke(null, src, KEY_TIL_VOLUME, value);
            int got = (Integer) valueClass.getMethod("getIntValue").invoke(value);
            return "ret=" + ret + " val=" + got;
        } catch (Exception failed) {
            return String.valueOf(failed);
        }
    }

    /** config_setOption_native(src, key, new ConfigValue(volume)): just the return code. */
    private static String nativeSetVolume(int src, int volume) {
        try {
            Class<?> valueClass = Class.forName("com.jamdeo.tv.common.ConfigValue");
            Object value = valueClass.getConstructor(int.class).newInstance(volume);
            java.lang.reflect.Method set = Class
                    .forName("com.jamdeo.tv.service.handlers.TvNative")
                    .getMethod("config_setOption_native", int.class, int.class, valueClass);
            return "ret=" + set.invoke(null, src, KEY_TIL_VOLUME, value);
        } catch (Exception failed) {
            return String.valueOf(failed);
        }
    }

    /**
     * Generic vendor-config probe (2026-11-21, stuck Bluetooth pairing). This TV's
     * first-time-experience option 0x01000017 reads TRUE out of TVMW's option table (a live
     * ret=0 JNI read through flow.jar's boot-classpath TvNative — the same read the settings
     * app's BluetoothPairingRequest runs via SystemManager.isFirstTimeExperienceEnabled), and
     * the receiver silently drops EVERY pairing request while it is true: no pairing dialog
     * ever launches and controllers time out (smali-checked 2026-11-21 in TvSettings
     * window_release0618). ConfigOptionManager's own get/setConfigurationBooleanValue run at
     * src 0 with a boolean ConfigValue; mirror them exactly. Writing false is the designed
     * end state — the vendor's own setup wizard writes it on completion; write true to put
     * the option back.
     */
    static void probeConfigSet(Context ctx, int key, boolean value) {
        StringBuilder out = new StringBuilder("cfgprobe 0x").append(Integer.toHexString(key))
                .append(": getBefore=").append(configBooleanGet(key));
        out.append(" set=").append(configBooleanSet(key, value));
        out.append(" getAfter=").append(configBooleanGet(key));
        Log.i("HomeKeySvc", out.toString());
        logLine(ctx, out.toString());
    }

    /** config_getOption_native(0, key, ConfigValue(boolean)): ret and the option's value. */
    private static String configBooleanGet(int key) {
        try {
            Class<?> valueClass = Class.forName("com.jamdeo.tv.common.ConfigValue");
            Object value = valueClass.getDeclaredConstructor(boolean.class).newInstance(false);
            Object ret = tvNativeAnyMethod("config_getOption_native", valueClass)
                    .invoke(null, 0, key, value);
            Object got = valueClass.getMethod("getBooleanValue").invoke(value);
            return "ret=" + ret + " val=" + got;
        } catch (Exception failed) {
            return String.valueOf(failed);
        }
    }

    /** config_setOption_native(0, key, ConfigValue(value)): just the return code. */
    private static String configBooleanSet(int key, boolean value) {
        try {
            Class<?> valueClass = Class.forName("com.jamdeo.tv.common.ConfigValue");
            Object box = valueClass.getDeclaredConstructor(boolean.class).newInstance(value);
            Object ret = tvNativeAnyMethod("config_setOption_native", valueClass)
                    .invoke(null, 0, key, box);
            return "ret=" + ret;
        } catch (Exception failed) {
            return String.valueOf(failed);
        }
    }

    /** TvNative's (int, int, ConfigValue) static methods; declared-lookup because the vendor
     *  ConfigValue constructors are not guaranteed public. */
    private static java.lang.reflect.Method tvNativeAnyMethod(String name, Class<?> valueClass)
            throws Exception {
        java.lang.reflect.Method method = Class
                .forName("com.jamdeo.tv.service.handlers.TvNative")
                .getDeclaredMethod(name, int.class, int.class, valueClass);
        method.setAccessible(true);
        return method;
    }

    private static final String AUDIO_DESCRIPTOR = "com.jamdeo.tv.service.IAudioRemoteService";
    private static final int CODE_AUDIO_ARC_VOLUME = 1;     // changeArcVolume(I)Z
    private static final int CODE_AUDIO_MAX_VOLUME = 8;     // getMaxVolume()I
    private static final int CODE_AUDIO_MIN_VOLUME = 10;    // getMinVolume()I
    private static final int CODE_AUDIO_GET_MUTE = 11;      // getMuteFlag()Z
    private static final int CODE_AUDIO_GET_STARTUP = 13;   // getStartUpVolume()I
    private static final int CODE_AUDIO_SET_STARTUP = 24;   // setStartUpVolume(I)Z

    /** One IAudioRemoteService transact: the interface token, then int args; the reply's int
     *  (return value or boolean) as a string, or the failure. */
    private static String audioCall(IBinder audio, int code, int... args) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(AUDIO_DESCRIPTOR);
            for (int arg : args) data.writeInt(arg);
            audio.transact(code, data, reply, 0);
            reply.readException();
            return String.valueOf(reply.readInt());
        } catch (Exception failed) {
            return String.valueOf(failed);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static void logLine(Context ctx, String line) {
        if (ctx == null) return;
        File dir = ctx.getExternalFilesDir(null);
        if (dir == null) return;
        try (FileWriter w = new FileWriter(new File(dir, "takeover.log"), true)) {
            w.write(SystemClock.elapsedRealtime() / 1000L + "s " + line + "\n");
        } catch (IOException unwritable) {
        }
    }

    private static final int CODE_OPTIONS_LOADED = 4;
    private static final int CODE_RESET = 6;

    /** One raw transact with the interface token and int args; the reply's first ints as hex. */
    private static String rawTransact(int code, int[] args) {
        if (bridge == null) return "no-bridge";
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            for (int arg : args) data.writeInt(arg);
            bridge.transact(code, data, reply, 0);
            reply.readException();
            StringBuilder out = new StringBuilder("[");
            for (int i = 0, ints = reply.dataSize() / 4; i < 6 && i < ints; i++) {
                if (i > 0) out.append(',');
                out.append(Integer.toHexString(reply.readInt()));
            }
            return out.append(']').toString();
        } catch (Exception failed) {
            return String.valueOf(failed);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** The server's own hammer through the boot-classpath JNI; int return, 0 on success. */
    private static String factoryResetNative(int type) {
        try {
            Class<?> tvNative = Class.forName("com.jamdeo.tv.service.handlers.TvNative");
            java.lang.reflect.Method reset = tvNative
                    .getMethod("factory_resetConfig_native", int.class);
            return String.valueOf(reset.invoke(null, type));
        } catch (Exception failed) {
            return String.valueOf(failed);
        }
    }
}
