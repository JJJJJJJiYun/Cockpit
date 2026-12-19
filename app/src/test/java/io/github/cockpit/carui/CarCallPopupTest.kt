package io.github.cockpit.carui

import io.github.cockpit.iap2.Iap2CallCommand
import io.github.cockpit.iap2.Iap2CallReport
import io.github.cockpit.iap2.Iap2CallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import io.github.cockpit.R
import java.util.Locale
import org.junit.Test

class CarCallPopupTest {
    @Test fun oldCallActionExpiresAndCannotFollowTheSameNumberIntoANewCall() {
        val popup = CarCallPopup("old", Iap2CallState.RINGING, "10086")
        val epoch = Any()
        val ticket = CarCallActionTicket(popup, epoch, 1000)
        assertEquals(true, ticket.accepts(popup, epoch, 1100))
        assertEquals(false, ticket.accepts(popup.copy(id = "new"), epoch, 1100))
        assertEquals(false, ticket.accepts(popup, Any(), 1100))
        assertEquals(false, ticket.accepts(popup, epoch, 2000))
        assertEquals(false, ticket.accepts(popup, epoch, 999))
    }
    @Test fun phoneHidSelectsAnActionFromTheCurrentCallWithoutDialingAtIdle() {
        val ringing = CarCallPopup("a", Iap2CallState.RINGING, null)
        assertEquals(CarCallAction.ANSWER, ringing.hidAction(0xb0020))
        assertEquals(CarCallAction.END, ringing.hidAction(0xb0026))
        val active = ringing.copy(state = Iap2CallState.ACTIVE)
        assertEquals(CarCallAction.END, active.hidAction(0xb0020))
        assertNull(active.hidAction(0x20))
        assertNull(active.copy(controlsAvailable = false).hidAction(0xb0026))
        assertNull(active.copy(state = Iap2CallState.HELD).hidAction(0xb0020))
    }
    @Test fun ringingCallTakesPriorityOverActiveCallAndUsesItsOwnId() {
        val active = Iap2CallReport(Iap2CallState.ACTIVE, id = "active")
        val incoming = Iap2CallReport(Iap2CallState.RINGING, id = "incoming", number = "+8610010")
        val popup = checkNotNull(CarCallPopup.select(listOf(active, incoming)))

        assertEquals("+8610010", popup.number)
        assertEquals(Iap2CallCommand.Accept("incoming", false), popup.command(CarCallAction.ANSWER))
        assertEquals(Iap2CallCommand.End("incoming"), popup.command(CarCallAction.END))
    }

    @Test fun anonymousCallHidesNumberAndConnectedCallOnlyOffersEnd() {
        val popup = checkNotNull(CarCallPopup.select(listOf(Iap2CallReport(Iap2CallState.ACTIVE, id = "active"))))

        assertNull(popup.number)
        assertEquals(listOf(CarCallAction.END), popup.actions)
        assertNull(popup.command(CarCallAction.ANSWER))
    }

    @Test fun endedAndUnidentifiedCallsHaveNoPopup() {
        assertNull(CarCallPopup.select(listOf(
            Iap2CallReport(Iap2CallState.DISCONNECTING, id = "ending"),
            Iap2CallReport(Iap2CallState.DISCONNECTED, id = "ended"),
            Iap2CallReport(Iap2CallState.RINGING),
        )))
    }

    @Test fun dialerNotificationTakesOverWhenTelecomCannotControlTheCall() {
        val report = Iap2CallReport(Iap2CallState.RINGING, id = "telecom")
        val dialer = CarCallPopup("notification", Iap2CallState.RINGING, null, notificationTime = 42)

        assertEquals(dialer, CarCallPopup.select(listOf(report), dialer, canManage = false))
        assertEquals("telecom", CarCallPopup.select(listOf(report), dialer, canManage = true)?.id)
        assertEquals(dialer, CarCallPopup.select(emptyList(), dialer, canManage = true))
    }

    @Test fun unmanageableTelecomCallWithoutDialerNotificationIsDisplayOnly() {
        val report = Iap2CallReport(Iap2CallState.RINGING, id = "telecom")
        val popup = checkNotNull(CarCallPopup.select(listOf(report), null, canManage = false))

        assertEquals(R.string.car_call_incoming, popup.titleRes)
        assertEquals(emptyList<CarCallAction>(), popup.actions)
        assertNull(popup.command(CarCallAction.ANSWER))
        assertNull(popup.command(CarCallAction.END))

        val overlay = MapCallPopup.layout(popup, DisplayRect(120, 40, 1000, 600))
        val area = overlay.bounds
        assertNull(overlay.actionAt(area.x + area.width / 2, area.y + area.height * 3 / 4))
    }

    @Test fun cellularStatesShowWithoutAnIdentifiedCallOrNotification() {
        for ((state, title) in listOf(
            Iap2CallState.RINGING to R.string.car_call_incoming,
            Iap2CallState.CONNECTING to R.string.car_call_generic,
            Iap2CallState.SENDING to R.string.car_call_outgoing,
            Iap2CallState.ACTIVE to R.string.car_call_active,
        )) {
            val popup = checkNotNull(CarCallPopup.select(null, cellular = state))
            assertEquals(title, popup.titleRes)
            assertNull(popup.number)
            assertEquals(emptyList<CarCallAction>(), popup.actions)
        }
        assertNull(CarCallPopup.select(null, cellular = Iap2CallState.DISCONNECTED))
    }

    @Test fun cellularFallbackPreservesVerifiedDialerNumberAndActions() {
        val dialer = CarCallPopup("notification", Iap2CallState.RINGING, "+8610010", notificationTime = 42,
            notificationActions = listOf(CarCallAction.ANSWER))

        val popup = checkNotNull(CarCallPopup.select(null, dialer, cellular = Iap2CallState.RINGING))
        assertEquals(dialer, popup)
        assertEquals("+8610010", popup.number)
        assertEquals(listOf(CarCallAction.ANSWER), popup.actions)
        assertNull(popup.command(CarCallAction.END))
    }

    // Read from the installed Xiaomi InCallUI's base and zh-CN resources.
    private val chinese = XiaomiCallActionLabels("接听", "忽略", "挂断")
    private val english = XiaomiCallActionLabels("Answer", "Dismiss", "Hang up")

    @Test fun xiaomiIncomingAndOngoingActionsFollowTheDialerLanguage() {
        fun labelsForPhone(locale: Locale) = xiaomiCallLabels(listOf(locale)) {
            when (it) {
                Locale.SIMPLIFIED_CHINESE -> chinese
                Locale.ENGLISH -> english
                else -> error("Unexpected test locale: $it")
            }
        }
        val englishPhone = labelsForPhone(Locale.ENGLISH)
        val chinesePhone = labelsForPhone(Locale.SIMPLIFIED_CHINESE)
        assertEquals(XiaomiCallActions(Iap2CallState.RINGING, answer = 2, end = 0),
            englishPhone.matchCallActions(listOf("忽略", "免提", "接听")))
        assertEquals(XiaomiCallActions(Iap2CallState.ACTIVE, answer = null, end = 1),
            englishPhone.matchCallActions(listOf("免提", "挂断")))
        assertEquals(XiaomiCallActions(Iap2CallState.RINGING, answer = 0, end = 1),
            chinesePhone.matchCallActions(listOf("Answer", "Dismiss")))
        assertEquals(XiaomiCallActions(Iap2CallState.ACTIVE, answer = null, end = 0),
            chinesePhone.matchCallActions(listOf("Hang up")))
    }

    @Test fun xiaomiRejectsMixedLanguagesAndConflictingOrDuplicateActions() {
        val labels = listOf(chinese, english)
        assertNull(labels.matchCallActions(listOf("忽略", "接受升级")))
        assertNull(labels.matchCallActions(listOf("接听", "忽略", "挂断")))
        assertNull(labels.matchCallActions(listOf("挂断", "挂断")))
        assertNull(labels.matchCallActions(listOf("Answer", "忽略")))
        assertNull(labels.matchCallActions(listOf("Answer", "Dismiss", "挂断")))
        assertNull(labels.matchCallActions(listOf("接听", "忽略", "Answer")))
        val reversed = XiaomiCallActionLabels("Dismiss", "Answer", "Hang up")
        assertNull(listOf(english, reversed).matchCallActions(listOf("Dismiss", "Answer")))
        assertEquals(XiaomiCallActions(Iap2CallState.ACTIVE, answer = null, end = 0),
            listOf(english, reversed).matchCallActions(listOf("Hang up")))
    }

    @Test fun fullscreenAnswerAndRejectHitDifferentTargetsInsideSafeArea() {
        val popup = MapCallPopup.layout(
            CarCallPopup("incoming", Iap2CallState.RINGING, null), DisplayRect(120, 40, 1000, 600),
        )
        val area = popup.bounds
        val buttonY = area.y + area.height * 3 / 4

        assertEquals(CarCallAction.ANSWER, popup.actionAt(area.x + area.width / 4, buttonY))
        assertEquals(CarCallAction.END, popup.actionAt(area.x + area.width * 3 / 4, buttonY))
        assertNull(popup.actionAt(area.x + area.width / 2, buttonY))
        assertNull(popup.actionAt(area.x + area.width / 4, area.y))
    }

    @Test fun fallbackCommandPreservesDiscreteDirectionAndExplicitCallId() {
        val ringing = CarCallPopup("call-1", Iap2CallState.RINGING, null)
        val active = CarCallPopup("call-1", Iap2CallState.ACTIVE, null)
        val connecting = CarCallPopup("call-1", Iap2CallState.CONNECTING, null)
        val unidentified = CarCallPopup(null, Iap2CallState.RINGING, null)
        val wechatRinging = CarCallPopup("wx-1", Iap2CallState.RINGING, null,
            notificationTime = 1L, notificationActions = listOf(CarCallAction.ANSWER, CarCallAction.END), wechat = true)

        assertEquals(CarCallAction.ANSWER, ringing.fallbackAction(Iap2CallCommand.Accept(null, endAndAccept = false)))
        assertEquals(CarCallAction.ANSWER, ringing.fallbackAction(Iap2CallCommand.Accept("call-1", endAndAccept = false)))
        assertNull(ringing.fallbackAction(Iap2CallCommand.Accept("call-2", endAndAccept = false)))
        assertNull(ringing.fallbackAction(Iap2CallCommand.Accept("call-1", endAndAccept = true)))
        assertNull(unidentified.fallbackAction(Iap2CallCommand.Accept("call-1", endAndAccept = false)))

        // Accept must NEVER hang up an already active or connecting call.
        assertNull(active.fallbackAction(Iap2CallCommand.Accept(null, endAndAccept = false)))
        assertNull(active.fallbackAction(Iap2CallCommand.Accept("call-1", endAndAccept = false)))
        assertNull(connecting.fallbackAction(Iap2CallCommand.Accept("call-1", endAndAccept = false)))

        // Explicit whitespace-only IDs must be rejected, never treated as omitted.
        assertNull(ringing.fallbackAction(Iap2CallCommand.Accept("   ", endAndAccept = false)))
        assertNull(active.fallbackAction(Iap2CallCommand.End(" \t ")))

        // End stays discrete and respects explicit call ID and WeChat guard.
        assertEquals(CarCallAction.END, active.fallbackAction(Iap2CallCommand.End(null)))
        assertEquals(CarCallAction.END, active.fallbackAction(Iap2CallCommand.End("call-1")))
        assertNull(active.fallbackAction(Iap2CallCommand.End("call-2")))
        assertEquals(CarCallAction.ANSWER, wechatRinging.fallbackAction(Iap2CallCommand.Accept("wx-1", endAndAccept = false)))
        assertNull(wechatRinging.fallbackAction(Iap2CallCommand.End("wx-1")))
    }

    @Test fun carWithFallbackRequiresRingingEvidenceValidTtlAndExplicitCallId() {
        val ringing = CarCallPopup("call-1", Iap2CallState.RINGING, null)
        val active = CarCallPopup("call-1", Iap2CallState.ACTIVE, null)
        // Missing permission (phoneState=null) or IDLE without ringing popup must reject Accept.
        assertEquals(CarCallPopup.CarWithFallbackDecision.Rejected("no-ringing-evidence"),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.Accept(null, false), null, null, 1_000L, 1_100L))
        assertEquals(CarCallPopup.CarWithFallbackDecision.Rejected("no-ringing-evidence"),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.Accept(null, false), null,
                android.telephony.TelephonyManager.CALL_STATE_IDLE, 1_000L, 1_100L))
        assertEquals(CarCallPopup.CarWithFallbackDecision.Rejected("no-ringing-evidence"),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.Accept(null, false), active,
                android.telephony.TelephonyManager.CALL_STATE_OFFHOOK, 1_000L, 1_100L))
        // Ringing popup or ringing cellular state allows Accept with remaining TTL from startedAtMillis.
        assertEquals(CarCallPopup.CarWithFallbackDecision.Allowed(0xb0020, 750L),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.Accept(null, false), null,
                android.telephony.TelephonyManager.CALL_STATE_RINGING, 1_000L, 1_250L))
        assertEquals(CarCallPopup.CarWithFallbackDecision.Allowed(0xb0020, 600L),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.Accept("call-1", false), ringing, null, 1_000L, 1_400L))
        // Blank or mismatched explicit ID is rejected.
        assertEquals(CarCallPopup.CarWithFallbackDecision.Rejected("id-unverified"),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.Accept("  ", false), ringing, null, 1_000L, 1_100L))
        assertEquals(CarCallPopup.CarWithFallbackDecision.Rejected("id-unverified"),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.End("call-2"), active, null, 1_000L, 1_100L))
        // Expired command (>=1000ms since startedAtMillis) is rejected.
        assertEquals(CarCallPopup.CarWithFallbackDecision.Rejected("expired"),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.Accept("call-1", false), ringing, null, 1_000L, 2_000L))
        // End requires active/ringing evidence and passes remaining TTL.
        assertEquals(CarCallPopup.CarWithFallbackDecision.Rejected("no-active-call-evidence"),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.End(null), null,
                android.telephony.TelephonyManager.CALL_STATE_IDLE, 1_000L, 1_100L))
        assertEquals(CarCallPopup.CarWithFallbackDecision.Allowed(0xb0026, 800L),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.End("call-1"), active, null, 1_000L, 1_200L))
        // Unidentified command queued before a call transition (lastCallChangedAtMillis >= startedAtMillis) is rejected.
        assertEquals(CarCallPopup.CarWithFallbackDecision.Rejected("call-changed-after-ingress"),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.End(null), active, null,
                startedAtMillis = 1_000L, nowMillis = 1_200L, lastCallChangedAtMillis = 1_050L))
        assertEquals(CarCallPopup.CarWithFallbackDecision.Allowed(0xb0026, 800L),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.End(null), active, null,
                startedAtMillis = 1_000L, nowMillis = 1_200L, lastCallChangedAtMillis = 900L))
        // Stale non-WeChat ringing popup conflicting with live OFFHOOK or IDLE cellular state is rejected.
        assertEquals(CarCallPopup.CarWithFallbackDecision.Rejected("ringing-conflicts-with-phone-state"),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.Accept("call-1", false), ringing,
                android.telephony.TelephonyManager.CALL_STATE_OFFHOOK, 1_000L, 1_200L))
        assertEquals(CarCallPopup.CarWithFallbackDecision.Rejected("ringing-conflicts-with-phone-state"),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.Accept("call-1", false), ringing,
                android.telephony.TelephonyManager.CALL_STATE_IDLE, 1_000L, 1_200L))
        // WeChat VoIP ringing popup is independent of cellular IDLE state and stays allowed (when observed in car_ui).
        val wechatRinging = CarCallPopup("wx-1", Iap2CallState.RINGING, null,
            notificationTime = 1L, notificationActions = listOf(CarCallAction.ANSWER, CarCallAction.END), wechat = true)
        assertEquals(CarCallPopup.CarWithFallbackDecision.Allowed(0xb0020, 800L),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.Accept("wx-1", false), wechatRinging,
                android.telephony.TelephonyManager.CALL_STATE_IDLE, 1_000L, 1_200L))
        // When no popup exists and explicit ID is omitted, cellular observer must be ready before accepting/ending.
        assertEquals(CarCallPopup.CarWithFallbackDecision.Rejected("cellular-observer-not-ready"),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.Accept(null, false), null,
                android.telephony.TelephonyManager.CALL_STATE_RINGING, 1_000L, 1_200L,
                cellularObserverReady = false))
        assertEquals(CarCallPopup.CarWithFallbackDecision.Rejected("cellular-observer-not-ready"),
            CarCallPopup.evaluateCarWithFallback(Iap2CallCommand.End(null), null,
                android.telephony.TelephonyManager.CALL_STATE_OFFHOOK, 1_000L, 1_200L,
                cellularObserverReady = false))
    }

    @Test fun publishCallStateUsesSeqlockAndMonotonicChangeTimestamp() {
        val beforeSeq = CarCallPopup.callSequence()
        assertEquals(0L, beforeSeq and 1L)
        val events = mutableListOf<String>()
        var midSeq = 0L
        CarCallPopup.publishCallState(
            changedAtMillis = 12_345L,
            syncNativeEpoch = { seq -> events += "native:$seq" },
        ) {
            midSeq = CarCallPopup.callSequence()
            events += "mutate:$midSeq"
        }
        assertEquals(1L, midSeq and 1L) // odd while publication is in progress
        val afterSeq = CarCallPopup.callSequence()
        assertEquals(beforeSeq + 2L, afterSeq)
        assertEquals(0L, afterSeq and 1L)
        // Native epoch must be invalidated to odd BEFORE state mutation and updated to even AFTER commit.
        assertEquals(listOf("native:${beforeSeq + 1L}", "mutate:${beforeSeq + 1L}", "native:$afterSeq"), events)
        org.junit.Assert.assertTrue(CarCallPopup.lastCallChangedAtMillis() >= 12_345L)
    }

    @Test fun cellularSessionObserverDoubleReleaseAcrossThreadsCannotUnregisterNewSession() {
        val registerCount = java.util.concurrent.atomic.AtomicInteger(0)
        val unregisterCount = java.util.concurrent.atomic.AtomicInteger(0)
        val inactiveCount = java.util.concurrent.atomic.AtomicInteger(0)
        val pool = CarCellularCall.SessionObserverPool(
            register = {
                registerCount.incrementAndGet()
                val cleanup: () -> Unit = { unregisterCount.incrementAndGet() }
                cleanup
            },
            onInactive = { inactiveCount.incrementAndGet() },
        )
        // Session 1 attaches, then two threads (close() and finally) concurrently release Session 1.
        val detachSession1 = pool.attach()
        org.junit.Assert.assertTrue(pool.ready)
        assertEquals(1, registerCount.get())
        val startGate = java.util.concurrent.CountDownLatch(1)
        val t1 = Thread { startGate.await(); detachSession1() }
        val t2 = Thread { startGate.await(); detachSession1() }
        t1.start(); t2.start(); startGate.countDown()
        t1.join(); t2.join()
        assertEquals(1, unregisterCount.get())
        assertEquals(1, inactiveCount.get())
        org.junit.Assert.assertFalse(pool.ready)

        // Session 2 attaches; a late duplicate release from Session 1 must NEVER decrement or unregister Session 2.
        val detachSession2 = pool.attach()
        org.junit.Assert.assertTrue(pool.ready)
        assertEquals(2, registerCount.get())
        detachSession1()
        detachSession1()
        org.junit.Assert.assertTrue(pool.ready)
        assertEquals(1, unregisterCount.get())
        assertEquals(1, inactiveCount.get())

        detachSession2()
        org.junit.Assert.assertFalse(pool.ready)
        assertEquals(2, unregisterCount.get())
        assertEquals(2, inactiveCount.get())
    }
}
