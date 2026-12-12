package io.github.hypercar.navigation

import io.github.hypercar.iap2.Iap2Csm
import io.github.hypercar.iap2.Iap2Messages
import io.github.hypercar.iap2.RouteGuidanceSession
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CarWithNavigationTest {
    @Test fun replayKeepsItsOriginalDeadlineWhileLiveGuidanceRemainsEventDriven() {
        val state = CarWithNavigationState()
        val cue = CarWithCueMapper.map(2, 7, 35, "测试路")!!
        val token = state.begin()
        assertTrue(state.update(token, cue, 89_000, replaySampledAt = 1_000))
        assertNotNull(state.snapshot(91_000))
        assertNull(state.snapshot(91_001))
        assertNull(state.ownedRouteGeneration(91_001))
        val replacement = state.begin()
        assertFalse(state.update(replacement, cue, 91_001, replaySampledAt = 1_000))
        assertNull(state.snapshot(91_001))
        assertTrue(state.update(replacement, cue, 91_001))
        assertNotNull(state.snapshot(601_000))
    }
    @Test fun identicalGuidanceAfterStopCannotReuseThePreviousRoute() {
        val state = CarWithNavigationState()
        val token = state.begin()
        val arrow = CarWithCueMapper.map(2, 7, 35, "测试路")!!
        state.update(token, arrow, 1_000)
        val before = state.snapshot(1_000)
        state.update(token, CarWithCueMapper.map(3, null, null, ""), 1_001)
        state.update(token, arrow, 1_002)
        val after = state.snapshot(1_002)
        assertNotEquals(before, after)
        state.update(token, arrow, 1_003)
        assertEquals(after, state.snapshot(1_003))
    }

    @Test fun lossOfOneGuidanceSampleKeepsTheLastArrowAndTheRoute() {
        val state = CarWithNavigationState()
        val token = state.begin()
        val arrow = CarWithCueMapper.map(2, 7, 35, "测试路")!!
        assertTrue(state.update(token, arrow, 1_000))
        val route = state.snapshot(1_000)?.routeGeneration
        assertNotNull(route)
        assertTrue(state.update(token, null, 1_001))
        assertEquals(arrow.copy(routeGeneration = route), state.snapshot(1_001))
        assertEquals(route, state.ownedRouteGeneration(1_001))
        assertTrue(state.update(token, arrow, 1_002))
        assertEquals(route, state.snapshot(1_002)?.routeGeneration)
    }

    @Test fun missingGuidanceDoesNotEndTheRouteAndAResetEndsItImmediately() {
        val state = CarWithNavigationState()
        val token = state.begin()
        val arrow = CarWithCueMapper.map(2, 7, 35, "测试路")!!
        state.update(token, arrow, 1_000)
        val route = state.ownedRouteGeneration(1_000)
        state.update(token, null, 2_000)
        state.update(token, null, 46_999)
        assertEquals(route, state.ownedRouteGeneration(47_001))
        assertEquals(arrow.copy(routeGeneration = route), state.snapshot(47_001))
        state.update(token, arrow, 48_000)
        assertEquals(route, state.ownedRouteGeneration(48_000))
        state.update(token, null, 48_001)
        state.reset(token)
        assertNull(state.ownedRouteGeneration(48_002))
        assertNull(state.snapshot(48_002))
    }

    @Test fun carLifeTurnIsTranslatedAndRoadAndMetersArePreserved() {
        val cue = CarWithCueMapper.map(2, 5, 35, "测试路")!!
        assertEquals(4, cue.maneuver) // CarLife 5 is U-turn; CP 5 is follow-road.
        assertEquals(35L, cue.distanceMeters)
        assertEquals("测试路", cue.nextRoad)
        assertEquals("CarWith", cue.sourceName) // protocol doesn't identify which map app
        assertEquals(1, CarWithCueMapper.map(1, 7, 100, "")!!.maneuver)
        assertEquals(2, CarWithCueMapper.map(2, 3, 100, "")!!.maneuver)
    }
    @Test fun cancellationIsNotArrivalAndUnknownTurnsDoNotInventArrows() {
        val stop = CarWithCueMapper.map(3, null, null, "")!!
        assertEquals(0, stop.state); assertNull(stop.maneuver)
        assertNull(CarWithCueMapper.map(2, 99, 50, "路名")!!.maneuver)
        assertNull(CarWithCueMapper.map(2, null, 50, "路名"))
    }
    @Test fun rejectsBadActionsDistancesAndOversizedRoad() {
        assertNull(CarWithCueMapper.map(4, 7, 5, ""))
        assertNull(CarWithCueMapper.map(2, 7, -1, ""))
        assertNull(CarWithCueMapper.map(2, 7, Long.MAX_VALUE, ""))
        assertNull(CarWithCueMapper.map(2, 999, 5, ""))
        assertNull(CarWithCueMapper.map(2, 7, 5, "路".repeat(200)))
    }
    @Test fun nativeRetriesRejectLateCallbacksAndResetClearsTheArrow() {
        val state = CarWithNavigationState()
        val cue = CarWithCueMapper.map(2, 5, 35, "测试路")!!
        val old = state.begin(); assertTrue(state.update(old, cue, 1000))
        val fresh = state.begin(); assertNull(state.snapshot(1000))
        assertFalse(state.update(old, cue, 1001))
        assertTrue(state.update(fresh, cue, 1001))
        assertEquals(cue, state.snapshot(1001)?.copy(routeGeneration = null))
        assertTrue(state.update(fresh, null, 1002)); assertEquals(cue, state.snapshot(1002)?.copy(routeGeneration = null))
        assertTrue(state.update(fresh, cue, 1003))
        state.clear(); assertFalse(state.update(fresh, cue, 1004))
    }
    @Test fun unchangedStructuredCueSurvivesAStoplightAndExplicitStopClearsIt() {
        val s = CarWithNavigationState(); val token = s.begin()
        val cue = CarWithCueMapper.map(2, 5, 35, "测试路")!!
        s.update(token, cue, 1000); assertEquals(cue, s.snapshot(601_000)?.copy(routeGeneration = null))
        s.update(token, cue, 100_000)
        s.update(token, CarWithCueMapper.map(3, null, null, ""), 100_001)
        assertNull(s.snapshot(100_001))
    }

    @Test fun oppoCarPlusFallsBackToLinkHudWhenCarLifeTurnIsAbsent() {
        val direct = CarWithCueMapper.map(2, 7, 120, "人民路")!!.copy(routeGeneration = 11L)
        val link = NavigationCue(
            instruction = "右转 科技路",
            maneuver = 2,
            distanceMeters = 80L,
            nextRoad = "科技路",
            remainingDistanceMeters = 1500L,
            remainingTimeSeconds = 180L,
            estimatedArrivalEpochSeconds = 1_700_000_000L,
            lanes = listOf(NavigationLane(0, true, 0)),
            routeGeneration = 22L,
        )
        assertEquals(direct, resolveCarWithHudSnapshot(direct, allowLinkFallback = true) { link })
        assertEquals(link, resolveCarWithHudSnapshot(null, allowLinkFallback = true) { link })
        assertNull(resolveCarWithHudSnapshot(null, allowLinkFallback = false) {
            error("fallback must not run when disallowed")
        })
        assertEquals(11L, resolveCarWithOwnedRouteGeneration(11L, allowLinkFallback = true) { 22L })
        assertEquals(22L, resolveCarWithOwnedRouteGeneration(null, allowLinkFallback = true) { 22L })
        assertNull(resolveCarWithOwnedRouteGeneration(null, allowLinkFallback = false) {
            error("fallback must not run when disallowed")
        })
    }

    @Test fun oppoCarPlusEndToEndLinkFallbackDrivesBmwHudAndClusterRouteLifecycle() {
        val carWith = CarWithNavigationState().also { it.begin() }
        val link = AmapLinkNavigationState(wallClockMillis = { 1_700_000_000_000L })
        val token = link.begin()
        val noNotification = ClusterRouteObservation(null, null, null)
        val clusterRoute = CarWithClusterRoute()
        val hud = RouteGuidanceSession {}
        hud.declareReceiveSupport(true, laneGuidanceSupported = true, maneuverTextLimits = mapOf(
            42 to Iap2Messages.GuidanceTextLimits(null, null, null, maneuverCapacity = 2),
        ))
        hud.handle(Iap2Csm.Frame(0x5200, Iap2Csm.u16(0, 42)))

        fun sample(now: Long): NavigationCue? = resolveCarWithHudSnapshot(carWith.snapshot(now), allowLinkFallback = true) {
            link.hudSnapshot(now, noNotification)
        }
        fun routeGen(now: Long): Long? = resolveCarWithOwnedRouteGeneration(carWith.ownedRouteGeneration(now), allowLinkFallback = true) {
            link.ownedRouteGeneration(now, noNotification)
        }

        // Before navigation starts: neither HUD nor cluster map activates.
        assertNull(sample(1_000))
        assertNull(routeGen(1_000))
        assertFalse(clusterRoute.update(sample(1_000)).active)

        // AMap Link pushes route plan (type=2), turn guidance (type=4), and lanes (type=14).
        val plan = JSONObject("""{"highlightRoute":88,"info":{"88":{"segmentInfo":[{"iconType":3,"length":200},{"iconType":2,"length":150}]}}}""")
        assertTrue(link.accept(token, 2, plan, 2_000))
        val turn = JSONObject()
            .put("curManeuverID", 3)
            .put("segmentRemainDist", 120)
            .put("routeRemainDist", 3500)
            .put("routeRemainTime", 420)
            .put("curRouteName", "深南大道")
            .put("nextRouteName", "科技南路")
            .put("pathID", 88)
            .put("curSegIdx", 0)
        assertTrue(link.accept(token, 4, turn, 2_100))
        val lanes = JSONObject("""{"laneCount":2,"backLane":[0,2],"frontLane":[255,2]}""")
        assertTrue(link.accept(token, 14, lanes, 2_150))

        val activeCue = sample(2_200)!!
        assertEquals(1, activeCue.state)
        assertEquals(2, activeCue.maneuver) // RIGHT
        assertEquals(120L, activeCue.distanceMeters)
        assertEquals(3500L, activeCue.remainingDistanceMeters)
        assertEquals(1_700_000_420L, activeCue.estimatedArrivalEpochSeconds)
        assertEquals(2, activeCue.lanes.size)
        assertEquals(1, activeCue.upcomingManeuver?.maneuver) // LEFT preview
        assertNotNull(routeGen(2_200))

        val activeCluster = clusterRoute.update(activeCue)
        assertTrue(activeCluster.active)
        val hudFrames = hud.updates(2_200, true, activeCue)
        val ids = hudFrames.map { it.messageId }
        assertTrue("expected maneuver frames 0x5202, got $ids", ids.count { it == 0x5202 } == 2)
        assertTrue("expected lane frame 0x5204, got $ids", 0x5204 in ids)
        assertTrue("expected route guidance frame 0x5201, got $ids", 0x5201 in ids)

        // Navigation ends (type=200): HUD stops, cluster map deactivates, route ownership clears.
        assertTrue(link.accept(token, 200, JSONObject().put("action", 0).put("isArrived", false), 5_000))
        val endedCue = sample(5_100)!!
        assertEquals(0, endedCue.state)
        assertNull(routeGen(5_100))
        assertFalse(clusterRoute.update(endedCue).active)
        val stopFrames = hud.updates(5_100, true, endedCue)
        assertTrue("expected stop frame 0x5201", stopFrames.any { it.messageId == 0x5201 })
    }
}
