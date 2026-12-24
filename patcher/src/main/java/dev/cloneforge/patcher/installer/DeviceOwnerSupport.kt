package dev.cloneforge.patcher.installer

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.util.Log

/**
 * Device Owner bridge. A Device Owner can commit PackageInstaller sessions
 * without user action, so a clone batch installs with no prompt per clone.
 * The owner is set once from a computer with ADB (see [setupCommand]).
 * When CloniX is not the owner these helpers return false and the pipeline
 * falls back to the normal install prompt.
 */
object DeviceOwnerSupport {

    private const val TAG = "DeviceOwnerSupport"

    /** Manifest receiver class that enables the admin (app module). */
    const val ADMIN_RECEIVER_CLASS = "dev.cloneforge.app.CloneDeviceAdminReceiver"

    /** True when CloniX is the Device Owner of this device. */
    fun isDeviceOwner(context: Context): Boolean = runCatching {
        val app = context.applicationContext
        val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        dpm?.isDeviceOwnerApp(app.packageName) == true
    }.getOrDefault(false)

    /** One-time ADB command that makes CloniX the Device Owner. */
    fun setupCommand(packageName: String): String =
        "adb shell dpm set-device-owner $packageName/$ADMIN_RECEIVER_CLASS"

    /** One-time ADB command that removes the Device Owner from CloniX. */
    fun removeCommand(packageName: String): String =
        "adb shell dpm remove-active-admin $packageName/$ADMIN_RECEIVER_CLASS"

    /** Grants a runtime permission through Device Owner (no ADB prompt needed). */
    fun grantRuntimePermission(context: Context, packageName: String, permission: String): Boolean {
        return runCatching {
            val app = context.applicationContext
            val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                ?: return false
            if (!isDeviceOwner(app)) return false
            val admin = ComponentName(app.packageName, ADMIN_RECEIVER_CLASS)
            dpm.setPermissionGrantState(
                admin,
                packageName,
                permission,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
            )
        }.onFailure { t -> Log.w(TAG, "grant $permission to $packageName failed", t) }
            .getOrDefault(false)
    }
}
