package dev.cloneforge.runtime.hooks;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * eMola (Viettel VDS Smart OTP) device-security neutralizer.
 *
 * The VDS SDK (libvds-sotp.so) rejects cloned apps: its TamperDetector native check sees a
 * different APK signature, and Utils.checkSecurity reports the clone as compromised. This
 * hook logs the detector values and inline-hooks those native checks inside this clone
 * process only, so Smart OTP ("OTP Inteligente") registration is allowed.
 *
 * It does nothing in clones that do not bundle the VDS security classes.
 */
public final class VdsSecurityHook {

    private static final String TAG = "CloneForgeRuntime";
    private static final String TAMPER_DETECTOR =
            "vn.com.viettel.vds.vanillalib.app.security.TamperDetector";
    private static final String VDS_LIB = "vds-sotp";

    private static volatile boolean sStarted;

    private static native boolean nativeNeutralize();

    private VdsSecurityHook() {
    }

    public static void onApplicationCreated(final Application application) {
        if (application == null || sStarted) {
            return;
        }
        try {
            if (!classExists(application, TAMPER_DETECTOR)) {
                return;
            }
            sStarted = true;
            Log.i(TAG, "VDS Smart OTP security detected; installing neutralizer");
            final Handler handler = new Handler(Looper.getMainLooper());
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    probeAndNeutralize(application);
                }
            }, 800L);
            // The React Native VDS module may load its native library later; hook again.
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    neutralize();
                }
            }, 5000L);
        } catch (Throwable t) {
            Log.w(TAG, "VDS security hook schedule failed", t);
        }
    }

    private static boolean classExists(Context context, String name) {
        try {
            Class.forName(name, false, context.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void neutralize() {
        try {
            // Make sure the VDS native library is loaded so its JNI exports can be hooked.
            System.loadLibrary(VDS_LIB);
        } catch (Throwable t) {
            Log.w(TAG, "VDS loadLibrary failed: " + t);
        }
        try {
            boolean ok = nativeNeutralize();
            Log.i(TAG, "VDS native neutralize result=" + ok);
        } catch (Throwable t) {
            Log.w(TAG, "VDS native neutralize failed", t);
        }
        forceCheckFlagFalse();
    }

    private static void probeAndNeutralize(Application application) {
        ClassLoader cl = application.getClassLoader();
        try {
            logBoolean(cl, application, "RootDetector", "isRooted");
            logBoolean(cl, application, "TaintDetector", "isTainted");
            logBoolean(cl, application, "EmulatorDetector", "isInsideEmulator");
            logBoolean(cl, application, "DetectAppClone", "isAppCloned");
        } catch (Throwable t) {
            Log.w(TAG, "VDS detector probe failed", t);
        }
        neutralize();
        try {
            logBoolean(cl, application, "TamperDetector", "ism");
            Class<?> utilsClass = Class.forName(
                    "vn.com.viettel.vds.vanillalib.app.security.Utils", false, cl);
            Method check = utilsClass.getMethod("checkSecurity", Context.class);
            Log.i(TAG, "VDS checkSecurity=" + check.invoke(null, application));
        } catch (Throwable t) {
            Log.w(TAG, "VDS post-neutralize probe failed: " + t);
        }
        logWrapperState(cl);
    }

    private static void logBoolean(ClassLoader cl, Context context, String shortName, String method) {
        try {
            Class<?> c = Class.forName(
                    "vn.com.viettel.vds.vanillalib.app.security." + shortName, false, cl);
            Method m = c.getMethod(method, Context.class);
            Object r = m.invoke(null, context);
            Log.i(TAG, "VDS " + shortName + "." + method + "=" + r);
        } catch (Throwable t) {
            Log.i(TAG, "VDS " + shortName + "." + method + " check failed: " + t);
        }
    }

    /** Logs the SmartAuthSdk wrapper flag b and forces b=false (checks skipped -> secure). */
    private static void logWrapperState(ClassLoader cl) {
        try {
            Class<?> aClass = Class.forName(
                    "io.github.congtuyenvip.smartauthsdk.a", false, cl);
            Object instance = null;
            try {
                Method getInstance = aClass.getDeclaredMethod("a");
                getInstance.setAccessible(true);
                instance = getInstance.invoke(null);
            } catch (Throwable ignored) {
            }
            Field b = aClass.getDeclaredField("b");
            b.setAccessible(true);
            if (instance != null) {
                boolean old = b.getBoolean(instance);
                b.setBoolean(instance, false);
                Log.i(TAG, "VDS wrapper.b=" + old + " -> false");
                try {
                    Method e = aClass.getDeclaredMethod("e");
                    e.setAccessible(true);
                    Object pair = e.invoke(instance);
                    Log.i(TAG, "VDS wrapper.e()=" + pair);
                } catch (Throwable t) {
                    Log.i(TAG, "VDS wrapper.e() failed: " + t);
                }
            } else {
                Log.i(TAG, "VDS wrapper.b not accessible (no singleton)");
            }
        } catch (Throwable t) {
            Log.i(TAG, "VDS wrapper state check skipped: " + t);
        }
    }

    private static void forceCheckFlagFalse() {
        try {
            ClassLoader cl = VdsSecurityHook.class.getClassLoader();
            if (cl == null) {
                return;
            }
            Class<?> aClass = Class.forName(
                    "io.github.congtuyenvip.smartauthsdk.a", false, cl);
            Method getInstance = aClass.getDeclaredMethod("a");
            getInstance.setAccessible(true);
            Object instance = getInstance.invoke(null);
            if (instance == null) {
                return;
            }
            Field b = aClass.getDeclaredField("b");
            b.setAccessible(true);
            b.setBoolean(instance, false);
        } catch (Throwable ignored) {
        }
    }
}
