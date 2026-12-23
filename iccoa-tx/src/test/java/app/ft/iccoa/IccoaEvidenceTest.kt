// Modified for CarBridge: verify the manual discovery hints used by this build.
package app.ft.iccoa

import org.junit.Assert.*
import org.junit.Test

class IccoaEvidenceTest {
    @Test fun advertisedCarlinkIsVisibleEvenWithoutName() {
        assertTrue(IccoaEvidence.hint("", listOf(IccoaEvidence.ADVERTISED_SERVICE.uppercase())))
    }

    @Test fun namesAreCaseInsensitive() {
        assertTrue(IccoaEvidence.hint("CarLink", emptyList()))
        assertTrue(IccoaEvidence.hint("ICCOA", emptyList()))
    }

    @Test fun unrelatedBluetoothServicesAreNotIccoaEvidence() {
        assertFalse(IccoaEvidence.hint(null, listOf("0000fe2c-0000-1000-8000-00805f9b34fb")))
        assertTrue(IccoaEvidence.hint("Toyota", listOf(IccoaEvidence.ADVERTISED_SERVICE)))
        assertFalse(IccoaEvidence.hint("Baidu CarLife", emptyList()))
        assertTrue(IccoaEvidence.hint(null, listOf(IccoaEvidence.REPORTED_SERVICE.uppercase())))
        assertTrue(IccoaEvidence.hint("ICCOA Carlink", emptyList()))
    }
}
