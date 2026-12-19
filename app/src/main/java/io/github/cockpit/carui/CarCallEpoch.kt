package io.github.cockpit.carui

/** Capture raw phone-state transitions before the UI StateFlow can conflate them. */
internal class CarCallEpoch(initialState: Int) {
    private var state: Int = initialState
    @Volatile var current: Any = Any()
        private set

    @Synchronized fun update(next: Int, publish: (() -> Unit) -> Unit = { it() }): Boolean {
        if (state == next) return false
        publish {
            state = next
            current = Any()
        }
        return true
    }
}
