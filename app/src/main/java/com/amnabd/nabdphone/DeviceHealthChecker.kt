package com.amnabd.nabdphone

/** Manufacturer family used to pick OEM-specific battery/autostart guidance. */
enum class DeviceVendor {
    XIAOMI, SAMSUNG, OPPO_FAMILY, HUAWEI_HONOR, GENERIC
}

enum class CheckStatus { OK, ACTION_REQUIRED, OPTIONAL_OFF }

enum class CheckId { ACCESSIBILITY, BATTERY, NOTIFICATIONS, NOTIFICATION_LISTENER, BRIDGE }

data class HealthCheckItem(
    val id: CheckId,
    val title: String,
    val status: CheckStatus,
    val detail: String
)

data class CheckupReport(
    val vendor: DeviceVendor,
    val items: List<HealthCheckItem>,
    val oemGuidance: List<String>
) {
    val readyCount: Int get() = items.count { it.status == CheckStatus.OK }
    val totalCount: Int get() = items.size
    /** Arabic summary, e.g. "4 من 5 بنود جاهزة". */
    val summary: String get() = "$readyCount من $totalCount بنود جاهزة"
    fun item(id: CheckId): HealthCheckItem? = items.firstOrNull { it.id == id }
}

/** Plain data read from Android (or a test) before the pure checks run. */
data class DeviceHealthSnapshot(
    val manufacturer: String = "",
    val brand: String = "",
    val device: String = "",
    val fingerprint: String = "",
    val accessibilityConnected: Boolean = false,
    val ignoringBatteryOptimizations: Boolean = false,
    val notificationsEnabled: Boolean = false,
    val notificationListenerEnabled: Boolean = false,
    val bridgeRunning: Boolean = false,
    val netMode: NetMode = NetMode.LOCAL_ONLY,
    val tunnelReady: Boolean = false
)

/** Pure device-health checks and OEM guidance. No Android runtime dependency. */
object DeviceHealthChecker {
    fun detectVendor(
        manufacturer: String?,
        brand: String? = "",
        device: String? = "",
        fingerprint: String? = ""
    ): DeviceVendor {
        val hay = listOf(manufacturer, brand, device, fingerprint).joinToString(" ").lowercase()
        return when {
            listOf("xiaomi", "redmi", "poco", "miui", "hyperos").any { it in hay } -> DeviceVendor.XIAOMI
            "samsung" in hay -> DeviceVendor.SAMSUNG
            listOf("oppo", "oneplus", "realme").any { it in hay } -> DeviceVendor.OPPO_FAMILY
            listOf("huawei", "honor").any { it in hay } -> DeviceVendor.HUAWEI_HONOR
            else -> DeviceVendor.GENERIC
        }
    }

    fun check(snapshot: DeviceHealthSnapshot): CheckupReport {
        val vendor = detectVendor(
            snapshot.manufacturer, snapshot.brand, snapshot.device, snapshot.fingerprint
        )
        val items = mutableListOf<HealthCheckItem>()

        items.add(
            if (snapshot.accessibilityConnected) {
                HealthCheckItem(
                    CheckId.ACCESSIBILITY,
                    "خدمة إمكانية الوصول",
                    CheckStatus.OK,
                    "PhoneAccessibilityService مفعّلة ومتصلة."
                )
            } else {
                HealthCheckItem(
                    CheckId.ACCESSIBILITY,
                    "خدمة إمكانية الوصول",
                    CheckStatus.ACTION_REQUIRED,
                    "PhoneAccessibilityService غير مفعّلة أو غير متصلة؛ لن تعمل أدوات القراءة والتحكم."
                )
            }
        )

        items.add(
            if (snapshot.ignoringBatteryOptimizations) {
                HealthCheckItem(
                    CheckId.BATTERY,
                    "استثناء تحسين البطارية",
                    CheckStatus.OK,
                    "PowerManager.isIgnoringBatteryOptimizations = true."
                )
            } else {
                HealthCheckItem(
                    CheckId.BATTERY,
                    "استثناء تحسين البطارية",
                    CheckStatus.ACTION_REQUIRED,
                    "النظام قد يوقف الخدمة لتوفير البطارية. اضبط التطبيق على «لا توجد قيود»."
                )
            }
        )

        items.add(
            if (snapshot.notificationsEnabled) {
                HealthCheckItem(
                    CheckId.NOTIFICATIONS,
                    "إذن الإشعارات",
                    CheckStatus.OK,
                    "NotificationManagerCompat.areNotificationsEnabled = true."
                )
            } else {
                HealthCheckItem(
                    CheckId.NOTIFICATIONS,
                    "إذن الإشعارات",
                    CheckStatus.ACTION_REQUIRED,
                    "الإشعارات معطّلة؛ لن يظهر إشعار الخدمة المستمرة ولا طلبات الموافقة."
                )
            }
        )

        items.add(
            if (snapshot.notificationListenerEnabled) {
                HealthCheckItem(
                    CheckId.NOTIFICATION_LISTENER,
                    "قراءة الإشعارات",
                    CheckStatus.OK,
                    "NotificationListenerService مفعّلة."
                )
            } else {
                HealthCheckItem(
                    CheckId.NOTIFICATION_LISTENER,
                    "قراءة الإشعارات",
                    CheckStatus.OPTIONAL_OFF,
                    "اختياري: قراءة الإشعارات والرد عليها معطّلة. الباقي يعمل دونها."
                )
            }
        )

        val bridgeItem = when {
            !snapshot.bridgeRunning -> HealthCheckItem(
                CheckId.BRIDGE,
                "حالة الجسر والنفق",
                CheckStatus.ACTION_REQUIRED,
                "الجسر المحلي متوقف؛ شغّله من بطاقة «جسر MCP المحلي»."
            )
            !snapshot.netMode.external -> HealthCheckItem(
                CheckId.BRIDGE,
                "حالة الجسر والنفق",
                CheckStatus.OK,
                "الجسر يعمل محليًا فقط على 127.0.0.1."
            )
            snapshot.tunnelReady -> HealthCheckItem(
                CheckId.BRIDGE,
                "حالة الجسر والنفق",
                CheckStatus.OK,
                if (snapshot.netMode == NetMode.FUNNEL) "الجسر وTailscale Funnel يعملان."
                else "الجسر ونفق Tailnet يعملان."
            )
            else -> HealthCheckItem(
                CheckId.BRIDGE,
                "حالة الجسر والنفق",
                CheckStatus.ACTION_REQUIRED,
                if (snapshot.netMode == NetMode.FUNNEL) "Tailscale Funnel غير جاهز بعد."
                else "نفق Tailnet غير جاهز بعد."
            )
        }
        items.add(bridgeItem)

        return CheckupReport(vendor, items, guidance(vendor))
    }

    fun guidance(vendor: DeviceVendor): List<String> = when (vendor) {
        DeviceVendor.XIAOMI -> listOf(
            "الإعدادات > البطارية > توفير البطارية > نبض فون > اختر «لا توجد قيود» (No restrictions).",
            "افتح شاشة التطبيقات الأخيرة، اضغط مطولًا على بطاقة نبض فون، ثم اختر القفل لمنع النظام من إيقاف الخدمة.",
            "فعّل التشغيل التلقائي (Autostart) إن وُجد في إعدادات الروم.",
            "تنبيه: تنفيذ «إيقاف إجباري» (Force-stop) يعطّل خدمة إمكانية الوصول تلقائيًا في MIUI/HyperOS."
        )
        DeviceVendor.SAMSUNG -> listOf(
            "الإعدادات > العناية بالبطارية > حدود استخدام الخلفية > نبض فون > عدم التقييد.",
            "الإعدادات > التطبيقات > نبض فون > البطارية > عدم التقييد."
        )
        DeviceVendor.OPPO_FAMILY -> listOf(
            "الإعدادات > البطارية > نبض فون > السماح بالتشغيل في الخلفية و«عدم التحسين».",
            "فعّل التشغيل التلقائي (Autostart) إن وُجد في إعدادات الروم."
        )
        DeviceVendor.HUAWEI_HONOR -> listOf(
            "الإعدادات > البطارية > تشغيل التطبيقات في الخلفية > نبض فون > إدارة يدوية.",
            "الإعدادات > التطبيقات > نبض فون > البطارية > تشغيل في الخلفية."
        )
        DeviceVendor.GENERIC -> listOf(
            "الإعدادات > التطبيقات > نبض فون > البطارية > عدم التقييد (أو «لا توجد قيود»)."
        )
    }
}
