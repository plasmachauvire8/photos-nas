package eu.chauvire.nasphotos.data

/** Bilan de sauvegarde d'un dossier du téléphone (DCIM/Camera/, Pictures/Screenshots/, WhatsApp…). */
data class FolderStat(
    val relativePath: String,
    val total: Int,
    val backedUp: Int,
    val notBackedUpBytes: Long,
    val oldestBackedUp: Long?, // date de prise de vue (ms)
    val newestBackedUp: Long?,
) {
    val notBackedUp get() = total - backedUp
}

/** Bilan global : photos du téléphone, et celles des dossiers à sauvegarder (cochés dans « Sauvegarde automatique »). */
data class BackupSummary(
    val phoneTotal: Int,         // photos et vidéos trouvées sur le téléphone
    val notBackedUp: Int,
    val trackedTotal: Int,       // dans les dossiers à sauvegarder
    val trackedNotBackedUp: Int,
)

/** Explique pourquoi une photo du téléphone n'est pas reconnue comme sauvegardée. Fonctions pures, testées. */
object Diagnosis {

    /** Dossiers du téléphone, les plus « en retard » d'abord. */
    fun folderStats(items: List<GalleryItem>): List<FolderStat> =
        items.filter { it.local != null }
            .groupBy { it.local!!.relativePath }
            .map { (path, list) ->
                val up = list.filter { it.status == Status.BACKED_UP }
                FolderStat(
                    relativePath = path,
                    total = list.size,
                    backedUp = up.size,
                    notBackedUpBytes = list.filter { it.status == Status.NOT_BACKED_UP }.sumOf { it.size },
                    oldestBackedUp = up.minOfOrNull { it.dateTaken },
                    newestBackedUp = up.maxOfOrNull { it.dateTaken },
                )
            }
            .sortedWith(compareByDescending<FolderStat> { it.notBackedUp }.thenBy { it.relativePath })

    fun summary(items: List<GalleryItem>, trackedFolders: Set<String>): BackupSummary {
        val phone = items.filter { it.local != null }
        val tracked = phone.filter { it.local!!.relativePath in trackedFolders }
        return BackupSummary(
            phoneTotal = phone.size,
            notBackedUp = phone.count { it.status == Status.NOT_BACKED_UP },
            trackedTotal = tracked.size,
            trackedNotBackedUp = tracked.count { it.status == Status.NOT_BACKED_UP },
        )
    }

    /**
     * Raisons possibles, de la plus probable à la moins probable.
     * [items] : galerie complète (téléphone + sauvegarde), qui contient aussi tous les fichiers indexés du NAS.
     * [formatDate] / [formatSize] : rendu des valeurs dans le texte.
     */
    fun explain(
        g: GalleryItem,
        items: List<GalleryItem>,
        formatDate: (Long) -> String,
        formatSize: (Long) -> String,
    ): List<String> {
        val l = g.local ?: return emptyList()
        if (g.status != Status.NOT_BACKED_UP) return emptyList()
        val nasFiles = items.mapNotNull { it.nas }.distinctBy { it.path }
        val out = ArrayList<String>()

        val sameName = nasFiles.filter { it.name.equals(l.name, ignoreCase = true) }
        sameName.take(3).forEach {
            out += "Un fichier du même nom est sur le NAS, mais sa taille diffère (${formatSize(it.size)} " +
                "contre ${formatSize(l.size)} ici) : ${it.path}. La photo a sans doute été modifiée sur le " +
                "téléphone (retouche, rotation, recadrage) après la sauvegarde."
        }
        val sameSize = nasFiles.filter { it.size == l.size && !it.name.equals(l.name, ignoreCase = true) }
        sameSize.take(3).forEach {
            out += "Un fichier de même taille, à l'octet près, est sur le NAS sous un autre nom : ${it.path}. " +
                "C'est très probablement la même photo, renommée ou copiée par une appli."
        }

        val folder = folderStats(items).firstOrNull { it.relativePath == l.relativePath }
        val folderName = l.relativePath.trimEnd('/').ifEmpty { "racine du stockage" }
        when {
            folder == null -> {}
            folder.backedUp == 0 -> out += "Aucune des ${folder.total} photos du dossier « $folderName » n'est sur le NAS : " +
                "ce dossier n'est sans doute pas coché dans Synology Drive > Sauvegarde de photos."
            folder.newestBackedUp != null && l.dateTaken > folder.newestBackedUp ->
                out += "Plus récente que la dernière photo sauvegardée de « $folderName » " +
                    "(${formatDate(folder.newestBackedUp)}) : la sauvegarde n'est peut-être pas encore passée " +
                    "(Synology Drive en pause, en attente du Wi-Fi ou de la recharge ?)."
            folder.oldestBackedUp != null && l.dateTaken < folder.oldestBackedUp ->
                out += "Plus ancienne que la première photo sauvegardée de « $folderName » " +
                    "(${formatDate(folder.oldestBackedUp)}) : la sauvegarde ne couvre peut-être que les photos " +
                    "prises après son activation."
            else -> out += "Le dossier « $folderName » est sauvegardé (${folder.backedUp} sur ${folder.total}), " +
                "mais pas cette photo : vérifier les erreurs ou les fichiers ignorés dans Synology Drive."
        }
        if (sameName.isEmpty() && sameSize.isEmpty()) {
            out += "Aucun fichier du même nom ni de la même taille dans le dossier de sauvegarde du NAS."
        }
        return out
    }
}
