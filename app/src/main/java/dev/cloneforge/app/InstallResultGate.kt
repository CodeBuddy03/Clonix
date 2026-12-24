package dev.cloneforge.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Links a committed PackageInstaller session to the coroutine that waits for it.
 * [InstallStatusReceiver] completes the result when the system reports the final
 * status. [CloneService] waits on it, so a prompt-based batch installs one clone
 * at a time instead of stacking installer prompts.
 */
object InstallResultGate {

    private const val MAX_EARLY_RESULTS = 512

    /** Results that arrived before anyone started waiting. */
    private val earlyResults = ConcurrentHashMap<Int, Boolean>()
    private val waiters = ConcurrentHashMap<Int, CompletableDeferred<Boolean>>()

    /**
     * Records the final result of [sessionId]. Do not call this for
     * STATUS_PENDING_USER_ACTION: the install is still waiting for the user.
     */
    fun complete(sessionId: Int, success: Boolean) {
        if (sessionId <= 0) return
        val waiter = waiters.remove(sessionId)
        if (waiter != null) {
            waiter.complete(success)
            return
        }
        if (earlyResults.size >= MAX_EARLY_RESULTS) earlyResults.clear()
        earlyResults[sessionId] = success
    }

    /**
     * Suspends until the final install result for [sessionId] arrives.
     * Returns true on success, false on failure or cancel, null on timeout.
     */
    suspend fun await(sessionId: Int, timeoutMs: Long): Boolean? {
        earlyResults.remove(sessionId)?.let { return it }
        val waiter = CompletableDeferred<Boolean>()
        waiters[sessionId] = waiter
        earlyResults.remove(sessionId)?.let {
            waiters.remove(sessionId)
            return it
        }
        return try {
            withTimeoutOrNull(timeoutMs) { waiter.await() }
        } finally {
            waiters.remove(sessionId)
        }
    }
}
