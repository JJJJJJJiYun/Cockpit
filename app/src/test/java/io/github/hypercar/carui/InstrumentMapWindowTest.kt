package io.github.hypercar.carui

import io.github.hypercar.spike.InstrumentMapCapture
import io.github.hypercar.spike.ShellInstrumentMap
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstrumentMapWindowTest {
    private fun instrumentMapFocused(dump: String, id: Int) = instrumentMapWindow(dump.lineSequence(), id) != null
    private val map = "mCurrentFocus=Window{abc23 u0 com.autonavi.minimap/com.autonavi.map.activity.UcarMapActivity}"
    private val phone = "Display: mDisplayId=0 rootTasks=2\n$map"
    private val card = "mImeWindow=null Display: mDisplayId=12 (organized)"

    @Test fun onlyFocusedNativeCardWithConfirmedHiddenImeCanSupplyClusterPixels() {
        val ime = "InsetsSource id=3 type=ime frame=[0,0][0,0] visible="
        assertTrue(instrumentMapFocused("$phone\n${ime}true\n$card\n$map\n${ime}false", 12))
        assertTrue(instrumentMapFocused("$card\n$map\nmImeWindow=null", 12))
        assertFalse(instrumentMapFocused("$phone\n$card\nmCurrentFocus=null\n${ime}false", 12))
        assertFalse(instrumentMapFocused("$card\n$map\nmImeWindow=null\n${ime}true", 12))
        assertFalse(instrumentMapFocused("$card\n$map", 12))
        assertFalse(instrumentMapFocused("$card\nmCurrentFocus=Window{abc01 u0 Permission Dialog}\n${ime}false", 12))
        assertFalse(instrumentMapFocused("$card\n$map\n${ime}false", 2))
    }

    data class Layer(val uid: Int, val secure: Boolean, val label: String)
    class LayerArgsBuilder {
        private var filter = -1L
        private var secure = true
        fun setUid(uid: Long) { filter = uid }
        fun setCaptureSecureLayers(include: Boolean) { secure = include }
        fun build(): (Layer) -> Boolean = { layer ->
            (filter == -1L || layer.uid.toLong() == filter) && (secure || !layer.secure)
        }
    }

    class PolicyArgsBuilder {
        var owner = -1L
        var secure = -1
        var protected = -1
        fun setUid(value: Long) { owner = value }
        fun setSecureContentPolicy(value: Int) { secure = value }
        fun setProtectedContentPolicy(value: Int) { protected = value }
        fun build() = this
    }
    class PolicyValues {
        companion object {
            const val SECURE_CONTENT_POLICY_REDACT = 5
            const val PROTECTED_CONTENT_POLICY_REDACT = 9
        }
    }

    @Test fun newerLayerCaptureUsesExplicitRedactionForSecureAndProtectedContent() {
        val builder = PolicyArgsBuilder()
        ShellInstrumentMap.filteredArgs(builder, 10291) { PolicyValues::class.java }
        assertEquals(10291L, builder.owner)
        assertEquals(5, builder.secure)
        assertEquals(9, builder.protected)
    }

    @Test fun mixedOwnersOnlyContributeMapUidLayers() {
        val layers = listOf(Layer(10291, false, "map"), Layer(10291, true, "secure"),
            Layer(1000, false, "overlay"), Layer(10031, false, "keyboard"))
        val result = readInstrumentMap(10291, 0, { InstrumentMapWindow("abc23", 0) },
            { uid ->
                @Suppress("UNCHECKED_CAST")
                val predicate = ShellInstrumentMap.filteredArgs(LayerArgsBuilder(), uid) as (Layer) -> Boolean
                layers.filter(predicate).map { it.label }
            }, { it }, {})
        assertEquals(listOf("map"), result)
    }

    @Test fun emptyCompositorResultCannotQualifyAsMapPixels() {
        val plan = checkNotNull(InstrumentMapCapture.plan(3, 1, 3, 1, fillBackground = true))
        fun detail(vararg pixels: Int) = plan.hasMapPixels(java.nio.IntBuffer.wrap(pixels), 3, 1)
        assertFalse(detail())
        assertFalse(detail(0, 0, 0))
        assertFalse(detail(-16777216, -16777216, -16777216))
        assertTrue(detail(-16777216, -16777216, -1))
    }

    @Test fun aNewDisplayMirrorGetsOneChanceToLatchBeforeCaptureEnds() {
        fun capture(vararg frames: String?): Triple<String?, Int, Int> {
            var waits = 0
            var reads = 0
            val result = ShellInstrumentMap.captureLatchedMirror(waitForCommit = { waits++ }) { frames[reads++] }
            return Triple(result, waits, reads)
        }
        assertEquals(Triple("ready", 0, 1), capture("ready"))
        assertEquals(Triple("latched", 1, 2), capture(null, "latched"))
        assertEquals(Triple(null, 1, 2), capture(null, null))
    }

    @Test fun rejectsImeFocusAndWindowReplacementDuringReadAndDisposesUnpublishedFrame() {
        val initial = "$card\n$map\nmImeWindow=null"
        for (after in listOf(initial.replace("abc23", "abc77"), initial.replace("mImeWindow=null", "type=ime visible=true"),
            initial.replace("u0 ", "u10 "), initial.replace("UcarMapActivity", "SearchActivity"))) {
            val observations = listOf(initial, after).iterator()
            var released = false
            val result = readInstrumentMap(10291, 0, { instrumentMapWindow(observations.next().lineSequence(), 12) },
                { "captured" }, { it }, { released = true })
            assertNull(result)
            assertTrue(released)
        }
    }

    @Test fun phoneAmapActivityRequiresExplicitOptInAndStillRejectsSearchAndIme() {
        val phoneMap = "$card\nmCurrentFocus=Window{abc23 u0 com.autonavi.minimap/com.autonavi.map.activity.NewMapActivity}\nmImeWindow=null"
        assertNull(instrumentMapWindow(phoneMap.lineSequence(), 12))
        assertEquals(InstrumentMapWindow("abc23", 0), instrumentMapWindow(phoneMap.lineSequence(), 12, allowPhoneMapActivity = true))
        assertNull(instrumentMapWindow(phoneMap.replace("NewMapActivity", "SearchActivity").lineSequence(), 12, allowPhoneMapActivity = true))
        assertNull(instrumentMapWindow("$phoneMap\nInsetsSource id=3 type=ime visible=true".lineSequence(), 12, allowPhoneMapActivity = true))
    }

    @Test fun focusedSearchActivityOrVisibleNonMapAmapOverlayBlocksVisibleMapFallback() {
        val searchFocused = "$card\nmCurrentFocus=Window{abc99 u0 com.autonavi.minimap/com.autonavi.map.activity.SearchActivity}\nmImeWindow=null"
        var visibleFallbackCalled = false
        assertNull(instrumentMapWindow(searchFocused.lineSequence(), 12, allowPhoneMapActivity = true) {
            visibleFallbackCalled = true
            InstrumentMapWindow("bg1", 0)
        })
        assertFalse("visibleMap fallback must not be used when another AMap activity owns focus", visibleFallbackCalled)

        val visibleMapPlusPopup = """
            Window #0 Window{a111 u0 com.autonavi.minimap/com.autonavi.map.activity.SearchActivity}:
              mDisplayId=12 mSession=Session{1 123:u0a314}
              mHasSurface=true isReadyForDisplay()=true mWindowRemovalAllowed=false
              isOnScreen=true
              isVisible=true
            Window #1 Window{b123 u0 com.autonavi.minimap/com.autonavi.map.activity.NewMapActivity}:
              mDisplayId=12 mSession=Session{1 123:u0a314}
              mHasSurface=true isReadyForDisplay()=true mWindowRemovalAllowed=false
              isOnScreen=true
              isVisible=true
        """.trimIndent()
        assertNull(visibleInstrumentMapWindow(visibleMapPlusPopup.lines(), 12, allowPhoneMapActivity = true))

        val visibleMapWithHiddenOverlay = visibleMapPlusPopup.replaceFirst("isVisible=true", "isVisible=false")
        assertEquals(InstrumentMapWindow("b123", 0), visibleInstrumentMapWindow(visibleMapWithHiddenOverlay.lines(), 12, allowPhoneMapActivity = true))
    }

    @Test fun focusedMapStillRejectsVisibleNonFocusableAmapPopupOnSameDisplay() {
        val focusedPhoneMap = "$card\nmCurrentFocus=Window{b123 u0 com.autonavi.minimap/com.autonavi.map.activity.NewMapActivity}\nmImeWindow=null"
        val windowsWithPopup = """
            Window #0 Window{a999 u0 com.autonavi.minimap/PopupWindow}:
              mDisplayId=12 mSession=Session{1 123:u0a314}
              mHasSurface=true isReadyForDisplay()=true mWindowRemovalAllowed=false
              isOnScreen=true
              isVisible=true
            Window #1 Window{b123 u0 com.autonavi.minimap/com.autonavi.map.activity.NewMapActivity}:
              mDisplayId=12 mSession=Session{1 123:u0a314}
              mHasSurface=true isReadyForDisplay()=true mWindowRemovalAllowed=false
              isOnScreen=true
              isVisible=true
        """.trimIndent().lines()

        assertTrue(hasOtherVisibleAmapWindow(windowsWithPopup, 12, allowPhoneMapActivity = true))
        assertNull(instrumentMapWindow(focusedPhoneMap.lineSequence(), 12, allowPhoneMapActivity = true,
            verifyFocusedWindow = { candidate ->
                candidate.takeUnless { hasOtherVisibleAmapWindow(windowsWithPopup, 12, allowPhoneMapActivity = true) }
            }))

        val cleanWindows = windowsWithPopup.map { if (it.contains("isVisible=true")) it else it }
            .joinToString("\n").replaceFirst("isVisible=true", "isVisible=false").lines()
        assertFalse(hasOtherVisibleAmapWindow(cleanWindows, 12, allowPhoneMapActivity = true))
        assertEquals(
            InstrumentMapWindow("b123", 0),
            instrumentMapWindow(focusedPhoneMap.lineSequence(), 12, allowPhoneMapActivity = true,
                verifyFocusedWindow = { candidate ->
                    candidate.takeUnless { hasOtherVisibleAmapWindow(cleanWindows, 12, allowPhoneMapActivity = true) }
                }),
        )
    }

    @Test fun reusableMirrorCacheReusesSameIdentityAndRecreatesOnIdentityBinderOrFailureChange() {
        data class FakeMirror(val seq: Int, val displayId: Int, var valid: Boolean = true)
        val cache = ShellInstrumentMap.ReusableMirrorCache<ShellInstrumentMap.MirrorKey, FakeMirror>()
        var nextSeq = 1
        val released = mutableListOf<Int>()
        var freshCalls = 0
        var onceCalls = 0
        val binderA = Any()
        val binderB = Any()

        fun key(displayId: Int, token: String? = "tok1", uniqueId: String? = "virt:1", binder: Any = binderA) =
            ShellInstrumentMap.MirrorKey(displayId, uniqueId, token, "com.oplus.ocar", binder)

        fun take(
            k: ShellInstrumentMap.MirrorKey,
            onceResult: (FakeMirror) -> String? = { "once:${it.seq}" },
            freshResult: (FakeMirror) -> String? = { "fresh:${it.seq}" },
        ) = cache.capture(
            key = k,
            isValid = { it.valid },
            create = { FakeMirror(nextSeq++, k.displayId) },
            release = { released += it.seq },
            captureOnce = { onceCalls++; onceResult(it) },
            captureFresh = { freshCalls++; freshResult(it) },
        )

        val k1 = key(12)
        assertEquals("fresh:1", take(k1))
        assertEquals("once:1", take(k1))
        assertEquals(1, freshCalls)
        assertEquals(1, onceCalls)
        assertTrue(released.isEmpty())

        // Stale mirror returning null triggers release + 1-shot fresh recreate.
        assertEquals("fresh:2", take(k1, onceResult = { null }))
        assertEquals(listOf(1), released)

        // Same displayId with different windowToken invalidates and releases previous mirror.
        assertEquals("fresh:3", take(key(12, token = "tok2")))
        assertEquals(listOf(1, 2), released)

        // Same displayId with restarted WM binder invalidates and releases previous mirror.
        assertEquals("fresh:4", take(key(12, token = "tok2", binder = binderB)))
        assertEquals(listOf(1, 2, 3), released)

        // Exception inside fresh capture still releases newly created mirror without caching it.
        try {
            take(key(15), freshResult = { throw IllegalStateException("boom") })
            assertTrue("expected exception", false)
        } catch (_: IllegalStateException) { }
        assertEquals(listOf(1, 2, 3, 4, 5), released)

        // Clear on empty cache does nothing extra.
        cache.clear { released += it.seq }
        assertEquals(listOf(1, 2, 3, 4, 5), released)
    }

    @Test fun windowVerifyCacheHonorsTtlIdentityAndClear() {
        val cache = ShellInstrumentMap.WindowVerifyCache<ShellInstrumentMap.WindowVerifyKey, String>(ttlMs = 1_200L)
        val k1 = ShellInstrumentMap.WindowVerifyKey(10023, "oplus_mirage_car:22", "tokA", "com.oplus.ocar", true, 10291, 0)
        val k2 = k1.copy(windowToken = "tokB")
        val k3 = k1.copy(displayId = 10022)

        assertNull(cache.get(k1, 1_000L))
        cache.put(k1, "win1", 1_000L)
        assertEquals("win1", cache.get(k1, 1_000L))
        assertEquals("win1", cache.get(k1, 2_199L))
        // Different windowToken or displayId must miss and invalidate.
        assertNull(cache.get(k2, 1_500L))
        assertNull(cache.get(k1, 1_500L))

        cache.put(k1, "win2", 3_000L)
        // At exact TTL boundary (3000 + 1200) must expire.
        assertNull(cache.get(k1, 4_200L))

        cache.put(k1, "win3", 5_000L)
        // Different displayId invalidates.
        assertNull(cache.get(k3, 5_100L))

        cache.put(k1, "win4", 6_000L)
        cache.clear()
        assertNull(cache.get(k1, 6_050L))
    }
}
