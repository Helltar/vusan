package com.helltar.vusan.common

import kotlinx.coroutines.delay
import kotlin.time.Duration

/**
 * Runs [pass] now and then every [interval], until the coroutine is canceled. A pass that fails goes to
 * [onFailure] and the next one tries again, so one bad pass never ends a background worker; only cancellation
 * does.
 */
internal suspend fun repeatEvery(interval: Duration, onFailure: (Throwable) -> Unit, pass: suspend () -> Unit): Nothing {
    while (true) {
        runCatching { pass() }
            .onFailure {
                it.rethrowIfCancellation()
                onFailure(it)
            }

        delay(interval)
    }
}
