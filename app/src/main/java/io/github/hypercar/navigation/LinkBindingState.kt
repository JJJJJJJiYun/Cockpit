package io.github.hypercar.navigation

/** One reader owns its retries and invalidates callbacks from an earlier binding. */
internal class LinkBindingState {
    private var generation = 0L
    private var closed = false
    private var fastReconnectReady = false
    var attempts = 0
        private set
    val retryDelayMillis: Long
        @Synchronized get() = if (fastReconnectReady && attempts == 0) FAST_RECONNECT_DELAY_MS
        else (2000L * attempts.coerceAtLeast(1)).coerceAtMost(15_000)

    @Synchronized fun begin(): Long? {
        if (closed || attempts >= 8) return null
        fastReconnectReady = false
        attempts++
        return ++generation
    }
    @Synchronized fun accepts(token: Long): Boolean = !closed && generation == token
    @Synchronized fun registered(token: Long) {
        if (accepts(token)) {
            attempts = 0
            fastReconnectReady = true
        }
    }
    @Synchronized fun mapStarted() { if (!closed) attempts = 0 }
    @Synchronized fun invalidate(token: Long) { if (accepts(token)) generation++ }
    @Synchronized fun close() { closed = true; fastReconnectReady = false; generation++ }

    companion object {
        internal const val FAST_RECONNECT_DELAY_MS = 300L
    }
}
