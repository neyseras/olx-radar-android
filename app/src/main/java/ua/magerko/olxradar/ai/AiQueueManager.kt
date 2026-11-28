package ua.magerko.olxradar.ai

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ua.magerko.olxradar.data.local.AppDatabase
import ua.magerko.olxradar.data.model.Finding
import ua.magerko.olxradar.data.model.Listing
import ua.magerko.olxradar.data.model.Watch
import ua.magerko.olxradar.data.prefs.AppPreferences
import ua.magerko.olxradar.service.NotificationHelper
import ua.magerko.olxradar.service.TelegramNotifier
import ua.magerko.olxradar.util.AppLog

/**
 * Менеджер очереди отложенных ИИ-запросов.
 * Сюда попадают лоты при таймауте (> 30 сек) И при ошибках ИИ API (402, 429, 5xx, сеть),
 * чтобы находки не попадали в «Подходящие» без проверки нейросетью.
 */
object AiQueueManager {

    private const val TAG = "AiQueueManager"
    private const val MAX_AUTO_RETRIES = 3
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var appContext: Context? = null
    private var engine: AiFilterEngine? = null
    private var database: AppDatabase? = null
    private var notificationHelper: NotificationHelper? = null
    private var prefs: SharedPreferences? = null

    @Volatile
    var isPausedForBillingOrAuth: Boolean = false
        private set

    data class QueuedTask(
        val listing: Listing,
        val watch: Watch,
        val enqueuedAtMs: Long = System.currentTimeMillis(),
        val attempt: Int = 0
    )

    private val tasksChannel = Channel<QueuedTask>(Channel.UNLIMITED)
    private val activeJobMutex = Mutex()
    private var isWorkerRunning = false

    private val cancelledListingIds = java.util.Collections.synchronizedSet(mutableSetOf<Long>())
    private val enqueuedListingIds = java.util.Collections.synchronizedSet(mutableSetOf<Long>())

    fun cancel(listingId: Long) {
        if (enqueuedListingIds.remove(listingId)) {
            cancelledListingIds.add(listingId)
        }
        AiRuntime.dequeue(listingId)
    }

    fun cancelAndDelete(listingId: Long) {
        cancel(listingId)
        scope.launch(Dispatchers.IO) {
            database?.findingDao()?.deleteFindingByListingId(listingId)
        }
    }

    fun cancelAll() {
        cancelledListingIds.clear()
        enqueuedListingIds.clear()
        AiRuntime.clearQueue()
    }

    fun init(
        engine: AiFilterEngine,
        database: AppDatabase,
        notificationHelper: NotificationHelper,
        prefs: SharedPreferences? = null,
        context: Context? = null
    ) {
        this.engine = engine
        this.database = database
        this.notificationHelper = notificationHelper
        this.prefs = prefs
        if (context != null) {
            this.appContext = context.applicationContext
        }
        ensureWorkerStarted()
        scope.launch {
            restorePendingFromDb()
        }
    }

    fun enqueue(listing: Listing, watch: Watch, attempt: Int = 0) {
        if (!enqueuedListingIds.add(listing.id)) {
            return
        }
        cancelledListingIds.remove(listing.id)
        val task = QueuedTask(listing, watch, attempt = attempt)
        tasksChannel.trySend(task)
        ensureWorkerStarted()
    }

    /**
     * Вызывается после изменения настроек/ключей ИИ или вручную пользователем:
     * снимает паузу по 402/401 и заново запускает обработку всех отложенных находок из БД.
     */
    fun resumeFromConfigChange() {
        isPausedForBillingOrAuth = false
        GroqVisionClient.resetCooldowns()
        scope.launch {
            restorePendingFromDb()
        }
    }

    suspend fun restorePendingFromDb() {
        val db = database ?: return
        if (isPausedForBillingOrAuth) return
        try {
            val queued = db.findingDao().getQueuedFindings()
            if (queued.isEmpty()) return
            val watchesById = db.watchDao().getAllWatches().associateBy { it.id }
            var added = 0
            for (f in queued) {
                if (enqueuedListingIds.contains(f.listingId)) continue
                val watch = watchesById[f.watchId] ?: continue
                val listing = findingToListing(f)
                AiRuntime.markQueued(
                    listingId = listing.id,
                    title = listing.title,
                    url = listing.url,
                    photoUrl = listing.photoUrl ?: listing.photoUrls.firstOrNull(),
                    price = listing.price,
                    currency = listing.currency ?: "грн",
                    radarTitle = watch.title,
                    photosTotal = listing.photoUrls.size,
                    reasons = f.aiRejectReason ?: "В очереди на повторный ИИ-анализ"
                )
                enqueue(listing, watch, attempt = 0)
                added++
            }
            if (added > 0) {
                AppLog.i(TAG, "Восстановлено $added лотов в очередь ИИ-потока из БД")
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "Не удалось загрузить очередь из БД: ${e.message}")
        }
    }

    private fun findingToListing(f: Finding): Listing = Listing(
        id = f.listingId,
        url = f.url,
        title = f.title,
        description = f.description,
        price = f.price,
        currency = f.currency,
        cityName = f.cityName,
        cityId = null,
        categoryId = null,
        isBusiness = false,
        state = null,
        photoUrl = f.photoUrl,
        photoUrls = f.parsedPhotoUrls(),
        createdAt = f.createdAt,
        pushedAt = null,
        refreshedAt = null,
        isDelivery = f.isDelivery,
        sellerName = f.sellerName
    )

    private fun ensureWorkerStarted() {
        scope.launch {
            activeJobMutex.withLock {
                if (isWorkerRunning) return@withLock
                isWorkerRunning = true
                launchQueueWorker()
            }
        }
    }

    private fun launchQueueWorker() = scope.launch {
        AppLog.i(TAG, "Воркер очереди ИИ-потока запущен")
        try {
            for (task in tasksChannel) {
                processQueuedTask(task)
                delay(3000L)
            }
        } catch (_: CancellationException) {
            AppLog.i(TAG, "Воркер очереди ИИ-потока остановлен")
        } catch (e: Exception) {
            AppLog.e(TAG, "Ошибка в воркере очереди ИИ-потока", e)
        } finally {
            activeJobMutex.withLock {
                isWorkerRunning = false
            }
        }
    }

    private fun isBillingOrAuthError(msg: String?): Boolean {
        if (msg.isNullOrBlank()) return false
        return msg.contains("HTTP 402") ||
            msg.contains("HTTP 401") ||
            msg.contains("HTTP 403") ||
            msg.contains("Payment Required", ignoreCase = true) ||
            msg.contains("insufficient", ignoreCase = true)
    }

    private suspend fun processQueuedTask(task: QueuedTask) {
        val eng = engine
        val db = database
        if (eng == null || db == null) {
            enqueuedListingIds.remove(task.listing.id)
            AppLog.w(TAG, "AiQueueManager не инициализирован для обработки ${task.listing.id}")
            return
        }

        val listing = task.listing
        val watch = task.watch

        if (cancelledListingIds.remove(listing.id)) {
            enqueuedListingIds.remove(listing.id)
            AppLog.i(TAG, "Очередь ИИ: лот '${listing.title.take(50)}' [ID: ${listing.id}] отменён пользователем, пропуск")
            AiRuntime.dequeue(listing.id)
            return
        }

        val existing = db.findingDao().getFindingByListingId(listing.id)
        if (existing == null || (existing.aiStatus != AiStatus.QUEUED && existing.aiStatus != null)) {
            enqueuedListingIds.remove(listing.id)
            AiRuntime.dequeue(listing.id)
            return
        }

        // Если очередь уже на паузе из-за 402/401 — оставляем лот в очереди в БД и UI без лишних запросов к API
        if (isPausedForBillingOrAuth) {
            enqueuedListingIds.remove(listing.id)
            AiRuntime.markQueued(
                listingId = listing.id,
                title = listing.title,
                url = listing.url,
                photoUrl = listing.photoUrl ?: listing.photoUrls.firstOrNull(),
                price = listing.price,
                currency = listing.currency ?: "грн",
                radarTitle = watch.title,
                photosTotal = listing.photoUrls.size,
                reasons = existing.aiRejectReason ?: "Ожидание настройки/пополнения ИИ-провайдера"
            )
            return
        }

        AppLog.i(TAG, "Очередь ИИ: обработка '${listing.title.take(50)}' (попытка ${task.attempt + 1})")
        AiRuntime.dequeue(listing.id)

        val eval = eng.evaluateListingDirect(listing, watch)

        if (cancelledListingIds.remove(listing.id)) {
            enqueuedListingIds.remove(listing.id)
            AppLog.i(TAG, "Очередь ИИ: лот '${listing.title.take(50)}' отменён во время анализа, результат отброшен")
            return
        }

        try {
            val freshExisting = db.findingDao().getFindingByListingId(listing.id)
            if (freshExisting == null) {
                enqueuedListingIds.remove(listing.id)
                return
            }

            if (eval.status == AiStatus.QUEUED) {
                // Ошибка API/сети повторилась — ни в коем случае не пускаем в «Подходящие», оставляем в QUEUED!
                val errText = eval.errorMessage ?: "Ошибка ИИ"
                db.findingDao().updateFinding(
                    freshExisting.copy(
                        aiStatus = AiStatus.QUEUED,
                        aiRejectReason = errText
                    )
                )
                AiRuntime.markQueued(
                    listingId = listing.id,
                    title = listing.title,
                    url = listing.url,
                    photoUrl = listing.photoUrl ?: listing.photoUrls.firstOrNull(),
                    price = listing.price,
                    currency = listing.currency ?: "грн",
                    radarTitle = watch.title,
                    photosTotal = listing.photoUrls.size,
                    reasons = "В очереди ($errText)"
                )
                enqueuedListingIds.remove(listing.id)

                if (isBillingOrAuthError(errText)) {
                    isPausedForBillingOrAuth = true
                    AppLog.w(TAG, "Очередь ИИ поставлена на паузу: $errText (пополните баланс / смените ключ)")
                } else if (task.attempt + 1 < MAX_AUTO_RETRIES) {
                    val waitMs = if (errText.contains("429")) 30_000L else 12_000L
                    scope.launch {
                        delay(waitMs)
                        if (!isPausedForBillingOrAuth && !cancelledListingIds.contains(listing.id)) {
                            enqueue(listing, watch, attempt = task.attempt + 1)
                        }
                    }
                }
                return
            }

            val updated = freshExisting.copy(
                aiScore = eval.result?.confidence,
                aiStatus = eval.status,
                aiProduct = eval.result?.detectedProduct,
                aiModel = eval.result?.detectedModel,
                aiPhotoMatch = eval.result?.photoMatchesTitle,
                aiReasons = eval.result?.reasons?.joinToString("\n• ", prefix = "• "),
                aiRejectReason = eval.result?.rejectReason,
                aiDetailsJson = eval.result?.toJsonString()
            )
            db.findingDao().updateFinding(updated)

            val ctx = appContext
            val appSnap = AppPreferences.state.value
            val inQuietHours = prefs?.let {
                ua.magerko.olxradar.service.MonitorService.isQuietHoursStatic(it)
            } ?: false
            val isSnoozed = watch.snoozedUntil != null && System.currentTimeMillis() < watch.snoozedUntil
            val shouldNotify = if (eval.status == AiStatus.REJECTED) {
                false
            } else if (freshExisting.reason == "price_drop" && !appSnap.notifPriceDrops) {
                false
            } else {
                eval.status == AiStatus.MATCH || eval.status == AiStatus.NEEDS_REVIEW || eval.status == AiStatus.SKIPPED
            }

            if (shouldNotify && !inQuietHours && !isSnoozed) {
                notificationHelper?.sendAlertNotificationAsync(updated, scope)
                if (ctx != null) {
                    TelegramNotifier.sendFindingAsync(ctx, updated, watch.title, scope)
                }
            }
            enqueuedListingIds.remove(listing.id)
            AppLog.i(TAG, "Очередь ИИ: лот '${listing.title.take(50)}' обработан со статусом ${eval.status}")
        } catch (e: Exception) {
            enqueuedListingIds.remove(listing.id)
            AppLog.e(TAG, "Ошибка обновления находки из очереди", e)
        }
    }
}
