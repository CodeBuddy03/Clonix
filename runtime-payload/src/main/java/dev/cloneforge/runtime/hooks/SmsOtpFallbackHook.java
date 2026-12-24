package dev.cloneforge.runtime.hooks;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.telephony.SmsMessage;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Per-clone SMS OTP fallback.
 *
 * Apps that use Google's SMS Retriever API (eMola, banking apps, ...) receive the OTP SMS
 * only when the SMS carries an 11-character hash derived from the ORIGINAL package name and
 * signing certificate. A clone has a different package name and signing key, so Google Play
 * services never delivers the OTP SMS to it.
 *
 * When the original app declared com.google.android.gms.permission.RECEIVE_SMS, the builder
 * adds android.permission.RECEIVE_SMS to the clone and the installer grants it. This hook
 * then listens for the normal SMS_RECEIVED broadcast, extracts the OTP, and feeds it to the
 * app's own SMS Retriever receiver through the app's internal SMS_RETRIEVER_RESULT broadcast
 * (same package/UID). The app's existing OTP screen and JS logic are unchanged.
 *
 * The SMS broadcast is never aborted, so the Messages app and other receivers still get it.
 *
 * When RECEIVE_SMS was not granted at install time (normal package-installer flow without
 * Shizuku or root), the clone asks the user for it once, on its first screen. After the
 * grant the receiver is registered, so the OTP step works the same way as the original app.
 */
public final class SmsOtpFallbackHook {

    private static final String TAG = "CloneForgeRuntime";
    private static final String PERMISSION_RECEIVE_SMS = "android.permission.RECEIVE_SMS";
    private static final String ACTION_SMS_RECEIVED = "android.provider.Telephony.SMS_RECEIVED";
    private static final String ACTION_RETRIEVER_RESULT = "SMS_RETRIEVER_RESULT";
    private static final String ACTION_GMS_SMS_RETRIEVED = "com.google.android.gms.auth.api.phone.SMS_RETRIEVED";
    private static final String EXTRA_GMS_STATUS = "com.google.android.gms.auth.api.phone.EXTRA_STATUS";
    private static final String EXTRA_GMS_SMS_MESSAGE = "com.google.android.gms.auth.api.phone.EXTRA_SMS_MESSAGE";
    private static final String GMS_STATUS_CLASS = "com.google.android.gms.common.api.Status";
    private static final String PREFS = "cloneforge_runtime";
    private static final String KEY_SMS_ASKS = "sms_permission_ask_count";
    private static final int MAX_SMS_ASKS = 2;
    private static final int REQUEST_RECEIVE_SMS = 0xCF01;
    /** SharedPreferences used by the app's own SMS Retriever module (eMola). */
    private static final String APP_SMS_RETRIEVER_PREFS = "sms_retriever_prefs";
    private static final String SMS_RECEIVER_CLASS = "dev.cloneforge.runtime.hooks.SmsOtpReceiver";

    private static final Pattern KEYWORD_OTP = Pattern.compile(
            "(?i)(?:otp|c[o\u00f3]digo|code|verifica[c\u00e7][a\u00e3]o|pin|senha)\\D{0,24}(\\d{4,8})");
    private static final Pattern SIX_DIGITS = Pattern.compile("(?<!\\d)(\\d{6})(?!\\d)");
    private static final Pattern FOUR_TO_EIGHT_DIGITS = Pattern.compile("(?<!\\d)(\\d{4,8})(?!\\d)");
    /** Same 6-digit patterns as eMola's SmsBroadcastReceiver, in the same order. */
    private static final Pattern[] EMOLA_OTP_PATTERNS = new Pattern[] {
            Pattern.compile("(?<!\\w)(\\d{6})(?!\\w)(?!\\s*L1RA7MpeDaQ)"),
            Pattern.compile("(\\d{6})\\s+(?:using|usando)"),
            Pattern.compile("(?:your|seu)\\s+otp\\s*:?\\s*(\\d{6})", Pattern.CASE_INSENSITIVE),
            Pattern.compile("otp\\s*:?\\s*(\\d{6})", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(?<!\\w)(\\d{6})(?!\\w)(?!\\s*lzEcV2O0B06)")
    };
    /** Time allowed for the app's own SMS Retriever receiver to store the OTP. */
    private static final long FALLBACK_DELAY_MS = 500L;

    private static final AtomicBoolean sRegistered = new AtomicBoolean(false);
    private static final AtomicBoolean sPermissionWatchInstalled = new AtomicBoolean(false);

    private SmsOtpFallbackHook() {
    }

    /**
     * Schedules installation on the main thread once the Application context is available.
     * Safe to call multiple times and from any thread.
     */
    public static void schedule(final String clonePkg) {
        try {
            final Handler handler = new Handler(Looper.getMainLooper());
            final int[] attempts = {0};
            handler.post(new Runnable() {
                @Override
                public void run() {
                    Context ctx = currentApplicationContext();
                    if (ctx != null) {
                        install(ctx, clonePkg);
                        return;
                    }
                    if (attempts[0]++ < 20) {
                        handler.postDelayed(this, 500);
                    }
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "SMS OTP fallback scheduling failed", t);
        }
    }

    /**
     * Called from CFComponentFactory right after the Application instance is created, before
     * any Activity can resume. Removes the startup race where the first onActivityResumed
     * could fire before the permission watch was registered.
     */
    public static void onApplicationCreated(final Application application) {
        if (application == null) {
            return;
        }
        try {
            if (!dev.cloneforge.runtime.CloneRuntimeEngine.isSmsRetrieverFallback()) {
                return;
            }
            final String clonePkg = dev.cloneforge.runtime.CloneRuntimeEngine.getClonePackage();
            if (clonePkg == null || clonePkg.isEmpty()) {
                return;
            }
            watchApplication(application, clonePkg);
        } catch (Throwable t) {
            Log.w(TAG, "SMS OTP fallback early watch failed", t);
        }
    }

    /**
     * Registers the SMS_RECEIVED receiver when RECEIVE_SMS has been granted. Otherwise asks
     * the user for the permission once, on the first resumed screen of the clone.
     */
    public static void install(Context context, final String clonePkg) {
        if (context == null || clonePkg == null || clonePkg.isEmpty()) {
            return;
        }
        try {
            if (context.checkSelfPermission(PERMISSION_RECEIVE_SMS)
                    == PackageManager.PERMISSION_GRANTED) {
                registerReceiver(context, clonePkg);
                return;
            }
            Log.i(TAG, "SMS OTP fallback waiting for RECEIVE_SMS grant");
            Context app = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
            if (app instanceof Application && declaresReceiveSms(app)) {
                watchApplication((Application) app, clonePkg);
            }
        } catch (Throwable t) {
            Log.w(TAG, "SMS OTP fallback install failed", t);
        }
    }

    private static void registerReceiver(Context context, final String clonePkg) {
        if (!sRegistered.compareAndSet(false, true)) {
            return;
        }
        try {
            final Context app = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
            if (hasManifestSmsReceiver(app)) {
                // New clones declare SmsOtpReceiver in the manifest; it also runs when the
                // clone is frozen or closed, so no dynamic receiver is registered twice.
                Log.i(TAG, "SMS OTP receiver active (manifest) for " + clonePkg);
                return;
            }
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    BroadcastReceiver.PendingResult pending = null;
                    try {
                        pending = goAsync();
                        SmsOtpFallbackHook.handleSms(c, intent, clonePkg, pending);
                        pending = null; // handleSms now owns and finishes it
                    } catch (Throwable t) {
                        Log.w(TAG, "SMS OTP fallback error", t);
                    } finally {
                        finishPending(pending);
                    }
                }
            };
            IntentFilter filter = new IntentFilter(ACTION_SMS_RECEIVED);
            filter.setPriority(999);
            app.registerReceiver(receiver, filter);
            Log.i(TAG, "SMS OTP fallback receiver active for " + clonePkg);
        } catch (Throwable t) {
            sRegistered.set(false);
            Log.w(TAG, "SMS OTP fallback receiver registration failed", t);
        }
    }

    /** True when the clone manifest declares the clone runtime's SmsOtpReceiver. */
    private static boolean hasManifestSmsReceiver(Context context) {
        try {
            PackageInfo pi = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), PackageManager.GET_RECEIVERS);
            if (pi.receivers != null) {
                for (ActivityInfo ai : pi.receivers) {
                    if (ai != null && SMS_RECEIVER_CLASS.equals(ai.name)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            // fall through: use the dynamic receiver
        }
        return false;
    }

    /** True when the clone manifest declares RECEIVE_SMS (added by the patcher). */
    private static boolean declaresReceiveSms(Context context) {
        try {
            String[] requested = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), PackageManager.GET_PERMISSIONS)
                    .requestedPermissions;
            if (requested != null) {
                for (String p : requested) {
                    if (PERMISSION_RECEIVE_SMS.equals(p)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            // fall through: not declared
        }
        return false;
    }

    /**
     * Watches Activity resumes on [application]: registers the receiver as soon as RECEIVE_SMS
     * is granted, or asks for it once from the first resumed Activity. The answer is stored in
     * the clone's private prefs, so a denial is respected and never re-asked.
     */
    private static void watchApplication(final Application application, final String clonePkg) {
        if (!sPermissionWatchInstalled.compareAndSet(false, true)) {
            return;
        }
        try {
            application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
                }

                @Override
                public void onActivityStarted(Activity activity) {
                }

                @Override
                public void onActivityResumed(Activity activity) {
                    try {
                        if (application.checkSelfPermission(PERMISSION_RECEIVE_SMS)
                                == PackageManager.PERMISSION_GRANTED) {
                            application.unregisterActivityLifecycleCallbacks(this);
                            registerReceiver(application, clonePkg);
                            return;
                        }
                        if (!declaresReceiveSms(application)) {
                            application.unregisterActivityLifecycleCallbacks(this);
                            return;
                        }
                        SharedPreferences p = application.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                        int asked = p.getInt(KEY_SMS_ASKS, 0);
                        if (asked >= MAX_SMS_ASKS) {
                            // Asked twice and still denied (or "don't ask again"): stop watching.
                            application.unregisterActivityLifecycleCallbacks(this);
                            return;
                        }
                        p.edit().putInt(KEY_SMS_ASKS, asked + 1).apply();
                        Log.i(TAG, "Requesting RECEIVE_SMS for SMS OTP autofill (ask " + (asked + 1) + ")");
                        activity.requestPermissions(
                                new String[]{PERMISSION_RECEIVE_SMS}, REQUEST_RECEIVE_SMS);
                    } catch (Throwable t) {
                        Log.w(TAG, "RECEIVE_SMS request failed", t);
                        application.unregisterActivityLifecycleCallbacks(this);
                    }
                }

                @Override
                public void onActivityPaused(Activity activity) {
                }

                @Override
                public void onActivityStopped(Activity activity) {
                }

                @Override
                public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
                }

                @Override
                public void onActivityDestroyed(Activity activity) {
                }
            });
        } catch (Throwable t) {
            sPermissionWatchInstalled.set(false);
            Log.w(TAG, "RECEIVE_SMS permission watch failed", t);
        }
    }

    static void handleSms(Context context, Intent intent, String clonePkg,
            BroadcastReceiver.PendingResult pending) {
        boolean deferred = false;
        try {
            if (intent == null || intent.getExtras() == null) {
                return;
            }
            Object[] pdus = (Object[]) intent.getExtras().get("pdus");
            if (pdus == null || pdus.length == 0) {
                return;
            }
            String format = intent.getStringExtra("format");
            StringBuilder body = new StringBuilder();
            for (Object pdu : pdus) {
                if (!(pdu instanceof byte[])) {
                    continue;
                }
                SmsMessage sm;
                if (format != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    sm = SmsMessage.createFromPdu((byte[]) pdu, format);
                } else {
                    sm = SmsMessage.createFromPdu((byte[]) pdu);
                }
                if (sm != null && sm.getMessageBody() != null) {
                    body.append(sm.getMessageBody());
                }
            }
            final String sms = body.toString();
            if (sms.isEmpty()) {
                return;
            }
            final String otp = extractOtp(sms);
            if (otp == null) {
                return;
            }
            final Context app = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
            final long beforeTs = getPrefsTimestamp(app);
            boolean gmsSent = sendGmsSmsRetrieverBroadcast(app, clonePkg, sms);
            if (!gmsSent) {
                deliverFallback(app, clonePkg, sms, otp);
                return;
            }
            final BroadcastReceiver.PendingResult result = pending;
            deferred = true;
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        long afterTs = getPrefsTimestamp(app);
                        String afterOtp = getPrefsOtp(app);
                        if (afterTs > beforeTs && otp.equals(afterOtp)) {
                            Log.i(TAG, "SMS OTP stored by app receiver; fallback skipped");
                        } else {
                            Log.i(TAG, "SMS OTP not stored by app receiver; using fallback");
                            deliverFallback(app, clonePkg, sms, otp);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "SMS OTP fallback check failed", t);
                    } finally {
                        finishPending(result);
                    }
                }
            }, FALLBACK_DELAY_MS);
        } catch (Throwable t) {
            Log.w(TAG, "SMS OTP handling failed", t);
        } finally {
            if (!deferred) {
                finishPending(pending);
            }
        }
    }

    /** Writes the result the way the app's own receiver does, used only if the app missed it. */
    private static void deliverFallback(Context context, String clonePkg, String sms, String otp) {
        try {
            long now = System.currentTimeMillis();
            saveOtpResult(context, sms, otp, now);
            Intent result = new Intent(ACTION_RETRIEVER_RESULT);
            result.setPackage(clonePkg);
            result.putExtra("timestamp", now);
            result.putExtra("needsConsent", false);
            result.putExtra("success", true);
            result.putExtra("sms", sms);
            result.putExtra("otp", otp);
            context.sendBroadcast(result);
            Log.i(TAG, "SMS OTP saved and forwarded by fallback (otp length=" + otp.length() + ")");
        } catch (Throwable t) {
            Log.w(TAG, "SMS OTP fallback delivery failed", t);
        }
    }

    private static long getPrefsTimestamp(Context context) {
        try {
            return context.getSharedPreferences(APP_SMS_RETRIEVER_PREFS, Context.MODE_PRIVATE)
                    .getLong("timestamp", 0L);
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static String getPrefsOtp(Context context) {
        try {
            return context.getSharedPreferences(APP_SMS_RETRIEVER_PREFS, Context.MODE_PRIVATE)
                    .getString("otp", null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void finishPending(BroadcastReceiver.PendingResult pending) {
        if (pending != null) {
            try {
                pending.finish();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Sends the broadcast Google Play services would send to a Google SMS Retriever app
     * (e.g. MB WAY): action SMS_RETRIEVED with EXTRA_STATUS (Status.SUCCESS) and
     * EXTRA_SMS_MESSAGE (the full SMS text). The app's own receiver reads the message and
     * fills the OTP screen. Skipped silently when the app does not bundle the GMS Status class
     * or does not use the standard SMS Retriever API.
     */
    private static boolean sendGmsSmsRetrieverBroadcast(Context context, String clonePkg, String sms) {
        try {
            if (!declaresGmsSmsRetriever(context)) {
                return false;
            }
            ClassLoader cl = context.getClassLoader();
            if (cl == null) {
                cl = SmsOtpFallbackHook.class.getClassLoader();
            }
            Class<?> statusClass = Class.forName(GMS_STATUS_CLASS, false, cl);
            Object status = null;
            try {
                status = statusClass.getConstructor(int.class).newInstance(0);
            } catch (Throwable ignored) {
                try {
                    status = statusClass.getField("RESULT_SUCCESS").get(null);
                } catch (Throwable ignored2) {
                    // no usable success status
                }
            }
            if (!(status instanceof Parcelable)) {
                Log.i(TAG, "Google SMS Retriever broadcast skipped: Status not available");
                return false;
            }
            Intent gms = new Intent(ACTION_GMS_SMS_RETRIEVED);
            gms.setPackage(clonePkg);
            gms.putExtra(EXTRA_GMS_STATUS, (Parcelable) status);
            gms.putExtra(EXTRA_GMS_SMS_MESSAGE, sms);
            context.sendBroadcast(gms);
            Log.i(TAG, "Google SMS Retriever broadcast sent to app");
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "Google SMS Retriever broadcast skipped: " + t.getClass().getSimpleName());
            return false;
        }
    }

    /** True when the clone manifest declares a receiver for the Google SMS Retriever result. */
    private static boolean declaresGmsSmsRetriever(Context context) {
        try {
            Intent probe = new Intent(ACTION_GMS_SMS_RETRIEVED);
            probe.setPackage(context.getPackageName());
            List<ResolveInfo> receivers =
                    context.getPackageManager().queryBroadcastReceivers(probe, 0);
            return receivers != null && !receivers.isEmpty();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Saves the result with the same keys the app's own SMS Retriever receiver uses
     * (eMola reads "sms_retriever_prefs"). The app checks these at its next OTP step, so
     * the code is not lost when the clone is frozen or restarted between steps.
     */
    private static void saveOtpResult(Context context, String sms, String otp, long timestamp) {
        try {
            SharedPreferences sp = context.getSharedPreferences(
                    APP_SMS_RETRIEVER_PREFS, Context.MODE_PRIVATE);
            sp.edit()
                    .putBoolean("success", true)
                    .putBoolean("needs_consent", false)
                    .putLong("timestamp", timestamp)
                    .putString("sms_text", sms)
                    .putString("otp", otp)
                    .remove("error")
                    .remove("consent_intent")
                    .commit();
        } catch (Throwable t) {
            Log.w(TAG, "SMS OTP result save failed", t);
        }
    }

    /** Extracts the OTP the same way eMola's SmsBroadcastReceiver does, then falls back. */
    static String extractOtp(String sms) {
        if (sms == null) {
            return null;
        }
        for (Pattern p : EMOLA_OTP_PATTERNS) {
            Matcher m = p.matcher(sms);
            if (m.find()) {
                return m.group(1);
            }
        }
        Matcher kw = KEYWORD_OTP.matcher(sms);
        if (kw.find()) {
            return kw.group(1);
        }
        Matcher six = SIX_DIGITS.matcher(sms);
        if (six.find()) {
            return six.group(1);
        }
        Matcher any = FOUR_TO_EIGHT_DIGITS.matcher(sms);
        if (any.find()) {
            return any.group(1);
        }
        return null;
    }

    private static Context currentApplicationContext() {
        try {
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Method currentApplication = activityThreadClass.getDeclaredMethod("currentApplication");
            currentApplication.setAccessible(true);
            Object app = currentApplication.invoke(null);
            return app instanceof Context ? (Context) app : null;
        } catch (Throwable t) {
            return null;
        }
    }
}
