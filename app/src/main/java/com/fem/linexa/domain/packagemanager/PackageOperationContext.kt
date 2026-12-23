package com.fem.linexa.domain.packagemanager

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * carries the UI's package-operation id through provider and binder
 * suspend calls without widening every provider signature.
 *
 * The Package Manager ViewModel launches its operation coroutine with this
 * element. Providers call `execCommandStreaming` from that same coroutine
 * (including inside `callbackFlow`/`flowOn`, which preserve custom context
 * elements), and the runtime reads the id when it enters the coordinator.
 *
 * Surfaces that do not set the element (shortcuts, feature provisioners) get
 * a coordinator-generated id. Cancellation is still available to them through
 * the coordinator if they choose to use it; the UI is the only current caller.
 */
class PackageOperationContext(
    val operationId: String
) : AbstractCoroutineContextElement(Key) {

    companion object Key : CoroutineContext.Key<PackageOperationContext>
}
