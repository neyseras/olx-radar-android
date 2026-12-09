package ua.magerko.olxradar.data.local

import androidx.room.*
import kotlinx.coroutines.flow.Flow
import ua.magerko.olxradar.data.model.Finding
import ua.magerko.olxradar.data.model.WatchPrice

data class WatchFindingsCount(
    @ColumnInfo(name = "watch_id") val watchId: Long,
    @ColumnInfo(name = "count") val count: Int
)

@Dao
interface FindingDao {

    // Медиана рынка считается по свежим находкам: без LIMIT запрос и пересчёт
    // медианы росли вместе со всей историей находок и грузили фон при каждом опросе.
    @Query("SELECT watch_id, price, currency FROM findings WHERE price IS NOT NULL AND price > 0 AND ((ai_status != 'rejected' AND ai_status != 'queued') OR ai_status IS NULL) ORDER BY found_at DESC LIMIT 900")
    fun getAllValidPricesFlow(): Flow<List<WatchPrice>>

    @Query("SELECT price FROM findings WHERE watch_id = :watchId AND price IS NOT NULL AND price > 0 AND ((ai_status != 'rejected' AND ai_status != 'queued') OR ai_status IS NULL)")
    fun getPricesForWatchFlow(watchId: Long): Flow<List<Int>>

    @Query("SELECT watch_id, COUNT(DISTINCT listing_id) as count FROM findings WHERE (ai_status != 'rejected' AND ai_status != 'queued') OR ai_status IS NULL GROUP BY watch_id")
    fun getFindingsCountsFlow(): Flow<List<WatchFindingsCount>>

    @Query("SELECT COUNT(DISTINCT listing_id) FROM findings WHERE (ai_status != 'rejected' AND ai_status != 'queued') OR ai_status IS NULL")
    fun getActiveFindingsCountFlow(): Flow<Int>

    @Query("SELECT * FROM findings ORDER BY found_at DESC LIMIT :limit")
    fun getAllFindingsFlow(limit: Int = 200): Flow<List<Finding>>

    @Query("SELECT * FROM findings WHERE watch_id = :watchId ORDER BY found_at DESC LIMIT :limit")
    fun getFindingsByWatchFlow(watchId: Long, limit: Int = 200): Flow<List<Finding>>

    @Query("SELECT * FROM findings WHERE (ai_status != 'rejected' AND ai_status != 'queued') OR ai_status IS NULL ORDER BY found_at DESC LIMIT :limit")
    fun getActiveFindingsFlow(limit: Int = 200): Flow<List<Finding>>

    @Query("SELECT * FROM findings WHERE ((ai_status != 'rejected' AND ai_status != 'queued') OR ai_status IS NULL) AND watch_id = :watchId ORDER BY found_at DESC LIMIT :limit")
    fun getActiveFindingsByWatchFlow(watchId: Long, limit: Int = 200): Flow<List<Finding>>

    @Query("SELECT * FROM findings WHERE ai_status = 'rejected' ORDER BY found_at DESC LIMIT :limit")
    fun getRejectedFindingsFlow(limit: Int = 200): Flow<List<Finding>>

    @Query("SELECT * FROM findings WHERE ai_status = 'rejected' AND watch_id = :watchId ORDER BY found_at DESC LIMIT :limit")
    fun getRejectedFindingsByWatchFlow(watchId: Long, limit: Int = 200): Flow<List<Finding>>

    @Query("SELECT * FROM findings WHERE ai_status = 'queued' ORDER BY found_at DESC LIMIT :limit")
    fun getQueuedFindingsFlow(limit: Int = 200): Flow<List<Finding>>

    @Query("SELECT * FROM findings WHERE ai_status = 'queued' AND watch_id = :watchId ORDER BY found_at DESC LIMIT :limit")
    fun getQueuedFindingsByWatchFlow(watchId: Long, limit: Int = 200): Flow<List<Finding>>

    @Query("SELECT * FROM findings WHERE ai_status = 'queued' ORDER BY found_at ASC")
    suspend fun getQueuedFindings(): List<Finding>

    @Query("SELECT COUNT(DISTINCT listing_id) FROM findings WHERE ai_status = 'queued'")
    fun getQueuedFindingsCountFlow(): Flow<Int>

    @Query("SELECT * FROM findings ORDER BY found_at DESC LIMIT :limit")
    suspend fun getAllFindings(limit: Int = 200): List<Finding>

    /**
     * Находки для бэкапа. Архив (rejected) и очередь ИИ (queued) в бэкап НЕ попадают:
     * архив — мусор по определению, очередь — временное состояние, которое
     * пересоздастся при следующем опросе.
     */
    @Query("SELECT * FROM findings WHERE ai_status IS NULL OR (ai_status != 'rejected' AND ai_status != 'queued') ORDER BY is_favorite DESC, found_at DESC LIMIT :limit")
    suspend fun getFindingsForBackup(limit: Int = 300): List<Finding>

    @Query("SELECT COUNT(DISTINCT listing_id) FROM findings WHERE ai_status = 'rejected'")
    fun getRejectedFindingsCountFlow(): Flow<Int>

    @Query("SELECT * FROM findings WHERE ((ai_status != 'rejected' AND ai_status != 'queued') OR ai_status IS NULL) ORDER BY found_at DESC LIMIT :limit")
    suspend fun getActiveFindings(limit: Int = 200): List<Finding>

    @Query("SELECT * FROM findings WHERE ai_status = 'rejected' ORDER BY found_at DESC LIMIT :limit")
    suspend fun getRejectedFindings(limit: Int = 200): List<Finding>

    @Query("SELECT * FROM findings WHERE ai_status = 'queued' ORDER BY found_at DESC LIMIT :limit")
    suspend fun getQueuedFindingsList(limit: Int = 200): List<Finding>

    @Query("SELECT * FROM findings WHERE id = :id")
    suspend fun getFindingById(id: Long): Finding?

    @Query("SELECT * FROM findings WHERE id = :id LIMIT 1")
    fun getFindingByIdFlow(id: Long): Flow<Finding?>

    @Query("SELECT * FROM findings WHERE listing_id = :listingId LIMIT 1")
    suspend fun getFindingByListingId(listingId: Long): Finding?

    /** Все копии одного объявления (по одному на каждый радар). */
    @Query("SELECT * FROM findings WHERE listing_id = :listingId")
    suspend fun getFindingsByListingId(listingId: Long): List<Finding>

    @Query("SELECT * FROM findings WHERE watch_id = :watchId AND listing_id = :listingId LIMIT 1")
    suspend fun getFindingByWatchAndListing(watchId: Long, listingId: Long): Finding?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFinding(finding: Finding): Long

    @Query("DELETE FROM findings WHERE id = :id")
    suspend fun deleteFinding(id: Long)

    @Query("DELETE FROM findings WHERE listing_id = :listingId")
    suspend fun deleteFindingByListingId(listingId: Long)

    @Query("DELETE FROM findings")
    suspend fun clearAllFindings()

    @Query("DELETE FROM findings WHERE ai_status = 'rejected'")
    suspend fun clearRejectedFindings()

    @Query("DELETE FROM findings WHERE ai_status = 'queued'")
    suspend fun clearQueuedFindings()

    @Query("UPDATE findings SET is_read = :isRead WHERE id = :id")
    suspend fun markAsRead(id: Long, isRead: Boolean = true)

    /** Помечает прочитанными все копии объявления, найденные разными радарами. */
    @Query("UPDATE findings SET is_read = :isRead WHERE listing_id = :listingId")
    suspend fun markAsReadByListingId(listingId: Long, isRead: Boolean = true)

    @Query("UPDATE findings SET is_read = 1 WHERE is_read = 0 AND ((ai_status != 'rejected' AND ai_status != 'queued') OR ai_status IS NULL)")
    suspend fun markAllAsRead()

    @Query("UPDATE findings SET is_favorite = :isFavorite WHERE id = :id")
    suspend fun setFavorite(id: Long, isFavorite: Boolean)

    /** Избранное для объявления, найденного несколькими радарами. */
    @Query("UPDATE findings SET is_favorite = :isFavorite WHERE listing_id = :listingId")
    suspend fun setFavoriteByListingId(listingId: Long, isFavorite: Boolean)

    @Query("SELECT COUNT(*) FROM findings")
    suspend fun getTotalCount(): Int

    @Query("SELECT COUNT(DISTINCT listing_id) FROM findings WHERE is_read = 0 AND ((ai_status != 'rejected' AND ai_status != 'queued') OR ai_status IS NULL)")
    fun getUnreadCountFlow(): Flow<Int>

    @Query("SELECT COUNT(DISTINCT listing_id) FROM findings WHERE watch_id = :watchId AND ((ai_status != 'rejected' AND ai_status != 'queued') OR ai_status IS NULL)")
    fun getFindingsCountByWatchFlow(watchId: Long): Flow<Int>

    @Query("SELECT COUNT(DISTINCT listing_id) FROM findings WHERE watch_id = :watchId AND ((ai_status != 'rejected' AND ai_status != 'queued') OR ai_status IS NULL)")
    suspend fun getFindingsCountByWatch(watchId: Long): Int

    @Query("DELETE FROM findings WHERE watch_id = :watchId")
    suspend fun deleteByWatchId(watchId: Long)

    @Update
    suspend fun updateFinding(finding: Finding)
}
