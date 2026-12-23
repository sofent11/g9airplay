package dev.carbridge

import org.junit.Assert.*
import org.junit.Test

class CarUsbTraceTest {
    @Test fun recognizesCommonLabelsWithoutRetainingAccessoryStrings() {
        val mode = CarUsbMode.classify("ICCOA", "CarLink", "PrivateName-123\nDevice")
        assertEquals(CarUsbMode.ICCOA, mode)
        assertEquals(CarUsbMode.ICCOA, CarUsbMode.classify(null, null, "iccoa CarLink"))
        assertEquals(CarUsbMode.CARLINK, CarUsbMode.classify(null, "CarLink", null))
        assertEquals(CarUsbMode.CARLINK, CarUsbMode.classify(null, null, "Car Link"))
        val report = CarUsbTrace().sample(0, mode, null)
        assertFalse(report.contains("PrivateName"))
        assertFalse(report.contains("123"))
        assertTrue(report.contains("仍需验证"))
    }

    @Test fun genericAndOtherAccessoriesDoNotImplyWiredIccoa() {
        assertEquals(CarUsbMode.AOA, CarUsbMode.classify(null, null, null))
        assertEquals(CarUsbMode.AOA, CarUsbMode.classify("Carlinkit", "CarLinkBox", "nonICCOA"))
        assertEquals(CarUsbMode.CARLIFE, CarUsbMode.classify("Baidu", "CarLife_Plus", null))
        assertEquals(CarUsbMode.ANDROID_AUTO, CarUsbMode.classify("Google", "Android Auto", null))
        for (mode in listOf(CarUsbMode.AOA, CarUsbMode.CARLIFE, CarUsbMode.ANDROID_AUTO))
            assertTrue(CarUsbTrace().sample(1, mode, true).contains("尚未识别"))
    }

    @Test fun retainsFirstEvidenceAcrossModeChangesAndUnplug() {
        val trace = CarUsbTrace()
        trace.sample(0, CarUsbMode.NONE, false)
        trace.sample(4, CarUsbMode.AOA, true)
        trace.sample(6, CarUsbMode.ICCOA, true)
        trace.sample(8, CarUsbMode.ICCOA, true)
        val unplugged = trace.sample(16, CarUsbMode.NONE, false)
        assertTrue(unplugged.startsWith("16s  未见 USB 配件"))
        assertTrue(unplugged.contains("4s 见有线供电"))
        assertTrue(unplugged.contains("6s AOA · ICCOA"))
        assertFalse(unplugged.contains("8s AOA"))
        assertTrue(unplugged.contains("仍需验证"))
        assertFalse(CarUsbTrace().sample(0, CarUsbMode.NONE, false).contains("ICCOA"))
    }

    @Test fun chargingHostAndReadFailuresRemainInconclusive() {
        val trace = CarUsbTrace()
        assertTrue(trace.sample(0, CarUsbMode.NONE, true).contains("暂未见配件模式"))
        assertTrue(trace.sample(1, CarUsbMode.HOST, true).contains("请让车机作为 USB 主机"))
        assertTrue(trace.sample(2, CarUsbMode.ERROR, null).contains("无法判断"))
        assertTrue(CarUsbTrace().sample(0, CarUsbMode.ERROR, null).contains("供电未知"))
    }
}
