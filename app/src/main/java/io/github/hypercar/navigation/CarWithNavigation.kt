package io.github.hypercar.navigation

import android.os.SystemClock
import io.github.hypercar.core.CarWithInstrumentMap
import io.github.hypercar.core.StatusStrings
import io.github.hypercar.session.HyperCarRepo
import org.json.JSONObject

/** Each nativeStart gets a fresh token, including retries within one Android connection attempt. */
internal object CarWithNavigation {
    private val state = CarWithNavigationState()
    private var nextLogAt = 0L

    fun prepareConfig(json: String): String {
        val token = HudSourceWrites.publish {
            CarWithInstrumentMap.invalidate()
            NavigationSources.resetArbiter()
            state.begin()
        }
        return JSONObject(json).put("carwith_navigation_token", token)
            .put("carwith_navigation_enabled", HyperCarRepo.carWithHudNavigationAllowed).toString()
    }

    fun clear() = HudSourceWrites.publish {
        CarWithInstrumentMap.invalidate()
        NavigationSources.resetArbiter()
        state.clear()
    }

    fun receive(sourceToken: Long, json: String) {
        if (!state.accepts(sourceToken)) return
        if (json == "{\"reset\":true}") {
            val ended = HudSourceWrites.publish {
                val hadRoute = state.reset(sourceToken, CarWithInstrumentMap::invalidate)
                // Only suppress active Link HUD when CarLife actually owned a route; initial
                // engine attach sends SourceReset with hadRoute=false and must not kill Link HUD.
                if (hadRoute) NavigationSources.onCarLifeRouteEnded(SystemClock.elapsedRealtime())
                hadRoute
            }
            if (ended) HyperCarRepo.log("HUD: CarWith route=source_reset")
            return
        }
        val update = if (HyperCarRepo.carWithHudNavigationAllowed && json != "null") runCatching {
            require(json.length <= 2048)
            val n = JSONObject(json)
            val action = n.getInt("action")
            val cue = CarWithCueMapper.map(action,
                if (n.isNull("turn")) null else n.getInt("turn"),
                if (n.isNull("distance")) null else n.getLong("distance"), n.getString("road"))
            Triple(action, cue, n.optLong("replaySampledAt").takeIf { n.has("replaySampledAt") })
        }.getOrNull() else null
        var transition: CarWithNavigationState.Transition? = null
        var routeStarted = false
        val loggedCue = HudSourceWrites.publish {
            if (!HyperCarRepo.carWithHudNavigationAllowed) {
                state.reset(sourceToken)
                NavigationSources.onCarLifeRouteEnded(SystemClock.elapsedRealtime())
                return@publish null
            }
            val cue = update?.second
            val now = SystemClock.elapsedRealtime()
            val startsRoute = update?.first == 1
            val updated = state.update(sourceToken, cue, now, startsRoute = startsRoute,
                replaySampledAt = update?.third) { transition = it }
            if (updated && cue?.state == 1 && (startsRoute || transition == CarWithNavigationState.Transition.RESUMED)) {
                routeStarted = true
            }
            if (updated && (cue?.state == 0 || cue?.state == 2 ||
                    transition == CarWithNavigationState.Transition.CANCELLED ||
                    transition == CarWithNavigationState.Transition.ARRIVED)) {
                NavigationSources.onCarLifeRouteEnded(now)
            }
            if (!updated || cue == null || now < nextLogAt) return@publish null
            nextLogAt = now + 10_000
            cue
        }
        transition?.let { HyperCarRepo.log("HUD: CarWith route=${it.name.lowercase()}") }
        if (routeStarted) {
            HyperCarRepo.notifyCarWithMapDisplayReady()
        }
        loggedCue?.let { cue ->
            HyperCarRepo.log("HUD: CarWith结构化导航 state=${cue.state} maneuver=${cue.maneuver} distance=${cue.distanceMeters}m（不记录道路文本）")
        }
    }

    fun snapshot(forHud: Boolean = false): NavigationCue? = if (HyperCarRepo.carWithHudNavigationAllowed) {
        val now = SystemClock.elapsedRealtime()
        val useLinkTrip = HyperCarRepo.carLifeLinkTripAllowed
        val continuity = HyperCarRepo.carWithBmwHudTripContinuityAllowed
        val cue = if (HyperCarRepo.carPlusLinkTripAllowed) {
            state.carPlusSnapshot(now, AmapLinkNavigation.carPlusTrip(now, forHud), continuity)
        } else {
            state.snapshot(now, if (useLinkTrip) AmapLinkNavigation.clusterRoute(now, forHud) else null, continuity)
        }
        cue?.copy(usesMatchedTrip = useLinkTrip)
    } else null

    fun ownedRouteGeneration(): Long? = state.ownedRouteGeneration(SystemClock.elapsedRealtime())
}

internal object CarWithCueMapper {
    // CarLife TurnKind and CP maneuver types are DIFFERENT enums. Unknowns have no arrow.
    private val turns = mapOf(
        1 to NavigationTurn.STRAIGHT, 2 to NavigationTurn.SLIGHT_RIGHT, 3 to NavigationTurn.RIGHT,
        4 to NavigationTurn.SHARP_RIGHT, 5 to NavigationTurn.UTURN, 6 to NavigationTurn.SHARP_LEFT,
        7 to NavigationTurn.LEFT, 8 to NavigationTurn.SLIGHT_LEFT,
        9 to NavigationTurn.ROUNDABOUT_ENTER, 10 to NavigationTurn.ROUNDABOUT_EXIT,
        11 to NavigationTurn.KEEP_LEFT, 12 to NavigationTurn.KEEP_RIGHT,
        23 to NavigationTurn.START, 24 to NavigationTurn.DESTINATION,
    )

    fun map(action: Int, turn: Int?, distance: Long?, road: String): NavigationCue? {
        if (action !in 1..3 || turn != null && turn !in 0..255 ||
            distance != null && distance !in 0..Int.MAX_VALUE.toLong() || road.encodeToByteArray().size > 512) return null
        // Action 3 means stop/hide, which may be cancellation rather than arrival.
        if (action == 3) return NavigationCue("", null, null, state = 0, sourceName = "CarWith")
        if (turn == null) return null
        val mapped = turns[turn]
        val nextRoad = road.replace('\u0000', ' ').trim().take(100)
        val instruction = listOfNotNull(mapped?.canonical, nextRoad.takeIf(String::isNotEmpty)).joinToString(" ")
        return NavigationCue(instruction, mapped?.wireType, distance,
            nextRoad = nextRoad, sourceName = "CarWith", generatedTurnLabel = mapped?.label)
    }
}

/**
 * Stateful arbiter for OPPO Car+ HUD guidance when CarLife 0x10030 and AMap Link coexist.
 * Guarantees:
 * - Explicit CarLife cancel/reset suppresses any pre-existing Link route so cancelled arrows never revive.
 * - Published routeGeneration is strictly monotonic across source transitions (never regresses).
 * - Incomplete CarLife turns (e.g. unknown maneuver) do not starve valid AMap Link guidance.
 */
internal class CarWithLinkFallbackArbiter(
    private val nextGeneration: () -> Long = NavigationRouteGenerations::next,
) {
    private var publishedGeneration: Long? = null
    private var highestPublishedGeneration: Long = 0L
    private var boundDirectGeneration: Long? = null
    private var boundLinkGeneration: Long? = null
    private var suppressedLinkFloor: Long = 0L
    private var lastEndedPublished: Long? = null

    @Synchronized fun reset() {
        publishedGeneration = null
        boundDirectGeneration = null
        boundLinkGeneration = null
        suppressedLinkFloor = 0L
        lastEndedPublished = null
    }

    @Synchronized fun onCarLifeRouteEnded(activeLinkRouteGeneration: Long?) {
        suppressedLinkFloor = maxOf(
            suppressedLinkFloor,
            activeLinkRouteGeneration ?: 0L,
            boundLinkGeneration ?: 0L,
        )
        if (publishedGeneration != null) lastEndedPublished = publishedGeneration
        publishedGeneration = null
        boundDirectGeneration = null
        boundLinkGeneration = null
    }

    private fun isLinkSuppressed(linkGeneration: Long?): Boolean =
        linkGeneration != null && linkGeneration <= suppressedLinkFloor

    private fun nextMonotonicGeneration(): Long {
        var next = nextGeneration()
        while (next <= highestPublishedGeneration) next = nextGeneration()
        highestPublishedGeneration = next
        return next
    }

    private fun ensurePublishedForDirect(directGen: Long?): Long? {
        if (directGen == null) return publishedGeneration
        val current = publishedGeneration
        if (current != null && (boundDirectGeneration == null || boundDirectGeneration == directGen)) {
            boundDirectGeneration = directGen
            return current
        }
        val allocated = nextMonotonicGeneration()
        publishedGeneration = allocated
        boundDirectGeneration = directGen
        boundLinkGeneration = null
        lastEndedPublished = null
        return allocated
    }

    private fun ensurePublishedForLink(linkGen: Long?): Long? {
        if (linkGen == null || isLinkSuppressed(linkGen)) return null
        val current = publishedGeneration
        if (current != null && (boundLinkGeneration == null || boundLinkGeneration == linkGen)) {
            boundLinkGeneration = linkGen
            return current
        }
        val allocated = nextMonotonicGeneration()
        publishedGeneration = allocated
        boundLinkGeneration = linkGen
        boundDirectGeneration = null
        lastEndedPublished = null
        return allocated
    }

    private fun NavigationCue.isUsableDirect(): Boolean =
        state == 1 && maneuver != null && instruction.isNotBlank()

    private fun NavigationCue.hasTripMetadata(): Boolean =
        estimatedArrivalEpochSeconds?.let { it > 0 } == true && remainingDistanceMeters != null

    @Synchronized fun resolveSnapshot(
        directCue: NavigationCue?,
        allowLinkFallback: Boolean,
        linkCueProvider: () -> NavigationCue?,
        linkOwnedGenerationProvider: () -> Long? = { null },
    ): NavigationCue? {
        if (!allowLinkFallback) return directCue
        if (directCue != null && directCue.isUsableDirect()) {
            val gen = ensurePublishedForDirect(directCue.routeGeneration)
            if (!directCue.hasTripMetadata()) {
                val linkCue = linkCueProvider()
                val sameRoad = linkCue != null && !isLinkSuppressed(linkCue.routeGeneration) &&
                    linkCue.state == 1 && linkCue.hasTripMetadata() &&
                    directCue.nextRoad.isNotBlank() && directCue.nextRoad == linkCue.nextRoad &&
                    (linkCue.maneuver == null || linkCue.maneuver == directCue.maneuver) &&
                    (directCue.distanceMeters == null || linkCue.remainingDistanceMeters!! >= directCue.distanceMeters)
                if (sameRoad) {
                    // Per docs/NAVIGATION.md, unverified road-name fallback may supply trip totals only;
                    // lanes and traffic-light signals require a verified junction match in CarWithHudTrip.
                    val merged = directCue.copy(
                        routeGeneration = gen,
                        estimatedArrivalEpochSeconds = linkCue!!.estimatedArrivalEpochSeconds,
                        remainingDistanceMeters = linkCue.remainingDistanceMeters,
                        remainingTimeSeconds = linkCue.remainingTimeSeconds,
                        currentRoad = directCue.currentRoad.ifBlank { linkCue.currentRoad },
                    )
                    if (linkCue.routeGeneration != null) boundLinkGeneration = linkCue.routeGeneration
                    return merged
                }
            }
            return directCue.copy(routeGeneration = gen)
        }
        val linkCue = linkCueProvider()
        val linkGen = linkCue?.routeGeneration ?: linkOwnedGenerationProvider()
        if (linkCue != null && !isLinkSuppressed(linkCue.routeGeneration)) {
            if (linkCue.state == 1 || linkCue.state == 5) {
                if (linkCue.isUsableInstrumentGuidance() || directCue == null) {
                    val gen = ensurePublishedForLink(linkCue.routeGeneration ?: linkOwnedGenerationProvider())
                    if (gen != null) {
                        // Track incomplete direct route if present so a later cancel/reset still suppresses cleanly.
                        if (directCue?.routeGeneration != null) boundDirectGeneration = directCue.routeGeneration
                        return linkCue.copy(routeGeneration = gen)
                    }
                }
            } else if (linkCue.state == 0 || linkCue.state == 2) {
                if (boundLinkGeneration != null && (linkGen == null || linkGen == boundLinkGeneration)) {
                    val terminalGen = publishedGeneration ?: lastEndedPublished
                    if (linkOwnedGenerationProvider() == null) {
                        publishedGeneration = null
                        boundLinkGeneration = null
                        boundDirectGeneration = null
                    }
                    return linkCue.copy(routeGeneration = terminalGen)
                }
            }
        }
        if (directCue != null) {
            val gen = ensurePublishedForDirect(directCue.routeGeneration)
            return directCue.copy(routeGeneration = gen)
        }
        if (linkOwnedGenerationProvider()?.takeUnless(::isLinkSuppressed) == null) {
            publishedGeneration = null
            boundDirectGeneration = null
            boundLinkGeneration = null
        }
        return null
    }

    @Synchronized fun resolveOwnedRouteGeneration(
        directGeneration: Long?,
        allowLinkFallback: Boolean,
        linkGenerationProvider: () -> Long?,
    ): Long? {
        if (!allowLinkFallback) return directGeneration
        if (directGeneration != null) return ensurePublishedForDirect(directGeneration)
        val linkGen = linkGenerationProvider()
        if (linkGen != null && !isLinkSuppressed(linkGen)) {
            return ensurePublishedForLink(linkGen)
        }
        publishedGeneration = null
        boundDirectGeneration = null
        boundLinkGeneration = null
        return null
    }
}

internal object NavigationSources {
    private val arbiter = CarWithLinkFallbackArbiter()
    @Volatile private var nextLinkFallbackLogAt = 0L
    // A debug test drive never owns the projected map or a live route.
    internal val preview = java.util.concurrent.atomic.AtomicReference<((Long) -> NavigationCue?)?>()

    internal fun resetArbiter() {
        arbiter.reset()
        nextLinkFallbackLogAt = 0L
    }

    internal fun onCarLifeRouteEnded(now: Long) {
        val activeLinkGen = AmapLinkNavigation.ownedRouteGeneration(now, AmapNavigation.clusterRoute(now))
        arbiter.onCarLifeRouteEnded(activeLinkGen)
    }

    internal fun carWithSnapshot(now: Long = SystemClock.elapsedRealtime(), forHud: Boolean = true): NavigationCue? {
        val direct = CarWithNavigation.snapshot(forHud = forHud)
        val cue = arbiter.resolveSnapshot(
            directCue = direct,
            allowLinkFallback = HyperCarRepo.carWithLinkHudFallbackAllowed,
            linkCueProvider = { AmapLinkNavigation.carPlusHudSnapshot(now, AmapNavigation.clusterRoute(now)) },
            linkOwnedGenerationProvider = { AmapLinkNavigation.ownedRouteGeneration(now, AmapNavigation.clusterRoute(now)) },
        )
        if ((direct == null || direct.maneuver == null) && cue != null && cue.state == 1 &&
            cue.sourceName != "CarWith" && now >= nextLinkFallbackLogAt) {
            nextLinkFallbackLogAt = now + 30_000L
            HyperCarRepo.log("HUD: Car+ 兜底使用高德 Link 导航指引 state=${cue.state} maneuver=${cue.maneuver} distance=${cue.distanceMeters}m（不记录道路文本）")
        }
        return cue
    }

    fun snapshot(): NavigationCue? {
        // Local map guidance must survive when a receiver has no HUD subscription/support.
        if (!HyperCarRepo.hudNavigationAllowed) return null
        val simulation = if (io.github.hypercar.BuildConfig.DEBUG) preview.get() else null
        val live = when {
            HyperCarRepo.carWithHudNavigationAllowed -> carWithSnapshot(forHud = true)
            HyperCarRepo.googleHudNavigationAllowed -> GoogleNavigation.snapshot()
            else -> {
                val now = SystemClock.elapsedRealtime()
                AmapLinkNavigation.hudSnapshot(now, AmapNavigation.clusterRoute(now))
            }
        }
        val cue = if (simulation == null) live else {
            val simulated = if (live == null && ownedRouteGeneration() == null)
                simulation(SystemClock.elapsedRealtime()) else null
            if (simulated == null) preview.compareAndSet(simulation, null)
            live ?: simulated
        } ?: return null
        val resources = HyperCarRepo.applicationResources ?: return cue
        return cue.withDisplayInstruction(StatusStrings(resources::getString))
    }

    fun ownedRouteGeneration(): Long? {
        if (!HyperCarRepo.hudNavigationAllowed) return null
        if (HyperCarRepo.googleHudNavigationAllowed) return null
        val now = SystemClock.elapsedRealtime()
        if (HyperCarRepo.carWithHudNavigationAllowed) {
            return arbiter.resolveOwnedRouteGeneration(
                directGeneration = CarWithNavigation.ownedRouteGeneration(),
                allowLinkFallback = HyperCarRepo.carWithLinkHudFallbackAllowed,
            ) {
                AmapLinkNavigation.ownedRouteGeneration(now, AmapNavigation.clusterRoute(now))
            }
        }
        return AmapLinkNavigation.ownedRouteGeneration(now, AmapNavigation.clusterRoute(now))
    }

    fun clear() {
        resetArbiter()
        if (io.github.hypercar.BuildConfig.DEBUG) HudSourceWrites.publish { preview.set(null) }
        AmapNavigation.clear()
        GoogleNavigation.clear()
        AmapLinkNavigation.clear()
        CarWithNavigation.clear()
        AmapLinkProbe.stop()
    }
}
