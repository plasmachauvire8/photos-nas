package eu.chauvire.nasphotos.data

/** Dossiers vidés par « Libérer de l'espace ». Fonctions pures, testées. */
object FreeSpace {

    /**
     * Cochés par défaut (sous-chaîne du RELATIVE_PATH, sans casse) : dossiers dont la copie locale peut partir
     * sans que rien ne la recrée.
     * - Téléchargements, Snapchat (« enregistrer dans la pellicule »), appareil photo, captures : simples fichiers.
     * - WhatsApp / Messenger / Instagram : le fichier n'est qu'une copie enregistrée, l'appli ne le retélécharge
     *   pas seule (WhatsApp affiche « média indisponible », re-téléchargeable à la main tant qu'il est sur ses
     *   serveurs) : pas de boucle.
     * Tout autre dossier part décoché, dont ceux des applis de synchronisation (Drive, OneDrive, Dropbox,
     * Syncthing…) qui, elles, redescendraient le fichier supprimé.
     */
    private val DEFAULTS = listOf("download", "snapchat", "dcim/camera", "screenshot", "whatsapp", "messenger", "instagram")

    fun isDefault(relativePath: String): Boolean {
        val p = relativePath.lowercase()
        return DEFAULTS.any { it in p }
    }

    /**
     * Dossiers cochés à l'ouverture : le dernier choix pour les dossiers déjà proposés ([seen]),
     * le choix par défaut pour les nouveaux.
     */
    fun initial(folders: Iterable<String>, chosen: Set<String>, seen: Set<String>): Set<String> =
        folders.filter { if (it in seen) it in chosen else isDefault(it) }.toSet()

    private const val DAY_MS = 24L * 3600 * 1000

    /**
     * Photo « récente » : prise OU arrivée sur le téléphone depuis moins de [days] jours
     * (une image WhatsApp reçue hier peut avoir été prise il y a un an : elle compte comme récente).
     */
    fun isRecent(l: LocalItem, now: Long, days: Int): Boolean =
        days > 0 && maxOf(l.dateTaken, l.dateAdded) >= now - days * DAY_MS

    /** Mémorise le choix fait sur [shown] sans oublier celui des dossiers absents cette fois-ci. */
    fun remember(shown: Iterable<String>, selected: Set<String>, chosen: Set<String>, seen: Set<String>): Pair<Set<String>, Set<String>> =
        (chosen - shown.toSet() + selected) to (seen + shown)
}
