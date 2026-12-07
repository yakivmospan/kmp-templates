package com.yakivmospan.templates.core.data.singleflight

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * A coroutine-based command that deduplicates concurrent requests
 * (the "single flight" pattern) for a single operation without parameters.
 *
 * It is [SingleFlightCommand] with one fixed key, so single flight, the flow contract,
 * error handling, cancellation and thread safety work exactly as described there.
 *
 * ### Usage
 *
 * Basic usage with suspending API:
 *
 * ```
 * val command = SingleFlightUnitCommand(
 *     scope = viewModelScope,
 *     executor = { api.fetchConfig() }
 * )
 *
 * // Multiple concurrent callers will share the same request
 * val config = command.execute()
 * ```
 *
 * Using Flow API:
 *
 * ```
 * viewModelScope.launch {
 *     command.executionFlow().collect { config ->
 *         render(config)
 *     }
 * }
 * ```
 *
 * Deduplicating concurrent refresh calls:
 *
 * ```
 * val refreshCommand = SingleFlightUnitCommand(
 *     scope = appScope,
 *     executor = { repository.refreshToken() }
 * )
 *
 * suspend fun refreshIfNeeded() {
 *     refreshCommand.execute()
 * }
 * ```
 *
 * @param V The value type produced by [executor].
 * @param scope The [CoroutineScope] in which executor coroutines are launched.
 * @param executor The suspending function invoked to produce a value.
 * @param onSuccess Optional callback invoked with the result after a successful
 * [executor] invocation, but before the result reaches the callers.
 * @param onError Optional callback invoked with the exception after a failed
 * [executor] invocation, but before the exception reaches the callers. Not called on cancellation.
 */
class SingleFlightUnitCommand<V>(
    scope: CoroutineScope,
    executor: suspend () -> V,
    onSuccess: (suspend (V) -> Unit)? = null,
    onError: (suspend (Exception) -> Unit)? = null,
) {
    private val command = SingleFlightCommand<Unit, V>(scope, { executor() }, onSuccess, onError)

    /**
     * Returns the value, suspending until the executor completes.
     * Throws if the executor throws.
     */
    suspend fun execute(): V = command.execute(Unit)

    /**
     * Returns a cold [Flow] that emits a single value and completes,
     * or throws if the executor throws.
     */
    fun executionFlow(): Flow<V> = command.executionFlow(Unit)
}
