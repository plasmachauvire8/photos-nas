package eu.chauvire.nasphotos

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import coil3.video.VideoFrameDecoder
import eu.chauvire.nasphotos.backup.BackupScheduler
import eu.chauvire.nasphotos.data.AppDb
import eu.chauvire.nasphotos.data.Repository
import eu.chauvire.nasphotos.data.Settings
import eu.chauvire.nasphotos.nas.NasVideoThumbFetcher
import eu.chauvire.nasphotos.nas.SynologyClient

class App : Application(), SingletonImageLoader.Factory {
    lateinit var repo: Repository
        private set

    override fun onCreate() {
        super.onCreate()
        val settings = Settings(this)
        repo = Repository(this, AppDb.create(this), SynologyClient(settings), settings)
        logStart(settings)
        // sauvegarde automatique : on complète la planification sans remplacer un passage en cours
        BackupScheduler.ensure(this, settings.loadBackup())
    }

    /** Démarrage du processus et plantages : vers le journal (s'il est configuré, sinon rien). */
    private fun logStart(settings: Settings) {
        val journal = repo.journal
        val backup = settings.loadBackup()
        val ai = settings.loadAi()
        val power = getSystemService(android.os.PowerManager::class.java)
        journal.log(
            "app_start", "sdk" to android.os.Build.VERSION.SDK_INT,
            "battery_optimized" to (power?.isIgnoringBatteryOptimizations(packageName) == false),
            "backup_auto" to backup.enabled, "nas_configured" to settings.load().isComplete,
            "ai_provider" to ai.provider.name, "ai_enabled" to ai.enabled,
            *journal.deviceMetrics(), *journal.deviceState(),
        )
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            // écrit de façon synchrone dans le fichier en attente : parti au prochain envoi
            runCatching {
                journal.log("crash", "thread" to thread.name, "exception" to e.javaClass.name, "error" to e.message?.take(300),
                    "stack" to e.stackTrace.take(12).joinToString(" | ") { "${it.className}.${it.methodName}:${it.lineNumber}" },
                    "cause" to e.cause?.let { "${it.javaClass.name}: ${it.message?.take(200)}" })
            }
            previous?.uncaughtException(thread, e)
        }
    }

    // Miniatures du NAS : passent par le client NAS (session + réécriture d'URL) et restent en cache disque
    // pour que la galerie s'affiche même hors connexion.
    override fun newImageLoader(context: PlatformContext): ImageLoader = ImageLoader.Builder(context)
        .components {
            add(OkHttpNetworkFetcherFactory(callFactory = { repo.client.callFactory }))
            add(VideoFrameDecoder.Factory())
            // miniatures des vidéos du NAS : extraites sur le téléphone, gardées sur disque
            add(NasVideoThumbFetcher.Factory({ repo.client }, cacheDir.resolve("video_thumbs")))
        }
        .memoryCache { MemoryCache.Builder().maxSizePercent(context, 0.25).build() }
        .diskCache {
            DiskCache.Builder().directory(cacheDir.resolve("nas_thumbs")).maxSizeBytes(1L shl 30).build()
        }
        .crossfade(true)
        .build()
}
