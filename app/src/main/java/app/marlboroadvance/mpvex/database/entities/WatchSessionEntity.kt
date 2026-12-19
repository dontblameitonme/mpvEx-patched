package app.marlboroadvance.mpvex.database.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * [Patch Watch-Stats] 单次有效观看会话记录。
 * 仅累计实际播放时长（暂停、缓冲、拖动跳过不计入）。
 */
@Entity(
  tableName = "watch_sessions",
  indices = [
    Index(value = ["dayKey"]),
    Index(value = ["mediaKey"]),
    Index(value = ["startTimeMs"]),
  ],
)
data class WatchSessionEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val mediaKey: String,
  val videoTitle: String,
  val folderName: String,
  val filePath: String,
  val startTimeMs: Long,
  val endTimeMs: Long,
  val watchedDurationMs: Long,
  val videoDurationMs: Long = 0L,
  val avgSpeed: Double = 1.0,
  val completed: Boolean = false,
  val dayKey: String, // yyyy-MM-dd (local timezone)
  val hourOfDay: Int, // 0..23 (local timezone)
)
