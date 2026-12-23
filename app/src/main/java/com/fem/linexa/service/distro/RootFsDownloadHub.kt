package com.fem.linexa.service.distro

import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * In-process rendezvous between the install flow (which needs the archive) and
 * the foreground [DownloadService] (which owns the transfer).
 *
 * The service is the executor: navigating away, Activity recreation, or a
 * cleared ViewModel never cancels the transfer. Terminal outcomes are also
 * persisted by [RootFsDownloadStore], so after process death the install flow
 * recovers by finding the completed archive or by restarting the service
 * against the same resumable partial file.
 */
@Singleton
class RootFsDownloadHub @Inject constructor() {

    data class Transfer(
        val identity: String,
        val state: RootFsArchiveState,
        val bytesDone: Long = 0L,
        val bytesTotal: Long? = null,
        val error: String? = null
    ) {
        val fraction: Float?
            get() = bytesTotal?.takeIf { it > 0 }
                ?.let { (bytesDone.toFloat() / it.toFloat()).coerceIn(0f, 1f) }
    }

    sealed interface Outcome {
        data class Success(
            val file: File,
            val sha256: String,
            /** Non-null only when a published checksum was actually verified. */
            val expectedSha256: String?,
            val reused: Boolean
        ) : Outcome

        data class Failure(val reason: String) : Outcome

        data object Cancelled : Outcome
    }

    private val lock = Any()
    private val transfers = mutableMapOf<String, Transfer>()
    private val waiters = mutableMapOf<String, CompletableDeferred<Outcome>>()
    private val outcomes = mutableMapOf<String, Outcome>()
    private val _state = MutableStateFlow<Map<String, Transfer>>(emptyMap())
    val state: StateFlow<Map<String, Transfer>> = _state.asStateFlow()

    /** Prepare the rendezvous for a new transfer (called before starting the service). */
    fun reset(identity: String) = synchronized(lock) {
        transfers.remove(identity)
        outcomes.remove(identity)
        waiters.remove(identity)
        publishLocked()
    }

    /**
     * The outcome future for [identity]. Creating it BEFORE the service starts
     * is what avoids the "completed before anyone listened" race; a terminal
     * outcome that already exists is returned immediately.
     */
    fun expect(identity: String): CompletableDeferred<Outcome> = synchronized(lock) {
        waiters.getOrPut(identity) {
            CompletableDeferred<Outcome>().also { deferred ->
                outcomes[identity]?.let { deferred.complete(it) }
            }
        }
    }

    suspend fun await(identity: String): Outcome = expect(identity).await()

    fun publish(identity: String, transfer: Transfer) = synchronized(lock) {
        if (outcomes.containsKey(identity)) return
        transfers[identity] = transfer
        publishLocked()
    }

    fun complete(identity: String, outcome: Outcome) = synchronized(lock) {
        outcomes[identity] = outcome
        val transfer = transfers[identity]
        transfers[identity] = Transfer(
            identity = identity,
            state = when (outcome) {
                is Outcome.Success -> RootFsArchiveState.READY_TO_INSTALL
                is Outcome.Failure -> RootFsArchiveState.FAILED
                Outcome.Cancelled -> RootFsArchiveState.CANCELLED
            },
            bytesDone = transfer?.bytesDone ?: 0L,
            bytesTotal = transfer?.bytesTotal,
            error = (outcome as? Outcome.Failure)?.reason
        )
        waiters.remove(identity)?.complete(outcome)
        publishLocked()
    }

    /** Drop terminal bookkeeping once the caller has consumed it. */
    fun forget(identity: String) = synchronized(lock) {
        transfers.remove(identity)
        outcomes.remove(identity)
        waiters.remove(identity)
        publishLocked()
    }

    private fun publishLocked() {
        _state.value = transfers.toMap()
    }
}
