package io.github.hypercar.net

import kotlinx.coroutines.CancellationException

/** A recent scan can identify an AP; an iAP2 device identifier alone cannot. */
internal data class WifiApHint(val bssid: String, val frequency: Int, val ageSeconds: Double,
    val fromMemory: Boolean = false) {
    internal data class ScanRow(val bssid: String, val frequency: Int, val rssi: Int, val ageSeconds: Double)

    companion object {
        private val row = Regex("^\\s*([0-9a-fA-F:]{17})\\s+(\\d+)\\s+(-?\\d+)\\s+([0-9.]+)\\s+(.*?)\\s{2,}\\[.*$")
        internal const val MAX_SCAN_AGE_SECONDS = 30.0
        internal const val SCAN_WAIT_MS = 2_400L

        internal fun parseMatches(text: String, ssid: String): List<ScanRow> {
            if (ssid.isBlank()) return emptyList()
            return text.lineSequence().mapNotNull { line ->
                row.matchEntire(line)?.groupValues?.let { values ->
                    if (values[5] != ssid) return@let null
                    val bssid = CarNetworkReuse.mac(values[1])?.takeIf { usable(it) } ?: return@let null
                    val frequency = values[2].toIntOrNull()?.takeIf { it in 2400..7125 } ?: return@let null
                    val rssi = values[3].toIntOrNull() ?: return@let null
                    val age = values[4].toDoubleOrNull()?.takeIf {
                        it.isFinite() && it in 0.0..MAX_SCAN_AGE_SECONDS
                    } ?: return@let null
                    ScanRow(bssid, frequency, rssi, age)
                }
            }.toList()
        }

        /** Privacy-safe per-band summary for on-car 2.4GHz/5GHz/6GHz verification (omits BSSIDs). */
        internal fun summarizeMatches(text: String, ssid: String): String {
            val matches = parseMatches(text, ssid)
            if (matches.isEmpty()) {
                val rawLines = text.lineSequence().count { it.isNotBlank() }
                return "matches=0 rawLines=$rawLines"
            }
            val distinct = matches.groupBy { it.bssid to it.frequency }.values.map { it.minBy { r -> r.ageSeconds } }
            val count6g = distinct.count { it.frequency > 5925 }
            val count5g = distinct.count { it.frequency in 5000..5925 }
            val count24g = distinct.count { it.frequency < 5000 }
            val detail = distinct.sortedByDescending { it.frequency }
                .joinToString(",") { "${it.frequency}MHz/${it.rssi}dBm/${"%.1f".format(java.util.Locale.US, it.ageSeconds)}s" }
            return "matches=${distinct.size} band5g=$count5g band6g=$count6g band24g=$count24g freqs=[$detail]"
        }

        fun fromScan(
            text: String,
            ssid: String,
            deviceIdentifierCandidate: String?,
            rememberedBssid: String? = null,
            prefer5Ghz: Boolean = false,
        ): WifiApHint? {
            val candidates = parseMatches(text, ssid).map { WifiApHint(it.bssid, it.frequency, it.ageSeconds) }
            if (candidates.isEmpty()) return null
            val preferred = CarNetworkReuse.mac(deviceIdentifierCandidate)?.takeIf { usable(it) }
            // Prefer only a corroborated device/AP match. Without one, multiple BSSIDs sharing
            // an SSID are ambiguous; scan age alone does not identify the intended receiver.
            candidates.filter { it.bssid == preferred }.minByOrNull { it.ageSeconds }?.let { return it }
            val remembered = CarWifiApMemory.normalize(rememberedBssid)
            if (prefer5Ghz) {
                val fiveGhz = candidates.filter { it.frequency in 5000..5925 }
                fiveGhz.filter { it.bssid == remembered }.minByOrNull { it.ageSeconds }
                    ?.let { return it.copy(fromMemory = true) }
                fiveGhz.groupBy { it.bssid }.values.singleOrNull()?.minByOrNull { it.ageSeconds }
                    ?.let { return it }
            }
            // History only disambiguates APs present in this fresh, exact-SSID scan.
            candidates.filter { it.bssid == remembered }.minByOrNull { it.ageSeconds }?.let { return it.copy(fromMemory = true) }
            return candidates.groupBy { it.bssid }.values.singleOrNull()?.minByOrNull { it.ageSeconds }
        }

        /** Optional bounded scan assistance; failure leaves the normal SSID request available. */
        suspend fun resolve(
            ssid: String,
            deviceIdentifier: () -> String?,
            scan: suspend () -> String,
            startScan: suspend () -> Unit,
            now: () -> Long,
            rememberedBssid: () -> String? = { null },
            prefer5Ghz: Boolean = false,
            allow24GhzFallback: Boolean = true,
            onScanObserved: ((String) -> Unit)? = null,
        ): WifiApHint? {
            var lastText: String? = null
            var rescanned = false
            var rescanMs = 0L
            var selected: WifiApHint? = null
            var fallback2g = false
            var suppressed2g = false
            suspend fun lookup(): WifiApHint? {
                val text = scan()
                lastText = text
                return fromScan(text, ssid, deviceIdentifier(), rememberedBssid(), prefer5Ghz) // identity may arrive during the scan
            }
            return try {
                val first = lookup()
                if (first != null && (!prefer5Ghz || first.frequency in 5000..5925)) {
                    first.also { selected = it }
                } else {
                    rescanned = true
                    val rescanStart = now()
                    startScan() // once only; never toggle Wi-Fi or drop a different AP
                    var bestFallback: WifiApHint? = first
                    val scanned = VerifiedWifiWait.await(SCAN_WAIT_MS, now, { true }) {
                        val candidate = lookup()
                        if (prefer5Ghz) {
                            if (candidate != null) bestFallback = candidate
                            candidate?.takeIf { it.frequency in 5000..5925 }
                        } else {
                            candidate
                        }
                    }
                    rescanMs = (now() - rescanStart).coerceAtLeast(0L)
                    val resolved = scanned ?: if (prefer5Ghz && bestFallback != null) {
                        if (allow24GhzFallback) {
                            fallback2g = true
                            lookup() ?: bestFallback
                        } else {
                            suppressed2g = true
                            null
                        }
                    } else null
                    resolved.also { selected = it }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) { null } finally {
                lastText?.let {
                    onScanObserved?.invoke(
                        "${summarizeMatches(it, ssid)} rescan=$rescanned rescanMs=$rescanMs " +
                            "selectedFreq=${selected?.frequency ?: 0} fallback2g=$fallback2g" +
                            if (suppressed2g) " suppressed2g=true" else "",
                    )
                }
            }
        }

        // Locally administered unicast APs are valid. Reject multicast and placeholder addresses.
        private fun usable(bssid: String): Boolean = bssid.take(2).toInt(16) and 1 == 0
    }
}
