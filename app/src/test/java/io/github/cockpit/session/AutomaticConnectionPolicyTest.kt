package io.github.cockpit.session

import org.junit.Assert.*
import org.junit.Test
import io.github.cockpit.session.AutomaticConnectionPolicy.IdleAction.*

class AutomaticConnectionPolicyTest {
    @Test fun pauseBlocksAllAutomaticStartsButNeverManualStarts() {
        for (enabled in listOf(false, true)) {
            assertTrue(AutomaticConnectionPolicy.mayStart(true, enabled, paused = true))
            assertFalse(AutomaticConnectionPolicy.mayStart(false, enabled, paused = true))
            assertFalse(AutomaticConnectionPolicy.keepListeningAfterStop(enabled, paused = true))
            assertEquals(enabled, AutomaticConnectionPolicy.keepIdentityAfterStop(enabled, paused = true))
            assertEquals(if (enabled) KEEP_IDENTITY else STOP_LISTENING, AutomaticConnectionPolicy.modeChanged(enabled, false, paused = true))
            assertEquals(KEEP_SESSION, AutomaticConnectionPolicy.modeChanged(enabled, true, paused = true))
        }
        assertTrue(AutomaticConnectionPolicy.mayStart(false, true, paused = false))
        assertEquals(START_LISTENING, AutomaticConnectionPolicy.modeChanged(true, false, paused = false))
    }

    @Test fun manualStartWorksWithBothAutomaticModes() {
        for (enabled in listOf(false, true)) {
            assertTrue(AutomaticConnectionPolicy.mayStart(manual = true, autoConnect = enabled))
        }
        assertFalse(AutomaticConnectionPolicy.mayStart(manual = false, autoConnect = false))
        assertTrue(AutomaticConnectionPolicy.mayStart(manual = false, autoConnect = true))
    }

    @Test fun idleSwitchControlsStandbyInsteadOfStartingASession() {
        assertEquals(START_LISTENING, AutomaticConnectionPolicy.modeChanged(true, false))
        assertEquals(STOP_LISTENING, AutomaticConnectionPolicy.modeChanged(false, false))
    }

    @Test fun switchingAutomaticModeNeverInterruptsAnActiveSession() {
        for (enabled in listOf(false, true)) {
            assertEquals(KEEP_SESSION, AutomaticConnectionPolicy.modeChanged(enabled, true))
        }
    }

    @Test fun manualStopRetainsOnlyTheCapabilitiesSelectedByAutomaticMode() {
        assertTrue(AutomaticConnectionPolicy.keepListeningAfterStop(true))
        assertFalse(AutomaticConnectionPolicy.keepListeningAfterStop(false))
    }

    @Test fun standbyNotificationActionRequiresIdleAutoConnectAndMatchingShownState() {
        assertEquals(AutomaticConnectionPolicy.Standby.LISTENING, AutomaticConnectionPolicy.standby(false, false))
        assertEquals(AutomaticConnectionPolicy.Standby.MANUAL_PAUSE, AutomaticConnectionPolicy.standby(true, false))
        assertEquals(AutomaticConnectionPolicy.Standby.MANUAL_PAUSE, AutomaticConnectionPolicy.standby(true, true))
        assertEquals(AutomaticConnectionPolicy.Standby.MANUAL_PAUSE, AutomaticConnectionPolicy.standby(true, true, quietHours = true))
        assertEquals(AutomaticConnectionPolicy.Standby.QUIET_HOURS, AutomaticConnectionPolicy.standby(false, false, quietHours = true))
        assertEquals(AutomaticConnectionPolicy.Standby.QUIET_HOURS, AutomaticConnectionPolicy.standby(false, true, quietHours = true))
        assertEquals(AutomaticConnectionPolicy.Standby.COOLDOWN, AutomaticConnectionPolicy.standby(false, true))

        assertFalse(AutomaticConnectionPolicy.acceptsStandbyAction(
            enabled = true, sessionActive = false,
            shown = AutomaticConnectionPolicy.Standby.QUIET_HOURS,
            current = AutomaticConnectionPolicy.Standby.QUIET_HOURS,
        ))

        assertTrue(AutomaticConnectionPolicy.acceptsStandbyAction(
            enabled = true, sessionActive = false,
            shown = AutomaticConnectionPolicy.Standby.LISTENING,
            current = AutomaticConnectionPolicy.Standby.LISTENING,
        ))
        assertFalse(AutomaticConnectionPolicy.acceptsStandbyAction(
            enabled = true, sessionActive = true,
            shown = AutomaticConnectionPolicy.Standby.LISTENING,
            current = AutomaticConnectionPolicy.Standby.LISTENING,
        ))
        assertFalse(AutomaticConnectionPolicy.acceptsStandbyAction(
            enabled = false, sessionActive = false,
            shown = AutomaticConnectionPolicy.Standby.MANUAL_PAUSE,
            current = AutomaticConnectionPolicy.Standby.MANUAL_PAUSE,
        ))
        assertFalse(AutomaticConnectionPolicy.acceptsStandbyAction(
            enabled = true, sessionActive = false,
            shown = AutomaticConnectionPolicy.Standby.LISTENING,
            current = AutomaticConnectionPolicy.Standby.MANUAL_PAUSE,
        ))
    }
}
