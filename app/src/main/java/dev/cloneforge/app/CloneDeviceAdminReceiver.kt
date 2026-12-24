package dev.cloneforge.app

import android.app.admin.DeviceAdminReceiver

/**
 * Device admin receiver for CloniX. When CloniX is the Device Owner it can
 * install clones without the system install prompt (no root or Shizuku needed).
 * The Device Owner is set once with ADB; see DeviceOwnerSupport.setupCommand.
 */
class CloneDeviceAdminReceiver : DeviceAdminReceiver()
