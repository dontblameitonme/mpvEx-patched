package app.marlboroadvance.mpvex.ui.player

import app.marlboroadvance.mpvex.database.entities.WatchSessionEntity
import app.marlboroadvance.mpvex.utils.history.WatchStatsCalculator

/**
 * [Patch Watch-Stats] 播放器活跃观看时长追踪器（纯状态机，使用单调时钟避免系统时间跳变导致误计）。
 *
 * 计时规则：
 * - 仅在 enabled == true && isPlaying && !isBuffering && (isForeground || countBackground) 时累计时长；
 * - 支持「按真实流逝时间」或「按倍速折算的视频进度时间」两种口径；
 * - 过滤小于 3 秒的误触短会话，避免污染历史统计。
 */
class WatchTimeTracker(
  private val monotonicNowMs: () -> Long,
  private val wallClockNowMs: () -> Long = { System.currentTimeMillis() },
) {
  companion object {
    const val MIN_PERSIST_DURATION_MS = 3_000L
    private const val MAX_SINGLE_TICK_MS = 120_000L // 防止进程挂起恢复时单次跃迁过大
  }

  private data class ActiveSession(
    var dbId: Long = 0L,
    val mediaKey: String,
    val videoTitle: String,
    val folderName: String,
    val filePath: String,
    val startWallMs: Long,
    val dayKey: String,
    val hourOfDay: Int,
    var watchedMs: Long = 0L,
    var videoDurationMs: Long = 0L,
    var lastSpeed: Double = 1.0,
    var weightedSpeedSum: Double = 0.0,
    var speedWeightMs: Long = 0L,
    var completed: Boolean = false,
  )

  private var session: ActiveSession? = null
  private var lastTickMs: Long? = null

  var enabled: Boolean = true
  var countBackground: Boolean = true
  var useSpeedAdjusted: Boolean = false

  private var isPlaying: Boolean = false
  private var isBuffering: Boolean = false
  private var isForeground: Boolean = true
  private var currentSpeed: Double = 1.0

  private fun isCurrentlyCounting(): Boolean =
    session != null && enabled && isPlaying && !isBuffering && (isForeground || countBackground)

  /** 切换或开始播放新视频；返回需要落盘保存的上一条会话（若有）。 */
  @Synchronized
  fun startSession(
    mediaKey: String,
    videoTitle: String,
    filePath: String,
    videoDurationMs: Long = 0L,
    initialSpeed: Double = 1.0,
    isCurrentlyPaused: Boolean = false,
  ): WatchSessionEntity? {
    val previous = finishSession()
    val nowWall = wallClockNowMs()
    currentSpeed = initialSpeed.coerceIn(0.25, 4.0)
    isPlaying = !isCurrentlyPaused
    isBuffering = false
    session = ActiveSession(
      mediaKey = mediaKey,
      videoTitle = videoTitle,
      folderName = WatchStatsCalculator.extractFolderName(filePath, videoTitle),
      filePath = filePath,
      startWallMs = nowWall,
      dayKey = WatchStatsCalculator.toDayKey(nowWall),
      hourOfDay = WatchStatsCalculator.toHourOfDay(nowWall),
      videoDurationMs = videoDurationMs.coerceAtLeast(0L),
      lastSpeed = currentSpeed,
    )
    lastTickMs = if (isCurrentlyCounting()) monotonicNowMs() else null
    return previous
  }

  @Synchronized
  fun onPauseChanged(paused: Boolean) {
    accrueNow()
    isPlaying = !paused
    lastTickMs = if (isCurrentlyCounting()) monotonicNowMs() else null
  }

  @Synchronized
  fun onBufferingChanged(buffering: Boolean) {
    accrueNow()
    isBuffering = buffering
    lastTickMs = if (isCurrentlyCounting()) monotonicNowMs() else null
  }

  @Synchronized
  fun onForegroundChanged(foreground: Boolean) {
    accrueNow()
    isForeground = foreground
    lastTickMs = if (isCurrentlyCounting()) monotonicNowMs() else null
  }

  @Synchronized
  fun onSpeedChanged(speed: Double) {
    accrueNow()
    val safeSpeed = speed.coerceIn(0.25, 4.0)
    currentSpeed = safeSpeed
    session?.lastSpeed = safeSpeed
    lastTickMs = if (isCurrentlyCounting()) monotonicNowMs() else null
  }

  @Synchronized
  fun updateVideoMeta(durationMs: Long, positionMs: Long? = null, speed: Double? = null) {
    accrueNow()
    val s = session ?: return
    if (durationMs > 0L) s.videoDurationMs = durationMs
    if (speed != null) {
      val safeSpeed = speed.coerceIn(0.25, 4.0)
      currentSpeed = safeSpeed
      s.lastSpeed = safeSpeed
    }
    if (positionMs != null && s.videoDurationMs > 0L && positionMs.toDouble() / s.videoDurationMs >= 0.90) {
      s.completed = true
    }
    lastTickMs = if (isCurrentlyCounting()) monotonicNowMs() else null
  }

  @Synchronized
  fun markCompleted() {
    accrueNow()
    session?.completed = true
  }

  /** 生成当前会话的持久化快照（若尚未达到最小时长阈值则返回 null）。 */
  @Synchronized
  fun snapshotForPersist(): WatchSessionEntity? {
    accrueNow()
    val s = session ?: return null
    if (s.watchedMs < MIN_PERSIST_DURATION_MS) return null
    val avgSpeed = if (s.speedWeightMs > 0L) s.weightedSpeedSum / s.speedWeightMs else s.lastSpeed
    return WatchSessionEntity(
      id = s.dbId,
      mediaKey = s.mediaKey,
      videoTitle = s.videoTitle,
      folderName = s.folderName,
      filePath = s.filePath,
      startTimeMs = s.startWallMs,
      endTimeMs = wallClockNowMs(),
      watchedDurationMs = s.watchedMs,
      videoDurationMs = s.videoDurationMs,
      avgSpeed = avgSpeed,
      completed = s.completed,
      dayKey = s.dayKey,
      hourOfDay = s.hourOfDay,
    )
  }

  /** 回写 Room insert 返回的自增 ID，保证同一观看会话持续更新同一行记录而非重复插入。 */
  @Synchronized
  fun attachPersistedId(mediaKey: String, startWallMs: Long, id: Long) {
    val s = session ?: return
    if (s.mediaKey == mediaKey && s.startWallMs == startWallMs && id > 0L) {
      s.dbId = id
    }
  }

  @Synchronized
  fun finishSession(): WatchSessionEntity? {
    val snapshot = snapshotForPersist()
    session = null
    lastTickMs = null
    return snapshot
  }

  @Synchronized
  fun hasActiveSession(): Boolean = session != null

  private fun accrueNow() {
    val s = session ?: run {
      lastTickMs = null
      return
    }
    val prev = lastTickMs
    if (prev == null || !isCurrentlyCounting()) {
      lastTickMs = null
      return
    }
    val now = monotonicNowMs()
    val rawDelta = (now - prev).coerceIn(0L, MAX_SINGLE_TICK_MS)
    if (rawDelta > 0L) {
      val effectiveDelta = if (useSpeedAdjusted) {
        (rawDelta * currentSpeed).toLong()
      } else {
        rawDelta
      }
      s.watchedMs += effectiveDelta
      s.weightedSpeedSum += currentSpeed * rawDelta
      s.speedWeightMs += rawDelta
      lastTickMs = now
    }
  }
}
