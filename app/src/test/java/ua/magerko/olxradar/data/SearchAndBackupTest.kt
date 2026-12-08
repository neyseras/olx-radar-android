package ua.magerko.olxradar.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ua.magerko.olxradar.data.backup.PersistentStorageManager
import ua.magerko.olxradar.data.backup.RadarBackup
import ua.magerko.olxradar.data.local.AppDatabase
import ua.magerko.olxradar.data.model.Finding
import ua.magerko.olxradar.data.model.Listing
import ua.magerko.olxradar.data.model.OlxCategory
import ua.magerko.olxradar.data.model.PriceHistory
import ua.magerko.olxradar.data.model.SellerBlacklist
import ua.magerko.olxradar.data.model.Watch
import ua.magerko.olxradar.data.network.OlxCities
import ua.magerko.olxradar.data.network.OlxParser
import ua.magerko.olxradar.data.network.OlxUrlImporter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SearchAndBackupTest {

    private fun listing(
        id: Long = 10L,
        title: String = "iPhone 13 Pro 128GB",
        description: String = "Ідеальний стан, все працює, неверлок",
        price: Int? = 18000,
        currency: String? = "UAH",
        cityName: String = "Київ",
        isDelivery: Boolean = true,
        isBusiness: Boolean = false
    ) = Listing(
        id = id,
        url = "https://www.olx.ua/d/$id",
        title = title,
        description = description,
        price = price,
        currency = currency,
        cityName = cityName,
        cityId = 268,
        categoryId = OlxCategory.PHONES.id,
        isBusiness = isBusiness,
        state = "used",
        photoUrl = "https://img.olx.ua/1.jpg",
        photoUrls = listOf("https://img.olx.ua/1.jpg", "https://img.olx.ua/2.jpg"),
        createdAt = System.currentTimeMillis(),
        pushedAt = null,
        refreshedAt = null,
        isDelivery = isDelivery
    )

    @Test
    fun testInlineQueryExclusions_andBuildSearchUrl() {
        val watch = Watch(title = "iPhone", query = "iphone 13 -max -чехол")
        val parsed = OlxParser.parseQuery(watch.query)
        assertEquals("iphone 13", parsed.positiveQuery)
        assertEquals(listOf("max", "чехол"), parsed.inlineExclusions)

        val url = OlxParser.buildSearchUrl(watch)
        assertTrue(url.contains("query=iphone+13") || url.contains("query=iphone%2013"))
        assertFalse(url.contains("-max"))

        val valid = listing(title = "iPhone 13 128GB")
        val excludedMax = listing(title = "iPhone 13 Pro Max 128GB")
        assertTrue(OlxParser.matchesWatch(valid, watch))
        assertFalse(OlxParser.matchesWatch(excludedMax, watch))
    }

    @Test
    fun testCityMatching_uaAndRuAliases() {
        assertTrue(OlxCities.citiesMatch("Київ", "Киев"))
        assertTrue(OlxCities.citiesMatch("Харків", "Харьков"))
        assertTrue(OlxCities.citiesMatch("Дніпро", "Днепр"))
        assertTrue(OlxCities.citiesMatch("Одеса", "Одесса"))
        assertFalse(OlxCities.citiesMatch("Львів", "Киев"))

        val kyivWatch = Watch(title = "iPhone", query = "iphone", cityName = "Киев", cityId = null)
        assertTrue(OlxParser.matchesWatch(listing(cityName = "Київ"), kyivWatch))
        assertFalse(OlxParser.matchesWatch(listing(cityName = "Одеса"), kyivWatch))
    }

    @Test
    fun testSmartMatch_antiSpamAndCurrencyConversion() {
        val watch = Watch(
            title = "iPhone 13",
            query = "iphone 13",
            priceFrom = 10000,
            priceTo = 22000,
            priceCurrency = "UAH"
        )
        val options = OlxParser.SearchMatchOptions(
            smartAntiSpam = true,
            convertForeignCurrency = true,
            usdToUahRate = 40f,
            eurToUahRate = 44f,
            strictQueryWordMatch = true
        )

        val spamLot = listing(title = "Скупка iPhone 13 дорого", description = "Выкуп любых телефонов")
        assertFalse("Buyback spam must be filtered out", OlxParser.matchesWatchSmart(spamLot, watch, options))

        val overpricedUsd = listing(price = 700, currency = "USD") // 700 * 40 = 28000 UAH > 22000
        assertFalse("Overpriced USD lot must be rejected after currency conversion", OlxParser.matchesWatchSmart(overpricedUsd, watch, options))

        val fairUsd = listing(price = 450, currency = "USD") // 450 * 40 = 18000 UAH in range
        assertTrue("In-range USD lot must pass currency conversion", OlxParser.matchesWatchSmart(fairUsd, watch, options))
    }

    @Test
    fun testDealScore_rewardsDiscountAndDelivery() {
        val watch = Watch(title = "iPhone 13", query = "iphone 13", priceCurrency = "UAH")
        val bargain = listing(title = "iPhone 13 Pro 128GB", price = 14000, isDelivery = true, isBusiness = false)
        val overpriced = listing(title = "Телефон", price = 25000, isDelivery = false, isBusiness = true)

        val bargainScore = OlxParser.computeDealScore(bargain, watch, marketMedianPrice = 20000, conditionScore = 85)
        val highScore = OlxParser.computeDealScore(overpriced, watch, marketMedianPrice = 20000, conditionScore = 50)

        assertTrue("Bargain deal score ($bargainScore) must be >= 80", bargainScore >= 80)
        assertTrue("Bargain deal score must beat overpriced lot ($highScore)", bargainScore > highScore)
    }

    @Test
    fun testUrlImporter_parsesOlxSearchLink() {
        val url = "https://www.olx.ua/uk/elektronika/telefony-i-aksesuary/q-iphone-14-pro/?search%5Bfilter_float_price:from%5D=15000&search%5Bfilter_float_price:to%5D=30000&search%5Bfilter_enum_state%5D%5B0%5D=used"
        val watch = OlxUrlImporter.parseOlxUrl(url)
        assertNotNull(watch)
        assertEquals("iphone 14 pro", watch?.query)
        assertEquals(15000, watch?.priceFrom)
        assertEquals(30000, watch?.priceTo)
        assertEquals("used", watch?.state)
        assertEquals(OlxCategory.PHONES.id, watch?.categoryId)
    }

    @Test
    fun testFullBackupV2_roundTrip() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val w = Watch(id = 7L, title = "RTX 4070", query = "rtx 4070", priceTo = 25000, cityName = "Киев")
        val f = Finding(
            id = 1L,
            watchId = 7L,
            listingId = 999888L,
            title = "ASUS RTX 4070",
            price = 21000,
            currency = "UAH",
            cityName = "Київ",
            url = "https://olx.ua/d/999888",
            photoUrl = "https://img.olx.ua/1.jpg",
            reason = "price_drop",
            createdAt = 1000L,
            foundAt = 2000L,
            isFavorite = true,
            oldPrice = 23500,
            dealScore = 88
        )

        val json = RadarBackup.toFullBackupJson(context, listOf(w), listOf(f), includeFindings = true)
        val parsed = RadarBackup.parseFullBackup(json)

        assertEquals(3, parsed.format)
        assertEquals(1, parsed.watches.size)
        assertEquals("RTX 4070", parsed.watches[0].title)
        assertEquals(1, parsed.findings.size)
        assertTrue(parsed.findings[0].isFavorite)
        assertEquals(23500, parsed.findings[0].oldPrice)
        assertEquals(88, parsed.findings[0].dealScore)
        assertNotNull(parsed.settingsJson)
    }

    @Test
    fun testCitiesMatchExact_andAntiSpamNegationGuard() {
        assertTrue(OlxCities.citiesMatchExact("Київ", "Киев"))
        assertTrue(OlxCities.citiesMatchExact("Миколаїв", "Николаев"))
        assertFalse(OlxCities.citiesMatchExact("Белая Церковь", "Киев"))

        val watch = Watch(title = "iPhone 13", query = "iphone 13", priceCurrency = "UAH")
        val options = OlxParser.SearchMatchOptions(smartAntiSpam = true, strictQueryWordMatch = true)
        val originalNotCopy = listing(
            title = "iPhone 13 128GB",
            description = "Оригинал, не копия, батарея 91%"
        )
        assertTrue(
            "Negated anti-spam word 'не копия' must not reject legitimate listing",
            OlxParser.matchesWatchSmart(originalNotCopy, watch, options)
        )
    }

    @Test
    fun testSeenItemLastCurrency_andFavoritesFirstBackup() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val watchId = db.watchDao().insertWatch(Watch(title = "Laptop", query = "laptop"))
            val seenDao = db.seenItemDao()
            seenDao.markSeenAndPrune(
                watchId = watchId,
                listingId = 5001L,
                lastPushedAt = 1000L,
                lastPrice = 550,
                lastCurrency = "USD"
            )
            // Re-mark without price/currency -> should preserve previous price & currency
            seenDao.markSeenAndPrune(
                watchId = watchId,
                listingId = 5001L,
                lastPushedAt = 2000L,
                lastPrice = null,
                lastCurrency = null
            )
            val savedSeen = seenDao.getSeenItem(watchId, 5001L)
            assertNotNull(savedSeen)
            assertEquals(550, savedSeen?.lastPrice)
            assertEquals("USD", savedSeen?.lastCurrency)

            val findingDao = db.findingDao()
            findingDao.insertFinding(
                Finding(
                    watchId = watchId,
                    listingId = 1L,
                    title = "Old Favorite",
                    price = 10000,
                    currency = "UAH",
                    cityName = "Київ",
                    url = "https://olx.ua/d/1",
                    photoUrl = null,
                    reason = "new",
                    createdAt = 100L,
                    foundAt = 100L,
                    isFavorite = true
                )
            )
            findingDao.insertFinding(
                Finding(
                    watchId = watchId,
                    listingId = 2L,
                    title = "Newer Non-Favorite",
                    price = 11000,
                    currency = "UAH",
                    cityName = "Київ",
                    url = "https://olx.ua/d/2",
                    photoUrl = null,
                    reason = "new",
                    createdAt = 5000L,
                    foundAt = 5000L,
                    isFavorite = false
                )
            )
            val backupList = findingDao.getFindingsForBackup(limit = 1)
            assertEquals(1, backupList.size)
            assertTrue(backupList[0].isFavorite)
            assertEquals("Old Favorite", backupList[0].title)
        } finally {
            db.close()
        }
    }

    @Test
    fun testMultiCityMatching_andEncryptedBackupRoundTrip() {
        assertTrue(OlxCities.isMultiCity("Киев, Бровары, Ирпень"))
        assertTrue(OlxCities.citiesMatch("Бровари", "Киев, Бровары, Ирпень"))
        assertTrue(OlxCities.citiesMatch("Київ, Дарницький район", "Киев, Бровары"))
        assertFalse(OlxCities.citiesMatch("Львів", "Киев, Бровары"))
        assertFalse(OlxCities.citiesMatchExact("Київ", "Киев, Бровары"))

        val plain = "{\"app\":\"OLX Radar\",\"format\":2,\"radars\":[],\"secret\":\"gsk_test123\"}"
        assertFalse(RadarBackup.isEncryptedBackup(plain))
        val encrypted = RadarBackup.encryptBackupJson(plain, "MyStrongPass42")
        assertTrue(RadarBackup.isEncryptedBackup(encrypted))
        assertFalse(encrypted.contains("gsk_test123"))

        val decrypted = RadarBackup.decryptBackupJson(encrypted, "MyStrongPass42")
        assertEquals(plain, decrypted)
    }

    @Test
    fun testJsonlBackupRoundTrip_andCompleteRestore() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val watch = Watch(id = 11L, title = "PlayStation 5", query = "ps5", priceTo = 16000)
            val finding = Finding(
                id = 1L,
                watchId = 11L,
                listingId = 777111L,
                title = "Sony PS5 Slim",
                price = 14500,
                currency = "UAH",
                cityName = "Одеса",
                url = "https://olx.ua/d/777111",
                photoUrl = null,
                reason = "new",
                createdAt = 1000L,
                foundAt = 2000L,
                isFavorite = true
            )
            val blocked = SellerBlacklist(sellerKey = "scammer_123", displayName = "Suspicious Seller")
            val priceHistory = PriceHistory(watchId = 11L, listingId = 777111L, price = 15000, currency = "UAH")

            val jsonl = RadarBackup.toFullBackupJsonl(
                context = context,
                watches = listOf(watch),
                findings = listOf(finding),
                blockedSellers = listOf(blocked),
                priceHistory = listOf(priceHistory),
                includeFindings = true
            )

            // Проверяем формат JSON Lines
            val lines = jsonl.trim().lines()
            assertTrue("JSONL должен содержать минимум 4 строки", lines.size >= 4)
            assertTrue("Первая строка — метаданные", lines[0].contains("\"type\":\"meta\""))
            assertTrue("Вторая строка — настройки", lines[1].contains("\"type\":\"settings\""))

            val parsed = RadarBackup.parseFullBackup(jsonl)
            assertEquals(3, parsed.format)
            assertEquals(1, parsed.watches.size)
            assertEquals("PlayStation 5", parsed.watches[0].title)
            assertEquals(1, parsed.findings.size)
            assertEquals("Sony PS5 Slim", parsed.findings[0].title)
            assertEquals(1, parsed.blockedSellers.size)
            assertEquals("scammer_123", parsed.blockedSellers[0].sellerKey)
            assertEquals(1, parsed.priceHistory.size)
            assertEquals(15000, parsed.priceHistory[0].price)
            assertNotNull(parsed.settingsJson)

            // Проверяем полное восстановление: "просто загрузил — всё загрузилось"
            val restoreResult = PersistentStorageManager.restoreFromBackupJson(context, jsonl)
            assertEquals(1, restoreResult.watchesImported)
            assertEquals(1, restoreResult.findingsImported)
            assertEquals(1, restoreResult.blockedSellersImported)
            assertEquals(1, restoreResult.priceHistoryImported)
            assertTrue(restoreResult.settingsApplied)

            // Проверяем данные в Room DB
            val savedWatches = db.watchDao().getAllWatches()
            // База в тесте создавалась отдельно для db, но restoreFromBackupJson использует синглтон AppDatabase.getInstance(context)
            // Проверим через singleton db
            val singletonDb = AppDatabase.getInstance(context)
            val restoredWatch = singletonDb.watchDao().getAllWatches().firstOrNull { it.query == "ps5" }
            assertNotNull("Радар должен быть в базе данных", restoredWatch)
            assertTrue("Продавец должен быть в черном списке", singletonDb.sellerBlacklistDao().isBlocked("scammer_123"))
        } finally {
            db.close()
        }
    }

    @Test
    fun testLegacyV1AndV2FormatsCompatibility() {
        // v1: только радары
        val v1Json = """
            {
              "app": "OLX Radar",
              "format": 1,
              "radars": [
                { "title": "MacBook Pro", "query": "macbook pro", "currency": "USD", "price_to": 1200 }
              ]
            }
        """.trimIndent()
        val parsedV1 = RadarBackup.parseFullBackup(v1Json)
        assertEquals(1, parsedV1.format)
        assertEquals(1, parsedV1.watches.size)
        assertEquals("MacBook Pro", parsedV1.watches[0].title)
        assertTrue(parsedV1.findings.isEmpty())
        assertNull(parsedV1.settingsJson)

        // Сырой JSON-массив радаров
        val rawArray = """[{"title": "Dyson", "query": "dyson"}]"""
        val parsedArray = RadarBackup.parseFullBackup(rawArray)
        assertEquals(1, parsedArray.watches.size)
        assertEquals("Dyson", parsedArray.watches[0].title)
    }

    private fun backupFinding(listingId: Long, title: String, aiStatus: String?) = Finding(
        watchId = 1L,
        listingId = listingId,
        title = title,
        description = "",
        price = 1000,
        currency = "UAH",
        cityName = "Київ",
        url = "https://www.olx.ua/d/$listingId",
        photoUrl = null,
        reason = "new",
        createdAt = 1000L,
        foundAt = 1000L,
        aiStatus = aiStatus
    )

    @Test
    fun testBackupExport_excludesArchiveAndQueue_andKeepsAiWishes() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val watch = Watch(
            title = "iPhone 13 Pro",
            query = "iphone 13 pro",
            aiWishes = "нужен именно Pro, родной аккумулятор без замен"
        )
        val findings = listOf(
            backupFinding(1L, "Подходящий лот", "match"),
            backupFinding(2L, "Архивный лот", "rejected"),
            backupFinding(3L, "Лот в очереди", "queued"),
            backupFinding(4L, "Без статуса ИИ", null)
        )

        val json = RadarBackup.toFullBackupJson(
            context = context,
            watches = listOf(watch),
            findings = findings
        )
        val parsed = RadarBackup.parseFullBackup(json)

        assertEquals("Пожелания должны сохраняться в бэкап", "нужен именно Pro, родной аккумулятор без замен", parsed.watches[0].aiWishes)
        assertEquals("Архив и очередь не должны попадать в бэкап", 2, parsed.findings.size)
        assertTrue(parsed.findings.none { it.aiStatus == "rejected" || it.aiStatus == "queued" })
        assertFalse(json.contains("Архивный лот"))
        assertFalse(json.contains("Лот в очереди"))
    }

    @Test
    fun testBackupImport_skipsLegacyArchiveFindings_andParsesAiWishes() {
        val legacyJson = """
            {
              "app": "OLX Radar",
              "format": 3,
              "radars": [
                { "title": "PS5", "query": "ps5", "ai_wishes": "только дисковая версия, без цифровых" }
              ],
              "findings": [
                { "watch_id": 1, "listing_id": 10, "title": "Хороший лот", "price": 15000, "currency": "UAH", "city_name": "Київ", "url": "https://www.olx.ua/d/10", "reason": "new", "created_at": 1000, "found_at": 1000, "ai_status": "match" },
                { "watch_id": 1, "listing_id": 11, "title": "Старый архив", "price": 100, "currency": "UAH", "city_name": "Київ", "url": "https://www.olx.ua/d/11", "reason": "new", "created_at": 1000, "found_at": 1000, "ai_status": "rejected" }
              ]
            }
        """.trimIndent()

        val parsed = RadarBackup.parseFullBackup(legacyJson)

        assertEquals(1, parsed.watches.size)
        assertEquals("только дисковая версия, без цифровых", parsed.watches[0].aiWishes)
        assertEquals("Архив из старого бэкапа не должен восстанавливаться", 1, parsed.findings.size)
        assertEquals(10L, parsed.findings[0].listingId)
    }
}
