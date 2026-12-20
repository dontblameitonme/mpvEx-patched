package app.marlboroadvance.mpvex.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import app.marlboroadvance.mpvex.database.entities.WatchSessionEntity
import kotlinx.coroutines.flow.Flow

/**
 * [Patch Watch-Stats] 观看会话数据访问对象。
 */
@Dao
interface WatchSessionDao {
  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(session: WatchSessionEntity): Long

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insertAll(sessions: List<WatchSessionEntity>)

  @Query("SELECT * FROM watch_sessions ORDER BY startTimeMs DESC")
  fun observeAllSessions(): Flow<List<WatchSessionEntity>>

  @Query("SELECT * FROM watch_sessions ORDER BY startTimeMs DESC")
  suspend fun getAllSessions(): List<WatchSessionEntity>

  @Query("SELECT COALESCE(SUM(watchedDurationMs), 0) FROM watch_sessions")
  fun observeTotalDurationMs(): Flow<Long>

  @Query("DELETE FROM watch_sessions")
  suspend fun clearAll()
}
