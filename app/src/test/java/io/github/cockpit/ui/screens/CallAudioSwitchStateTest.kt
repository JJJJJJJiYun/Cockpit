package io.github.cockpit.ui.screens

import io.github.cockpit.R
import io.github.cockpit.session.autoLockOppoCarPlusSourceLocked
import io.github.cockpit.shizuku.ShizukuState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAudioSwitchStateTest {
    @Test fun instrumentMapExplainsWhyTheSwitchIsDisabledForBothSources() {
        for (system in listOf(false, true)) {
            fun hint(state: ShizukuState, connected: Boolean = false, sourceReady: Boolean = true) =
                instrumentMapHint(system, connected, state, sourceReady)
            assertEquals(R.string.phone_carwith_unavailable, hint(ShizukuState.Ready, sourceReady = false))
            assertEquals(R.string.phone_instrument_map_install_shizuku, hint(ShizukuState.NotInstalled))
            assertEquals(R.string.phone_instrument_map_start_shizuku, hint(ShizukuState.NotRunning))
            assertEquals(R.string.phone_instrument_map_authorize_shizuku, hint(ShizukuState.NotGranted))
            assertEquals(R.string.phone_instrument_map_disconnect, hint(ShizukuState.Ready, true))
            assertEquals(if (system) R.string.phone_system_instrument_map_hint else R.string.phone_instrument_map_hint,
                hint(ShizukuState.Ready))
        }
    }

    @Test fun instrumentMapDisablesWhenCarPlusSourceUnavailable() {
        val state = ShizukuSwitchState(saved = true, connected = false, shizukuReady = true, sourceReady = false)
        assertFalse(state.enabled)
        assertFalse(state.checked)
        assertFalse(state.canChange(readyNow = true))
    }

    @Test fun autoLockOppoCarPlusSourceSerializesWithBeginConnectUnderSharedMutex() = runTest {
        val sharedMutex = Mutex()
        var sessionSource = "car_ui"
        var persistedSource = "car_ui"
        var sessionActive = false
        val connectEnteredLock = CompletableDeferred<Unit>()
        val finishConnectSetup = CompletableDeferred<Unit>()

        // Simulate background beginConnect() reading old source before marking session active
        val beginConnect = async {
            sharedMutex.withLock {
                sessionSource = persistedSource
                connectEnteredLock.complete(Unit)
                finishConnectSetup.await()
                sessionActive = true
            }
        }
        connectEnteredLock.await()

        // Concurrent UI auto-lock waits on the same Mutex and must NOT mutate persistedSource while connecting
        val autoLockWhileConnecting = async {
            autoLockOppoCarPlusSourceLocked(
                mutex = sharedMutex,
                isIdle = { !sessionActive },
                isOppoReady = { true },
                currentSource = { persistedSource },
                applyLock = { persistedSource = "carwith" },
            )
        }
        finishConnectSetup.complete(Unit)
        beginConnect.await()

        assertFalse(autoLockWhileConnecting.await())
        assertEquals("car_ui", sessionSource)
        assertEquals("car_ui", persistedSource)

        // Once session becomes idle, auto-lock succeeds cleanly
        sessionActive = false
        assertTrue(
            autoLockOppoCarPlusSourceLocked(
                mutex = sharedMutex,
                isIdle = { !sessionActive },
                isOppoReady = { true },
                currentSource = { persistedSource },
                applyLock = { persistedSource = "carwith" },
            ),
        )
        assertEquals("carwith", persistedSource)
    }

    @Test fun unavailableServiceDisablesTheRowEvenWithAnOldOptIn() {
        for (saved in listOf(false, true)) {
            val state = ShizukuSwitchState(saved, connected = false, shizukuReady = false)
            assertFalse(state.enabled)
            assertFalse(state.checked)
            assertFalse(state.canChange(readyNow = true))
        }
    }

    @Test fun rechecksAuthorizationAtTapTime() {
        val state = ShizukuSwitchState(saved = false, connected = false, shizukuReady = true)
        assertTrue(state.enabled)
        assertFalse(state.checked)
        assertFalse(state.canChange(readyNow = false))
        assertFalse(state.canChange(readyNow = true, connectedNow = true))
        assertFalse(state.canChange(readyNow = true, sameSource = false))
        assertTrue(state.canChange(readyNow = true))
    }

    @Test fun restoredAuthorizationShowsSavedChoiceButConnectionStillLocksEditing() {
        val state = ShizukuSwitchState(saved = true, connected = true, shizukuReady = true)
        assertTrue(state.checked)
        assertFalse(state.enabled)
        assertFalse(state.canChange(readyNow = true))
    }
}
