package eu.chauvire.nasphotos.backup

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import eu.chauvire.nasphotos.App
import eu.chauvire.nasphotos.data.AiConfigException
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Analyse IA en arrière-plan : décrit les photos en file avec le fournisseur choisi (ou les envoie au serveur
 * auto-hébergé, puis récupère ses descriptions : un passage de synchro est replanifié tant qu'il en reste en attente).
 */
class VisionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val vision = (applicationContext as App).repo.vision
        if (!vision.available) return Result.success()
        return try {
            vision.sendPending()
            vision.sync()
            // serveur auto-hébergé : résultats encore attendus du worker, on repasse plus tard
            if (vision.config.queued && vision.pendingCount() > 0) schedule(applicationContext, delayMin = 15)
            Result.success()
        } catch (e: AiConfigException) {
            Result.failure() // clé ou modèle à corriger : la file attend les nouveaux réglages
        } catch (e: IOException) {
            // réseau, quota (429) ou serveur en panne : nouvel essai avec délai croissant
            if (runAttemptCount < 8) Result.retry() else Result.failure()
        }
    }

    companion object {
        /**
         * Envoi immédiat (après une sélection) : chaîné derrière un passage en cours, sans l'interrompre.
         * Synchro différée : file à part (le passage qui la planifie est lui-même en cours dans « vision »).
         */
        fun schedule(context: Context, delayMin: Long = 0) {
            val req = OneTimeWorkRequestBuilder<VisionWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .setInitialDelay(delayMin, TimeUnit.MINUTES)
                .build()
            val wm = WorkManager.getInstance(context)
            if (delayMin == 0L) wm.enqueueUniqueWork("vision", ExistingWorkPolicy.APPEND_OR_REPLACE, req)
            else wm.enqueueUniqueWork("vision_sync", ExistingWorkPolicy.REPLACE, req)
        }
    }
}
