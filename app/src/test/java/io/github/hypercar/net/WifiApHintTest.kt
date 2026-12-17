package io.github.hypercar.net

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class WifiApHintTest {
    private val scan="  3e:af:6d:8e:33:09       5745        -38             2.203    Beam Pro                          [WPA2-PSK][ESS]"

    @Test fun matchesApByCarSuppliedSsidEvenWhenDeviceIdentifierIsNotTheBssid() {
        // 车机 0x5703 只给 SSID：deviceIdentifier 对不上/为空时仍要定位到具体 AP
        val hint=WifiApHint.fromScan(scan,"Beam Pro","54:2f:04:37:44:15")!!
        assertEquals("3e:af:6d:8e:33:09",hint.bssid)
        assertEquals(5745,hint.frequency)
        assertEquals(2.203,hint.ageSeconds,0.001)
        assertEquals("3e:af:6d:8e:33:09",WifiApHint.fromScan(scan,"Beam Pro",null)!!.bssid)
    }

    @Test fun requiresExactSsidMatch() {
        assertNull(WifiApHint.fromScan(scan,"Beam","3e:af:6d:8e:33:09"))
        assertNull(WifiApHint.fromScan(scan,"Beam Pro 2","3e:af:6d:8e:33:09"))
    }

    @Test fun rememberedSuccessfulApDisambiguatesSameNameOnlyWithFreshScan() {
        val other = scan.replace("3e:af:6d:8e:33:09", "3e:af:6d:8e:33:0a")
        val remembered = "3E:AF:6D:8E:33:09"
        assertEquals("3e:af:6d:8e:33:09",
            WifiApHint.fromScan(scan + "\n" + other, "Beam Pro", null, remembered)!!.bssid)
        assertTrue(WifiApHint.fromScan(scan + "\n" + other, "Beam Pro", null, remembered)!!.fromMemory)
        assertNull(WifiApHint.fromScan(other + "\n" + other.replace("33:0a", "33:0b"),
            "Beam Pro", null, remembered))
        assertNull(WifiApHint.fromScan(scan.replace("2.203", "30.001") + "\n" + other + "\n" +
            other.replace("33:0a", "33:0b"), "Beam Pro", null, remembered))
        assertNull(WifiApHint.fromScan(scan + "\n" + other, "another SSID", null, remembered))
        // A newly corroborated peer hint wins over historical AP information.
        assertEquals("3e:af:6d:8e:33:0a",
            WifiApHint.fromScan(scan + "\n" + other, "Beam Pro", "3e:af:6d:8e:33:0a", remembered)!!.bssid)
        assertFalse(WifiApHint.fromScan(scan + "\n" + other, "Beam Pro", "3e:af:6d:8e:33:0a", remembered)!!.fromMemory)
    }

    @Test fun rememberedApDoesNotPreventFallbackWhenCarChangesItsAp() {
        assertEquals("3e:af:6d:8e:33:09",
            WifiApHint.fromScan(scan, "Beam Pro", null, "3e:af:6d:8e:33:ff")!!.bssid)
        assertFalse(WifiApHint.fromScan(scan, "Beam Pro", null, "3e:af:6d:8e:33:ff")!!.fromMemory)
        assertNull(WifiApHint.fromScan(scan + "\n" + scan.replace("33:09", "33:0a"),
            "Beam Pro", null, "01:af:6d:8e:33:09"))
    }

    @Test fun prefersTheApMatchingTheDeviceIdentifier() {
        val older="  3e:af:6d:8e:33:09       5745        -38             9.500    Beam Pro                          [WPA2-PSK][ESS]"
        val newer="  3e:af:6d:8e:33:0a        5745        -52             0.500    Beam Pro                          [WPA2-PSK][ESS]"
        val two=older+"\n"+newer
        assertEquals("3e:af:6d:8e:33:09",WifiApHint.fromScan(two,"Beam Pro","3E:AF:6D:8E:33:09")!!.bssid)
        // 同名但不同 BSSID 时，扫描年龄不能证明哪一个属于本车。
        assertNull(WifiApHint.fromScan(two,"Beam Pro","54:2f:04:37:44:15"))
    }

    @Test fun rejectsMalformedRowsAndUnusableApAddresses() {
        assertNull(WifiApHint.fromScan("malformed","Beam Pro","3e:af:6d:8e:33:09"))
        // 非法/占位的 deviceIdentifier 不参与匹配，但不影响按 SSID 定位 AP
        assertEquals("3e:af:6d:8e:33:09",WifiApHint.fromScan(scan,"Beam Pro","unknown")!!.bssid)
        assertNull(WifiApHint.fromScan(scan.replace("3e:","ff:"),"Beam Pro","3e:af:6d:8e:33:09"))
        assertNull(WifiApHint.fromScan(scan.replace("3e:af:6d:8e:33:09","00:00:00:00:00:00"),"Beam Pro","3e:af:6d:8e:33:09"))
        assertNull(WifiApHint.fromScan(scan.replace("3e:af:6d:8e:33:09","02:00:00:00:00:00"),"Beam Pro","3e:af:6d:8e:33:09"))
    }

    @Test fun acceptsLocallyAdministeredCarHotspotAddress() {
        // BMW DIRECT-* 常用本地管理地址（第一字节 bit1），不能因为 LAA 就丢弃
        val laa="  12:34:56:78:9a:bc       5745        -40             1.000    Test Car                 [WPA2-PSK][ESS]"
        val hint=WifiApHint.fromScan(laa,"Test Car","aa:bb:cc:dd:ee:00")!!
        assertEquals("12:34:56:78:9a:bc",hint.bssid)
    }

    @Test fun stale_malformed_and_invalid_frequency_rows_never_pin_a_request() {
        for ((bad, id) in listOf(
            scan.replace("2.203", "30.001") to "3e:af:6d:8e:33:09",
            scan.replace("5745", "0") to null,
            scan.replace("3e:af:6d:8e:33:09", "3eaf6d8e330900000") to null,
        )) assertNull(WifiApHint.fromScan(bad,"Beam Pro",id))
        val duplicate=scan+"\n"+scan.replace("2.203","1.000")
        assertEquals(1.0,WifiApHint.fromScan(duplicate,"Beam Pro",null)!!.ageSeconds,0.001)
    }

    @Test fun late_identifier_is_read_again_and_a_cached_hit_does_not_start_a_scan() = runTest {
        var scans=0
        val hit=WifiApHint.resolve("Beam Pro",{ null },{ scan },{ scans++ },{ testScheduler.currentTime })
        assertNotNull(hit);assertEquals(0,scans);assertEquals(0L,testScheduler.currentTime)
        val ambiguous=scan+"\n"+scan.replace("3e:af:6d:8e:33:09","3e:af:6d:8e:33:0a")
        val late=WifiApHint.resolve("Beam Pro",{
            "3e:af:6d:8e:33:0a".takeIf { testScheduler.currentTime>=400 }
        },{ ambiguous },{ scans++ },{ testScheduler.currentTime })
        assertEquals("3e:af:6d:8e:33:0a",late!!.bssid)
        assertEquals(1,scans);assertEquals(400L,testScheduler.currentTime)
    }

    @Test fun scan_is_requested_once_and_waiting_is_bounded_and_cancellable() = runTest {
        var starts=0
        assertNull(WifiApHint.resolve("missing",{null},{scan},{starts++},{testScheduler.currentTime}))
        assertEquals(1,starts);assertEquals(WifiApHint.SCAN_WAIT_MS,testScheduler.currentTime)
        assertNull(WifiApHint.resolve("Beam Pro",{null},{throw SecurityException()},{starts++},{testScheduler.currentTime}))
        assertEquals(1,starts)
        try {
            WifiApHint.resolve("Beam Pro",{null},{throw CancellationException("stopped")},{starts++},{testScheduler.currentTime})
            fail("cancellation swallowed")
        } catch (_: CancellationException) { /* expected */ }
    }

    @Test fun new_scan_can_succeed_before_the_old_fixed_delay() = runTest {
        var starts=0
        val result=WifiApHint.resolve("Beam Pro",{null},{
            if (testScheduler.currentTime>=200) scan else ""
        },{starts++},{testScheduler.currentTime})
        assertNotNull(result);assertEquals(1,starts);assertEquals(200L,testScheduler.currentTime)
    }

    @Test fun prefer5GhzPicksUnique5GhzOver24GhzAndSummarizesWithoutBssids() {
        val ap24 = "  12:34:56:78:9a:24       2462        -40             0.800    DIRECT-BMW 16194                  [WPA2-PSK][ESS]"
        val ap5g = "  12:34:56:78:9a:58       5785        -42             1.200    DIRECT-BMW 16194                  [WPA2-PSK][ESS]"
        val dualBand = "$ap24\n$ap5g"

        // Without prefer5Ghz, dual-band SSID with no remembered BSSID remains ambiguous.
        assertNull(WifiApHint.fromScan(dualBand, "DIRECT-BMW 16194", null, prefer5Ghz = false))

        // With prefer5Ghz, unique 5GHz BSSID wins even when an older 2.4GHz BSSID was remembered.
        val picked = WifiApHint.fromScan(dualBand, "DIRECT-BMW 16194", null,
            rememberedBssid = "12:34:56:78:9a:24", prefer5Ghz = true)!!
        assertEquals("12:34:56:78:9a:58", picked.bssid)
        assertEquals(5785, picked.frequency)

        // Two distinct 5GHz BSSIDs remain ambiguous unless remembered/corroborated.
        val second5g = ap5g.replace("9a:58", "9a:59")
        assertNull(WifiApHint.fromScan("$ap24\n$ap5g\n$second5g", "DIRECT-BMW 16194", null, prefer5Ghz = true))

        val summary = WifiApHint.summarizeMatches(dualBand, "DIRECT-BMW 16194")
        assertTrue(summary.contains("band5g=1"))
        assertTrue(summary.contains("band24g=1"))
        assertTrue(summary.contains("5785MHz/-42dBm"))
        assertTrue(summary.contains("2462MHz/-40dBm"))
        assertFalse(summary.contains("12:34:56"))
    }

    @Test fun prefer5GhzTriggersFreshScanWhenCacheOnlyHas24GhzAndFallsBackIf5GhzAbsent() = runTest {
        val ap24 = "  12:34:56:78:9a:24       2462        -43             4.700    DIRECT-BMW 16194                  [WPA2-PSK][ESS]"
        val ap5g = "  12:34:56:78:9a:58       5785        -42             0.200    DIRECT-BMW 16194                  [WPA2-PSK][ESS]"

        // Case 1: Cached scan only has 2.4GHz; fresh scan discovers 5GHz at 400ms -> returns 5GHz immediately.
        var scans = 0
        val upgraded = WifiApHint.resolve(
            ssid = "DIRECT-BMW 16194",
            deviceIdentifier = { null },
            scan = { if (testScheduler.currentTime >= 400L) "$ap24\n$ap5g" else ap24 },
            startScan = { scans++ },
            now = { testScheduler.currentTime },
            rememberedBssid = { "12:34:56:78:9a:24" },
            prefer5Ghz = true,
        )
        assertNotNull(upgraded)
        assertEquals(5785, upgraded!!.frequency)
        assertEquals("12:34:56:78:9a:58", upgraded.bssid)
        assertEquals(1, scans)
        assertEquals(400L, testScheduler.currentTime)

        // Case 2: 2.4GHz-only head unit (5GHz never appears) -> falls back cleanly to 2.4GHz after SCAN_WAIT_MS.
        var fallbackScans = 0
        val startAt = testScheduler.currentTime
        val fallback = WifiApHint.resolve(
            ssid = "DIRECT-BMW 16194",
            deviceIdentifier = { null },
            scan = { ap24 },
            startScan = { fallbackScans++ },
            now = { testScheduler.currentTime },
            rememberedBssid = { "12:34:56:78:9a:24" },
            prefer5Ghz = true,
        )
        assertNotNull(fallback)
        assertEquals(2462, fallback!!.frequency)
        assertEquals(1, fallbackScans)
        assertEquals(WifiApHint.SCAN_WAIT_MS, testScheduler.currentTime - startAt)

        // Case 3: Cold entry with empty initial scan cache (first == null); 2.4GHz appears first at +200ms,
        // 5GHz appears at +600ms -> prefer5Ghz must wait for 5GHz instead of grabbing 2.4GHz early.
        var coldScans = 0
        val coldStart = testScheduler.currentTime
        val coldPicked = WifiApHint.resolve(
            ssid = "DIRECT-BMW 16194",
            deviceIdentifier = { null },
            scan = {
                val dt = testScheduler.currentTime - coldStart
                when {
                    dt >= 600L -> "$ap24\n$ap5g"
                    dt >= 200L -> ap24
                    else -> ""
                }
            },
            startScan = { coldScans++ },
            now = { testScheduler.currentTime },
            rememberedBssid = { null },
            prefer5Ghz = true,
        )
        assertNotNull(coldPicked)
        assertEquals(5785, coldPicked!!.frequency)
        assertEquals("12:34:56:78:9a:58", coldPicked.bssid)
        assertEquals(1, coldScans)
        assertEquals(600L, testScheduler.currentTime - coldStart)
    }

    @Test fun prefer5GhzSuppressesEarly24GhzFallbackWhenAllow24GhzFallbackIsFalse() = runTest {
        val ap24 = "  12:34:56:78:9a:24       2462        -43             0.800    DIRECT-BMW 16194                  [WPA2-PSK][ESS]"
        var observed = ""
        val result = WifiApHint.resolve(
            ssid = "DIRECT-BMW 16194",
            deviceIdentifier = { null },
            scan = { ap24 },
            startScan = {},
            now = { testScheduler.currentTime },
            prefer5Ghz = true,
            allow24GhzFallback = false,
            onScanObserved = { observed = it },
        )
        assertNull("cached ACL pre-0x5703 scan must not lock onto 2.4GHz when 5GHz is absent", result)
        assertTrue("expected suppressed2g=true in summary, got: $observed", observed.contains("suppressed2g=true"))
        assertTrue("expected fallback2g=false in summary, got: $observed", observed.contains("fallback2g=false"))
    }
}
