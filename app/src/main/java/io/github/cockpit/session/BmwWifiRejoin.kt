package io.github.cockpit.session

import io.github.cockpit.net.CarWifiApMemory
import io.github.cockpit.net.CarWifiRequestIdentity

internal object BmwWifiRejoin {
    fun exactBssid(credentials: CarWifiRequestIdentity, observed: String?): String? {
        val advertised = CarWifiApMemory.normalize(credentials.bssid)
        val bound = CarWifiApMemory.normalize(observed)
        if (advertised != null && bound != null && advertised != bound) return null
        return advertised ?: bound
    }

    /** Missing WifiInfo is allowed only after the caller verifies ownership of an exact-BSSID request. */
    fun acceptsNetwork(lost: Long, joined: Long, ssid: String, bssid: String, visibleSsid: String?, visibleBssid: String?) =
        joined != lost && (visibleSsid == null || visibleSsid == ssid) &&
            (CarWifiApMemory.normalize(visibleBssid)?.equals(bssid, ignoreCase = true) != false)
}
