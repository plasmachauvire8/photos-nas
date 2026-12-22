package eu.chauvire.nasphotos.backup

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import eu.chauvire.nasphotos.App

/**
 * Ce qui peut empêcher la sauvegarde de tourner en arrière-plan, et comment y remédier.
 * Rien n'est contourné : chaque réglage est proposé à l'utilisateur, qui l'accepte dans l'écran système.
 */
object BackgroundHealth {

    data class State(
        val ignoringBatteryOptimizations: Boolean, // « Non restreinte » / « Sans restriction »
        val backgroundRestricted: Boolean,         // réglage « Restreint » d'Android (bloque tout en arrière-plan)
        val notificationsAllowed: Boolean,
        val standbyBucket: String?,                // seau de mise en veille d'Android (rare / restreint = tâches rationnées)
    ) {
        val ok get() = ignoringBatteryOptimizations && !backgroundRestricted
    }

    fun state(context: Context): State {
        val pm = context.getSystemService(PowerManager::class.java)
        val am = context.getSystemService(ActivityManager::class.java)
        val usm = context.getSystemService(UsageStatsManager::class.java)
        val bucket = when (usm?.appStandbyBucket) {
            UsageStatsManager.STANDBY_BUCKET_ACTIVE -> "active"
            UsageStatsManager.STANDBY_BUCKET_WORKING_SET -> "utilisée souvent"
            UsageStatsManager.STANDBY_BUCKET_FREQUENT -> "utilisée parfois"
            UsageStatsManager.STANDBY_BUCKET_RARE -> "rarement utilisée (tâches limitées)"
            UsageStatsManager.STANDBY_BUCKET_RESTRICTED -> "restreinte (tâches limitées à 1 par jour)"
            else -> null // exemptée (batterie sans restriction) ou inconnu
        }
        return State(
            ignoringBatteryOptimizations = pm.isIgnoringBatteryOptimizations(context.packageName),
            backgroundRestricted = am.isBackgroundRestricted,
            notificationsAllowed = Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
            standbyBucket = bucket,
        )
    }

    /** Demande système « Autoriser l'appli à toujours fonctionner en arrière-plan ? ». */
    @SuppressLint("BatteryLife") // appli personnelle de sauvegarde : usage prévu de cette demande
    fun batteryOptimizationIntent(context: Context) =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))

    fun appDetailsIntent(context: Context) =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))

    fun notificationSettingsIntent(context: Context) =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)

    /**
     * Écrans « démarrage automatique » / « applis protégées » des surcouches constructeur, qui tuent les applis
     * en arrière-plan même quand Android les autorise. Essayés dans l'ordre ; à défaut, la fiche de l'appli.
     */
    private val OEM_AUTOSTART = listOf(
        "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",          // Xiaomi, Redmi, Poco
        "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity", // Huawei
        "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity",
        "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity", // Honor
        "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",     // Oppo, Realme, OnePlus
        "com.coloros.safecenter" to "com.coloros.safecenter.startupapp.StartupAppListActivity",
        "com.oplus.safecenter" to "com.oplus.safecenter.permission.startup.StartupAppListActivity",
        "com.oppo.safe" to "com.oppo.safe.permission.startup.StartupAppListActivity",
        "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",     // Vivo
        "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
        "com.samsung.android.lool" to "com.samsung.android.sm.ui.battery.BatteryActivity",                  // Samsung
        "com.asus.mobilemanager" to "com.asus.mobilemanager.autostart.AutoStartActivity",                   // Asus
    )

    /** Ouvre l'écran constructeur s'il existe ; renvoie false si on a dû se rabattre sur la fiche de l'appli. */
    fun openOemAutostart(context: Context): Boolean {
        for ((pkg, cls) in OEM_AUTOSTART) {
            val i = Intent().setComponent(ComponentName(pkg, cls)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { context.startActivity(i) }.isSuccess) return true
        }
        context.startActivity(appDetailsIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return false
    }

    /** Surcouches connues pour tuer les applis en arrière-plan (affichage d'un conseil). */
    val aggressiveOem: Boolean
        get() = Build.MANUFACTURER.lowercase() in setOf(
            "xiaomi", "redmi", "poco", "huawei", "honor", "oppo", "realme", "oneplus", "vivo", "iqoo", "samsung", "asus", "meizu",
        )
}

/**
 * Après un redémarrage du téléphone ou une mise à jour de l'appli : la sauvegarde automatique est réarmée
 * (WorkManager reprogramme aussi ses tâches de son côté ; ceci garantit la surveillance des nouvelles photos).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val app = context.applicationContext as App
                BackupScheduler.ensure(context, app.repo.settings.loadBackup())
            }
        }
    }
}
