package dev.cloneforge.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * Simple process-wide event bus for clone progress.
 *
 * [CloneService] publishes here; [MainActivity] collects and can react
 * (e.g. refresh the "Your clones" section) without any explicit wiring.
 * Chosen over a Broadcast Intent to avoid the deprecated LocalBroadcastManager.
 */
object CloneBus {

    data class CloneProgressEvent(
        val targetPackage: String,
        val labelPrefix: String,
        val cloneIndex: Int,
        val totalClones: Int,
        /** Pipeline percent 0..100, or -1 while unknown. */
        val percent: Int,
        val message: String,
        /** True once this clone finished (success or failure). */
        val finished: Boolean,
        val success: Boolean,
        val mutatedPackage: String?,
        val sessionId: Int,
        val apkPath: String? = null
    )

    private val _events = MutableSharedFlow<CloneProgressEvent>(
        replay = 4,
        extraBufferCapacity = 64
    )

    /** Hot stream of progress/finish events; late collectors get the last 4 events. */
    val events: SharedFlow<CloneProgressEvent> = _events

    fun post(event: CloneProgressEvent) {
        _events.tryEmit(event)
    }

    /**
     * Asks the user before deleting an old clone whose signing key differs from the
     * key the new clone would use. [deferred] carries the answer back to the service.
     */
    data class UninstallConfirmEvent(
        val targetPackage: String,
        val clonePackage: String,
        val deferred: CompletableDeferred<Boolean>
    )

    private val _uninstallConfirms = MutableSharedFlow<UninstallConfirmEvent>(
        replay = 0,
        extraBufferCapacity = 8
    )

    val uninstallConfirms: SharedFlow<UninstallConfirmEvent> = _uninstallConfirms

    fun requestUninstallConfirm(event: UninstallConfirmEvent) {
        _uninstallConfirms.tryEmit(event)
    }
}
