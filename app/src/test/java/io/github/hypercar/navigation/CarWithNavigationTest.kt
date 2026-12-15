package io.github.hypercar.navigation

import io.github.hypercar.iap2.Iap2Csm
import io.github.hypercar.iap2.Iap2Messages
import io.github.hypercar.iap2.RouteGuidanceSession
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CarWithNavigationTest {
    @Test fun lateResetCannotInvalidateTheNextEnginesInstrumentBinding() {
        val state = CarWithNavigationState()
        val old = state.begin()
        assertTrue(state.accepts(old))
        val current = state.begin()
        var cleared = 0
        assertFalse(state.reset(old) { cleared++ })
        assertEquals(0, cleared)
        // A reset also retires a cruise map when there was no active guidance.
        assertFalse(state.reset(current) { cleared++ })
        assertEquals(1, cleared)
    }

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

    private fun tlvFields(frame: Iap2Csm.Frame) = Iap2Csm.parseParams(frame.body).associate { it.id to it.value }

    private fun u32(bytes: ByteArray?): Long {
        assertNotNull(bytes)
        assertEquals(4, bytes!!.size)
        return ((bytes[0].toLong() and 0xff) shl 24) or
            ((bytes[1].toLong() and 0xff) shl 16) or
            ((bytes[2].toLong() and 0xff) shl 8) or
            (bytes[3].toLong() and 0xff)
    }

    private fun u64(bytes: ByteArray?): Long {
        assertNotNull(bytes)
        assertEquals(8, bytes!!.size)
        var value = 0L
        for (b in bytes) value = (value shl 8) or (b.toLong() and 0xff)
        return value
    }

    @Test fun oppoCarPlusArbiterFallsBackToLinkOnlyWhenAllowed() {
        val arbiter = CarWithLinkFallbackArbiter()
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
        assertNull(arbiter.resolveSnapshot(null, allowLinkFallback = false, linkCueProvider = {
            error("fallback must not run when disallowed")
        }))
        assertNull(arbiter.resolveOwnedRouteGeneration(null, allowLinkFallback = false) {
            error("fallback must not run when disallowed")
        })
        val fallbackCue = arbiter.resolveSnapshot(null, allowLinkFallback = true, linkCueProvider = { link }, linkOwnedGenerationProvider = { 22L })!!
        assertEquals(2, fallbackCue.maneuver)
        assertNotNull(fallbackCue.routeGeneration)
        val directCue = arbiter.resolveSnapshot(direct, allowLinkFallback = true, linkCueProvider = { link }, linkOwnedGenerationProvider = { 22L })!!
        assertEquals("CarWith", directCue.sourceName)
        assertEquals(fallbackCue.routeGeneration, directCue.routeGeneration)
        // Cross-road Link metadata must NOT be merged into an unrelated CarWith cue.
        assertNull(directCue.remainingDistanceMeters)

        // Same-road Car+ direct cue missing ETA/remaining distance merges fresh Link trip totals only
        // (never unverified lanes or traffic-light signals, per docs/NAVIGATION.md).
        val sameRoadLink = link.copy(nextRoad = "人民路", maneuver = null, distanceMeters = 118L)
        val mergedCue = arbiter.resolveSnapshot(direct, allowLinkFallback = true, linkCueProvider = { sameRoadLink }, linkOwnedGenerationProvider = { 22L })!!
        assertEquals("CarWith", mergedCue.sourceName)
        assertEquals(1500L, mergedCue.remainingDistanceMeters)
        assertEquals(1_700_000_000L, mergedCue.estimatedArrivalEpochSeconds)
        assertTrue(mergedCue.lanes.isEmpty())
        assertNull(mergedCue.hudSignal)

        // Reject inconsistent Link trip whose remaining distance is smaller than direct junction distance.
        val impossibleLink = sameRoadLink.copy(remainingDistanceMeters = 80L)
        val unmergedCue = arbiter.resolveSnapshot(direct, allowLinkFallback = true, linkCueProvider = { impossibleLink }, linkOwnedGenerationProvider = { 22L })!!
        assertNull(unmergedCue.remainingDistanceMeters)
    }

    @Test fun carPlusHudTripMatchesRoundedLongDistanceAndPreservesContinuityPast30Seconds() {
        val trip = CarWithHudTrip()
        val source = CarWithCueMapper.map(2, 7, 3400, "京沪高速")!!.copy(routeGeneration = 10L)
        val link = NavigationCue(
            instruction = "左转 京沪高速",
            maneuver = source.maneuver,
            distanceMeters = 3442L,
            nextRoad = "京沪高速",
            remainingDistanceMeters = 12_000L,
            remainingTimeSeconds = 600L,
            estimatedArrivalEpochSeconds = 1_700_000_600L,
            lanes = listOf(NavigationLane(0, true, 0)),
            routeGeneration = 20L,
        )
        // Rounded 3400m vs exact 3442m matches on Car+ when Link maneuver matches.
        val enriched = trip.enrich(source, sourceAt = 10_000L, routeStartedAt = 9_000L, link = link, linkAt = 10_100L,
            now = 10_200L, linkBinding = 1L, allowRouteContinuity = true, canMatchJunction = true, carPlus = true)
        assertEquals(12_000L, enriched.remainingDistanceMeters)
        assertEquals(1_700_000_600L, enriched.estimatedArrivalEpochSeconds)

        // Unknown Link maneuver MUST keep strict 5m tolerance (docs/NAVIGATION.md:39) and reject remaining < source distance.
        val strictTrip = CarWithHudTrip()
        val source1km = CarWithCueMapper.map(2, 7, 1000, "人民路")!!.copy(routeGeneration = 11L)
        val unknownWideGap = link.copy(maneuver = null, nextRoad = "人民路", distanceMeters = 960L, remainingDistanceMeters = 5_000L)
        val rejectedWide = strictTrip.enrich(source1km, sourceAt = 10_000L, routeStartedAt = 9_000L, link = unknownWideGap, linkAt = 10_100L,
            now = 10_200L, linkBinding = 1L, allowRouteContinuity = true, canMatchJunction = true, carPlus = true)
        assertNull(rejectedWide.remainingDistanceMeters)
        assertTrue(rejectedWide.lanes.isEmpty())

        val impossibleRemaining = link.copy(maneuver = source1km.maneuver, nextRoad = "人民路", distanceMeters = 960L, remainingDistanceMeters = 980L)
        val rejectedRemaining = strictTrip.enrich(source1km, sourceAt = 10_000L, routeStartedAt = 9_000L, link = impossibleRemaining, linkAt = 10_100L,
            now = 10_200L, linkBinding = 1L, allowRouteContinuity = true, canMatchJunction = true, carPlus = true)
        assertNull(rejectedRemaining.remainingDistanceMeters)
        assertTrue(rejectedRemaining.lanes.isEmpty())

        // 75s later on the same confirmed route (past old 30s limit), fresh monotonic Link still sustains ETA.
        val laterSource = source.copy(distanceMeters = 2800L, nextRoad = "出口匝道")
        val laterLink = link.copy(distanceMeters = 2810L, nextRoad = "京沪高速", remainingDistanceMeters = 11_400L)
        val sustained = trip.enrich(laterSource, sourceAt = 85_000L, routeStartedAt = 9_000L, link = laterLink, linkAt = 85_000L,
            now = 85_100L, linkBinding = 1L, allowRouteContinuity = true, canMatchJunction = true, carPlus = true)
        assertEquals(11_400L, sustained.remainingDistanceMeters)
    }

    @Test fun carLifeCancelAndResetSuppressOldLinkAndKeepGenerationMonotonic() {
        val carWith = CarWithNavigationState()
        val carWithToken = carWith.begin()
        val link = AmapLinkNavigationState(wallClockMillis = { 1_700_000_000_000L })
        val linkToken = link.begin()
        val noNotification = ClusterRouteObservation(null, null, null)
        val arbiter = CarWithLinkFallbackArbiter()
        val hud = RouteGuidanceSession {}
        hud.declareReceiveSupport(true, laneGuidanceSupported = true, maneuverTextLimits = mapOf(
            42 to Iap2Messages.GuidanceTextLimits(null, null, null, maneuverCapacity = 2),
        ))
        hud.handle(Iap2Csm.Frame(0x5200, Iap2Csm.u16(0, 42)))

        fun sample(now: Long): NavigationCue? = arbiter.resolveSnapshot(
            directCue = carWith.snapshot(now, link.clusterRoute(now), allowRouteContinuity = true),
            allowLinkFallback = true,
            linkCueProvider = { link.hudSnapshot(now, noNotification) },
            linkOwnedGenerationProvider = { link.ownedRouteGeneration(now, noNotification) },
        )
        fun routeGen(now: Long): Long? = arbiter.resolveOwnedRouteGeneration(
            directGeneration = carWith.ownedRouteGeneration(now),
            allowLinkFallback = true,
            linkGenerationProvider = { link.ownedRouteGeneration(now, noNotification) },
        )

        // 1. Link starts full navigation.
        val turn = JSONObject()
            .put("curManeuverID", 3)
            .put("segmentRemainDist", 120)
            .put("routeRemainDist", 3500)
            .put("routeRemainTime", 420)
            .put("curRouteName", "深南大道")
            .put("nextRouteName", "科技南路")
        assertTrue(link.accept(linkToken, 4, turn, 2_400))
        val firstCue = sample(2_400)!!
        val firstGen = firstCue.routeGeneration!!
        assertEquals(firstGen, routeGen(2_400))
        assertTrue(hud.updates(2_400, true, firstCue).any { it.messageId == 0x5201 && tlvFields(it)[1]?.contentEquals(byteArrayOf(1)) == true })

        // 2. CarLife starts sending turns on the same logical trip: published generation stays stable (no jump/regression).
        val directTurn = CarWithCueMapper.map(2, 3, 115, "科技南路")!!
        assertTrue(carWith.update(carWithToken, directTurn, 3_600, startsRoute = true))
        val directCue = sample(3_600)!!
        assertEquals("CarWith", directCue.sourceName)
        assertEquals(firstGen, directCue.routeGeneration)
        assertEquals(firstGen, routeGen(3_600))

        // 3. CarLife explicitly cancels (action=3): old Link route must NOT revive even though Link has not sent type=200 yet.
        assertTrue(carWith.update(carWithToken, CarWithCueMapper.map(3, null, null, ""), 6_100))
        arbiter.onCarLifeRouteEnded(link.ownedRouteGeneration(6_100, noNotification))
        assertNull(sample(6_200))
        assertNull(routeGen(6_200))
        val stopFrames = hud.updates(6_200, true, sample(6_200))
        assertTrue("expected inactive 0x5201 after cancel", stopFrames.any { it.messageId == 0x5201 && tlvFields(it)[1]?.contentEquals(byteArrayOf(0)) == true })

        // 4. Subsequent CarLife reset also keeps old Link suppressed.
        carWith.reset(carWithToken)
        arbiter.onCarLifeRouteEnded(link.ownedRouteGeneration(7_300, noNotification))
        assertNull(sample(7_300))
        assertNull(routeGen(7_300))

        // 5. Link finally ends (type=200), then a brand-new Link route starts later: generation must strictly increase.
        assertTrue(link.accept(linkToken, 200, JSONObject().put("action", 0).put("isArrived", false), 9_500))
        assertNull(sample(9_600))
        assertTrue(link.accept(linkToken, 4, JSONObject(turn.toString()).put("segmentRemainDist", 260), 12_000))
        val secondCue = sample(12_100)!!
        val secondGen = secondCue.routeGeneration!!
        assertTrue("expected monotonic generation > $firstGen, got $secondGen", secondGen > firstGen)
        assertEquals(secondGen, routeGen(12_100))
    }

    @Test fun incompleteCarLifeTurnDoesNotStarveValidAmapLink() {
        val carWith = CarWithNavigationState()
        val carWithToken = carWith.begin()
        val link = AmapLinkNavigationState(wallClockMillis = { 1_700_000_000_000L })
        val linkToken = link.begin()
        val noNotification = ClusterRouteObservation(null, null, null)
        val arbiter = CarWithLinkFallbackArbiter()

        val turn = JSONObject()
            .put("curManeuverID", 2)
            .put("segmentRemainDist", 95)
            .put("routeRemainDist", 2100)
            .put("routeRemainTime", 240)
            .put("nextRouteName", "滨海大道")
        assertTrue(link.accept(linkToken, 4, turn, 1_000))
        val initialGen = arbiter.resolveSnapshot(carWith.snapshot(1_000), true,
            { link.hudSnapshot(1_000, noNotification) }, { link.ownedRouteGeneration(1_000, noNotification) })!!.routeGeneration!!

        // CarLife emits an unknown turn (turn=99 -> maneuver=null): Link must keep driving HUD without going inactive.
        val unknownTurn = CarWithCueMapper.map(2, 99, 90, "滨海大道")!!
        assertNull(unknownTurn.maneuver)
        assertTrue(carWith.update(carWithToken, unknownTurn, 1_500))
        val kept = arbiter.resolveSnapshot(carWith.snapshot(1_500), true,
            { link.hudSnapshot(1_500, noNotification) }, { link.ownedRouteGeneration(1_500, noNotification) })!!
        assertEquals(1, kept.maneuver) // LEFT from AMap Link
        assertEquals(initialGen, kept.routeGeneration)
        assertEquals(2100L, kept.remainingDistanceMeters)

        // Once CarLife sends a valid turn, direct takes over with the same monotonic generation.
        val validDirect = CarWithCueMapper.map(2, 7, 85, "滨海大道")!!
        assertTrue(carWith.update(carWithToken, validDirect, 2_000))
        val promoted = arbiter.resolveSnapshot(carWith.snapshot(2_000), true,
            { link.hudSnapshot(2_000, noNotification) }, { link.ownedRouteGeneration(2_000, noNotification) })!!
        assertEquals("CarWith", promoted.sourceName)
        assertEquals(1, promoted.maneuver)
        assertEquals(initialGen, promoted.routeGeneration)
    }

    @Test fun oppoCarPlusEndToEndBmwQueuedUpdatesVerifyLaneGrantTlvFieldsAndExpiry() {
        val carWith = CarWithNavigationState().also { it.begin() }
        val link = AmapLinkNavigationState(wallClockMillis = { 1_700_000_000_000L })
        val token = link.begin()
        val noNotification = ClusterRouteObservation(null, null, null)
        val arbiter = CarWithLinkFallbackArbiter()
        val clusterRoute = CarWithClusterRoute()
        val hud = RouteGuidanceSession {}
        hud.declareReceiveSupport(true, laneGuidanceSupported = true, maneuverTextLimits = mapOf(
            42 to Iap2Messages.GuidanceTextLimits(null, null, null, maneuverCapacity = 2),
        ))
        hud.handle(Iap2Csm.Frame(0x5200, Iap2Csm.u16(0, 42)))

        fun sample(now: Long): NavigationCue? = arbiter.resolveSnapshot(
            directCue = carWith.snapshot(now),
            allowLinkFallback = true,
            linkCueProvider = { link.hudSnapshot(now, noNotification) },
            linkOwnedGenerationProvider = { link.ownedRouteGeneration(now, noNotification) },
        )
        fun routeGen(now: Long): Long? = arbiter.resolveOwnedRouteGeneration(
            directGeneration = carWith.ownedRouteGeneration(now),
            allowLinkFallback = true,
            linkGenerationProvider = { link.ownedRouteGeneration(now, noNotification) },
        )

        // Before navigation starts: neither HUD nor cluster map activates.
        assertNull(sample(1_000))
        assertNull(routeGen(1_000))
        assertFalse(clusterRoute.update(sample(1_000)).active)

        // Feed raw JSON through LinkPayload -> AmapLinkNavigationState.
        val payload = LinkPayload()
        val planRaw = payload.accept("""{"highlightRoute":88,"info":{"88":{"segmentInfo":[{"iconType":3,"length":200},{"iconType":2,"length":150}]}}}""", 2_000)!!
        assertTrue(link.accept(token, 2, JSONObject(planRaw), 2_000))
        val turnRaw = payload.accept(JSONObject()
            .put("curManeuverID", 3)
            .put("segmentRemainDist", 120)
            .put("routeRemainDist", 3500)
            .put("routeRemainTime", 420)
            .put("curRouteName", "深南大道")
            .put("nextRouteName", "科技南路")
            .put("pathID", 88)
            .put("curSegIdx", 0).toString(), 2_100)!!
        assertTrue(link.accept(token, 4, JSONObject(turnRaw), 2_100))
        val lanesRaw = payload.accept("""{"laneCount":2,"backLane":[0,2],"frontLane":[255,2]}""", 2_150)!!
        assertTrue(link.accept(token, 14, JSONObject(lanesRaw), 2_150))

        val activeCue = sample(2_200)!!
        assertTrue(clusterRoute.update(activeCue).active)
        assertNotNull(routeGen(2_200))

        // Real BMW queuedUpdates(): lane table 0x5204 is written first under lane grant before 0x5201 references it.
        var grantToken: Long? = null
        val firstQueued = hud.queuedUpdates(2_200, true, activeCue, laneGrant = { grantToken })
        assertEquals(listOf(0x5202, 0x5202, 0x5201), firstQueued.map { it.frame.messageId })
        firstQueued.forEach { it.commitStart?.invoke(); it.onWritten?.invoke() }

        val first5201 = tlvFields(firstQueued.last().frame)
        assertArrayEquals(byteArrayOf(1), first5201[0x01]) // state = active
        assertEquals(1_700_000_420L, u64(first5201[0x05])) // ETA epoch seconds
        assertEquals(420L, u64(first5201[0x06])) // remaining time seconds
        assertEquals(3500L, u32(first5201[0x07])) // total remaining meters
        assertEquals(120L, u32(first5201[0x0a])) // next maneuver distance
        assertArrayEquals(byteArrayOf(0, 0, 0, 1), first5201[0x0d]) // 2 maneuver slots (current + preview)
        assertFalse("lane reference must not appear before 0x5204 is written", first5201.containsKey(0x10))

        // Once lane grant is enabled, queuedUpdates emits 0x5204 first, then references it after commit.
        grantToken = 1L
        val laneBatch = hud.queuedUpdates(3_300, true, activeCue, laneGrant = { grantToken })
        assertEquals(listOf(0x5204), laneBatch.map { it.frame.messageId })
        laneBatch.forEach { it.commitStart?.invoke(); it.onWritten?.invoke() }

        val afterLaneBatch = hud.queuedUpdates(4_400, true, activeCue, laneGrant = { grantToken })
        val postLane5201 = afterLaneBatch.last { it.frame.messageId == 0x5201 }
        assertTrue("0x5201 should reference lane guidance after 0x5204 commit", tlvFields(postLane5201.frame).containsKey(0x10))
        afterLaneBatch.forEach { it.commitStart?.invoke(); it.onWritten?.invoke() }

        // 15s guidance staleness clears HUD arrows while keeping route ownership during 45s grace; after 45s ownership ends.
        val staleCue = sample(18_000)!!
        assertEquals(0, staleCue.state)
        assertNotNull(routeGen(18_000))
        assertFalse(clusterRoute.update(staleCue).active)
        assertNull(routeGen(48_000))
    }

    @Test fun carPlusLinkFallbackWithdrawsOldRouteImmediatelyOnRerouteUntilNewPathTurnArrives() {
        val link = AmapLinkNavigationState(wallClockMillis = { 1_700_000_000_000L })
        val token = link.begin()
        val noNotification = ClusterRouteObservation(null, null, null)
        val routeA = JSONObject()
            .put("curManeuverID", 3)
            .put("segmentRemainDist", 120)
            .put("routeRemainDist", 3500)
            .put("routeRemainTime", 420)
            .put("nextRouteName", "旧路线A")
            .put("pathID", 101)
            .put("curSegIdx", 0)
        assertTrue(link.accept(token, 4, routeA, 1_000, carPlus = true))
        assertEquals(2, link.carPlusHudSnapshot(1_100, noNotification)?.maneuver)

        // AMap selects rerouted path 202 via type=1 before path 202's first type=4 arrives.
        assertTrue(link.accept(token, 1, JSONObject().put("highlightPathID", 202), 2_000, carPlus = true))
        val withdrawn = link.carPlusHudSnapshot(2_100, noNotification)
        assertEquals(0, withdrawn?.state)
        assertNull(withdrawn?.maneuver)

        // Once path 202's full type=4 arrives, guidance immediately resumes with path 202's turn.
        val routeB = JSONObject()
            .put("curManeuverID", 2)
            .put("segmentRemainDist", 260)
            .put("routeRemainDist", 4100)
            .put("routeRemainTime", 480)
            .put("nextRouteName", "新路线B")
            .put("pathID", 202)
            .put("curSegIdx", 0)
        assertTrue(link.accept(token, 4, routeB, 3_000, carPlus = true))
        val resumed = link.carPlusHudSnapshot(3_100, noNotification)!!
        assertEquals(1, resumed.state)
        assertEquals(1, resumed.maneuver) // LEFT
        assertEquals(260L, resumed.distanceMeters)
    }
}
