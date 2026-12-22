package io.github.foxdenlabs.vivarium;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.WebView;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/*
 * Experimental WebGPU. Chromium refuses WebGPU on GPUs it hasn't cleared yet.
 * Chrome has a flag to skip that check, WebView doesn't offer it to apps. The
 * check runs in this app's own process though, from a list of switches read
 * when the engine starts, so the switch is added after WebView is loaded and
 * before the first WebView exists.
 *
 * Off unless asked for. If a WebView update moves things, nothing happens and
 * the shelf says so. Two starts in a row that don't last turn it off again.
 */
final class WebGpu {

    private static final String TAG = "VivariumWebGpu";
    private static final String SWITCH = "enable-unsafe-webgpu";
    private static final String PREFS = "webgpu";
    private static final long SETTLED = 5_000;

    private static boolean tried;
    private static volatile boolean active;

    private WebGpu() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean supported() { return Build.VERSION.SDK_INT >= 28; }
    static boolean active() { return active; }
    static boolean on(Context ctx) { return prefs(ctx).getBoolean("on", false); }

    /** True once after it turned itself off. */
    static boolean takeTripped(Context ctx) {
        SharedPreferences p = prefs(ctx);
        boolean t = p.getBoolean("tripped", false);
        if (t) p.edit().remove("tripped").apply();
        return t;
    }

    @SuppressLint("ApplySharedPref")
    static void set(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean("on", on).remove("strikes").remove("tripped").commit();
    }

    /** Main thread, before the first WebView of the process. */
    @SuppressLint("ApplySharedPref")
    static void apply(Context ctx) {
        if (tried) return;
        tried = true;
        if (!supported() || !on(ctx)) return;
        final SharedPreferences p = prefs(ctx);
        int strikes = p.getInt("strikes", 0);
        if (strikes >= 2) {
            p.edit().putBoolean("on", false).remove("strikes").putBoolean("tripped", true).commit();
            return;
        }
        p.edit().putInt("strikes", strikes + 1).commit();
        new Handler(Looper.getMainLooper()).postDelayed(() -> p.edit().remove("strikes").apply(), SETTLED);
        try {
            addSwitch(WebView.getWebViewClassLoader(), SWITCH);
            active = true;
        } catch (Throwable t) {
            Log.w(TAG, "this WebView didn't take the switch", t);
        }
    }

    // The class keeps its name in release builds, its members don't, so those
    // are found by shape: the one static instance, and add(name, value).
    static void addSwitch(ClassLoader glue, String name) throws Exception {
        ClassLoader engine = Class.forName(
            "org.chromium.support_lib_glue.SupportLibReflectionUtil", false, glue).getClassLoader();
        Class<?> type = Class.forName("org.chromium.base.CommandLine", true, engine);
        Object line = null;
        for (Field f : type.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && f.getType() == type) {
                f.setAccessible(true);
                line = f.get(null);
            }
        }
        if (line == null) throw new NoSuchFieldException("instance");

        Method add = null, has = null;
        for (Method m : type.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers())) continue;
            Class<?>[] a = m.getParameterTypes();
            if (a.length == 2 && a[0] == String.class && a[1] == String.class && m.getReturnType() == void.class) {
                if (add != null) throw new NoSuchMethodException("add is ambiguous");
                add = m;
            } else if (a.length == 1 && a[0] == String.class && m.getReturnType() == boolean.class) {
                has = m;
            }
        }
        if (add == null) throw new NoSuchMethodException("add");
        add.setAccessible(true);
        add.invoke(line, name, "");
        if (has != null) {
            has.setAccessible(true);
            if (!Boolean.TRUE.equals(has.invoke(line, name))) throw new IllegalStateException("did not stick");
        }
    }
}
