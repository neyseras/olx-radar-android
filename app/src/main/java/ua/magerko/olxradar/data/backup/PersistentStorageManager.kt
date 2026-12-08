package ua.magerko.olxradar.data.backup

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ua.magerko.olxradar.data.local.AppDatabase
import ua.magerko.olxradar.data.model.Finding
import ua.magerko.olxradar.data.model.MAX_RADARS
import ua.magerko.olxradar.data.model.Watch
import ua.magerko.olxradar.data.prefs.AppPreferences
import ua.magerko.olxradar.util.AppLog
import java.io.File

/**
 * Управляет сохранением файлов в общую пользовательскую папку (Documents/OLXRadar и/или выбранную SAF-папку),
 * чтобы радары, настройки, избранные находки и логи НЕ удалялись системой при удалении приложения.
 */
object PersistentStorageManager {

    private const val TAG = "PersistentStorage"
    const val PUBLIC_SUBFOLDER = "OLXRadar"
    const val PUBLIC_DISPLAY_PATH = "Documents/OLXRadar"

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val debounceLock = Any()
    @Volatile
    private var debounceJob: Job? = null

    /** Не чаще одного автобэкапа в 10 минут: иначе при активном сканировании
     *  полный JSON (300 находок + запись в Documents через MediaStore) строится
     *  после каждого всплеска новых лотов и душит IO/интерфейс. */
    private const val MIN_AUTO_BACKUP_INTERVAL_MS = 10 * 60_000L

    @Volatile
    private var lastAutoBackupStartedAtMs: Long = 0L

    data class BackupWriteResult(
        val success: Boolean,
        val locationDescription: String,
        val bytesWritten: Int = 0,
        val error: String? = null
    )

    data class RestoreResult(
        val watchesImported: Int,
        val watchesSkipped: Int,
        val findingsImported: Int,
        val settingsApplied: Boolean,
        val blockedSellersImported: Int = 0,
        val priceHistoryImported: Int = 0
    )

    fun isSafTreeAccessible(context: Context, uriStr: String?): Boolean {
        if (uriStr.isNullOrBlank()) return false
        return try {
            val target = Uri.parse(uriStr)
            context.applicationContext.contentResolver.persistedUriPermissions.any {
                it.uri == target && it.isReadPermission && it.isWritePermission
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Запускает отложенное (debounce 1.5с) фоновое авто-сохранение полного бэкапа,
     * если включена опция «Сохранять файлы после удаления».
     */
    fun scheduleAutoBackup(context: Context) {
        val appContext = context.applicationContext
        AppPreferences.init(appContext)
        if (!AppPreferences.state.value.autoBackupToPublicStorage) return

        synchronized(debounceLock) {
            val now = System.currentTimeMillis()
            if (now - lastAutoBackupStartedAtMs < MIN_AUTO_BACKUP_INTERVAL_MS) return
            lastAutoBackupStartedAtMs = now
            debounceJob?.cancel()
            debounceJob = ioScope.launch {
                delay(1500L)
                performFullBackupNow(appContext)
            }
        }
    }

    /**
     * Записывает полный бэкап (радары + настройки + избранные/находки + черный список)
     * ровно в ОДИН файл с датой и временем (сек + мс) в общую папку Documents/OLXRadar:
     * olx_radar_backup_YYYY-MM-DD_HH-mm-ss_SSS.json
     */
    suspend fun performFullBackupNow(context: Context): BackupWriteResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        AppPreferences.init(appContext)
        val snap = AppPreferences.state.value

        try {
            val now = System.currentTimeMillis()
            lastAutoBackupStartedAtMs = now
            val fileName = RadarBackup.generateBackupFileName("json", now)

            val db = AppDatabase.getInstance(appContext)
            val watches = db.watchDao().getAllWatches()
            val findings = if (snap.backupIncludeFindings) {
                db.findingDao().getFindingsForBackup(limit = 300)
            } else {
                emptyList()
            }
            val blockedSellers = db.sellerBlacklistDao().getAll()
            val priceHistory = db.priceHistoryDao().getRecent(500)

            val fullJson = RadarBackup.toFullBackupJson(
                context = appContext,
                watches = watches,
                findings = findings,
                blockedSellers = blockedSellers,
                priceHistory = priceHistory,
                includeFindings = snap.backupIncludeFindings,
                includeApiKeys = snap.backupIncludeApiKeys,
                exportedAt = now
            )

            // 1. Внутренняя актуальная копия на случай hasFragileUserData=true
            runCatching {
                File(appContext.filesDir, "olx_radar_backup_latest.json").writeText(fullJson, Charsets.UTF_8)
            }

            // 2. Пишем ровно ОДИН файл в публичную папку Documents/OLXRadar
            val pubResult = writeToPublicDocuments(
                context = appContext,
                fileName = fileName,
                mimeType = "application/json",
                content = fullJson
            )

            // 3. Удаляем старые бэкапы, оставляя только 5 самых свежих
            cleanupOldBackups(appContext, maxToKeep = 5)

            if (pubResult.isSuccess) {
                val desc = "$PUBLIC_DISPLAY_PATH/$fileName"
                AppPreferences.recordBackupResult(appContext, now, "Сохранено: $fileName")
                BackupWriteResult(
                    success = true,
                    locationDescription = desc,
                    bytesWritten = fullJson.toByteArray(Charsets.UTF_8).size
                )
            } else {
                val errText = pubResult.exceptionOrNull()?.message ?: "Нет доступа к общему хранилищу"
                AppPreferences.recordBackupResult(appContext, now, "Ошибка: $errText")
                BackupWriteResult(
                    success = false,
                    locationDescription = PUBLIC_DISPLAY_PATH,
                    error = errText
                )
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "Ошибка бэкапа", e)
            BackupWriteResult(
                success = false,
                locationDescription = PUBLIC_DISPLAY_PATH,
                error = e.message ?: e.javaClass.simpleName
            )
        }
    }

    /**
     * Экспортирует текстовый файл (логи отладки, мысли ИИ, отчёт о сбое) в Documents/OLXRadar.
     */
    suspend fun exportDiagnosticFile(context: Context, fileName: String, content: String): Result<String> =
        withContext(Dispatchers.IO) {
            val res = writeToPublicDocuments(context.applicationContext, fileName, "text/plain", content)
            val safTreeStr = AppPreferences.state.value.safBackupTreeUri
            if (!safTreeStr.isNullOrBlank()) {
                runCatching {
                    writeToSafTree(context.applicationContext, Uri.parse(safTreeStr), fileName, "text/plain", content)
                }
            }
            res.map { "$PUBLIC_DISPLAY_PATH/$fileName" }
        }

    private fun watchSignature(w: Watch): String {
        return listOf(
            w.query.lowercase().trim(),
            w.priceFrom?.toString() ?: "",
            w.priceTo?.toString() ?: "",
            w.priceCurrency.uppercase().trim(),
            w.cityName?.lowercase()?.trim() ?: "",
            w.categoryId?.toString() ?: "",
            w.categoryPreset.lowercase().trim(),
            w.ownerType?.lowercase()?.trim() ?: "",
            w.state?.lowercase()?.trim() ?: "",
            w.conditionTarget.lowercase().trim(),
            w.stopWords.lowercase().trim(),
            w.mustWords.lowercase().trim()
        ).joinToString("|")
    }

    /**
     * Импортирует полный бэкап (радары, настройки, находки/избранное) из JSON-строки.
     */
    suspend fun restoreFromBackupJson(context: Context, json: String): RestoreResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val parsed = RadarBackup.parseFullBackup(json)
        val db = AppDatabase.getInstance(appContext)
        val watchDao = db.watchDao()
        val findingDao = db.findingDao()
        val seenItemDao = db.seenItemDao()

        val existingWatches = watchDao.getAllWatches()
        val knownWatches = existingWatches.associateBy { watchSignature(it) }.toMutableMap()

        val oldToNewWatchId = mutableMapOf<Long, Long>()
        var importedWatches = 0
        var skippedWatches = 0

        for (w in parsed.watches) {
            val sourceId = w.id
            val sig = watchSignature(w)
            val existing = knownWatches[sig]
            if (existing != null) {
                if (sourceId > 0L) oldToNewWatchId[sourceId] = existing.id
                skippedWatches++
                continue
            }
            if (existingWatches.size + importedWatches >= MAX_RADARS) {
                skippedWatches++
                continue
            }
            val insertedWatch = w.copy(
                id = 0L,
                createdAt = System.currentTimeMillis(),
                initialized = false,
                lastSuccessAt = null,
                lastError = null,
                lastHttpCode = null
            )
            val newId = watchDao.insertWatch(insertedWatch)
            if (sourceId > 0L) oldToNewWatchId[sourceId] = newId
            knownWatches[sig] = insertedWatch.copy(id = newId)
            importedWatches++
        }

        var importedFindings = 0
        if (parsed.findings.isNotEmpty()) {
            val fallbackWatchId = watchDao.getAllWatches().firstOrNull()?.id ?: 0L
            val seenBatchByWatch = mutableMapOf<Long, MutableList<ua.magerko.olxradar.data.model.SeenItem>>()
            for (f in parsed.findings) {
                val mappedWatchId = oldToNewWatchId[f.watchId] ?: fallbackWatchId
                if (mappedWatchId <= 0L) continue
                val existingFinding = findingDao.getFindingByWatchAndListing(mappedWatchId, f.listingId)
                if (existingFinding == null) {
                    findingDao.insertFinding(f.copy(id = 0L, watchId = mappedWatchId))
                    importedFindings++
                }
                seenBatchByWatch.getOrPut(mappedWatchId) { mutableListOf() }.add(
                    ua.magerko.olxradar.data.model.SeenItem(
                        watchId = mappedWatchId,
                        listingId = f.listingId,
                        lastPushedAt = null,
                        lastPrice = f.price,
                        lastCurrency = f.currency,
                        addedAt = f.foundAt
                    )
                )
            }
            // Засеваем seen_items для восстановленных находок, чтобы избежать дублирования
            for ((wId, seenItems) in seenBatchByWatch) {
                seenItemDao.markSeenBatchAndPrune(wId, seenItems)
            }
        }

        var settingsApplied = false
        if (parsed.settingsJson != null) {
            RadarBackup.applySettingsFromJson(appContext, parsed.settingsJson)
            settingsApplied = true
        }

        var importedSellers = 0
        if (parsed.blockedSellers.isNotEmpty()) {
            val sellerDao = db.sellerBlacklistDao()
            for (s in parsed.blockedSellers) {
                sellerDao.upsert(s)
                importedSellers++
            }
        }

        var importedPriceHistory = 0
        if (parsed.priceHistory.isNotEmpty()) {
            val priceHistoryDao = db.priceHistoryDao()
            val fallbackWatchId = watchDao.getAllWatches().firstOrNull()?.id ?: 0L
            for (ph in parsed.priceHistory) {
                val mappedWatchId = oldToNewWatchId[ph.watchId] ?: fallbackWatchId
                priceHistoryDao.insert(ph.copy(id = 0L, watchId = mappedWatchId))
                importedPriceHistory++
            }
        }

        RestoreResult(
            watchesImported = importedWatches,
            watchesSkipped = skippedWatches,
            findingsImported = importedFindings,
            settingsApplied = settingsApplied,
            blockedSellersImported = importedSellers,
            priceHistoryImported = importedPriceHistory
        )
    }

    /**
     * Очищает старые авто-бэкапы в папке Documents/OLXRadar, оставляя только maxToKeep самых свежих.
     * Также удаляет старые файлы дубликатов (olx-radar-list*, olx_radar_autobackup*).
     */
    fun cleanupOldBackups(context: Context, maxToKeep: Int = 5) {
        // 1. Android < 10 или прямой файловый доступ
        runCatching {
            val pubDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), PUBLIC_SUBFOLDER)
            if (pubDir.exists()) {
                val files = pubDir.listFiles { f ->
                    f.name.startsWith("olx_radar_backup_") || f.name.startsWith("olx_radar_autobackup") || f.name.startsWith("olx-radar-list")
                }?.sortedByDescending { it.lastModified() } ?: emptyList()

                var count = 0
                for (file in files) {
                    if (file.name.startsWith("olx-radar-list") || file.name.startsWith("olx_radar_autobackup")) {
                        runCatching { file.delete() }
                    } else {
                        count++
                        if (count > maxToKeep) {
                            runCatching { file.delete() }
                        }
                    }
                }
            }
        }

        // 2. Android 10+ (MediaStore)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val relPath = "${Environment.DIRECTORY_DOCUMENTS}/$PUBLIC_SUBFOLDER/"
                val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
                val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND (${MediaStore.MediaColumns.DISPLAY_NAME} LIKE 'olx_radar_%' OR ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE 'olx-radar-%')"
                val args = arrayOf(relPath)
                val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC, ${MediaStore.MediaColumns._ID} DESC"

                val idsToDelete = mutableListOf<Long>()
                context.contentResolver.query(collection, projection, selection, args, sortOrder)?.use { cursor ->
                    var count = 0
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(1) ?: ""
                        if (name.startsWith("olx-radar-list") || name.startsWith("olx_radar_autobackup")) {
                            idsToDelete.add(cursor.getLong(0))
                        } else {
                            count++
                            if (count > maxToKeep) {
                                idsToDelete.add(cursor.getLong(0))
                            }
                        }
                    }
                }
                for (id in idsToDelete) {
                    runCatching {
                        context.contentResolver.delete(ContentUris.withAppendedId(collection, id), null, null)
                    }
                }
            }
        }
    }

    private fun readLatestFromMediaStoreDocuments(context: Context): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relPath = "${Environment.DIRECTORY_DOCUMENTS}/$PUBLIC_SUBFOLDER/"
        val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND (${MediaStore.MediaColumns.DISPLAY_NAME} LIKE 'olx_radar_%' OR ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE 'olx-radar-%')"
        val args = arrayOf(relPath)
        val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC, ${MediaStore.MediaColumns._ID} DESC"
        return try {
            context.contentResolver.query(collection, projection, selection, args, sortOrder)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val uri = ContentUris.withAppendedId(collection, id)
                    val content = runCatching {
                        context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
                    }.getOrNull()
                    if (!content.isNullOrBlank() && content.length > 10) {
                        return content
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Ищет доступный бэкап, оставшийся после предыдущей установки приложения.
     * Берёт самый свежий файл по дате создания/изменения.
     */
    suspend fun discoverSurvivingBackupJson(context: Context): String? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext

        // 1. Внутренний актуальный файл
        val internalLatest = File(appContext.filesDir, "olx_radar_backup_latest.json")
        if (internalLatest.exists() && internalLatest.length() > 10) {
            runCatching { return@withContext internalLatest.readText(Charsets.UTF_8) }
        }

        // 2. В публичной папке Documents/OLXRadar
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val pubDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), PUBLIC_SUBFOLDER)
            if (pubDir.exists()) {
                val files = pubDir.listFiles { f ->
                    (f.name.startsWith("olx_radar") || f.name.startsWith("olx-radar")) && f.length() > 10
                }?.sortedByDescending { it.lastModified() }
                files?.firstOrNull()?.let {
                    runCatching { return@withContext it.readText(Charsets.UTF_8) }
                }
            }
        } else {
            readLatestFromMediaStoreDocuments(appContext)?.let {
                return@withContext it
            }
        }

        null
    }

    private fun writeToPublicDocuments(
        context: Context,
        fileName: String,
        mimeType: String,
        content: String
    ): Result<Uri?> {
        return try {
            val bytes = content.toByteArray(Charsets.UTF_8)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val relPath = "${Environment.DIRECTORY_DOCUMENTS}/$PUBLIC_SUBFOLDER/"

                // Ищем существующий файл, принадлежащий нашему приложению
                val existingUri = findOwnedMediaStoreUri(context, collection, relPath, fileName)
                if (existingUri != null) {
                    try {
                        resolver.openOutputStream(existingUri, "wt")?.use { os ->
                            os.write(bytes)
                            os.flush()
                        }
                        return Result.success(existingUri)
                    } catch (_: SecurityException) {
                        // Файл мог остаться от прошлой установки с другим UID — создаём чистую копию ниже
                    } catch (_: Exception) {
                    }
                }

                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }

                val uri = resolver.insert(collection, values)
                    ?: return Result.failure(IllegalStateException("MediaStore.insert вернул null"))

                try {
                    resolver.openOutputStream(uri, "wt")?.use { os ->
                        os.write(bytes)
                        os.flush()
                    } ?: error("Не удалось открыть OutputStream")
                } finally {
                    val publish = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    runCatching { resolver.update(uri, publish, null, null) }
                }
                Result.success(uri)
            } else {
                val docsRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                val targetDir = File(docsRoot, PUBLIC_SUBFOLDER)
                if (!targetDir.exists()) targetDir.mkdirs()
                val targetFile = File(targetDir, fileName)
                targetFile.writeBytes(bytes)
                Result.success(Uri.fromFile(targetFile))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun findOwnedMediaStoreUri(
        context: Context,
        collection: Uri,
        relPath: String,
        fileName: String
    ): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
        val args = arrayOf(relPath, fileName)
        return try {
            context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    ContentUris.withAppendedId(collection, id)
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readFromMediaStoreDocuments(context: Context, fileName: String): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relPath = "${Environment.DIRECTORY_DOCUMENTS}/$PUBLIC_SUBFOLDER/"
        val uri = findOwnedMediaStoreUri(context, collection, relPath, fileName) ?: return null
        return try {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (_: Exception) {
            null
        }
    }

    private fun writeToSafTree(
        context: Context,
        treeUri: Uri,
        fileName: String,
        mimeType: String,
        content: String
    ): Boolean {
        return try {
            val resolver = context.contentResolver
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            val existingDocUri = findChildInSafTree(context, treeUri, treeDocId, fileName)
            val targetDocUri = existingDocUri ?: DocumentsContract.createDocument(resolver, parentDocUri, mimeType, fileName)
            if (targetDocUri != null) {
                val bytes = content.toByteArray(Charsets.UTF_8)
                try {
                    resolver.openOutputStream(targetDocUri, "wt")?.use { os ->
                        os.write(bytes)
                        os.flush()
                    }
                } catch (_: Exception) {
                    resolver.openOutputStream(targetDocUri, "w")?.use { os ->
                        os.write(bytes)
                        os.flush()
                    }
                }
                true
            } else false
        } catch (e: Exception) {
            AppLog.w(TAG, "SAF write failed: ${e.message}")
            false
        }
    }

    private fun readFromSafTree(context: Context, treeUri: Uri, fileName: String): String? {
        return try {
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val docUri = findChildInSafTree(context, treeUri, treeDocId, fileName) ?: return null
            context.contentResolver.openInputStream(docUri)?.use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (_: Exception) {
            null
        }
    }

    private fun findChildInSafTree(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        displayName: String
    ): Uri? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
        )
        return try {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(0)
                    val name = cursor.getString(1)
                    if (name.equals(displayName, ignoreCase = true)) {
                        return@use DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }
}
