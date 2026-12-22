package eu.chauvire.nasphotos.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

/**
 * Index d'un dossier du NAS. [collection] = 0 : dossier de sauvegarde Synology Drive (comparé au téléphone),
 * sinon id d'une [Collection] supplémentaire. Un même fichier peut figurer dans plusieurs collections.
 */
@Entity(tableName = "nas_file", primaryKeys = ["collection", "path"], indices = [Index("collection", "parent")])
data class NasFile(
    val collection: Long,
    val path: String,
    val parent: String,
    val name: String,
    val size: Long,
    val mtime: Long, // secondes
)

/** Dossier déjà indexé + sa date de modification : s'il n'a pas bougé, inutile de relister son contenu. */
@Entity(tableName = "nas_folder", primaryKeys = ["collection", "path"], indices = [Index("collection", "parent")])
data class NasFolder(
    val collection: Long,
    val path: String,
    val parent: String,
    val mtime: Long,
)

/** Dossier du NAS ajouté par l'utilisateur pour le parcourir comme un album (sous-dossiers inclus). */
@Entity(tableName = "collection")
data class Collection(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val path: String,
)

/**
 * Ce que le téléphone savait d'une photo avant sa suppression locale : date de prise de vue, dossier d'origine,
 * dimensions. Permet de la ranger au bon endroit dans la galerie puis de la restaurer à l'identique.
 */
@Entity(tableName = "local_meta")
data class LocalMeta(
    @PrimaryKey val nasPath: String,
    val dateTaken: Long, // ms
    val relativePath: String,
    val mime: String,
    val width: Int,
    val height: Int,
    val durationMs: Long,
)

const val BACKUP_COLLECTION = 0L

/** Photo du téléphone à envoyer vers le NAS (envoi manuel ou sauvegarde automatique). */
@Entity(tableName = "upload_task")
data class UploadTask(
    @PrimaryKey val localId: Long,
    val uri: String,
    val name: String,
    val size: Long,
    val dateTaken: Long,
    val relativePath: String,
    val mime: String,
    val state: Int,        // TASK_PENDING / TASK_RUNNING / TASK_FAILED (supprimée une fois envoyée)
    val error: String?,
    val attempts: Int,
    val auto: Boolean,
    val queuedAt: Long,
)

const val TASK_PENDING = 0
const val TASK_RUNNING = 1
const val TASK_FAILED = 2

@Dao
interface NasDao {
    @Query("SELECT * FROM nas_file WHERE collection = :collection")
    fun observeFiles(collection: Long): Flow<List<NasFile>>

    @Query("SELECT * FROM nas_folder WHERE collection = :collection")
    suspend fun folders(collection: Long): List<NasFolder>

    @Query("SELECT * FROM nas_file WHERE collection = :collection AND parent = :parent")
    suspend fun filesIn(collection: Long, parent: String): List<NasFile>

    @Query("SELECT COUNT(*) FROM nas_file WHERE collection = :collection")
    suspend fun fileCount(collection: Long): Int

    /** Remplace le contenu direct d'un dossier par ce que File Station vient de renvoyer. */
    @Transaction
    suspend fun replaceFolder(folder: NasFolder, files: List<NasFile>, subfolders: List<NasFolder>) {
        val c = folder.collection
        deleteFilesIn(c, folder.path)
        insertFiles(files)
        // sous-dossiers disparus : on purge leur arborescence
        val keep = subfolders.map { it.path }.toSet()
        childFolders(c, folder.path).filter { it.path !in keep }.forEach { deleteTree(c, it.path) }
        // les sous-dossiers déjà connus gardent leur mtime en base (comparée lors de leur propre visite)
        insertFoldersIgnore(subfolders.map { it.copy(mtime = -1) })
        upsertFolder(folder)
    }

    @Transaction
    suspend fun deleteTree(collection: Long, path: String) {
        // substr plutôt que LIKE : « _ » et « % » sont fréquents dans les noms de dossiers
        deleteFilesUnder(collection, path, "$path/")
        deleteFoldersUnder(collection, path, "$path/")
    }

    @Query("SELECT * FROM nas_folder WHERE collection = :collection AND parent = :parent")
    suspend fun childFolders(collection: Long, parent: String): List<NasFolder>

    @Query("DELETE FROM nas_file WHERE collection = :collection AND parent = :parent")
    suspend fun deleteFilesIn(collection: Long, parent: String)

    @Query("DELETE FROM nas_file WHERE collection = :collection AND (parent = :path OR substr(parent, 1, length(:prefix)) = :prefix)")
    suspend fun deleteFilesUnder(collection: Long, path: String, prefix: String)

    @Query("DELETE FROM nas_folder WHERE collection = :collection AND (path = :path OR substr(path, 1, length(:prefix)) = :prefix)")
    suspend fun deleteFoldersUnder(collection: Long, path: String, prefix: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFiles(files: List<NasFile>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertFoldersIgnore(folders: List<NasFolder>)

    @Upsert
    suspend fun upsertFolder(folder: NasFolder)

    @Transaction
    suspend fun clearCollection(collection: Long) {
        clearFiles(collection); clearFolders(collection)
    }

    @Query("DELETE FROM nas_file WHERE collection = :collection")
    suspend fun clearFiles(collection: Long)

    @Query("DELETE FROM nas_folder WHERE collection = :collection")
    suspend fun clearFolders(collection: Long)

    // --- collections supplémentaires ---

    @Query("SELECT * FROM collection ORDER BY name COLLATE NOCASE")
    fun observeCollections(): Flow<List<Collection>>

    @Query("SELECT * FROM collection ORDER BY name COLLATE NOCASE")
    suspend fun collectionList(): List<Collection>

    @Query("SELECT * FROM nas_file WHERE collection = :collection AND path = :path")
    suspend fun file(collection: Long, path: String): NasFile?

    /** Recherche par nom (sélecteur de fichiers Android). */
    @Query("SELECT * FROM nas_file WHERE collection = :collection AND name LIKE :pattern ORDER BY mtime DESC LIMIT 200")
    suspend fun searchFiles(collection: Long, pattern: String): List<NasFile>

    @Query("SELECT * FROM collection WHERE id = :id")
    suspend fun collection(id: Long): Collection?

    @Insert
    suspend fun insertCollection(c: Collection): Long

    @Delete
    suspend fun deleteCollection(c: Collection)

    // --- file d'envoi vers le NAS ---

    @Query("SELECT * FROM upload_task ORDER BY queuedAt, localId")
    fun observeTasks(): Flow<List<UploadTask>>

    /** Prochaine tâche en attente (une tâche « en cours » orpheline est reprise). 2 = TASK_FAILED */
    @Query("SELECT * FROM upload_task WHERE state != 2 ORDER BY queuedAt, localId LIMIT 1")
    suspend fun nextPending(): UploadTask?

    @Query("SELECT COUNT(*) FROM upload_task WHERE state != 2")
    suspend fun pendingCount(): Int

    /** Échecs à retenter (3 tentatives au plus, une par passage). */
    @Query("SELECT localId FROM upload_task WHERE state = 2 AND attempts < 3 ORDER BY queuedAt, localId")
    suspend fun retryableFailedIds(): List<Long>

    @Query("SELECT * FROM upload_task WHERE localId = :localId")
    suspend fun task(localId: Long): UploadTask?

    /** « Tout annuler » : vide la file (en attente, en cours et échecs). */
    @Query("DELETE FROM upload_task")
    suspend fun clearTasks()

    /** N'écrase pas une tâche déjà connue (sa progression et ses échecs sont gardés). */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertTasks(tasks: List<UploadTask>)

    @Upsert
    suspend fun upsertTask(task: UploadTask)

    @Query("DELETE FROM upload_task WHERE localId = :localId")
    suspend fun deleteTask(localId: Long)

    /** Échecs remis en file (bouton « Réessayer »). */
    @Query("UPDATE upload_task SET state = 0, attempts = 0, error = NULL WHERE state = 2")
    suspend fun retryFailed()

    @Query("DELETE FROM upload_task WHERE state = 2")
    suspend fun clearFailed()

    // --- métadonnées locales ---

    @Query("SELECT * FROM local_meta")
    fun observeMetas(): Flow<List<LocalMeta>>

    @Query("SELECT * FROM local_meta WHERE nasPath = :path")
    suspend fun meta(path: String): LocalMeta?

    @Upsert
    suspend fun upsertMetas(metas: List<LocalMeta>)
}

@Database(
    entities = [NasFile::class, NasFolder::class, Collection::class, LocalMeta::class, UploadTask::class, VisionRow::class],
    version = 4,
    exportSchema = true,
)
abstract class AppDb : RoomDatabase() {
    abstract fun dao(): NasDao
    abstract fun visionDao(): VisionDao

    companion object {
        /** v1 → v2 : index par collection. L'index du NAS n'est qu'un cache (reconstruit au prochain scan) ;
         *  les métadonnées locales, elles, sont conservées. */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS nas_file")
                db.execSQL("DROP TABLE IF EXISTS nas_folder")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `nas_file` (`collection` INTEGER NOT NULL, `path` TEXT NOT NULL, " +
                        "`parent` TEXT NOT NULL, `name` TEXT NOT NULL, `size` INTEGER NOT NULL, `mtime` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`collection`, `path`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_nas_file_collection_parent` ON `nas_file` (`collection`, `parent`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `nas_folder` (`collection` INTEGER NOT NULL, `path` TEXT NOT NULL, " +
                        "`parent` TEXT NOT NULL, `mtime` INTEGER NOT NULL, PRIMARY KEY(`collection`, `path`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_nas_folder_collection_parent` ON `nas_folder` (`collection`, `parent`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `collection` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, `path` TEXT NOT NULL)"
                )
            }
        }

        /** v2 → v3 : file d'envoi vers le NAS. */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `upload_task` (`localId` INTEGER NOT NULL, `uri` TEXT NOT NULL, " +
                        "`name` TEXT NOT NULL, `size` INTEGER NOT NULL, `dateTaken` INTEGER NOT NULL, " +
                        "`relativePath` TEXT NOT NULL, `mime` TEXT NOT NULL, `state` INTEGER NOT NULL, `error` TEXT, " +
                        "`attempts` INTEGER NOT NULL, `auto` INTEGER NOT NULL, `queuedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`localId`))"
                )
            }
        }

        /** v3 → v4 : descriptions des photos par l'IA. */
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `vision` (`key` TEXT NOT NULL, `state` INTEGER NOT NULL, " +
                        "`description` TEXT NOT NULL, `categorie` TEXT NOT NULL, `tags` TEXT NOT NULL, `texte` TEXT NOT NULL, " +
                        "`error` TEXT, `name` TEXT NOT NULL, `localUri` TEXT, `nasPath` TEXT, `force` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`key`))"
                )
            }
        }

        fun create(context: Context) = Room.databaseBuilder(context, AppDb::class.java, "photosnas.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
            .build()
    }
}
