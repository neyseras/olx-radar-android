package ua.magerko.olxradar.ai

import android.util.Log
import ua.magerko.olxradar.data.local.AiCacheDao
import ua.magerko.olxradar.data.local.AiCacheEntry
import ua.magerko.olxradar.data.local.FindingDao
import ua.magerko.olxradar.data.model.Finding
import ua.magerko.olxradar.data.model.Listing
import ua.magerko.olxradar.data.model.Watch
import ua.magerko.olxradar.util.AppLog

data class AiEvaluation(
    val status: String,
    val shouldNotify: Boolean,
    val shouldSaveFinding: Boolean,
    val result: AiAnalysisResult?,
    val errorMessage: String? = null
)

class AiFilterEngine(
    private val aiPreferences: AiPreferences,
    private val groqClient: GroqVisionClient,
    private val imageProcessor: AiImageProcessor,
    private val aiCacheDao: AiCacheDao? = null
) {

    companion object {
        private const val TAG = "AiFilterEngine"
        const val AI_MAX_PROCESSING_TIMEOUT_MS = 30_000L // 30 секунд лимит на синхронный анализ (Failover & Circuit Breaker)
    }

    fun isAiConfigured(): Boolean {
        if (!aiPreferences.isAiEnabled) return false
        return aiPreferences.apiKey.isNotBlank() ||
            groqClient.isPrimaryLocalUrl() ||
            aiPreferences.isBackupConfigured()
    }

    /** Сколько ИИ-агентов одновременно обрабатывают лоты (1..10). */
    fun maxConcurrentRequests(): Int = aiPreferences.maxConcurrentRequests.coerceIn(1, 10)

    /**
     * Ключ в ИИ-кэше: запрос + пожелания владельца. Если пользователь меняет
     * пожелания радара, старые кэшированные вердикты перестают подходить и
     * лоты анализируются заново с актуальными пожеланиями.
     */
    internal fun cacheKeyFor(watch: Watch): String {
        val wishes = watch.aiWishes.trim()
        return if (wishes.isBlank()) {
            watch.query.trim()
        } else {
            "${watch.query.trim()} ## ai_wishes: $wishes"
        }
    }

    /**
     * Возвращает готовый результат только из локального кэша (без сетевого запроса).
     * null — если кэша нет или он не подходит под текущий поисковый запрос.
     * Нужен сканеру, чтобы не блокировать опрос радаров ожиданием ИИ.
     */
    suspend fun evaluateCached(listing: Listing, watch: Watch): AiEvaluation? {
        if (!isAiConfigured()) return null

        val cached = try {
            aiCacheDao?.getByListingId(listing.id)
        } catch (e: Exception) {
            Log.w(TAG, "Cache lookup error: ${e.message}")
            null
        } ?: return null

        val parsed = AiAnalysisResult.fromJson(cached.resultJson) ?: return null
        val cachedQuery = parsed.query
        val queryMismatchForRejected = !parsed.isMatch && cachedQuery != null &&
            !cachedQuery.equals(cacheKeyFor(watch), ignoreCase = true)
        if (queryMismatchForRejected) return null

        val statusLabel = when {
            parsed.condition == "broken" || parsed.visibleDefects.isNotEmpty() -> AiStatus.NEEDS_REVIEW
            !parsed.isMatch && parsed.confidence >= 75 -> AiStatus.REJECTED
            else -> AiStatus.MATCH
        }
        val reasonText = parsed.reasons.firstOrNull()
            ?: parsed.rejectReason
            ?: (if (parsed.isMatch) "Подходит под условия поиска" else "Не подходит")
        AiRuntime.recordCached(
            listingId = listing.id,
            title = listing.title,
            url = listing.url,
            photoUrl = listing.photoUrl ?: listing.photoUrls.firstOrNull(),
            price = listing.price,
            currency = listing.currency ?: "грн",
            radarTitle = watch.title,
            status = statusLabel,
            confidence = parsed.confidence,
            reasons = reasonText
        )

        val eval = evaluateResult(parsed)
        val reasonsJoined = if (parsed.reasons.isNotEmpty()) {
            parsed.reasons.joinToString("\n• ", prefix = "• ")
        } else {
            parsed.rejectReason ?: (if (parsed.isMatch) "Подходит под условия поиска" else "Не подходит под критерии")
        }
        AiRuntime.finish(eval.status, parsed.confidence, reasonsJoined)
        AiThoughtLogger.log(
            AiThoughtLog(
                listingId = listing.id,
                title = listing.title,
                price = if (listing.price != null) "${listing.price} ${listing.currency ?: "грн"}" else "Договорная",
                radarTitle = watch.title,
                status = eval.status,
                confidence = parsed.confidence,
                reasons = reasonsJoined,
                rawJson = parsed.toJsonString(),
                thinking = parsed.thinking
            )
        )
        return eval.copy(result = parsed)
    }

    suspend fun evaluateListing(listing: Listing, watch: Watch): AiEvaluation {
        if (!isAiConfigured()) {
            return AiEvaluation(
                status = AiStatus.SKIPPED,
                shouldNotify = true,
                shouldSaveFinding = true,
                result = null
            )
        }

        // Periodically prune stale cache entries (older than 14 days)
        try {
            val twoWeeksAgo = System.currentTimeMillis() - 14L * 24 * 60 * 60 * 1000L
            aiCacheDao?.pruneOld(twoWeeksAgo)
        } catch (e: Exception) {
            AppLog.w(TAG, "Не удалось очистить устаревший ИИ-кэш", e)
        }

        // 1. Check AI cache to avoid re-analyzing the same listing
        val cached = try {
            aiCacheDao?.getByListingId(listing.id)
        } catch (e: Exception) {
            Log.w(TAG, "Cache lookup error: ${e.message}")
            null
        }

        val parsedCached = cached?.let { AiAnalysisResult.fromJson(it.resultJson) }
        val cachedQuery = parsedCached?.query
        val queryMismatchForRejected = parsedCached != null && !parsedCached.isMatch && cachedQuery != null &&
                !cachedQuery.equals(cacheKeyFor(watch), ignoreCase = true)

        val analysisResult: AiAnalysisResult
        if (parsedCached != null && !queryMismatchForRejected) {
            analysisResult = parsedCached
            val statusLabel = when {
                analysisResult.condition == "broken" || analysisResult.visibleDefects.isNotEmpty() -> AiStatus.NEEDS_REVIEW
                !analysisResult.isMatch && analysisResult.confidence >= 75 -> AiStatus.REJECTED
                else -> AiStatus.MATCH
            }
            val reasonText = analysisResult.reasons.firstOrNull()
                ?: analysisResult.rejectReason
                ?: (if (analysisResult.isMatch) "Подходит под условия поиска" else "Не подходит")
            AiRuntime.recordCached(
                listingId = listing.id,
                title = listing.title,
                url = listing.url,
                photoUrl = listing.photoUrl ?: listing.photoUrls.firstOrNull(),
                price = listing.price,
                currency = listing.currency ?: "грн",
                radarTitle = watch.title,
                status = statusLabel,
                confidence = analysisResult.confidence,
                reasons = reasonText
            )
        } else {
            val fresh = kotlinx.coroutines.withTimeoutOrNull(AI_MAX_PROCESSING_TIMEOUT_MS) {
                runAnalysis(listing, watch)
            }
            if (fresh == null) {
                AppLog.w(TAG, "ИИ-анализ '${listing.title}' занял > 30 секунд -> отправка в очередь ИИ-потока")
                return enqueueForRetry(
                    listing = listing,
                    watch = watch,
                    reasonText = "Анализ превысил 30 секунд (лимит API или много фото). Лот отправлен в очередь ИИ-потока.",
                    errorText = "Таймаут 30 сек -> Очередь ИИ"
                )
            }
            if (fresh.isFailure) {
                val ex = fresh.exceptionOrNull()
                val rawErr = ex?.message ?: "Ошибка запроса к ИИ"
                AppLog.w(TAG, "Ошибка ИИ для '${listing.title}': $rawErr -> отправка в очередь")
                return enqueueForRetry(
                    listing = listing,
                    watch = watch,
                    reasonText = "Ошибка ИИ ($rawErr). Лот перенесён в очередь для повторной проверки.",
                    errorText = rawErr
                )
            }
            analysisResult = fresh.getOrThrow().copy(query = cacheKeyFor(watch))
            try {
                aiCacheDao?.insert(AiCacheEntry(listing.id, analysisResult.toJsonString()))
            } catch (e: Exception) {
                Log.w(TAG, "Cache insert error: ${e.message}")
            }
        }

        val eval = evaluateResult(analysisResult)
        val reasonsJoined = if (analysisResult.reasons.isNotEmpty()) {
            analysisResult.reasons.joinToString("\n• ", prefix = "• ")
        } else {
            analysisResult.rejectReason ?: (if (analysisResult.isMatch) "Подходит под условия поиска" else "Не подходит под критерии")
        }
        AiRuntime.finish(eval.status, analysisResult.confidence, reasonsJoined)
        AiThoughtLogger.log(
            AiThoughtLog(
                listingId = listing.id,
                title = listing.title,
                price = if (listing.price != null) "${listing.price} ${listing.currency ?: "грн"}" else "Договорная",
                radarTitle = watch.title,
                status = eval.status,
                confidence = analysisResult.confidence,
                reasons = reasonsJoined,
                rawJson = analysisResult.toJsonString(),
                thinking = analysisResult.thinking
            )
        )
        return eval
    }

    private fun enqueueForRetry(
        listing: Listing,
        watch: Watch,
        reasonText: String,
        errorText: String
    ): AiEvaluation {
        AiRuntime.markQueued(
            listingId = listing.id,
            title = listing.title,
            url = listing.url,
            photoUrl = listing.photoUrl ?: listing.photoUrls.firstOrNull(),
            price = listing.price,
            currency = listing.currency ?: "грн",
            radarTitle = watch.title,
            photosTotal = (listing.photoUrls.takeIf { it.isNotEmpty() } ?: listOfNotNull(listing.photoUrl)).size,
            reasons = reasonText
        )
        AiThoughtLogger.log(
            AiThoughtLog(
                listingId = listing.id,
                title = listing.title,
                price = if (listing.price != null) "${listing.price} ${listing.currency ?: "грн"}" else "Договорная",
                radarTitle = watch.title,
                status = AiStatus.QUEUED,
                confidence = null,
                reasons = reasonText,
                rawJson = "",
                error = errorText
            )
        )
        AiQueueManager.enqueue(listing, watch)
        return AiEvaluation(
            status = AiStatus.QUEUED,
            shouldNotify = false,
            shouldSaveFinding = true,
            result = null,
            errorMessage = errorText
        )
    }

    /**
     * Прямой анализ лота из очереди ИИ-потока без 30-секундного таймаута отсечения.
     * При ошибке API (402, 429, сеть и т.д.) НЕ переводит находку в «Подходящие», а оставляет в очереди.
     */
    suspend fun evaluateListingDirect(listing: Listing, watch: Watch): AiEvaluation {
        if (!isAiConfigured()) {
            return AiEvaluation(
                status = AiStatus.SKIPPED,
                shouldNotify = true,
                shouldSaveFinding = true,
                result = null
            )
        }

        // Если тот же лот уже проверялся (например, другим радаром) — берём результат из кэша.
        evaluateCached(listing, watch)?.let { return it }

        val fresh = runAnalysis(listing, watch)
        if (fresh.isFailure) {
            val errorMsg = fresh.exceptionOrNull()?.message ?: "AI direct failed"
            AppLog.w(TAG, "Очередь ИИ: ошибка при анализе '${listing.title}': $errorMsg (остаётся в очереди)")
            AiThoughtLogger.log(
                AiThoughtLog(
                    listingId = listing.id,
                    title = listing.title,
                    price = if (listing.price != null) "${listing.price} ${listing.currency ?: "грн"}" else "Договорная",
                    radarTitle = watch.title,
                    status = AiStatus.QUEUED,
                    confidence = null,
                    reasons = "Повтор из очереди не удался ($errorMsg). Лот остаётся в очереди.",
                    rawJson = "",
                    error = errorMsg
                )
            )
            return AiEvaluation(
                status = AiStatus.QUEUED,
                shouldNotify = false,
                shouldSaveFinding = true,
                result = null,
                errorMessage = errorMsg
            )
        }
        val analysisResult = fresh.getOrThrow().copy(query = cacheKeyFor(watch))
        try {
            aiCacheDao?.insert(AiCacheEntry(listing.id, analysisResult.toJsonString()))
        } catch (e: Exception) {
            Log.w(TAG, "Cache insert error in evaluateListingDirect: ${e.message}")
        }

        val eval = evaluateResult(analysisResult)
        val reasonsJoined = if (analysisResult.reasons.isNotEmpty()) {
            analysisResult.reasons.joinToString("\n• ", prefix = "• ")
        } else {
            analysisResult.rejectReason ?: (if (analysisResult.isMatch) "Подходит под условия поиска" else "Не подходит под критерии")
        }
        AiRuntime.finish(eval.status, analysisResult.confidence, reasonsJoined)
        AiThoughtLogger.log(
            AiThoughtLog(
                listingId = listing.id,
                title = listing.title,
                price = if (listing.price != null) "${listing.price} ${listing.currency ?: "грн"}" else "Договорная",
                radarTitle = watch.title,
                status = eval.status,
                confidence = analysisResult.confidence,
                reasons = reasonsJoined,
                rawJson = analysisResult.toJsonString(),
                thinking = analysisResult.thinking
            )
        )
        return eval
    }
    /**
     * Повторный ИИ-анализ уже сохранённой находки: сбрасывает кэш по listing_id,
     * запускает свежий анализ и обновляет ИИ-поля находки в БД.
     */
    suspend fun reanalyzeFinding(finding: Finding, watch: Watch, findingDao: FindingDao): AiEvaluation {
        val listing = Listing(
            id = finding.listingId,
            url = finding.url,
            title = finding.title,
            description = finding.description,
            price = finding.price,
            currency = finding.currency,
            cityName = finding.cityName,
            cityId = null,
            categoryId = null,
            isBusiness = false,
            state = null,
            photoUrl = finding.photoUrl,
            photoUrls = finding.parsedPhotoUrls(),
            createdAt = finding.createdAt,
            pushedAt = null,
            refreshedAt = null
        )
        try {
            aiCacheDao?.deleteByListingId(listing.id)
        } catch (e: Exception) {
            Log.w(TAG, "Cache delete error on reanalysis: ${e.message}")
        }

        val fresh = runAnalysis(listing, watch)
        val eval = fresh.fold(
            onSuccess = { rawResult ->
                val withQuery = rawResult.copy(query = cacheKeyFor(watch))
                val res = evaluateResult(withQuery).copy(result = withQuery)
                val reasonsJoined = if (withQuery.reasons.isNotEmpty()) {
                    withQuery.reasons.joinToString("\n• ", prefix = "• ")
                } else {
                    withQuery.rejectReason ?: (if (withQuery.isMatch) "Подходит под условия поиска" else "Не подходит")
                }
                AiRuntime.finish(res.status, withQuery.confidence, reasonsJoined)
                res
            },
            onFailure = {
                val errEval = handleAiError(it, listing, watch)
                AiRuntime.finishError(it.message ?: "Ошибка повторного анализа")
                errEval
            }
        )

        val updated = finding.copy(
            aiScore = eval.result?.confidence,
            aiStatus = eval.status,
            aiProduct = eval.result?.detectedProduct,
            aiModel = eval.result?.detectedModel,
            aiPhotoMatch = eval.result?.photoMatchesTitle,
            aiReasons = eval.result?.reasons?.joinToString("\n• ", prefix = "• "),
            aiRejectReason = eval.result?.rejectReason,
            aiDetailsJson = eval.result?.toJsonString()
        )
        try {
            findingDao.updateFinding(updated)
        } catch (e: Exception) {
            Log.w(TAG, "Finding update error: ${e.message}")
        }
        if (eval.result != null) {
            val reasonsJoined = if (eval.result.reasons.isNotEmpty()) {
                eval.result.reasons.joinToString("\n• ", prefix = "• ")
            } else {
                eval.result.rejectReason ?: (if (eval.result.isMatch) "Подходит под условия поиска" else "Не подходит")
            }
            AiThoughtLogger.log(
                AiThoughtLog(
                    listingId = listing.id,
                    title = listing.title,
                    price = if (listing.price != null) "${listing.price} ${listing.currency ?: "грн"}" else "Договорная",
                    radarTitle = watch.title,
                    status = eval.status,
                    confidence = eval.result.confidence,
                    reasons = reasonsJoined,
                    rawJson = eval.result.toJsonString(),
                    thinking = eval.result.thinking
                )
            )
            try {
                aiCacheDao?.insert(AiCacheEntry(listing.id, eval.result.toJsonString()))
            } catch (e: Exception) {
                Log.w(TAG, "Cache insert error on reanalysis: ${e.message}")
            }
        }
        return eval
    }

    private suspend fun runAnalysis(listing: Listing, watch: Watch): Result<AiAnalysisResult> {
        val photosToProcess = if (listing.photoUrls.isNotEmpty()) {
            listing.photoUrls
        } else if (!listing.photoUrl.isNullOrEmpty()) {
            listOf(listing.photoUrl)
        } else {
            emptyList()
        }

        // Внешний статус: что нейросеть обрабатывает прямо сейчас (с ссылкой и фото)
        AiRuntime.start(
            listingId = listing.id,
            listingTitle = listing.title,
            url = listing.url,
            photoUrl = listing.photoUrl ?: listing.photoUrls.firstOrNull(),
            price = listing.price,
            currency = listing.currency ?: "грн",
            radarTitle = watch.title,
            photosTotal = photosToProcess.take(aiPreferences.maxPhotos).size
        )
        AppLog.d(TAG, "ИИ: анализ '${listing.title.take(60)}' (радар '${watch.title}', фото: ${photosToProcess.size})")

        val base64Images = imageProcessor.processImages(photosToProcess, aiPreferences.maxPhotos)
        val result = groqClient.analyzeListing(listing, watch, base64Images)
        result.onFailure { AiRuntime.finishError(it.message ?: it.toString()) }
        return result
    }

    internal fun evaluateResult(ai: AiAnalysisResult): AiEvaluation {
        val confidence = ai.confidence
        val threshold = aiPreferences.confidenceThreshold
        val isManual = aiPreferences.isManualReviewMode
        val isStrict = aiPreferences.isStrictMode
        val checkSuspicious = aiPreferences.isCheckSuspicious
        val notifyRejected = aiPreferences.isNotifyRejected
        // Отклонённые находки сохраняются в режиме ручной проверки (когда strict mode выключен),
        // чтобы они корректно отображались во вкладке «Архив» (rejectedFindingsFlow).
        val shouldSaveRejected = !isStrict && isManual

        // 1. Completeness filter: Box only or parts only -> REJECTED
        val isDefinitelyBoxOrParts = ai.completeness in listOf("box_only", "parts_only")
        val isBoxOrParts = ai.completeness in listOf("box_only", "parts_only", "parts", "box")
        if ((isDefinitelyBoxOrParts && checkSuspicious) || (isBoxOrParts && !ai.isMatch)) {
            return AiEvaluation(
                status = AiStatus.REJECTED,
                shouldNotify = notifyRejected,
                shouldSaveFinding = shouldSaveRejected,
                result = ai
            )
        }

        // 2. Photo does not match title -> REJECTED (при высоком confidence >= 75 или при включённом Строгом режиме)
        if (!ai.photoMatchesTitle && (confidence >= 75 || isStrict)) {
            return AiEvaluation(
                status = AiStatus.REJECTED,
                shouldNotify = notifyRejected,
                shouldSaveFinding = shouldSaveRejected,
                result = ai
            )
        }

        // 3. AI reports definite mismatch (confidence >= 75) -> REJECTED
        if (!ai.isMatch && confidence >= 75) {
            return AiEvaluation(
                status = AiStatus.REJECTED,
                shouldNotify = notifyRejected,
                shouldSaveFinding = shouldSaveRejected,
                result = ai
            )
        }

        // 4. Defective product (condition == "broken" or visible defects present)
        val isDefective = ai.condition == "broken" || ai.visibleDefects.isNotEmpty()
        if (isDefective && checkSuspicious) {
            return if (isStrict) {
                AiEvaluation(
                    status = AiStatus.REJECTED,
                    shouldNotify = notifyRejected,
                    shouldSaveFinding = shouldSaveRejected,
                    result = ai
                )
            } else {
                AiEvaluation(
                    status = AiStatus.NEEDS_REVIEW,
                    shouldNotify = true,
                    shouldSaveFinding = true,
                    result = ai
                )
            }
        }

        // 5. Explicit suspicious flag
        if (ai.isSuspicious && checkSuspicious) {
            return if (isStrict) {
                AiEvaluation(
                    status = AiStatus.REJECTED,
                    shouldNotify = notifyRejected,
                    shouldSaveFinding = shouldSaveRejected,
                    result = ai
                )
            } else {
                AiEvaluation(
                    status = AiStatus.NEEDS_REVIEW,
                    shouldNotify = true,
                    shouldSaveFinding = true,
                    result = ai
                )
            }
        }

        // 6. AI reports is_match == true
        if (ai.isMatch) {
            return when {
                confidence >= threshold -> {
                    AiEvaluation(
                        status = AiStatus.MATCH,
                        shouldNotify = true,
                        shouldSaveFinding = true,
                        result = ai
                    )
                }
                confidence >= 50 -> {
                    // 50..(threshold-1): в строгом режиме отклоняем, иначе отправляем на проверку
                    if (isStrict) {
                        AiEvaluation(
                            status = AiStatus.REJECTED,
                            shouldNotify = notifyRejected,
                            shouldSaveFinding = shouldSaveRejected,
                            result = ai
                        )
                    } else {
                        AiEvaluation(
                            status = AiStatus.NEEDS_REVIEW,
                            shouldNotify = true,
                            shouldSaveFinding = true,
                            result = ai
                        )
                    }
                }
                else -> {
                    // 0-49: low relevance
                    if (isStrict) {
                        AiEvaluation(
                            status = AiStatus.REJECTED,
                            shouldNotify = notifyRejected,
                            shouldSaveFinding = shouldSaveRejected,
                            result = ai
                        )
                    } else if (isManual) {
                        // "Не пропускать потенциально выгодные объявления из-за недостаточной уверенности AI"
                        AiEvaluation(
                            status = AiStatus.NEEDS_REVIEW,
                            shouldNotify = true,
                            shouldSaveFinding = true,
                            result = ai
                        )
                    } else {
                        AiEvaluation(
                            status = AiStatus.REJECTED,
                            shouldNotify = notifyRejected,
                            shouldSaveFinding = shouldSaveRejected,
                            result = ai
                        )
                    }
                }
            }
        }

        // 7. AI reports is_match == false with low confidence (< 75, AI is uncertain)
        // "Не пропускать потенциально выгодные объявления из-за недостаточной уверенности AI"
        return if (isStrict) {
            AiEvaluation(
                status = AiStatus.REJECTED,
                shouldNotify = notifyRejected,
                shouldSaveFinding = shouldSaveRejected,
                result = ai
            )
        } else if (isManual) {
            AiEvaluation(
                status = AiStatus.NEEDS_REVIEW,
                shouldNotify = true,
                shouldSaveFinding = true,
                result = ai
            )
        } else {
            AiEvaluation(
                status = AiStatus.REJECTED,
                shouldNotify = notifyRejected,
                shouldSaveFinding = shouldSaveRejected,
                result = ai
            )
        }
    }

    private fun handleAiError(e: Throwable?): AiEvaluation = handleAiError(e, null, null)

    private fun handleAiError(e: Throwable?, listing: Listing? = null, watch: Watch? = null): AiEvaluation {
        val errorMsg = e?.message ?: "AI request failed"
        Log.w(TAG, "AI processing error: $errorMsg")
        if (listing != null && watch != null) {
            AiThoughtLogger.log(
                AiThoughtLog(
                    listingId = listing.id,
                    title = listing.title,
                    price = if (listing.price != null) "${listing.price} ${listing.currency ?: "грн"}" else "Договорная",
                    radarTitle = watch.title,
                    status = AiStatus.ERROR,
                    confidence = null,
                    reasons = "Ошибка запроса к ИИ-провайдеру",
                    rawJson = "",
                    error = errorMsg
                )
            )
        }
        // Graceful fallback: do NOT drop the listing when AI fails!
        return AiEvaluation(
            status = AiStatus.ERROR,
            shouldNotify = true,
            shouldSaveFinding = true,
            result = null,
            errorMessage = errorMsg
        )
    }
}
