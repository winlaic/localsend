package org.localsend.localsend_app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/** Called only from a visible user action. An opened page does not imply an exemption. */
internal object BatterySettings {
    fun open(activity: Activity?, target: String): String? {
        if (activity == null || activity.isFinishing || activity.isDestroyed) return null
        val uri = Uri.fromParts("package", activity.packageName, null)
        val candidates = mutableListOf<Pair<String, Intent>>()
        if (target == "request") {
            val power = activity.getSystemService(PowerManager::class.java)
            if (power.isIgnoringBatteryOptimizations(activity.packageName)) return "exempt"
            candidates.add("request" to Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, uri))
        }
        if (target == "request" || target == "list") {
            candidates.add("list" to Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        for (intent in vendorPages(activity)) candidates.add("vendor" to intent)
        candidates.add("details" to Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))

        // Fall back only if a page cannot be launched. Never follow a user's denial with another prompt.
        for ((page, intent) in candidates) {
            try {
                activity.startActivity(intent)
                return page
            } catch (_: RuntimeException) {
                // OEM components can be absent, renamed or inaccessible to third-party apps.
            }
        }
        return null
    }

    private fun vendorPages(activity: Activity): List<Intent> {
        val brand = (Build.MANUFACTURER + " " + Build.BRAND).lowercase()
        val pages = mutableListOf<Intent>()
        fun page(pkg: String, name: String): Intent {
            return Intent().setClassName(pkg, name).also { pages.add(it) }
        }
        when {
            "xiaomi" in brand || "redmi" in brand || "poco" in brand -> {
                page("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
                    .putExtra("package_name", activity.packageName)
                    .putExtra("package_label", activity.applicationInfo.loadLabel(activity.packageManager).toString())
                page("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsContainerManagementActivity")
            }
            "huawei" in brand || "honor" in brand -> {
                for (pkg in listOf("com.hihonor.systemmanager", "com.huawei.systemmanager")) {
                    page(pkg, "$pkg.startupmgr.ui.StartupNormalAppListActivity")
                    page(pkg, "$pkg.optimize.process.ProtectActivity")
                    page(pkg, "$pkg.power.HwPowerManagerActivity")
                }
            }
            "oppo" in brand || "oplus" in brand || "oneplus" in brand || "realme" in brand -> {
                page("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerConsumptionActivity")
                page("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity")
                page("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerConsumptionActivity")
            }
            "vivo" in brand || "iqoo" in brand -> {
                page("com.vivo.abe", "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity")
                page("com.iqoo.powersaving", "com.iqoo.powersaving.PowerSavingManagerActivity")
            }
            "meizu" in brand -> page("com.meizu.safe", "com.meizu.safe.permission.SmartBGActivity")
            "samsung" in brand -> {
                page("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.usage.CheckableAppListActivity")
                page("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity")
            }
        }
        return pages
    }
}
