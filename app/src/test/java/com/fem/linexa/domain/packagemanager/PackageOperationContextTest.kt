package com.fem.linexa.domain.packagemanager

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * the UI operation id must survive the provider's
 * `callbackFlow`/`flowOn` so the runtime can join the operation the user can
 * cancel. This is the exact shape every package provider uses.
 */
class PackageOperationContextTest {

    @Test
    fun `context survives callbackFlow and flowOn`() = runBlocking {
        val seen = CompletableDeferred<String?>()
        withTimeout(10_000) {
            withContext(PackageOperationContext("op-ctx")) {
                callbackFlow<String?> {
                    seen.complete(coroutineContext[PackageOperationContext]?.operationId)
                    close()
                }.flowOn(Dispatchers.IO).collect { }
            }
        }
        assertEquals("op-ctx", seen.await())
    }

    @Test
    fun `context survives a plain flow with flowOn`() = runBlocking {
        val seen = CompletableDeferred<String?>()
        withTimeout(10_000) {
            withContext(PackageOperationContext("op-flow")) {
                flow<String?> {
                    emit(coroutineContext[PackageOperationContext]?.operationId)
                }.flowOn(Dispatchers.IO).collect { seen.complete(it) }
            }
        }
        assertEquals("op-flow", seen.await())
    }
}
