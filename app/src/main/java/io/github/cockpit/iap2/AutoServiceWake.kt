package io.github.cockpit.iap2

/** One automatic candidate scan, including its no-candidate wait. A UUID is
 * only a wake hint. The normal scan still checks bond, class and service. */
internal class AutoServiceWake(private val wake: () -> Unit) {
    private var probing: String? = null
    private var cancelActiveProbe: (() -> Unit)? = null
    private var positiveDuringProbe = false
    private var hint: String? = null
    private var closed = false

    fun begin(address: String, cancelProbe: () -> Unit = {}) {
        val cancelImmediately = synchronized(this) {
            if (closed || hint != null) {
                true
            } else {
                probing = address
                cancelActiveProbe = cancelProbe
                positiveDuringProbe = false
                false
            }
        }
        if (cancelImmediately) cancelProbe()
    }

    fun report(address: String) {
        var cancel: (() -> Unit)? = null
        var shouldWake = false
        synchronized(this) {
            if (closed || hint != null) return
            if (probing.equals(address, true)) {
                // Let the active SDP receiver finish. Interrupting it can discard
                // its positive result before Android updates the UUID cache.
                positiveDuringProbe = true
            } else {
                hint = address
                cancel = cancelActiveProbe
                cancelActiveProbe = null
                shouldWake = true
            }
        }
        // Wake before releasing the probe latch so a waking thread always sees the
        // retry signal as well as its own probe cancellation flag.
        if (shouldWake) wake()
        cancel?.invoke()
    }

    fun finish(found: Boolean) {
        val deferred = synchronized(this) {
            val address = probing ?: return
            probing = null
            cancelActiveProbe = null
            if (!found && positiveDuringProbe) address else null
        }
        if (deferred != null) report(deferred)
    }

    fun bonded(address: String) {
        var cancel: (() -> Unit)? = null
        var shouldWake = false
        synchronized(this) {
            if (!closed && hint == null && !probing.equals(address, true)) {
                cancel = cancelActiveProbe
                cancelActiveProbe = null
                shouldWake = true
            }
        }
        if (shouldWake) wake()
        cancel?.invoke()
    }

    fun close(): String? {
        var cancel: (() -> Unit)? = null
        val saved = synchronized(this) {
            closed = true
            cancel = cancelActiveProbe
            cancelActiveProbe = null
            hint
        }
        cancel?.invoke()
        return saved
    }

    // Only the idle worker waits for cache publication. New ACL/selection
    // events interrupt the wait. No callback starts SDP or dials a socket.
    fun awaitCache(current: () -> Boolean, cached: () -> Boolean, interrupted: (Long) -> Boolean) {
        for (ms in listOf(50L, 100L, 150L)) {
            if (!current() || cached() || interrupted(ms)) return
        }
    }
}
