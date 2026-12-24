package eu.chauvire.nasphotos.backup

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import eu.chauvire.nasphotos.App
import eu.chauvire.nasphotos.R
import eu.chauvire.nasphotos.data.BACKUP_COLLECTION
import eu.chauvire.nasphotos.data.BackupSettings
import eu.chauvire.nasphotos.nas.NasException
import eu.chauvire.nasphotos.nas.OtpRequiredException
import eu.chauvire.nasphotos.nas.RepeatedFailureException
import eu.chauvire.nasphotos.ui.MainActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Envoi vers le NAS en arrière-plan : la file d'envoi manuel, plus (si activée) la sauvegarde automatique.
 * Un même worker sert aux trois déclencheurs : « envoyer maintenant », nouvelle photo, passage périodique.
 */
class BackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun getForegroundInfo() = foregroundInfo("Envoi vers le NAS…", null)

    override suspend fun doWork(): Result = coroutineScope {
        val app = applicationContext as App
        val repo = app.repo
        val settings = repo.settings
        val backup = settings.loadBackup()
        val auto = inputData.getBoolean(KEY_AUTO, false)
        if (!repo.client.config.isComplete || !repo.client.config.uploads) return@coroutineScope Result.success()

        // notification de premier plan (sans elle, Android coupe un long envoi au bout de quelques minutes)
        runCatching { setForeground(foregroundInfo("Préparation de l'envoi…", null)) }
        val progressJob: Job = launch {
            repo.uploadProgress.collectLatest { p ->
                if (p != null) runCatching {
                    setForeground(foregroundInfo("${p.name} · ${p.remaining} restante(s)", p.fraction))
                }
            }
        }
        // « Tout annuler » pendant la préparation : ne pas remettre la sélection auto en file
        val generation = repo.cancelGeneration
        val journal = repo.journal
        val started = System.currentTimeMillis()
        val attempt = inputData.getInt(KEY_ATTEMPT, 0) // 0 : premier essai, puis nouveaux essais après échec
        val trigger = inputData.getString(KEY_ORIGIN) ?: when {
            !auto -> "manuel"
            BackupScheduler.TAG_TRIGGER in tags -> "nouvelle_photo"
            else -> "periodique"
        }
        journal.log("pass_start", "trigger" to trigger, "attempt" to attempt + runAttemptCount, "auto_enabled" to backup.enabled,
            "wifi_only" to backup.wifiOnly, "charging_only" to backup.chargingOnly, "videos" to backup.videos,
            "standby_bucket" to applicationContext.getSystemService(android.app.usage.UsageStatsManager::class.java)?.appStandbyBucket,
            *journal.deviceState())
        // fin de passage : bilan dans le journal, puis envoi du journal (hors annulation du worker)
        fun end(result: String, message: String?) {
            val p = repo.lastPass
            journal.log(
                "pass_end", "trigger" to trigger, "result" to result, "message" to message,
                "sent" to p.sent, "already_there" to p.alreadyThere, "failed" to p.failed, "bytes" to p.bytes,
                "duration_ms" to System.currentTimeMillis() - started, "nas_url" to repo.client.activeUrlKind,
            )
        }
        suspend fun retryLater(): Result {
            BackupScheduler.retryLater(applicationContext, if (auto) backup else null, attempt + 1, trigger, BackupScheduler.TAG_RETRY in tags)
            return Result.success() // ce passage est terminé, le nouvel essai est une tâche à part
        }
        // un passage déjà en cours (périodique, nouvelle photo, manuel) : on attend qu'il finisse
        if (repo.passLock.isLocked) journal.log("pass_wait", "trigger" to trigger)
        repo.passLock.lock()
        try {
            repo.reloadLocal()
            // index à jour avant de choisir : ne pas renvoyer ce que Synology Drive vient d'envoyer
            repo.scanNas(BACKUP_COLLECTION, full = false) {}
            val queued = if (backup.enabled && repo.cancelGeneration == generation) repo.enqueueAuto(backup) else 0
            val sent = repo.processQueue(generation)
            if (auto || sent > 0 || queued > 0) {
                settings.lastBackupRun = System.currentTimeMillis()
                settings.lastBackupMessage = if (sent > 0) "$sent photo(s) envoyée(s)" else "Rien de nouveau à envoyer"
            }
            end("ok", "file : $queued ajoutée(s)")
            Result.success()
        } catch (e: OtpRequiredException) {
            settings.lastBackupMessage = "Code 2FA requis : ouvrir l'appli"
            end("otp", e.message)
            notifyProblem(settings.lastBackupMessage)
            Result.success() // inutile de réessayer sans l'utilisateur
        } catch (e: NasException) {
            settings.lastBackupMessage = e.message ?: "Erreur NAS"
            end("nas_error", "${e.message} (code ${e.code})")
            // le NAS refuse tout : on prévient, et on attend le prochain passage normal plutôt que de réessayer vite
            if (e is RepeatedFailureException || e.code in setOf(105, 407, 415, 416)) {
                notifyProblem(settings.lastBackupMessage); Result.success()
            }
            else retryLater()
        } catch (e: IOException) {
            settings.lastBackupMessage = "Réseau : ${e.message}"
            end("network_error", "${e.javaClass.simpleName}: ${e.message}")
            retryLater()
        } catch (e: kotlinx.coroutines.CancellationException) {
            end("cancelled", "worker arrêté par Android (stop reason ${if (android.os.Build.VERSION.SDK_INT >= 31) stopReason else "?"})")
            throw e
        } catch (e: Exception) {
            end("crash", "${e.javaClass.simpleName}: ${e.message}")
            throw e
        } finally {
            repo.passLock.unlock()
            progressJob.cancel()
            withContext(NonCancellable) { runCatching { journal.flush() } }
            // déclenché par une nouvelle photo : on se réarme pour la suivante (à la suite de ce passage)
            if (backup.enabled && BackupScheduler.TAG_TRIGGER in tags) {
                BackupScheduler.watchNewMedia(applicationContext, backup, replace = false)
            }
        }
    }

    private fun foregroundInfo(text: String, progress: Float?): ForegroundInfo {
        ensureChannel(applicationContext)
        val n = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_upload)
            .setContentTitle("Sauvegarde vers le NAS")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(applicationContext))
            .apply { if (progress != null) setProgress(100, (progress * 100).toInt(), false) else setProgress(0, 0, true) }
            .build()
        return ForegroundInfo(NOTIF_PROGRESS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    private fun notifyProblem(text: String) {
        ensureChannel(applicationContext)
        val n = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_upload)
            .setContentTitle("Sauvegarde vers le NAS arrêtée")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp(applicationContext))
            .setAutoCancel(true)
            .build()
        runCatching { applicationContext.getSystemService(NotificationManager::class.java).notify(NOTIF_PROBLEM, n) }
    }

    companion object {
        const val KEY_AUTO = "auto"
        const val KEY_ATTEMPT = "attempt"
        const val KEY_ORIGIN = "origin"
        private const val CHANNEL = "backup"
        private const val NOTIF_PROGRESS = 42
        private const val NOTIF_PROBLEM = 43

        fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Sauvegarde vers le NAS", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }

        private fun openApp(context: Context) = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

/** Délai avant le nouvel essai n° [attempt] (1 = après le premier échec) : 30 s, doublé à chaque échec, 5 min au plus. */
internal fun retryDelaySeconds(attempt: Int): Long = (30L shl (attempt - 1).coerceIn(0, 4)).coerceAtMost(300)

/** Planification : envoi immédiat, réaction aux nouvelles photos, passage périodique de rattrapage, nouveaux essais. */
object BackupScheduler {
    private const val NOW = "upload-now"
    private const val PERIODIC = "backup-periodic"
    private const val TRIGGER = "backup-new-media"
    private const val RETRY = "backup-retry"
    const val TAG_TRIGGER = "trigger"
    const val TAG_RETRY = "retry"

    private fun constraints(b: BackupSettings?) = Constraints.Builder()
        .setRequiredNetworkType(if (b?.wifiOnly == true) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresCharging(b?.chargingOnly == true)
        .build()

    /**
     * Passage coupé par Android (réseau perdu, durée limite) : WorkManager le relance lui-même, avec par défaut un
     * délai doublé à chaque coupure. Ici, 10 s de plus par coupure.
     */
    private fun <B : WorkRequest.Builder<B, *>> B.shortBackoff(): B =
        setBackoffCriteria(BackoffPolicy.LINEAR, WorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)

    /**
     * Passage en échec (réseau, NAS) : nouvel essai après [retryDelaySeconds]. Programmé ici plutôt que par
     * Result.retry(), dont WorkManager double le délai jusqu'à 5 h sans plafond réglable.
     * [b] : réglages de la sauvegarde automatique, null pour un envoi manuel. [fromRetry] : l'échec est celui d'un nouvel essai.
     */
    suspend fun retryLater(context: Context, b: BackupSettings?, attempt: Int, origin: String, fromRetry: Boolean) {
        val req = retry(b, attempt, origin)
        val wm = WorkManager.getInstance(context)
        when {
            // même file que l'envoi manuel : « Lancer maintenant » remplace l'essai en attente
            b == null -> wm.enqueueUniqueWork(NOW, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
            fromRetry -> wm.enqueueUniqueWork(RETRY, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
            // périodique ou nouvelle photo : un essai déjà en attente suffit
            else -> wm.enqueueUniqueWork(RETRY, ExistingWorkPolicy.KEEP, req)
        }.await()
    }

    private fun retry(b: BackupSettings?, attempt: Int, origin: String) = OneTimeWorkRequestBuilder<BackupWorker>()
        .setConstraints(constraints(b))
        .shortBackoff()
        .setInitialDelay(retryDelaySeconds(attempt), TimeUnit.SECONDS)
        .setInputData(workDataOf(
            BackupWorker.KEY_AUTO to (b != null), BackupWorker.KEY_ATTEMPT to attempt, BackupWorker.KEY_ORIGIN to origin,
        ))
        .addTag(TAG_RETRY)
        .build()

    /**
     * Envoi manuel : tout de suite, sur n'importe quel réseau. Un envoi en cours n'est pas interrompu (le passage
     * suivant est chaîné derrière) ; un passage en attente de nouvel essai est remplacé pour partir sans délai.
     */
    fun runNow(context: Context) {
        val wm = WorkManager.getInstance(context)
        val req = OneTimeWorkRequestBuilder<BackupWorker>()
            .setConstraints(constraints(null))
            .shortBackoff()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setInputData(workDataOf(BackupWorker.KEY_AUTO to false))
            .build()
        val infos = wm.getWorkInfosForUniqueWork(NOW)
        infos.addListener({
            val running = runCatching { infos.get() }.getOrNull().orEmpty().any { it.state == WorkInfo.State.RUNNING }
            wm.enqueueUniqueWork(NOW, if (running) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE, req)
        }, Runnable::run)
    }

    /**
     * Démarrage de l'appli, du téléphone, mise à jour : programme ce qui manque SANS toucher à ce qui existe.
     * (Remplacer ici annulerait le passage en cours quand Android relance l'appli pour une nouvelle photo.)
     */
    fun ensure(context: Context, b: BackupSettings) {
        val wm = WorkManager.getInstance(context)
        if (!b.enabled) {
            cancelAuto(wm); return
        }
        wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, periodic(b))
        wm.enqueueUniqueWork(TRIGGER, ExistingWorkPolicy.KEEP, trigger(b))
    }

    /** Options modifiées : la planification est mise à jour avec les nouvelles contraintes. */
    fun apply(context: Context, b: BackupSettings) {
        val wm = WorkManager.getInstance(context)
        if (!b.enabled) {
            cancelAuto(wm); return
        }
        wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, periodic(b))
        watchNewMedia(context, b, replace = true)
        // nouvel essai en attente : remplacé, sinon il garderait les anciennes contraintes (Wi-Fi, charge)
        val infos = wm.getWorkInfosForUniqueWork(RETRY)
        infos.addListener({
            val waiting = runCatching { infos.get() }.getOrNull().orEmpty().any { !it.state.isFinished }
            if (waiting) wm.enqueueUniqueWork(RETRY, ExistingWorkPolicy.REPLACE, retry(b, 1, "periodique"))
        }, Runnable::run)
    }

    private fun cancelAuto(wm: WorkManager) {
        for (name in listOf(PERIODIC, TRIGGER, RETRY)) wm.cancelUniqueWork(name)
    }

    private fun periodic(b: BackupSettings) = PeriodicWorkRequestBuilder<BackupWorker>(1, TimeUnit.HOURS)
        .setConstraints(constraints(b))
        .shortBackoff()
        .setInputData(workDataOf(BackupWorker.KEY_AUTO to true))
        .build()

    /** Réveil à l'arrivée d'une photo ou vidéo (à reprogrammer après chaque passage). */
    fun watchNewMedia(context: Context, b: BackupSettings, replace: Boolean) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            TRIGGER, if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE, trigger(b),
        )
    }

    private fun trigger(b: BackupSettings): androidx.work.OneTimeWorkRequest {
        val c = Constraints.Builder()
            .setRequiredNetworkType(if (b.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .setRequiresCharging(b.chargingOnly)
            .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
            .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
            .setTriggerContentUpdateDelay(30, TimeUnit.SECONDS)
            .setTriggerContentMaxDelay(2, TimeUnit.MINUTES)
            .build()
        return OneTimeWorkRequestBuilder<BackupWorker>()
            .setConstraints(c)
            .shortBackoff()
            .setInputData(workDataOf(BackupWorker.KEY_AUTO to true))
            .addTag(TAG_TRIGGER)
            .build()
    }
}
