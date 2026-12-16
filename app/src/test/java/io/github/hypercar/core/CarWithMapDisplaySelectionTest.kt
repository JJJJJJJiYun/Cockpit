package io.github.hypercar.core

import io.github.hypercar.spike.activeCarWithMapDisplay
import io.github.hypercar.spike.carWithMapIdentity
import io.github.hypercar.spike.carWithForeground
import io.github.hypercar.spike.carPlusMapWindow
import io.github.hypercar.session.CarWithSourceProvider
import org.junit.Assert.*
import org.junit.Test

class CarWithMapDisplaySelectionTest {
    @Test fun carPlusInventorySkipsPhoneAndDoesNotLogRawNamesOrUniqueIds() {
        val inventory = mutableListOf<String>()
        val screen = full.copy(ownerPackage = "com.oplus.test", name = "private name", uniqueId = "secret")
        val info = DisplayInfo(screen.ownerPackage, screen)
        assertNull(carWithMapIdentity(0, info, true, inventory))
        assertNull(carWithMapIdentity(screen.id, info))
        assertEquals(screen, carWithMapIdentity(screen.id, info, true, inventory))
        assertEquals(listOf("13/vendor/app/t5/800x480"), inventory)
        assertNull(CarWithMapIdentity.parse(screen.wire()))
    }

    @Test fun carPlusDelegatedDisplayRequiresSameScreenOwnerAndUniqueWindowToken() {
        val owner = CarWithSourceProvider.Oppo.packageName
        val proxy = full.copy(ownerPackage = "android", ownerUid = 1000, name = "external")
        val car = """
            Window #1 Window{1234 u0 com.oplus.ocar/.Launcher}:
              mDisplayId=13 mSession=Session{a}
              mOwnerUid=10456 showForAllUsers=false package=com.oplus.ocar appop=NONE
              mHasSurface=true isReadyForDisplay()=true
              isOnScreen=true
              isVisible=true
        """.trimIndent()
        val map = visibleMapWindow(13).replace("a123", "abc13")
        fun select(screen: CarWithMapIdentity = proxy, anchor: String = car, visible: String = map) =
            carPlusMapWindow(listOf(screen), display(13, true).lines(), (anchor + "\n" + visible).lines(), 10456)?.first
        val bound = proxy.copy(windowToken = "abc13")
        assertEquals(bound, select())
        assertNull(select(anchor = car.replace("Id=13", "Id=0")))
        assertNull(select(anchor = car.replace("Uid=10456", "Uid=10457")))
        assertNull(select(anchor = car.replace("isVisible=true", "isVisible=false")))
        assertNull(select(anchor = car.replace("isOnScreen=true", "isOnScreen=false")))
        assertNull(select(anchor = car.replace("package=com.oplus.ocar", "package=com.oplus.ocar.other")))
        assertNull(select(visible = map.replace("abc13", "bad")))
        assertNull(select(visible = map + "\n" + visibleMapWindow(13)))
        assertNull(select(visible = visibleMapWindow(0)))
        assertNull(select(proxy.copy(id = 0)))
        assertNull(select(proxy.copy(type = 1)))
        assertNull(CarWithMapIdentity.parse(proxy.wire()))
        val reply = bound.wire() + "focused"
        assertEquals(bound, CarWithMapObservation.parse(reply, owner).source)
        assertNull(CarWithMapObservation.parse(reply, CarWithSourceProvider.Xiaomi.packageName).source)
        assertNull(CarWithMapObservation.parse(reply, "com.baidu.carlife.vivo").source)
        assertNull(CarWithMapObservation.parse(bound.copy(ownerPackage = "unrelated.app").wire() + "focused", owner).source)
    }

    @Test fun carPlusDirectScreenSwitchRequiresUniqueVisibleWindowAndRetiresOldTicket() {
        val owner = CarWithSourceProvider.Oppo.packageName
        val first = full.copy(ownerPackage = owner)
        val other = first.copy(id = 14, uniqueId = "virtual:other")
        val displays = (display(13, true) + "\n" + display(14, false) + "\n" + display(0, true)).lines()
        val windows = visibleMapWindow(13).replace("a123", "abc13")
        fun select(visible: String) = carPlusMapWindow(listOf(first, other), displays, visible.lines(), first.ownerUid)?.first
        assertNull(select(visibleMapWindow(0)))
        assertNull(select(windows + "\n" + visibleMapWindow(14)))
        val selected = requireNotNull(select(windows))
        assertEquals("abc13", selected.windowToken)
        assertNull(CarWithMapObservation.parse(first.wire() + "focused", owner).source)
        val state = CarWithMapBindingState<Any>()
        val service = Any()
        val old = state.update(selected, service)
        val current = state.update(requireNotNull(select(visibleMapWindow(14))), service)
        assertEquals(0L, state.acquireWrite(old))
        assertFalse(state.clearIfCurrent(old))
        assertTrue(state.isCurrent(current))
    }

    private val mini = CarWithMapIdentity(12, "virtual:mini", "com.xiaomi.ucar.minimap", 10234, "com.miui.carlink", 5, 800, 480)
    private val full = mini.copy(id = 13, uniqueId = "virtual:full", name = "com.miui.carlink")
    private fun display(id: Int, map: Boolean, ime: Boolean = false) = """
        Display: mDisplayId=$id
        mCurrentFocus=Window{abc$id u0 ${if (map) "com.autonavi.minimap/com.autonavi.map.activity.UcarMapActivity" else "com.miui.carlink/com.carwith.launcher.MainActivity"}}
        InsetsSource type=ime visible=$ime
    """.trimIndent()

    @Test fun recognizesBothRealMapDisplayNames() {
        assertNotNull(CarWithMapIdentity.parse(mini.wire()))
        assertNotNull(CarWithMapIdentity.parse(full.wire()))
    }

    @Test fun systemCarLifeRequiresASingleVisibleAmapWindowForTheDisplayUser() {
        val system = full.copy(name = "external", ownerPackage = "com.baidu.carlife.vivo")
        assertEquals(system, carWithMapIdentity(system.id, DisplayInfo(system.ownerPackage, system)))
        val windows = display(13, true)
        val visible = visibleMapWindow(13).replace("a123", "abc13")
        assertEquals(system.copy(windowToken = "abc13"), activeCarWithMapDisplay(listOf(system), windows.lines()) { visible.lines() })
        assertNull(activeCarWithMapDisplay(listOf(system), windows.lines()))
        assertNull(activeCarWithMapDisplay(listOf(system), windows.lines()) { visibleMapWindow(13).lines() })
        assertNull(activeCarWithMapDisplay(listOf(system), windows.lines()) { visible.replace("isVisible=true", "isVisible=false").lines() })
        assertNull(activeCarWithMapDisplay(listOf(system), windows.replace("u0 ", "u1 ").lines()) { visible.lines() })
        assertNull(activeCarWithMapDisplay(listOf(system), display(13, true, ime = true).lines()) { visible.lines() })
        val second = system.copy(id = 14, uniqueId = "other")
        val displays = (windows + "\n" + display(14, false)).lines()
        val other = visibleMapWindow(14)
        assertNull(activeCarWithMapDisplay(listOf(system, second), displays) { (visible + "\n" + other).lines() })
        assertEquals(second.copy(windowToken = "a123"), activeCarWithMapDisplay(listOf(system, second), displays) { other.lines() })
        // Ambiguity on the first display must not turn the second into a unique match.
        assertNull(activeCarWithMapDisplay(listOf(system, second), displays) {
            listOf(visible, visibleMapWindow(13), other).flatMap { it.lines() }
        })
    }

    @Test fun carPlusAcceptsOnlyItsOwnVirtualDisplayWithAnUnambiguousUcarWindow() {
        val provider = CarWithSourceProvider.Oppo
        val source = full.copy(name = "external map", ownerPackage = provider.packageName)
        val displayInfo = DisplayInfo(provider.packageName, source)
        assertEquals(source, carWithMapIdentity(source.id, displayInfo))
        assertNull(carWithMapIdentity(0, displayInfo))
        assertNull(carWithMapIdentity(source.id, DisplayInfo("other.app", source)))
        assertNull(CarWithMapIdentity.parse(source.copy(type = 1).wire()))
        assertNull(CarWithMapIdentity.parse(source.copy(ownerUid = 1000).wire()))
        assertFalse(source.copy(name = full.name).xiaomiParent)
        val windows = display(13, true)
        val visible = visibleMapWindow(13).replace("a123", "abc13")
        fun select(dump: String, maps: String = visible) =
            carPlusMapWindow(listOf(source), dump.lines(), maps.lines(), source.ownerUid)?.first
        assertEquals(source.copy(windowToken = "abc13"), select(windows))
        assertNull(select(windows.replace("u0 ", "u1 ")))
        assertNull(select(display(13, true, true)))
        assertNull(select(display(13, false), ""))
        assertEquals(source.copy(windowToken = "abc13"), select(display(13, false)))
        val card = source.copy(id = 12, uniqueId = "card")
        assertNull(carPlusMapWindow(listOf(source, card), (windows + "\n" + display(12, true)).lines(),
            (visible + "\n" + visibleMapWindow(12)).lines(), source.ownerUid))
        // A non-map AMap popup on the active display must NOT turn a second cached display into a unique candidate.
        val popupOnSource = """
            Window #9 Window{p999 u0 com.autonavi.minimap/com.autonavi.map.activity.SearchActivity}:
              mDisplayId=13 mSession=Session{1 123:u0a314}
              mHasSurface=true isReadyForDisplay()=true mWindowRemovalAllowed=false
              isOnScreen=true
              isVisible=true
        """.trimIndent()
        assertNull(carPlusMapWindow(listOf(source, card), (display(13, false) + "\n" + display(12, false)).lines(),
            (popupOnSource + "\n" + visible + "\n" + visibleMapWindow(12)).lines(), source.ownerUid))
    }

    @Test fun delayedObservationsCannotSwitchProviderOrClaimAnotherProvidersFocus() {
        val provider = CarWithSourceProvider.Oppo
        val source = full.copy(name = "map", ownerPackage = provider.packageName)
        val reply = source.wire() + "abc13" + "focused"
        val current = CarWithMapObservation.parse(reply, provider.packageName)
        assertEquals(source.copy(windowToken = "abc13"), current.source)
        assertTrue(current.focused == true)
        assertEquals(source.uniqueId, current.parentId)
        assertNull(CarWithMapObservation.parse(reply, CarWithSourceProvider.Xiaomi.packageName).source)
        assertNull(CarWithMapObservation.parse(full.wire() + "focused", provider.packageName).source)
        assertNull(CarWithMapObservation.parse(arrayOf("focused", full.uniqueId), provider.packageName).focused)
        assertEquals(false, CarWithMapObservation.parse(arrayOf("away", "no_unique_amap_window"), provider.packageName).focused)
    }

    @Test fun mainContextRequiresFocusOnTheParentDisplay() {
        val windows = (display(12, true) + "\n" + display(13, false)).lines()
        assertEquals(false, carWithForeground(listOf(mini, full), windows))
        assertEquals(true, carWithForeground(listOf(full), display(13, true).lines()))
        assertNull(carWithForeground(listOf(full), display(13, true, true).lines()))
        assertNull(carWithForeground(listOf(full), display(13, true).replace("u0 ", "u1 ").lines()))
        assertNull(carWithForeground(listOf(full), listOf("DUMP TIMEOUT")))
    }

    @Test fun foregroundEntrySurvivesUncertainSamplesAndRearmsAfterLeaving() {
        val focus = CarWithForegroundEntry()
        focus.observe(true, full.uniqueId)
        val first = focus.current
        assertTrue(first > 0L)
        focus.observe(null, null)
        assertEquals(0L, focus.current)
        focus.observe(true, full.uniqueId)
        assertEquals(first, focus.current)
        focus.observe(false, null)
        assertEquals(0L, focus.current)
        focus.observe(true, full.uniqueId)
        assertTrue(focus.current > first)
    }

    @Test fun twoFocusedMapsKeepParentContextWithoutSelectingPixels() {
        val displays = (display(12, true) + "\n" + display(13, true)).lines()
        val candidates = listOf(mini, full)
        val pixels = activeCarWithMapDisplay(candidates, displays)
        assertNull(pixels)
        assertEquals(true, carWithForeground(candidates, displays))
        val observation = CarWithMapObservation.parse(arrayOf("focused", full.uniqueId))
        assertNull(observation.source)
        val entry = CarWithForegroundEntry()
        entry.observe(observation.focused, observation.parentId)
        assertTrue(entry.current > 0)
        val legacy = CarWithMapObservation.parse(mini.wire())
        assertEquals(mini, legacy.source)
        assertNull(legacy.focused)
    }

    internal class DisplayInfo(@JvmField val ownerPackageName: String?, source: CarWithMapIdentity) {
        @JvmField val ownerUid = source.ownerUid
        @JvmField val uniqueId = source.uniqueId
        @JvmField val name = source.name
        @JvmField val type = source.type
        @JvmField val logicalWidth = source.width
        @JvmField val logicalHeight = source.height
    }

    @Test fun ownerlessSystemDisplayDoesNotAbortDiscoveryOfTheNextMap() {
        val displays = listOf(1 to DisplayInfo(null, mini), mini.id to DisplayInfo(mini.ownerPackage, mini))
        assertEquals(listOf(mini), displays.mapNotNull { (id, info) -> carWithMapIdentity(id, info) })
    }
    @Test fun fullMapWinsWhenCachedMiniAndParentDisplayCoexist() {
        val dump = display(0, false) + "\n" + display(12, false) + "\n" + display(13, true)
        assertEquals(full, activeCarWithMapDisplay(listOf(mini, full), dump.lines()) {
            error("A focused map does not require the visible-window fallback")
        })
    }
    @Test fun keyboardOrAmbiguousActiveMapsCannotSupplyPixels() {
        assertNull(activeCarWithMapDisplay(listOf(mini, full), (display(12, false) + "\n" + display(13, true, true)).lines()))
        assertNull(activeCarWithMapDisplay(listOf(mini, full), (display(12, true) + "\n" + display(13, true)).lines()))
    }
    @Test fun onlyTheVerifiedMapCandidateCanBeSelected() {
        assertNull(activeCarWithMapDisplay(listOf(mini), display(13, true).lines()))
        assertEquals(mini, activeCarWithMapDisplay(listOf(mini, full), (display(12, true) + "\n" + display(13, false)).lines()))
    }

    private fun visibleMapWindow(id: Int, visible: Boolean = true) = """
        Window #0 Window{a123 u0 com.autonavi.minimap/com.autonavi.map.activity.UcarMapActivity}:
          mDisplayId=$id mSession=Session{1 123:u0a314}
          mHasSurface=true isReadyForDisplay()=true mWindowRemovalAllowed=false
          isOnScreen=$visible
          isVisible=$visible
    """.trimIndent()

    @Test fun resumesAnAlreadyVisibleMapWithoutWindowFocus() {
        val displays = (display(12, false) + "\n" + display(13, false)).lines()
        assertEquals(mini, activeCarWithMapDisplay(listOf(mini, full), displays) { visibleMapWindow(12).lines() })
        assertNull(activeCarWithMapDisplay(listOf(mini), displays) { visibleMapWindow(0).lines() })
        assertNull(activeCarWithMapDisplay(listOf(mini), displays) { visibleMapWindow(12, false).lines() })
        assertNull(activeCarWithMapDisplay(listOf(mini), display(12, false, ime = true).lines()) { visibleMapWindow(12).lines() })
        assertNull(activeCarWithMapDisplay(listOf(mini, full), displays) {
            (visibleMapWindow(12) + "\n" + visibleMapWindow(13)).lines()
        })
    }

    @Test fun selectsOppoCarPlusVirtualDisplayForBothUcarAndPhoneAmapActivities() {
        val oppo = CarWithMapIdentity(21, "virtual:ocar,1", "OCarVirtualDisplay", 10288, "com.oplus.ocar", 5, 1920, 1080)
        val oppoMini = oppo.copy(id = 22, uniqueId = "virtual:ocar,2", name = "OCarCard", width = 800, height = 480)
        assertEquals(listOf(oppo), listOf(oppo.id to DisplayInfo(oppo.ownerPackage, oppo)).mapNotNull { (id, info) ->
            carWithMapIdentity(id, info)
        })
        val phoneMapDisplay = """
            Display: mDisplayId=21
            mCurrentFocus=Window{abc21 u0 com.autonavi.minimap/com.autonavi.map.activity.NewMapActivity}
            InsetsSource type=ime visible=false
        """.trimIndent()
        val launcherDisplay = """
            Display: mDisplayId=21
            mCurrentFocus=Window{abc21 u0 com.oplus.ocar/com.oplus.ocar.CarlifeActivity}
            InsetsSource type=ime visible=false
        """.trimIndent()
        val visiblePhoneMap = """
            Window #0 Window{b123 u0 com.autonavi.minimap/com.autonavi.map.activity.NewMapActivity}:
              mDisplayId=21 mSession=Session{1 123:u0a314}
              mHasSurface=true isReadyForDisplay()=true mWindowRemovalAllowed=false
              isOnScreen=true
              isVisible=true
        """.trimIndent()
        assertEquals(oppo, activeCarWithMapDisplay(listOf(oppo), phoneMapDisplay.lines()))
        assertEquals(true, carWithForeground(listOf(oppo), phoneMapDisplay.lines()))
        assertEquals(false, carWithForeground(listOf(oppo), launcherDisplay.lines()))
        assertEquals(oppo, activeCarWithMapDisplay(listOf(oppo), launcherDisplay.lines()) { visiblePhoneMap.lines() })
        assertEquals(true, carWithForeground(listOf(oppoMini, oppo), (display(22, false) + "\n" + phoneMapDisplay).lines()))

        // SearchActivity focused on OPPO display must reject visible NewMapActivity fallback (P0-3).
        val searchDisplay = """
            Display: mDisplayId=21
            mCurrentFocus=Window{abc21 u0 com.autonavi.minimap/com.autonavi.map.activity.SearchActivity}
            mImeWindow=null
        """.trimIndent()
        assertNull(activeCarWithMapDisplay(listOf(oppo), searchDisplay.lines()) { visiblePhoneMap.lines() })

        // Cross-provider isolation (P1-2): expectedOwner strictly scopes selection and foreground checks.
        val mixedDump = (launcherDisplay + "\n" + display(13, true)).lines()
        assertEquals(oppo, activeCarWithMapDisplay(listOf(oppo, full), mixedDump, expectedOwner = CarWithMapIdentity.OPPO_OWNER) { visiblePhoneMap.lines() })
        assertEquals(full, activeCarWithMapDisplay(listOf(oppo, full), mixedDump, expectedOwner = CarWithMapIdentity.XIAOMI_OWNER) { visiblePhoneMap.lines() })
        assertEquals(false, carWithForeground(listOf(oppo, full), mixedDump, expectedOwner = CarWithMapIdentity.OPPO_OWNER))
        assertEquals(true, carWithForeground(listOf(oppo, full), mixedDump, expectedOwner = CarWithMapIdentity.XIAOMI_OWNER))
    }

    @Test fun colorOs17MirageOwnerlessCarDisplayIsDiscoveredAndVerifiedAcrossSiblingMirageDisplays() {
        val main = CarWithMapIdentity(10016, "oplus_mirage_car:16", "Mirage_car_display", 1000, "", 5, 2736, 800)
        val sub = CarWithMapIdentity(10017, "oplus_mirage_car:17", "Mirage_car_display", 1000, "", 5, 2256, 655)
        val nonSystemMirage = main.copy(id = 10019, ownerUid = 10456)
        val inventory = mutableListOf<String>()

        // Non-Car+ mode must never accept ownerless Mirage displays.
        assertNull(carWithMapIdentity(main.id, DisplayInfo(null, main), carPlus = false))
        // Non-system UID or non-virtual ownerless displays must stay rejected even in Car+ mode.
        assertNull(carWithMapIdentity(nonSystemMirage.id, DisplayInfo(null, nonSystemMirage), carPlus = true))
        assertNull(carWithMapIdentity(main.id, DisplayInfo(null, main.copy(type = 1)), carPlus = true))

        // ColorOS 17 Mirage Car+ displays with ownerPackageName=null keep ownerPackage="" (uid 1000)
        // and require both windowToken and carPlusHostToken to cross Binder.
        assertEquals(main, carWithMapIdentity(main.id, DisplayInfo(null, main), carPlus = true, diagnostic = inventory))
        assertEquals(sub, carWithMapIdentity(sub.id, DisplayInfo(null, sub), carPlus = true, diagnostic = inventory))
        assertEquals(listOf("10016/none/system/t5/2736x800", "10017/none/system/t5/2256x655"), inventory)
        assertNull(CarWithMapIdentity.parse(main.wire()))
        assertNull(CarWithMapIdentity.parse(main.copy(windowToken = "abc10016").wire()))

        val ocarOnMain = """
            Window #1 Window{1234 u0 com.oplus.ocar/.Launcher}:
              mDisplayId=10016 mSession=Session{a}
              mOwnerUid=10456 showForAllUsers=false package=com.oplus.ocar appop=NONE
              mHasSurface=true isReadyForDisplay()=true
              isOnScreen=true
              isVisible=true
        """.trimIndent()
        val amapOnMain = visibleMapWindow(10016).replace("a123", "abc10016")
            .replace("mHasSurface=", "mOwnerUid=10314 package=com.autonavi.minimap appop=NONE\n  mHasSurface=")
        val amapOnSub = visibleMapWindow(10017).replace("a123", "abc10017")
            .replace("mHasSurface=", "mOwnerUid=10314 package=com.autonavi.minimap appop=NONE\n  mHasSurface=")
        val displaysMainFocused = (display(10016, true) + "\n" + display(10017, false)).lines()
        val displaysSubFocused = (display(10016, false) + "\n" + display(10017, true)).lines()

        // Case A: AMap and com.oplus.ocar both on main Mirage display (10016).
        assertEquals(
            main.copy(windowToken = "abc10016", carPlusHostToken = "1234"),
            carPlusMapWindow(listOf(main, sub), displaysMainFocused, (ocarOnMain + "\n" + amapOnMain).lines(), 10456, { 10314 })?.first,
        )
        // Case B: com.oplus.ocar on main Mirage display (10016) and AMap on sibling Mirage sub-display (10017).
        assertEquals(
            sub.copy(windowToken = "abc10017", carPlusHostToken = "1234"),
            carPlusMapWindow(listOf(main, sub), displaysSubFocused, (ocarOnMain + "\n" + amapOnSub).lines(), 10456, { 10314 })?.first,
        )
        // Security: com.oplus.ocar on phone display (0) must NOT authorize Mirage capture.
        var rejectReason = ""
        assertNull(
            carPlusMapWindow(
                listOf(main, sub),
                displaysSubFocused,
                (ocarOnMain.replace("mDisplayId=10016", "mDisplayId=0") + "\n" + amapOnSub).lines(),
                10456,
                { 10314 },
            ) { rejectReason = it },
        )
        assertEquals("no_same_display_carplus_window", rejectReason)
        // Security: spoofed AMap window with wrong UID must be rejected on anonymous system displays.
        assertNull(
            carPlusMapWindow(
                listOf(main, sub),
                displaysSubFocused,
                (ocarOnMain + "\n" + amapOnSub.replace("mOwnerUid=10314", "mOwnerUid=19999")).lines(),
                10456,
                { 10314 },
            ) { rejectReason = it },
        )
        assertEquals("unverified_amap_owner", rejectReason)
        // Wire observation round-trip for Oppo provider succeeds with 10-field anonymous identity; other providers rejected.
        val boundSub = sub.copy(windowToken = "abc10017", carPlusHostToken = "1234")
        assertEquals(sub, boundSub.displayOnly())
        assertEquals(boundSub, CarWithMapObservation.parse(boundSub.wire() + "focused", CarWithSourceProvider.Oppo.packageName).source)
        assertNull(CarWithMapObservation.parse(boundSub.wire() + "focused", CarWithSourceProvider.Xiaomi.packageName).source)
    }

    @Test fun carPlusHostTokenStaysStableAcrossCarPlusFocusChangesAndTransientWindows() {
        val main = CarWithMapIdentity(10016, "oplus_mirage_car:16", "Mirage_car_display", 1000, "", 5, 2736, 800)
        val sub = CarWithMapIdentity(10017, "oplus_mirage_car:17", "Mirage_car_display", 1000, "", 5, 2256, 655)
        val launcher = """
            Window #1 Window{1234 u0 com.oplus.ocar/.Launcher}:
              mDisplayId=10016 mSession=Session{a}
              mOwnerUid=10456 showForAllUsers=false package=com.oplus.ocar appop=NONE
              mHasSurface=true isReadyForDisplay()=true
              isOnScreen=true
              isVisible=true
        """.trimIndent()
        val dock = """
            Window #2 Window{5678 u0 com.oplus.ocar/.Dock}:
              mDisplayId=10017 mSession=Session{b}
              mOwnerUid=10456 showForAllUsers=false package=com.oplus.ocar appop=NONE
              mHasSurface=true isReadyForDisplay()=true
              isOnScreen=true
              isVisible=true
        """.trimIndent()
        val transientOverlay = """
            Window #3 Window{0100 u0 com.oplus.ocar/.Toast}:
              mDisplayId=10017 mSession=Session{c}
              mOwnerUid=10456 showForAllUsers=false package=com.oplus.ocar appop=NONE
              mHasSurface=true isReadyForDisplay()=true
              isOnScreen=true
              isVisible=true
        """.trimIndent()
        val amapOnSub = visibleMapWindow(10017).replace("a123", "abc10017")
            .replace("mHasSurface=", "mOwnerUid=10314 package=com.autonavi.minimap appop=NONE\n  mHasSurface=")
        val dockFocusedDisplay = """
            Display: mDisplayId=10016
            mCurrentFocus=null
            InsetsSource type=ime visible=false
            Display: mDisplayId=10017
            mCurrentFocus=Window{5678 u0 com.oplus.ocar/.Dock}
            InsetsSource type=ime visible=false
        """.trimIndent().lines()

        // Shifting focus to another verified Car+ host window ("5678") must NOT churn carPlusHostToken away from "1234".
        val initial = carPlusMapWindow(
            listOf(main, sub),
            dockFocusedDisplay,
            listOf(launcher, dock, amapOnSub).joinToString("\n").lines(),
            10456,
            { 10314 },
        )?.first
        assertEquals(sub.copy(windowToken = "abc10017", carPlusHostToken = "1234"), initial)

        // A transient smaller-token Car+ overlay ("0100") must NOT churn carPlusHostToken while preferred "1234" stays visible.
        val withTransient = carPlusMapWindow(
            listOf(main, sub),
            dockFocusedDisplay,
            listOf(launcher, dock, transientOverlay, amapOnSub).joinToString("\n").lines(),
            10456,
            { 10314 },
            preferredHostToken = "1234",
        )?.first
        assertEquals(sub.copy(windowToken = "abc10017", carPlusHostToken = "1234"), withTransient)

        // Security: an unverified non-Car+ focused window is still rejected even when preferredHostToken is present.
        val foreignFocus = """
            Display: mDisplayId=10016
            mCurrentFocus=null
            InsetsSource type=ime visible=false
            Display: mDisplayId=10017
            mCurrentFocus=Window{9999 u0 com.evil.app/.Overlay}
            InsetsSource type=ime visible=false
        """.trimIndent().lines()
        var rejectReason = ""
        assertNull(
            carPlusMapWindow(
                listOf(main, sub),
                foreignFocus,
                listOf(launcher, dock, amapOnSub).joinToString("\n").lines(),
                10456,
                { 10314 },
                preferredHostToken = "1234",
            ) { rejectReason = it },
        )
        assertEquals("unverified_carplus_focus", rejectReason)
    }
}
