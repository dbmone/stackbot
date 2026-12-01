package com.stackbot;

import android.content.Context;
import android.content.SharedPreferences;

/** Настройки, которые переживают перезапуск: задержка (в т.ч. выученная), авто-подстройка, масштаб захвата. */
final class Prefs {
    private static final String NAME = "stackbot";
    static final String LATENCY = "latency_ms";
    static final String AUTO = "auto_latency";
    static final String SCALE = "capture_scale";

    private Prefs() { }

    static SharedPreferences get(Context c) {
        return c.getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    static float latency(Context c) { return get(c).getFloat(LATENCY, 45f); }
    static boolean auto(Context c) { return get(c).getBoolean(AUTO, true); }
    static int scale(Context c) { return Math.max(1, Math.min(4, get(c).getInt(SCALE, 2))); }

    static void save(Context c, float latency, boolean auto, int scale) {
        get(c).edit().putFloat(LATENCY, latency).putBoolean(AUTO, auto).putInt(SCALE, scale).apply();
    }

    static void saveLatency(Context c, float latency) {
        get(c).edit().putFloat(LATENCY, latency).apply();
    }
}
