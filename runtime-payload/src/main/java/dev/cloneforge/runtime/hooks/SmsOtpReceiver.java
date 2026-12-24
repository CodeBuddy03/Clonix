package dev.cloneforge.runtime.hooks;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import dev.cloneforge.runtime.CloneRuntimeEngine;

/**
 * Manifest-declared SMS_RECEIVED receiver, added by the CloniX patcher only for clones that
 * use Google SMS Retriever (eMola and banking apps).
 *
 * It saves the OTP and sends the app's own SMS_RETRIEVER_RESULT broadcast. Because it is
 * declared in the manifest, it wakes the clone even when the clone is frozen (TECNO HiOS
 * freezes background apps quickly) or closed between two OTP steps.
 */
public final class SmsOtpReceiver extends BroadcastReceiver {

    private static final String TAG = "CloneForgeRuntime";

    @Override
    public void onReceive(Context context, Intent intent) {
        BroadcastReceiver.PendingResult pending = null;
        try {
            if (context == null || intent == null) {
                return;
            }
            CloneRuntimeEngine.preloadFromApplicationInfo(context.getApplicationInfo());
            if (!CloneRuntimeEngine.isSmsRetrieverFallback()) {
                return;
            }
            String clonePkg = CloneRuntimeEngine.getClonePackage();
            if (clonePkg == null || clonePkg.isEmpty()) {
                clonePkg = context.getPackageName();
            }
            pending = goAsync();
            SmsOtpFallbackHook.handleSms(context, intent, clonePkg, pending);
            pending = null; // handleSms now owns and finishes it
        } catch (Throwable t) {
            Log.w(TAG, "SMS OTP receiver failed", t);
        } finally {
            if (pending != null) {
                try {
                    pending.finish();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
