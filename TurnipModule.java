package com.turnip.switcher;

import android.util.Log;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

/**
 * Vector / libxposed API 102 entry point (listed in META-INF/xposed/java_init.list).
 *
 * How the redirect works
 * ----------------------
 * Android's Vulkan loader (libvulkan.so) already supports a *per-process* "updatable
 * graphics driver": before it falls back to the built-in /vendor/lib64/hw/vulkan.<hw>.so
 * it asks GraphicsEnv for a driver linker-namespace, and if one exists it dlopens
 * vulkan.<hw>.so from THAT directory instead.  The namespace is only created when the
 * process calls
 *     android.os.GraphicsEnvironment.setDriverPathAndSphalLibraries(path, sphalLibs)
 * which normally only happens for apps opted in to Game Driver.
 *
 * This module calls that method inside the selected app's own process, at
 * onPackageLoaded() (before the app's first line of code and long before Vulkan is
 * initialised), pointing it at /data/local/tmp/turnip.  Because it is a plain dlopen in
 * the app's own process there is no bind mount, so KernelSU-Next "Umount modules",
 * Zygisk Next denylist unmounting and mount-namespace isolation are irrelevant.
 *
 * Safety
 * ------
 *  - Nothing is replaced on disk and nothing runs at boot.
 *  - Only packages listed in /data/local/tmp/turnip/config.txt (written by the companion
 *    UI) AND ticked in Vector's scope are touched.  Every other process keeps the stock driver.
 *  - If the driver file is missing / unreadable (e.g. SELinux), flagged incompatible by the
 *    companion, or anything throws, we do nothing and the app uses the stock driver.
 *    (libvulkan aborts the process if an *armed* driver then fails to load, which is why
 *    we pre-validate so strictly.)
 */
public class TurnipModule extends XposedModule {

    private static final String TAG = "TurnipHook";
    private static final String DIR = "/data/local/tmp/turnip";
    private static final String CFG = DIR + "/config.txt";

    private boolean armed;

    public TurnipModule() {
        super();
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        try {
            Log.i(TAG, "module loaded in " + param.getProcessName()
                    + " (xposed api " + getApiVersion()
                    + ", " + getFrameworkName() + " " + getFrameworkVersion() + ")");
        } catch (Throwable ignored) {
            Log.i(TAG, "module loaded");
        }
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        if (!param.isFirstPackage()) return;
        final String pkg = param.getPackageName();
        try {
            arm(pkg);
        } catch (Throwable t) {
            Log.e(TAG, "[" + pkg + "] unexpected error, stock driver kept", t);
        }
    }

    private void arm(String pkg) throws Exception {
        if (armed) return;

        File cfgFile = new File(CFG);
        if (!cfgFile.isFile() || !cfgFile.canRead()) {
            Log.w(TAG, "[" + pkg + "] " + CFG + " not readable (missing, or SELinux label?) -> stock driver");
            return;
        }

        String lib = "vulkan.adreno.so";
        boolean compat = true;
        boolean selected = false;
        try (BufferedReader br = new BufferedReader(new FileReader(cfgFile))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.startsWith("lib=")) lib = line.substring(4).trim();
                else if (line.startsWith("compat=")) compat = !line.substring(7).trim().equals("0");
                else if (line.startsWith("pkg=") && line.substring(4).trim().equals(pkg)) selected = true;
            }
        }

        if (!selected) {
            Log.d(TAG, "[" + pkg + "] not selected -> stock driver");
            return;
        }
        if (!compat) {
            Log.w(TAG, "[" + pkg + "] driver flagged incompatible by companion app -> stock driver");
            return;
        }
        if (lib.isEmpty() || lib.contains("/") || !lib.endsWith(".so")) {
            Log.w(TAG, "[" + pkg + "] bad lib name '" + lib + "' -> stock driver");
            return;
        }

        File so = new File(DIR, lib);
        if (!so.isFile() || !so.canRead() || so.length() < 65536L || !looksLikeElf(so)) {
            Log.w(TAG, "[" + pkg + "] " + so + " missing/unreadable/not ELF (SELinux?) -> stock driver");
            return;
        }

        Method m = findMethod(Class.forName("android.os.GraphicsEnvironment"),
                "setDriverPathAndSphalLibraries", String.class, String.class);
        m.setAccessible(true);
        m.invoke(null, DIR, "");
        armed = true;
        Log.i(TAG, "[" + pkg + "] armed: Vulkan loader will use " + so + " (process "
                + android.os.Process.myPid() + ")");
    }

    private static boolean looksLikeElf(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] h = new byte[4];
            return in.read(h) == 4 && h[0] == 0x7f && h[1] == 'E' && h[2] == 'L' && h[3] == 'F';
        } catch (Throwable t) {
            return false;
        }
    }

    /** Normal reflection first; if hidden-API policy blocks it, retry through meta-reflection. */
    private static Method findMethod(Class<?> c, String name, Class<?>... types) throws Exception {
        try {
            return c.getDeclaredMethod(name, types);
        } catch (NoSuchMethodException e) {
            Method gdm = Class.class.getDeclaredMethod("getDeclaredMethod", String.class, Class[].class);
            return (Method) gdm.invoke(c, name, types);
        }
    }
}
