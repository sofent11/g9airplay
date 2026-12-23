package app.ft.iccoa

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class VehicleStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun trustIsBoundToProfileAndForgettingClearsBothStores() {
        val scope = UUID.randomUUID().toString()
        val keys = IccoaTrustedCarKey(context, scope)
        val name = IccoaQuickTrustPolicy.PRIMARY_TRUST_SCOPE
        val profile = IccoaClientProfile.load(context).id
        val publicData = ByteArray(64) { it.toByte() }
        val address = "02:00:00:00:11:22"
        try {
            assertFalse(IccoaVehicleStores.remember(context, scope, "invalid"))
            assertTrue(IccoaVehicleStores.remember(context, scope, address))
            assertEquals(address, IccoaVehicleStores.rememberedAddress(context, scope))
            assertTrue(keys.saveIfAbsent(profile, name, publicData))
            assertArrayEquals(publicData, IccoaTrustedCarKey(context, scope).load(profile, name))
            assertNull(keys.load("another", name))
            assertFalse(keys.saveIfAbsent(profile, name, ByteArray(64)))
            assertArrayEquals(publicData, keys.load(profile, name))
            val prefs = context.getSharedPreferences(IccoaVehicleStores.name("iccoa-trusted-quick-v1", scope), Context.MODE_PRIVATE)
            prefs.edit().putString("car_auth_pk", "invalid").apply()
            assertNull(keys.load(profile, name))
            assertTrue(keys.hasEntry)
            assertFalse(keys.saveIfAbsent(profile, name, publicData))
        } finally {
            IccoaVehicleStores.clear(context, scope)
        }
        assertFalse(keys.hasEntry)
        assertNull(IccoaVehicleStores.rememberedAddress(context, scope))
    }
}
