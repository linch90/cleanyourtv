package com.gathin.tvhome;

import android.os.IBinder;
import android.os.Parcel;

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
}
