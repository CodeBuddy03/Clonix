package dev.cloneforge.patcher.installer

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import dev.cloneforge.patcher.CfConstants
import java.io.File

/**
 * Result of committing a multi-APK install session.
 */
data class InstallCommit(
    val sessionId: Int,
    val packageName: String
)

/**
 * Atomic multi-APK PackageInstaller dispatcher (spec 7.3).
 *
 * All signed APKs (base + splits) go into a single session and are committed
 * atomically. Commit status is delivered to the app's InstallStatusReceiver
 * (explicit component, so it works with exported=false), carrying the session
 * id, mutated package and display label.
 */
class ClonePackageInstaller(private val context: Context) {

    companion object {
        const val EXTRA_SESSION_LABEL = "dev.cloneforge.EXTRA_SESSION_LABEL"
        const val EXTRA_TARGET_PACKAGE = "dev.cloneforge.EXTRA_TARGET_PACKAGE"
        const val EXTRA_GRANT_SMS = "dev.cloneforge.EXTRA_GRANT_SMS"
    }

    fun installCloneBundle(
        mutatedPackageName: String,
        signedBaseApk: File,
        signedSplitApks: List<File>,
        silent: Boolean,
        appLabel: String = "",
        originalPackageName: String = "",
        grantSmsPermission: Boolean = false,
    ): InstallCommit {
        val packageInstaller = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        ).apply {
            setAppPackageName(mutatedPackageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(
                    if (silent) PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
                    else PackageInstaller.SessionParams.USER_ACTION_REQUIRED
                )
            }
        }

        val sessionId = packageInstaller.createSession(params)
        val session = packageInstaller.openSession(sessionId)

        session.use { activeSession ->
            val allApks = listOf(signedBaseApk) + signedSplitApks
            for (apkFile in allApks) {
                apkFile.inputStream().use { input ->
                    activeSession.openWrite(apkFile.name, 0, apkFile.length()).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                        activeSession.fsync(output)
                    }
                }
            }

            // Explicit broadcast to the host app's InstallStatusReceiver, so the
            // receiver does not need to be exported.
            val callbackIntent = Intent(CfConstants.INSTALL_COMMIT_ACTION).apply {
                setClassName(
                    context.packageName,
                    "dev.cloneforge.app.InstallStatusReceiver"
                )
                putExtra(CfConstants.EXTRA_MUTATED_PACKAGE, mutatedPackageName)
                putExtra(CfConstants.EXTRA_SESSION_ID, sessionId)
                putExtra(EXTRA_SESSION_LABEL, appLabel)
                putExtra(EXTRA_TARGET_PACKAGE, originalPackageName)
                putExtra(EXTRA_GRANT_SMS, grantSmsPermission)
            }

            // The system attaches EXTRA_STATUS to this PendingIntent, so it
            // must be mutable (official PackageInstaller receiver guidance).
            val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }

            val pendingIntent = PendingIntent.getBroadcast(
                context,
                sessionId,
                callbackIntent,
                pendingFlags
            )

            activeSession.commit(pendingIntent.intentSender)
        }

        return InstallCommit(sessionId, mutatedPackageName)
    }
}
