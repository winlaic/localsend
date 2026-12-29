package org.localsend.localsend_app

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log

internal object ReceivingSettings {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("background_receiving", Context.MODE_PRIVATE)
    private fun bootCount(ctx: Context) = Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1)

    fun enable(ctx: Context, temporary: Boolean) {
        val prefs = prefs(ctx)
        prefs.edit().putBoolean("enabled", true)
            .putBoolean("boot", !temporary && prefs.getBoolean("boot", false))
            .putLong("since", System.currentTimeMillis())
            .putInt("bootCount", bootCount(ctx))
            .putLong("deadline", if (temporary) SystemClock.elapsedRealtime() + 30 * 60_000L else 0L)
            .apply()
    }

    fun disable(ctx: Context) = prefs(ctx).edit().clear().apply()
    fun boot(ctx: Context, enabled: Boolean) {
        check(wanted(ctx) && deadline(ctx) == 0L)
        prefs(ctx).edit().putBoolean("boot", enabled).apply()
    }
    fun deadline(ctx: Context) = prefs(ctx).getLong("deadline", 0L)
    fun wanted(ctx: Context): Boolean {
        val end = deadline(ctx)
        return prefs(ctx).getBoolean("enabled", false) &&
            (end == 0L || (bootCount(ctx) == prefs(ctx).getInt("bootCount", -2) && end > SystemClock.elapsedRealtime()))
    }

    fun shouldRestore(ctx: Context): Boolean {
        if (!wanted(ctx) || !prefs(ctx).getBoolean("boot", false) || deadline(ctx) != 0L) return false
        val am = ctx.getSystemService(ActivityManager::class.java)
        // Android 15 also sends BOOT_COMPLETED on leaving the package-stopped state.
        if (Build.VERSION.SDK_INT >= 35 && am.getHistoricalProcessStartReasons(1).firstOrNull()?.wasForceStopped() == true) return false
        if (Build.VERSION.SDK_INT >= 30) {
            val last = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 1).firstOrNull()
            if (last?.reason == ApplicationExitInfo.REASON_USER_REQUESTED && last.timestamp >= prefs(ctx).getLong("since", 0)) return false
        }
        return true
    }

    fun lan(ctx: Context) = Build.VERSION.SDK_INT < 37 ||
        ctx.checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") == PackageManager.PERMISSION_GRANTED

    fun notifications(ctx: Context): Boolean {
        val manager = ctx.getSystemService(NotificationManager::class.java)
        return manager.areNotificationsEnabled() && (Build.VERSION.SDK_INT < 26 ||
            listOf(ReceivingService.REQUESTS, ReceivingService.STATUS).none {
                manager.getNotificationChannel(it)?.importance == NotificationManager.IMPORTANCE_NONE
            })
    }

    fun status(ctx: Context): Map<String, Any> {
        val power = ctx.getSystemService(PowerManager::class.java)
        val service = ReceivingService.instance
        return mapOf(
            "enabled" to ReceiverRuntime.retained, "ready" to (service != null && ReceiverRuntime.ready),
            "temporary" to (deadline(ctx) != 0L), "boot" to prefs(ctx).getBoolean("boot", false),
            "remaining" to (deadline(ctx) - SystemClock.elapsedRealtime()).coerceAtLeast(0),
            "brand" to (Build.MANUFACTURER + " " + Build.BRAND),
            "lan" to lan(ctx), "notifications" to notifications(ctx),
            "exempt" to power.isIgnoringBatteryOptimizations(ctx.packageName),
            "restricted" to (Build.VERSION.SDK_INT >= 28 && ctx.getSystemService(ActivityManager::class.java).isBackgroundRestricted),
            "saving" to power.isPowerSaveMode,
            "connected" to (service?.connected == true),
            "multicast" to (service?.multicastHeld == true)
        )
    }

    fun open(ctx: Context, target: String): Boolean {
        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName))
        val intents = mutableListOf<Intent>()
        when (target) {
            "battery" -> intents.add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            "notifications" -> if (Build.VERSION.SDK_INT >= 26) {
                intents.add(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName))
            }
            "boot" -> {
                val brand = (Build.MANUFACTURER + " " + Build.BRAND).lowercase()
                fun page(pkg: String, name: String) { intents.add(Intent().setClassName(pkg, name)) }
                when {
                    "xiaomi" in brand || "redmi" in brand || "poco" in brand -> {
                        intents.add(Intent("miui.intent.action.OP_AUTO_START").setPackage("com.miui.securitycenter"))
                        page("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
                    }
                    "huawei" in brand || "honor" in brand -> {
                        for (pkg in listOf("com.hihonor.systemmanager", "com.huawei.systemmanager")) {
                            page(pkg, "$pkg.startupmgr.ui.StartupNormalAppListActivity")
                        }
                    }
                    "oppo" in brand || "oplus" in brand || "oneplus" in brand || "realme" in brand -> {
                        page("com.oplus.battery", "com.oplus.startupapp.view.StartupAppListActivity")
                        page("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")
                    }
                    "vivo" in brand || "iqoo" in brand -> {
                        page("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")
                        page("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")
                    }
                    "meizu" in brand -> page("com.meizu.safe", "com.meizu.safe.permission.SmartBGActivity")
                    "samsung" in brand -> intents.add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
        }
        for (intent in intents + details) {
            try {
                ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return intent !== details || target == "details"
            } catch (_: RuntimeException) {
                // OEM system apps change names and export rules between releases.
            }
        }
        return false
    }
}

class ReceivingBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        try {
            if (ReceivingSettings.shouldRestore(context)) ReceivingService.enable(context, false)
        } catch (e: Exception) {
            Log.w("LocalSend", "Receiving could not be restored", e)
        }
    }
}
