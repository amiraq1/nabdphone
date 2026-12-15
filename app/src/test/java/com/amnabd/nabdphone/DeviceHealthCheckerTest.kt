package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class DeviceHealthCheckerTest {
    private fun healthy() = DeviceHealthSnapshot(
        manufacturer = "Xiaomi",
        brand = "Redmi",
        device = "mi",
        fingerprint = "Xiaomi/miui",
        accessibilityConnected = true,
        ignoringBatteryOptimizations = true,
        notificationsEnabled = true,
        notificationListenerEnabled = true,
        bridgeRunning = true,
        netMode = NetMode.LOCAL_ONLY,
        tunnelReady = false
    )

    @Test fun detectsXiaomiFamilyFromManufacturerBrandOrFingerprint() {
        assertEquals(DeviceVendor.XIAOMI, DeviceHealthChecker.detectVendor("Xiaomi"))
        assertEquals(DeviceVendor.XIAOMI, DeviceHealthChecker.detectVendor("Redmi"))
        assertEquals(DeviceVendor.XIAOMI, DeviceHealthChecker.detectVendor("POCO"))
        assertEquals(DeviceVendor.XIAOMI, DeviceHealthChecker.detectVendor("unknown", "unknown", "x", "MIUI/HyperOS"))
        assertEquals(DeviceVendor.XIAOMI, DeviceHealthChecker.detectVendor("", "", "", "HyperOS build"))
    }

    @Test fun detectsOtherVendors() {
        assertEquals(DeviceVendor.SAMSUNG, DeviceHealthChecker.detectVendor("samsung", "samsung"))
        assertEquals(DeviceVendor.OPPO_FAMILY, DeviceHealthChecker.detectVendor("OPPO"))
        assertEquals(DeviceVendor.OPPO_FAMILY, DeviceHealthChecker.detectVendor("OnePlus"))
        assertEquals(DeviceVendor.OPPO_FAMILY, DeviceHealthChecker.detectVendor("realme"))
        assertEquals(DeviceVendor.HUAWEI_HONOR, DeviceHealthChecker.detectVendor("HUAWEI"))
        assertEquals(DeviceVendor.HUAWEI_HONOR, DeviceHealthChecker.detectVendor("HONOR"))
        assertEquals(DeviceVendor.GENERIC, DeviceHealthChecker.detectVendor("Google", "google", "pixel", "google/pixel"))
        assertEquals(DeviceVendor.GENERIC, DeviceHealthChecker.detectVendor(null))
    }

    @Test fun allHealthyReportIsFiveOfFive() {
        val report = DeviceHealthChecker.check(healthy())
        assertEquals(5, report.readyCount)
        assertEquals(5, report.totalCount)
        assertEquals("5 من 5 بنود جاهزة", report.summary)
        assertTrue(report.items.all { it.status == CheckStatus.OK })
        assertTrue(report.items.all { it.detail.isNotBlank() })
    }

    @Test fun notificationListenerOffIsOptionalNotActionRequired() {
        val report = DeviceHealthChecker.check(healthy().copy(notificationListenerEnabled = false))
        val item = report.item(CheckId.NOTIFICATION_LISTENER)!!
        assertEquals(CheckStatus.OPTIONAL_OFF, item.status)
        assertEquals(4, report.readyCount)
        assertTrue(report.items.none { it.status == CheckStatus.ACTION_REQUIRED })
    }

    @Test fun missingRequiredPermissionsAreActionRequired() {
        val report = DeviceHealthChecker.check(
            healthy().copy(
                accessibilityConnected = false,
                ignoringBatteryOptimizations = false,
                notificationsEnabled = false
            )
        )
        assertEquals(CheckStatus.ACTION_REQUIRED, report.item(CheckId.ACCESSIBILITY)!!.status)
        assertEquals(CheckStatus.ACTION_REQUIRED, report.item(CheckId.BATTERY)!!.status)
        assertEquals(CheckStatus.ACTION_REQUIRED, report.item(CheckId.NOTIFICATIONS)!!.status)
        assertEquals(2, report.readyCount)
        assertTrue(report.item(CheckId.BATTERY)!!.detail.contains("لا توجد قيود"))
    }

    @Test fun bridgeLocalAndExternalChecks() {
        val local = DeviceHealthChecker.check(healthy())
        assertEquals(CheckStatus.OK, local.item(CheckId.BRIDGE)!!.status)

        val stopped = DeviceHealthChecker.check(healthy().copy(bridgeRunning = false))
        assertEquals(CheckStatus.ACTION_REQUIRED, stopped.item(CheckId.BRIDGE)!!.status)

        val funnelNotReady = DeviceHealthChecker.check(
            healthy().copy(netMode = NetMode.FUNNEL, tunnelReady = false)
        )
        assertEquals(CheckStatus.ACTION_REQUIRED, funnelNotReady.item(CheckId.BRIDGE)!!.status)

        val funnelReady = DeviceHealthChecker.check(
            healthy().copy(netMode = NetMode.FUNNEL, tunnelReady = true)
        )
        assertEquals(CheckStatus.OK, funnelReady.item(CheckId.BRIDGE)!!.status)
        assertTrue(funnelReady.item(CheckId.BRIDGE)!!.detail.contains("Funnel"))
    }

    @Test fun xiaomiGuidanceCoversNoRestrictionsLockAutostartAndForceStop() {
        val guidance = DeviceHealthChecker.guidance(DeviceVendor.XIAOMI).joinToString("\n")
        assertTrue(guidance.contains("لا توجد قيود"))
        assertTrue(guidance.contains("No restrictions"))
        assertTrue(guidance.contains("القفل") || guidance.contains("قفل"))
        assertTrue(guidance.contains("التشغيل التلقائي"))
        assertTrue(guidance.contains("إيقاف إجباري"))
        assertTrue(guidance.contains("Force-stop"))
    }

    @Test fun genericGuidanceExistsAndHasNoXiaomiWarning() {
        val guidance = DeviceHealthChecker.guidance(DeviceVendor.GENERIC).joinToString("\n")
        assertTrue(guidance.isNotBlank())
        assertFalse(guidance.contains("Force-stop"))
    }

    @Test fun reportCarriesVendorFromSnapshot() {
        val report = DeviceHealthChecker.check(healthy())
        assertEquals(DeviceVendor.XIAOMI, report.vendor)
        assertTrue(report.oemGuidance.any { it.contains("MIUI/HyperOS") })
    }
}
