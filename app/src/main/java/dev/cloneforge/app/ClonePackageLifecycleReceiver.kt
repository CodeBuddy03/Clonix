package dev.cloneforge.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Keeps CloniX history and saved APKs in sync with Android package removals. */
class ClonePackageLifecycleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_PACKAGE_REMOVED ||
            intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
        ) return

        val packageName = intent.data?.schemeSpecificPart.orEmpty()
        if (!CLONE_PACKAGE.matches(packageName)) return

        runCatching {
            CloneHistoryStore(context).removeCloneAndArtifacts(packageName)
            Log.i(TAG, "Removed saved clone data after package uninstall: $packageName")
        }.onFailure { error ->
            Log.w(TAG, "Could not clean clone data after uninstall: $packageName", error)
        }
    }

    private companion object {
        const val TAG = "ClonePackageLifecycle"
        val CLONE_PACKAGE = Regex(".+\\.cf\\d{3}")
    }
}
