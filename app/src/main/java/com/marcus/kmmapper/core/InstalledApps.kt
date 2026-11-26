package com.marcus.kmmapper.core

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.provider.Settings

data class InstalledApp(
    val packageName: String,
    val label: String,
    val isGame: Boolean
)

object InstalledApps {

    fun load(ctx: Context): List<InstalledApp> {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = pm.queryIntentActivities(intent, 0)
        val out = LinkedHashMap<String, InstalledApp>()
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == ctx.packageName) continue
            if (out.containsKey(pkg)) continue
            val ai = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: continue
            if (!ai.enabled) continue
            val label = runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault(pkg)
            val game = (ai.flags and ApplicationInfo.FLAG_IS_GAME) != 0 ||
                (ai.category == ApplicationInfo.CATEGORY_GAME)
            out[pkg] = InstalledApp(pkg, label, game)
        }
        return out.values.sortedWith(compareByDescending<InstalledApp> { it.isGame }.thenBy { it.label })
    }

    fun labelOf(ctx: Context, packageName: String): String = runCatching {
        val pm: PackageManager = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    }.getOrDefault(packageName)
}

object PermissionState {

    fun canDrawOverlays(ctx: Context): Boolean = Settings.canDrawOverlays(ctx)

    fun accessibilityEnabled(ctx: Context): Boolean {
        val expected = "${ctx.packageName}/${com.marcus.kmmapper.service.MapperAccessibilityService::class.java.name}"
        val enabled = Settings.Secure.getString(
            ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }
}
