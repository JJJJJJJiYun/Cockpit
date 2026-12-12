package io.github.hypercar.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Completion runs even if cancellation wins before the coroutine's first dispatch. */
internal fun CoroutineScope.launchConnectionAttempt(
    attempt: Long,
    cancelInbound: (Long) -> Unit,
    finish: (Long) -> Unit,
    connect: suspend () -> Unit,
): Job = launch { connect() }.also { job ->
    job.invokeOnCompletion {
        try {
            cancelInbound(attempt)
        } finally {
            finish(attempt)
        }
    }
}
