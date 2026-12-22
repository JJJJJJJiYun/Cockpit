package io.github.cockpit.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveVpnInspectorTest {

    @Test
    fun parseConnectivityNetworks_extractsActiveVpnAndStopsBeforeEventLog() {
        val sample = """
            NetworkFactories for:
            Current Networks:
              NetworkAgentInfo{network{560} ni{WIFI[] CONNECTED/CONNECTED}
                NC{[ Transports: WIFI Capabilities: INTERNET OwnerUid: 1000 ]}
              }
              NetworkAgentInfo{network{569} ni{VPN[] CONNECTED/CONNECTED}
                NC{[ Transports: VPN Capabilities: NOT_RESTRICTED&TRUSTED TransportInfo: <VpnTransportInfo{type=1, sessionId=corp, bypassable=false}> OwnerUid: 10316 ]}
              }
              NetworkAgentInfo{network{570} ni{VPN[] DISCONNECTED/DISCONNECTED}
                NC{[ Transports: VPN OwnerUid: 10400 ]}
              }
            Network Requests:
              Request from uid 10316
            Event log:
              NetworkAgentInfo{network{999} ni{VPN[] CONNECTED/CONNECTED} NC{[ Transports: VPN OwnerUid: 10999 ]}}
        """.trimIndent()

        val entries = ActiveVpnInspector.parseConnectivityNetworks(sample)
        assertEquals(1, entries.size)
        assertEquals(0, entries[0].userId)
        assertEquals(10316, entries[0].ownerUid)
        assertFalse(entries[0].isLegacyOrPlatform)
    }

    @Test
    fun parseVpnManagement_handlesMultiUserAndStopsBeforeLocksSection() {
        val sample = """
            CLIENTS:
            0: com.follow.clash
              Active package name: com.follow.clash
              Active vpn type: 1
              mOwnerUID: 10246
              mInterface: tun0
              VpnConfig:
                user: com.follow.clash
            10: com.corp.anyconnect
              Active package name: com.corp.anyconnect
              Active vpn type: 1
              mOwnerUID: 1010352
              mInterface: tun1
              mAlwaysOn=true
              mLockdown=true

            Locks and States:
              [LockdownAlwaysOn] Mode changed: lockdown=false alwaysOn=false calling from 1000
        """.trimIndent()

        val records = ActiveVpnInspector.parseVpnManagement(sample)
        assertEquals(2, records.size)
        assertEquals("com.follow.clash", records[0].packageName)
        assertEquals(0, records[0].userId)
        assertEquals(10246, records[0].ownerUid)
        assertTrue(records[0].hasActiveEvidence)
        assertFalse(records[0].alwaysOn)

        assertEquals("com.corp.anyconnect", records[1].packageName)
        assertEquals(10, records[1].userId)
        assertEquals(1010352, records[1].ownerUid)
        assertTrue(records[1].alwaysOn)
        assertTrue(records[1].lockdown)
    }

    @Test
    fun combineActiveVpns_doesNotTriggerOnStalePreparedPackageWhenNoActiveVpn() {
        val staleMgmt = ActiveVpnInspector.parseVpnManagement(
            """
            User 0:
              mPackage=com.v2ray.ang
              mOwnerUID=10320
              mInterface=null
              state: DISCONNECTED/DISCONNECTED
            """.trimIndent(),
        )

        val combined = ActiveVpnInspector.combineActiveVpns(
            connEntries = emptyList(),
            mgmtRecords = staleMgmt,
            cmReportsActiveVpn = false,
            resolveUidPackages = { emptyList() },
        )
        assertTrue(combined.isEmpty())
    }

    @Test
    fun combineActiveVpns_fallsBackToActiveVpnManagementWhenConnectivityUnmatchedButCmActive() {
        val activeMgmt = ActiveVpnInspector.parseVpnManagement(
            """
            User 0:
              mPackage=com.corp.vpn
              mOwnerUID=10388
              mInterface=tun0
            """.trimIndent(),
        )

        val combined = ActiveVpnInspector.combineActiveVpns(
            connEntries = emptyList(),
            mgmtRecords = activeMgmt,
            cmReportsActiveVpn = true,
            resolveUidPackages = { emptyList() },
        )
        assertEquals(1, combined.size)
        assertEquals(listOf("com.corp.vpn"), combined[0].candidatePackages)
    }

    @Test
    fun parsePmPackagesOutput_matchesExactUidOnly() {
        val pmOut = """
            package:com.follow.clash uid:10246
            package:com.other.app uid:102460
            package:com.corp.vpn uid:10316
        """.trimIndent()

        assertEquals(listOf("com.follow.clash"), ActiveVpnInspector.parsePmPackagesOutput(pmOut, 10246))
        assertEquals(listOf("com.corp.vpn"), ActiveVpnInspector.parsePmPackagesOutput(pmOut, 10316))
        assertTrue(ActiveVpnInspector.parsePmPackagesOutput(pmOut, 99999).isEmpty())
    }

    @Test
    fun flClashProtection_preservesFlClashVariantsAndLabelWhileStoppingOthers() {
        assertTrue(ActiveVpnInspector.isProtectedFlClash("com.follow.clash", null))
        assertTrue(ActiveVpnInspector.isProtectedFlClash("com.follow.clash.beta", null))
        assertTrue(ActiveVpnInspector.isProtectedFlClash("io.custom.flclash", null))
        assertTrue(ActiveVpnInspector.isProtectedFlClash("com.fork.proxy", "FlClash"))
        assertTrue(ActiveVpnInspector.isProtectedFlClash("com.fork.proxy", "FlClashX"))

        assertFalse(ActiveVpnInspector.isProtectedFlClash("com.github.metacubex.clash.meta", "Clash Meta"))
        assertFalse(ActiveVpnInspector.isProtectedFlClash("com.v2ray.ang", "v2rayNG"))
        assertFalse(ActiveVpnInspector.isProtectedFlClash("com.tailscale.ipn", "Tailscale"))
    }

    @Test
    fun planDisconnect_keepsFlClashAndTargetsOtherThirdPartyVpn() {
        val entries = listOf(
            ActiveVpnEntry(
                userId = 0,
                ownerUid = 10246,
                candidatePackages = listOf("com.follow.clash"),
            ),
            ActiveVpnEntry(
                userId = 10,
                ownerUid = 1010352,
                candidatePackages = listOf("com.corp.vpn"),
            ),
        )

        val plan = ActiveVpnInspector.planDisconnect(
            entries = entries,
            selfPackage = "io.github.cockpit",
            labelResolver = { pkg -> if (pkg == "com.follow.clash") "FlClash" else "CorpVPN" },
        )

        assertEquals(listOf("com.corp.vpn"), plan.targetsToStop.map { it.primaryPackage })
        assertEquals(listOf("com.follow.clash"), plan.protectedEntries.map { it.primaryPackage })
        assertTrue(plan.unsupportedEntries.isEmpty())
        assertTrue(plan.unidentifiableEntries.isEmpty())
    }

    @Test
    fun planDisconnect_blocksSelfSystemLegacyAndShellInjectionPackages() {
        val entries = listOf(
            ActiveVpnEntry(userId = 0, ownerUid = 10200, candidatePackages = listOf("io.github.cockpit")),
            ActiveVpnEntry(userId = 0, ownerUid = 1000, candidatePackages = listOf("com.android.vpndialogs")),
            ActiveVpnEntry(userId = 0, ownerUid = 1000, candidatePackages = emptyList(), isLegacyOrPlatform = true),
            ActiveVpnEntry(userId = 0, ownerUid = 10333, candidatePackages = listOf("com.evil;rm -rf /")),
            ActiveVpnEntry(userId = 0, ownerUid = 10344, candidatePackages = emptyList()),
        )

        val plan = ActiveVpnInspector.planDisconnect(entries, selfPackage = "io.github.cockpit")
        assertTrue(plan.targetsToStop.isEmpty())
        assertTrue(plan.protectedEntries.isEmpty())
        assertEquals(4, plan.unsupportedEntries.size)
        assertEquals(1, plan.unidentifiableEntries.size)
    }

    @Test
    fun planDisconnect_preservesWholeSharedUidEntryIfAnyPackageIsFlClash() {
        val entries = listOf(
            ActiveVpnEntry(
                userId = 0,
                ownerUid = 10246,
                candidatePackages = listOf("com.helper.plugin", "com.follow.clash"),
            ),
        )

        val plan = ActiveVpnInspector.planDisconnect(entries)
        assertTrue(plan.targetsToStop.isEmpty())
        assertEquals(1, plan.protectedEntries.size)
    }

    @Test
    fun parseVpnManagement_doesNotSplitSectionOnIpv6OrTimestampLines() {
        val sample = """
            CLIENTS:
            0: com.corp.vpn
              Active package name: com.corp.vpn
              Active vpn type: 1
              VpnConfig:
                interfaces:
                  2001:db8::1/64
                routes:
                  240e:1234::/32
              12:34:56 connected
              mOwnerUID: 10388
              mInterface: tun0
              mAlwaysOn=true
        """.trimIndent()

        val records = ActiveVpnInspector.parseVpnManagement(sample)
        assertEquals(1, records.size)
        assertEquals(0, records[0].userId)
        assertEquals("com.corp.vpn", records[0].packageName)
        assertEquals(10388, records[0].ownerUid)
        assertTrue(records[0].alwaysOn)
        assertTrue(records[0].hasActiveEvidence)
    }

    @Test
    fun combineActiveVpns_ignoresDisconnectedMgmtRecordWhenConnLacksOwnerUid() {
        val connEntries = listOf(
            ActiveVpnEntry(userId = 0, ownerUid = null, candidatePackages = emptyList()),
        )
        val staleMgmt = ActiveVpnInspector.parseVpnManagement(
            """
            User 0:
              mPackage=com.old.vpn
              mInterface=null
              state: DISCONNECTED/DISCONNECTED
            """.trimIndent(),
        )

        val combined = ActiveVpnInspector.combineActiveVpns(
            connEntries = connEntries,
            mgmtRecords = staleMgmt,
            cmReportsActiveVpn = true,
            resolveUidPackages = { emptyList() },
        )
        assertEquals(1, combined.size)
        assertTrue(combined[0].candidatePackages.isEmpty())
    }

    @Test
    fun parseConnectivityNetworks_marksNonServiceVpnTypeAsLegacyOrPlatform() {
        val sample = """
            Current Networks:
              NetworkAgentInfo{network{571} ni{VPN[] CONNECTED/CONNECTED}
                NC{[ Transports: VPN TransportInfo: <VpnTransportInfo{type=4, sessionId=oem}> OwnerUid: 10399 ]}
              }
        """.trimIndent()

        val entries = ActiveVpnInspector.parseConnectivityNetworks(sample)
        assertEquals(1, entries.size)
        assertTrue(entries[0].isLegacyOrPlatform)
        val plan = ActiveVpnInspector.planDisconnect(
            entries.map { it.copy(candidatePackages = listOf("com.oem.vpn")) },
        )
        assertTrue(plan.targetsToStop.isEmpty())
        assertEquals(1, plan.unsupportedEntries.size)
    }

    @Test
    fun inspectCmd_escapesSedEndOfFileDollarInsideInnerDoubleQuotes() {
        assertTrue(VpnDisconnectController.INSPECT_CMD.contains("sed -n \"/^Current Networks:/,\\\$p\""))
        assertFalse(VpnDisconnectController.INSPECT_CMD.contains("/^NetworkFactories/q"))
        assertTrue(VpnDisconnectController.INSPECT_CMD.contains("/NetworkRequest \\[/d"))
    }

    @Test
    fun planDisconnect_tileModeClosesAllThirdPartyVpnsIncludingFlClashWhileBlockingSystemAndSelf() {
        val entries = listOf(
            ActiveVpnEntry(userId = 0, ownerUid = 10246, candidatePackages = listOf("com.follow.clash")),
            ActiveVpnEntry(userId = 10, ownerUid = 1010352, candidatePackages = listOf("com.corp.vpn")),
            ActiveVpnEntry(userId = 0, ownerUid = 10200, candidatePackages = listOf("io.github.cockpit")),
            ActiveVpnEntry(userId = 0, ownerUid = 1000, candidatePackages = emptyList(), isLegacyOrPlatform = true),
        )

        val plan = ActiveVpnInspector.planDisconnect(
            entries = entries,
            selfPackage = "io.github.cockpit",
            preserveFlClash = false,
            labelResolver = { pkg -> if (pkg == "com.follow.clash") "FlClash" else null },
        )

        assertEquals(listOf("com.follow.clash", "com.corp.vpn"), plan.targetsToStop.map { it.primaryPackage })
        assertTrue(plan.protectedEntries.isEmpty())
        assertEquals(2, plan.unsupportedEntries.size)
        assertTrue(plan.unidentifiableEntries.isEmpty())
    }

    @Test
    fun selectFlClashPackage_prefersOfficialThenVariantThenLabelAndRejectsUnsafe() {
        val candidates = listOf(
            "com.fork.proxy" to "FlClashX",
            "com.follow.clash.beta" to "FlClash Beta",
            "com.follow.clash" to "FlClash",
        )
        assertEquals("com.follow.clash", ActiveVpnInspector.selectFlClashPackage(candidates))
        assertEquals(
            "com.follow.clash.beta",
            ActiveVpnInspector.selectFlClashPackage(candidates.dropLast(1)),
        )
        assertEquals(
            "com.fork.proxy",
            ActiveVpnInspector.selectFlClashPackage(listOf("com.fork.proxy" to "FlClashX")),
        )
        assertEquals(
            null,
            ActiveVpnInspector.selectFlClashPackage(
                listOf(
                    "io.github.cockpit" to "FlClash",
                    "com.bad;rm" to "FlClash",
                    "com.v2ray.ang" to "v2rayNG",
                ),
            ),
        )
    }

    @Test
    fun isAmStartSuccess_rejectsErrorOutputEvenWithExitZero() {
        assertTrue(ActiveVpnInspector.isAmStartSuccess(0, "Starting: Intent { act=com.follow.clash.action.START }", ""))
        assertFalse(
            ActiveVpnInspector.isAmStartSuccess(
                0,
                "Starting: Intent { act=com.follow.clash.action.START }\nError: Activity not started, unable to resolve Intent",
                "",
            ),
        )
        assertFalse(ActiveVpnInspector.isAmStartSuccess(0, "", "java.lang.SecurityException: Permission Denial"))
        assertFalse(ActiveVpnInspector.isAmStartSuccess(1, "Starting: Intent", ""))
    }

    @Test
    fun buildFlClashQuickActionAmCmd_includesMultipleTaskAndNoAnimationFlags() {
        val startCmd = VpnDisconnectController.buildFlClashQuickActionAmCmd(0, "com.follow.clash", "START")
        val stopCmd = VpnDisconnectController.buildFlClashQuickActionAmCmd(0, "com.follow.clash", "STOP")
        assertTrue(startCmd.contains("-f 0x18010000"))
        assertTrue(startCmd.contains("-a 'com.follow.clash.action.START'"))
        assertTrue(startCmd.contains("-p 'com.follow.clash'"))
        assertTrue(stopCmd.contains("-f 0x18010000"))
        assertTrue(stopCmd.contains("-a 'com.follow.clash.action.STOP'"))
        assertTrue(stopCmd.contains("-p 'com.follow.clash'"))
    }

    @Test
    fun shouldSuppressDuplicateFlClashStopToast_onlyWhenAllGracefullyStoppedFlClash() {
        assertTrue(
            ActiveVpnInspector.shouldSuppressDuplicateFlClashStopToast(
                stoppedCount = 1,
                forceStoppedCount = 0,
                allStoppedAreFlClash = true,
            ),
        )
        assertFalse(
            ActiveVpnInspector.shouldSuppressDuplicateFlClashStopToast(
                stoppedCount = 1,
                forceStoppedCount = 1,
                allStoppedAreFlClash = true,
            ),
        )
        assertFalse(
            ActiveVpnInspector.shouldSuppressDuplicateFlClashStopToast(
                stoppedCount = 1,
                forceStoppedCount = 0,
                allStoppedAreFlClash = false,
            ),
        )
        assertFalse(
            ActiveVpnInspector.shouldSuppressDuplicateFlClashStopToast(
                stoppedCount = 0,
                forceStoppedCount = 0,
                allStoppedAreFlClash = true,
            ),
        )
    }
}
