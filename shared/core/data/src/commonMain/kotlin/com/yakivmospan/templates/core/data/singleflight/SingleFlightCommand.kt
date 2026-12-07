package com.yakivmospan.templates.core.data.singleflight

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A coroutine-based command that deduplicates concurrent requests for the same key
 * (the "single flight" pattern).
 *
 * ### Single flight
 * If multiple coroutines call [execute] or [executionFlow] for the same key concurrently,
 * only one [executor] invocation is launched on [scope]. All callers await the same
 * [Deferred] and receive the result (or error) when the executor completes.
 *
 * ### Flow contract
 * The returned flow is a single-shot stream that emits one value and completes.
 * It is primarily intended for structured concurrency integration rather than
 * continuous observation.
 *
 * ### Error handling
 * If [executor] throws, the entry is removed before the error reaches the callers, so the
 * next caller will trigger a fresh [executor] invocation. Every current caller receives
 * the exception, an [Error] included. The failure never escapes into [scope], so a scope
 * without a `SupervisorJob` is not cancelled by it. If [onError] throws too, its exception
 * is added to the original one as suppressed.
 *
 * ### Cancellation
 * A caller that is cancelled stops waiting; the executor keeps running on [scope] for the
 * others. If [scope] is cancelled, the executor is cancelled, [onError] is not called, and
 * every caller receives a [kotlinx.coroutines.CancellationException], including callers
 * that arrive after the scope was cancelled.
 *
 * ### Thread safety
 * All mutations to internal state are guarded by a [Mutex]. [executor] is never called
 * while holding it.
 *
 * ### When parameters are NOT needed
 * If you only need to deduplicate a single operation without keys,
 * use the non-parameter variant: [SingleFlightUnitCommand].
 *
 * ### Usage
 *
 * Basic usage with suspending API:
 *
 * ```
 * val command = SingleFlightCommand<String, User>(
 *     scope = viewModelScope,
 *     executor = { userId -> api.getUser(userId) }
 * )
 *
 * val user = command.execute("123")
 * ```
 *
 * Using Flow API:
 *
 * ```
 * viewModelScope.launch {
 *     command.executionFlow("123").collect { user ->
 *         render(user)
 *     }
 * }
 * ```
 *
 * Deduplicating concurrent requests per key:
 *
 * ```
 * suspend fun loadUser(id: String): User {
 *     return command.execute(id)
 * }
 * ```
 *
 * @param K The key type used to identify distinct in-flight entries.
 * @param V The value type produced by [executor].
 * @param scope The [CoroutineScope] in which executor coroutines are launched.
 * @param executor The suspending function invoked to produce a value for a given key.
 * @param onSuccess Optional callback invoked with the result after a successful [executor]
 * invocation, but before the result reaches the callers.
 *   Runs on [scope], so it survives cancellation of any individual caller's scope.
 * @param onError Optional callback invoked with the exception after a failed [executor]
 * invocation, but before the exception reaches the callers. Not called on cancellation.
 *   Runs on [scope], so it survives cancellation of any individual caller's scope.
 */
class SingleFlightCommand<K, V>(
    private val scope: CoroutineScope,
    private val executor: suspend (K) -> V,
    private val onSuccess: (suspend (V) -> Unit)? = null,
    private val onError: (suspend (Exception) -> Unit)? = null,
) {
    private val mutex = Mutex()

    private val inFlight = HashMap<K, Deferred<Result<V>>>()

    /**
     * Returns the value for [key], suspending until the executor completes.
     * Throws if the executor throws.
     */
    suspend fun execute(key: K): V = flightFor(key).await().getOrThrow()

    /**
     * Returns a cold [Flow] that emits a single value for [key] and completes,
     * or throws if the executor throws.
     *
     * Collecting this flow will either join an in-flight executor or launch a new
     * one — depending on state at the time of collection.
     */
    fun executionFlow(key: K): Flow<V> = flow { emit(execute(key)) }

    /**
     * Returns the running flight for [key], or registers a new one and starts it
     * after the lock is released, so [executor] never runs under the lock.
     */
    private suspend fun flightFor(key: K): Deferred<Result<V>> {
        var created: Deferred<Result<V>>? = null
        val flight = mutex.withLock {
            inFlight[key]?.takeUnless { it.isCompleted }
                ?: scope.async(start = CoroutineStart.LAZY) { run(key) }
                    .also { inFlight[key] = it; created = it }
        }
        created?.start()
        return flight
    }

    /**
     * Invokes [executor] and returns its outcome, so a failure never cancels [scope].
     * Removes the entry before the outcome reaches the callers.
     */
    private suspend fun run(key: K): Result<V> {
        val self = currentCoroutineContext().job
        return try {
            Result.success(executor(key).also { onSuccess?.invoke(it) })
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            if (e is Exception) notifyError(e)
            Result.failure(e)
        } finally {
            withContext(NonCancellable) {
                mutex.withLock { if (inFlight[key] === self) inFlight.remove(key) }
            }
        }
    }

    private suspend fun notifyError(error: Exception) {
        try {
            onError?.invoke(error)
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            error.addSuppressed(e)
        }
    }
}
