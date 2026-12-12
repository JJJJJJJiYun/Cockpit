package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test

class DialerCallNotificationTest {
    @Test fun oplusRequiresVerifiedServiceAndDoesNotEnableXiaomiLegacyParsing() {
        for (brand in listOf("OPPO", "OnePlus", "realme")) {
            assertNull(trustedInCallUi(brand, brand) { false })
            assertEquals(TrustedInCallUi.Oplus, trustedInCallUi(brand, brand) { true })
        }
    }

    @Test fun xiaomiStillRequiresVerificationAndUnrelatedManufacturersSkipLookup() {
        assertNull(trustedInCallUi("Xiaomi", "Redmi") { false })
        assertEquals(TrustedInCallUi.Xiaomi, trustedInCallUi("Xiaomi", "Redmi") { true })
        assertNull(trustedInCallUi("Google", "Pixel") { error("unexpected service lookup") })
    }
}
