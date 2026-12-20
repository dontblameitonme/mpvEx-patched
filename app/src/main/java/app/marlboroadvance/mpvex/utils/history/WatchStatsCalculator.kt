package app.marlboroadvance.mpvex.utils.history

import app.marlboroadvance.mpvex.database.entities.WatchSessionEntity
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToInt

/**
 * [Patch Watch-Stats] 观看时长统计聚合计算、格式化与导出工具（纯 Kotlin，可直接进行 JVM 单元测试）。
 */
enum class WatchStatsRange(val label: String) {
  TODAY("Today"),
  WEEK("Week"),
  MONTH("Month"),
  YEAR("Year"),
  ALL("All"),
}

data class WatchTrendBar(
  val key: String,
  val durationMs: Long,
  val sessionCount: Int,
  val items: List<Pair<String, Long>>, // (videoTitle, totalMs)
)

data class WatchHeatmapDay(
  val date: LocalDate,
  val dayKey: String,
  val durationMs: Long,
)

data class FolderWatchStat(
  val folderName: String,
  val durationMs: Long,
  val videoCount: Int,
  val completedVideoCount: Int,
  val sharePercent: Int,
)

data class VideoWatchStat(
  val mediaKey: String,
  val videoTitle: String,
  val folderName: String,
  val durationMs: Long,
  val watchCount: Int,
  val completed: Boolean,
  val lastWatchedMs: Long,
)

data class WatchStatsSnapshot(
  val range: WatchStatsRange,
  val rangeLabel: String,
  val totalDurationMs: Long,
  val deltaPercent: Int?, // null when no baseline (ALL or zero previous)
  val uniqueVideoCount: Int,
  val completedVideoCount: Int,
  val completionRatePercent: Int,
  val dailyAvgMs: Long,
  val peakLabel: String,
  val peakDurationMs: Long,
  val currentStreakDays: Int,
  val longestStreakDays: Int,
  val avgSpeed: Double,
  val trendBars: List<WatchTrendBar>,
  val heatmapDays: List<WatchHeatmapDay>, // 84 days (12 weeks)
  val activeDaysInHeatmap: Int,
  val hourlyDistributionMs: LongArray, // size 24
  val peakHourRangeLabel: String,
  val folderStats: List<FolderWatchStat>,
  val videoStats: List<VideoWatchStat>,
  val sessionsInRange: List<WatchSessionEntity>,
)

object WatchStatsCalculator {
  val DAY_KEY_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)

  fun toDayKey(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String =
    Instant.ofEpochMilli(epochMs).atZone(zoneId).toLocalDate().format(DAY_KEY_FORMATTER)

  fun toHourOfDay(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): Int =
    Instant.ofEpochMilli(epochMs).atZone(zoneId).hour

  fun extractFolderName(filePath: String, videoTitle: String): String {
    val trimmed = filePath.trim()
    val lower = trimmed.lowercase(Locale.ROOT)
    return when {
      lower.startsWith("http://") || lower.startsWith("https://") ||
        lower.startsWith("rtsp://") || lower.startsWith("rtmp://") -> "Network Streams"
      lower.startsWith("smb://") || lower.startsWith("ftp://") ||
        lower.startsWith("webdav://") || lower.startsWith("dav://") -> "SMB / WebDAV"
      lower.startsWith("content://") -> "External Files"
      trimmed.contains('/') || trimmed.contains('\\') -> {
        val normalized = trimmed.replace('\\', '/')
        val parent = File(normalized).parentFile?.name?.trim()
        if (!parent.isNullOrBlank()) parent else "Other"
      }
      else -> if (videoTitle.contains("http", ignoreCase = true)) "Network Streams" else "Local Videos"
    }
  }

  fun formatDurationCompact(ms: Long): String {
    val safeMs = ms.coerceAtLeast(0L)
    if (safeMs == 0L) return "0m"
    val totalMinutes = safeMs / 60_000L
    if (totalMinutes == 0L) return "< 1m"
    val hours = totalMinutes / 60L
    val mins = totalMinutes % 60L
    return when {
      hours == 0L -> "${mins}m"
      mins == 0L -> "${hours}h"
      else -> "${hours}h ${mins}m"
    }
  }

  fun formatDurationShortAxis(ms: Long): String {
    val safeMs = ms.coerceAtLeast(0L)
    if (safeMs <= 0L) return ""
    val mins = safeMs / 60_000.0
    return if (mins >= 60.0) {
      val h = mins / 60.0
      if (h >= 10.0) "${h.roundToInt()}h" else String.format(Locale.US, "%.1fh", h).replace(".0h", "h")
    } else {
      "${mins.roundToInt().coerceAtLeast(1)}m"
    }
  }

  fun compute(
    allSessions: List<WatchSessionEntity>,
    range: WatchStatsRange,
    nowMs: Long = System.currentTimeMillis(),
    zoneId: ZoneId = ZoneId.systemDefault(),
  ): WatchStatsSnapshot {
    val today = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
    val validSessions = allSessions.filter { it.watchedDurationMs > 0L }

    fun sessionDate(s: WatchSessionEntity): LocalDate =
      runCatching { LocalDate.parse(s.dayKey, DAY_KEY_FORMATTER) }
        .getOrElse { Instant.ofEpochMilli(s.startTimeMs).atZone(zoneId).toLocalDate() }

    val (startDate, endDate, prevStartDate, prevEndDate, rangeLabel) = when (range) {
      WatchStatsRange.TODAY -> RangeBounds(
        start = today,
        end = today,
        prevStart = today.minusDays(1),
        prevEnd = today.minusDays(1),
        label = today.format(DAY_KEY_FORMATTER),
      )
      WatchStatsRange.WEEK -> {
        val start = today.minusDays(6)
        RangeBounds(
          start = start,
          end = today,
          prevStart = start.minusDays(7),
          prevEnd = start.minusDays(1),
          label = "${start.format(DateTimeFormatter.ofPattern("MM-dd"))} ~ ${today.format(DateTimeFormatter.ofPattern("MM-dd"))}",
        )
      }
      WatchStatsRange.MONTH -> {
        val start = today.withDayOfMonth(1)
        val prevEnd = start.minusDays(1)
        val prevStart = prevEnd.withDayOfMonth(1)
        RangeBounds(
          start = start,
          end = today,
          prevStart = prevStart,
          prevEnd = prevEnd,
          label = today.format(DateTimeFormatter.ofPattern("MMM yyyy", Locale.US)),
        )
      }
      WatchStatsRange.YEAR -> {
        val start = today.withDayOfYear(1)
        RangeBounds(
          start = start,
          end = today,
          prevStart = start.minusYears(1),
          prevEnd = today.minusYears(1),
          label = "${today.year}",
        )
      }
      WatchStatsRange.ALL -> {
        val earliest = validSessions.minOfOrNull { sessionDate(it) } ?: today
        RangeBounds(
          start = earliest,
          end = today,
          prevStart = null,
          prevEnd = null,
          label = "All Time",
        )
      }
    }

    val sessionsInRange = validSessions.filter {
      val d = sessionDate(it)
      !d.isBefore(startDate) && !d.isAfter(endDate)
    }.sortedByDescending { it.startTimeMs }

    val totalDurationMs = sessionsInRange.sumOf { it.watchedDurationMs }
    val prevTotalMs = if (prevStartDate != null && prevEndDate != null) {
      validSessions.filter {
        val d = sessionDate(it)
        !d.isBefore(prevStartDate) && !d.isAfter(prevEndDate)
      }.sumOf { it.watchedDurationMs }
    } else {
      0L
    }
    val deltaPercent = if (range == WatchStatsRange.ALL || prevTotalMs <= 0L) {
      null
    } else {
      (((totalDurationMs - prevTotalMs).toDouble() / prevTotalMs) * 100.0).roundToInt()
    }

    val byVideo = sessionsInRange.groupBy { it.mediaKey }
    val uniqueVideoCount = byVideo.size
    val completedVideoCount = byVideo.values.count { list -> list.any { it.completed } }
    val completionRate = if (uniqueVideoCount > 0) {
      ((completedVideoCount.toDouble() / uniqueVideoCount) * 100.0).roundToInt()
    } else {
      0
    }

    val daySpan = (ChronoUnit.DAYS.between(startDate, endDate).toInt() + 1).coerceAtLeast(1)
    val dailyAvgMs = totalDurationMs / daySpan

    val totalWeightMs = sessionsInRange.sumOf { it.watchedDurationMs }.coerceAtLeast(1L)
    val avgSpeed = if (sessionsInRange.isEmpty()) {
      1.0
    } else {
      sessionsInRange.sumOf { it.avgSpeed.coerceIn(0.25, 4.0) * it.watchedDurationMs } / totalWeightMs
    }

    val (currentStreak, longestStreak) = computeStreaks(validSessions.map { sessionDate(it) }.toSet(), today)
    val trendBars = buildTrendBars(sessionsInRange, range, startDate, endDate, ::sessionDate)
    val peakBar = trendBars.maxByOrNull { it.durationMs }
    val peakLabel = peakBar?.takeIf { it.durationMs > 0L }?.key ?: "-"
    val peakDurationMs = peakBar?.durationMs ?: 0L

    // 近 12 周活跃热力图（始终基于全部有效会话计算）
    val durationByDayKey = validSessions.groupBy { it.dayKey }
      .mapValues { (_, list) -> list.sumOf { it.watchedDurationMs } }
    val heatmapStart = today.minusDays(83)
    val heatmapDays = (0L..83L).map { offset ->
      val d = heatmapStart.plusDays(offset)
      val key = d.format(DAY_KEY_FORMATTER)
      WatchHeatmapDay(d, key, durationByDayKey[key] ?: 0L)
    }
    val activeDaysInHeatmap = heatmapDays.count { it.durationMs > 0L }

    // 24 小时时段分布（基于当前周期内的会话）
    val hourly = LongArray(24)
    for (s in sessionsInRange) {
      val h = s.hourOfDay.coerceIn(0, 23)
      hourly[h] += s.watchedDurationMs
    }
    val peakHourRangeLabel = computePeakHourRange(hourly)

    // 按文件夹/剧集统计
    val folderStats = sessionsInRange
      .groupBy { it.folderName.ifBlank { "Other" } }
      .map { (folder, list) ->
        val folderMs = list.sumOf { it.watchedDurationMs }
        val videosInFolder = list.groupBy { it.mediaKey }
        val share = if (totalDurationMs > 0L) {
          ((folderMs.toDouble() / totalDurationMs) * 100.0).roundToInt()
        } else {
          0
        }
        FolderWatchStat(
          folderName = folder,
          durationMs = folderMs,
          videoCount = videosInFolder.size,
          completedVideoCount = videosInFolder.values.count { v -> v.any { it.completed } },
          sharePercent = share,
        )
      }
      .sortedByDescending { it.durationMs }

    // 按视频累计时长排行
    val videoStats = byVideo.map { (key, list) ->
      val latest = list.maxByOrNull { it.startTimeMs } ?: list.first()
      VideoWatchStat(
        mediaKey = key,
        videoTitle = latest.videoTitle,
        folderName = latest.folderName,
        durationMs = list.sumOf { it.watchedDurationMs },
        watchCount = list.size,
        completed = list.any { it.completed },
        lastWatchedMs = latest.endTimeMs,
      )
    }.sortedByDescending { it.durationMs }

    return WatchStatsSnapshot(
      range = range,
      rangeLabel = rangeLabel,
      totalDurationMs = totalDurationMs,
      deltaPercent = deltaPercent,
      uniqueVideoCount = uniqueVideoCount,
      completedVideoCount = completedVideoCount,
      completionRatePercent = completionRate,
      dailyAvgMs = dailyAvgMs,
      peakLabel = peakLabel,
      peakDurationMs = peakDurationMs,
      currentStreakDays = currentStreak,
      longestStreakDays = longestStreak,
      avgSpeed = avgSpeed,
      trendBars = trendBars,
      heatmapDays = heatmapDays,
      activeDaysInHeatmap = activeDaysInHeatmap,
      hourlyDistributionMs = hourly,
      peakHourRangeLabel = peakHourRangeLabel,
      folderStats = folderStats,
      videoStats = videoStats,
      sessionsInRange = sessionsInRange,
    )
  }

  private data class RangeBounds(
    val start: LocalDate,
    val end: LocalDate,
    val prevStart: LocalDate?,
    val prevEnd: LocalDate?,
    val label: String,
  )

  private fun computeStreaks(activeDates: Set<LocalDate>, today: LocalDate): Pair<Int, Int> {
    if (activeDates.isEmpty()) return 0 to 0

    // 当前连续天数：如果今天没看但昨天看了，仍算延续到昨天的连续记录
    var current = 0
    var cursor = when {
      today in activeDates -> today
      today.minusDays(1) in activeDates -> today.minusDays(1)
      else -> null
    }
    while (cursor != null && cursor in activeDates) {
      current++
      cursor = cursor.minusDays(1)
    }

    val sorted = activeDates.sorted()
    var longest = 1
    var run = 1
    for (i in 1 until sorted.size) {
      if (ChronoUnit.DAYS.between(sorted[i - 1], sorted[i]) == 1L) {
        run++
        if (run > longest) longest = run
      } else {
        run = 1
      }
    }
    return current to longest
  }

  private fun buildTrendBars(
    sessions: List<WatchSessionEntity>,
    range: WatchStatsRange,
    startDate: LocalDate,
    endDate: LocalDate,
    sessionDate: (WatchSessionEntity) -> LocalDate,
  ): List<WatchTrendBar> {
    return when (range) {
      WatchStatsRange.TODAY -> {
        val buckets = listOf(
          "00-08" to (0..7),
          "08-12" to (8..11),
          "12-14" to (12..13),
          "14-18" to (14..17),
          "18-21" to (18..20),
          "21-24" to (21..23),
        )
        buckets.map { (label, hours) ->
          makeBar(label, sessions.filter { it.hourOfDay in hours })
        }
      }
      WatchStatsRange.WEEK -> {
        val weekLabels = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        val byDate = sessions.groupBy { sessionDate(it) }
        (0L..6L).map { offset ->
          val d = startDate.plusDays(offset)
          val label = weekLabels[(d.dayOfWeek.value - 1).coerceIn(0, 6)]
          makeBar(label, byDate[d].orEmpty())
        }
      }
      WatchStatsRange.MONTH -> {
        val totalDays = endDate.dayOfMonth
        val maxWeek = ((totalDays - 1) / 7) + 1
        (1..maxWeek).map { weekIdx ->
          val wStart = (weekIdx - 1) * 7 + 1
          val wEnd = (weekIdx * 7).coerceAtMost(totalDays)
          val matched = sessions.filter { sessionDate(it).dayOfMonth in wStart..wEnd }
          makeBar("W$weekIdx", matched)
        }
      }
      WatchStatsRange.YEAR -> {
        val monthLabels = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        val byMonth = sessions.groupBy { sessionDate(it).monthValue }
        (1..12).map { m ->
          makeBar(monthLabels[m - 1], byMonth[m].orEmpty())
        }
      }
      WatchStatsRange.ALL -> {
        val byYear = sessions.groupBy { sessionDate(it).year }.toSortedMap()
        if (byYear.isEmpty()) {
          listOf(makeBar(endDate.year.toString(), emptyList()))
        } else {
          byYear.map { (year, list) -> makeBar(year.toString(), list) }
        }
      }
    }
  }

  private fun makeBar(label: String, list: List<WatchSessionEntity>): WatchTrendBar {
    val total = list.sumOf { it.watchedDurationMs }
    val items = list.groupBy { it.videoTitle }
      .map { (title, vList) -> title to vList.sumOf { it.watchedDurationMs } }
      .sortedByDescending { it.second }
      .take(5)
    return WatchTrendBar(
      key = label,
      durationMs = total,
      sessionCount = list.size,
      items = items,
    )
  }

  private fun computePeakHourRange(hourly: LongArray): String {
    if (hourly.all { it == 0L }) return "No data"
    var bestStart = 0
    var bestSum = -1L
    for (start in 0..21) {
      val sum = hourly[start] + hourly[start + 1] + hourly[start + 2]
      if (sum > bestSum) {
        bestSum = sum
        bestStart = start
      }
    }
    return String.format(Locale.US, "%02d:00 – %02d:00", bestStart, bestStart + 3)
  }

  fun exportToCsv(sessions: List<WatchSessionEntity>): String {
    val sb = StringBuilder()
    sb.appendLine("id,date,hour,videoTitle,folderName,watchedDurationMs,videoDurationMs,avgSpeed,completed,filePath")
    for (s in sessions) {
      sb.append(s.id).append(',')
        .append(csvEscape(s.dayKey)).append(',')
        .append(s.hourOfDay).append(',')
        .append(csvEscape(s.videoTitle)).append(',')
        .append(csvEscape(s.folderName)).append(',')
        .append(s.watchedDurationMs).append(',')
        .append(s.videoDurationMs).append(',')
        .append(String.format(Locale.US, "%.2f", s.avgSpeed)).append(',')
        .append(s.completed).append(',')
        .append(csvEscape(s.filePath))
        .append('\n')
    }
    return sb.toString()
  }

  fun exportToJson(sessions: List<WatchSessionEntity>): String {
    val sb = StringBuilder()
    sb.append("[\n")
    sessions.forEachIndexed { idx, s ->
      sb.append("  {")
      sb.append("\"dayKey\":\"").append(jsonEscape(s.dayKey)).append("\",")
      sb.append("\"hourOfDay\":").append(s.hourOfDay).append(',')
      sb.append("\"videoTitle\":\"").append(jsonEscape(s.videoTitle)).append("\",")
      sb.append("\"folderName\":\"").append(jsonEscape(s.folderName)).append("\",")
      sb.append("\"watchedDurationMs\":").append(s.watchedDurationMs).append(',')
      sb.append("\"videoDurationMs\":").append(s.videoDurationMs).append(',')
      sb.append("\"avgSpeed\":").append(String.format(Locale.US, "%.2f", s.avgSpeed)).append(',')
      sb.append("\"completed\":").append(s.completed).append(',')
      sb.append("\"startTimeMs\":").append(s.startTimeMs).append(',')
      sb.append("\"endTimeMs\":").append(s.endTimeMs)
      sb.append('}')
      if (idx < sessions.lastIndex) sb.append(',')
      sb.append('\n')
    }
    sb.append("]\n")
    return sb.toString()
  }

  data class MergeResult(
    val toUpsert: List<WatchSessionEntity>,
    val skippedCount: Int,
  )

  /**
   * [Patch Watch-Stats] 备份导入去重合并策略：
   * 以 `(mediaKey, startTimeMs)` 作为会话唯一标识：
   * - 本地不存在：新增插入（id = 0，交给 Room 自增）；
   * - 本地已存在且导入记录的 watchedDurationMs 更大：保留本地 id 并更新该记录；
   * - 本地已存在且时长相同或更短：跳过，避免重复导入导致总时长翻倍。
   */
  fun mergeImportedSessions(
    existing: List<WatchSessionEntity>,
    imported: List<WatchSessionEntity>,
  ): MergeResult {
    val existingByKey = existing.associateBy { it.mediaKey to it.startTimeMs }.toMutableMap()
    val toUpsert = mutableListOf<WatchSessionEntity>()
    var skipped = 0

    for (candidate in imported) {
      if (candidate.watchedDurationMs <= 0L) {
        skipped++
        continue
      }
      val key = candidate.mediaKey to candidate.startTimeMs
      val current = existingByKey[key]
      when {
        current == null -> {
          val newRow = candidate.copy(id = 0L)
          toUpsert.add(newRow)
          existingByKey[key] = newRow
        }
        candidate.watchedDurationMs > current.watchedDurationMs -> {
          val updated = candidate.copy(id = current.id)
          toUpsert.add(updated)
          existingByKey[key] = updated
        }
        else -> skipped++
      }
    }
    return MergeResult(toUpsert = toUpsert, skippedCount = skipped)
  }

  private fun csvEscape(raw: String): String {
    val escaped = raw.replace("\"", "\"\"")
    return "\"$escaped\""
  }

  private fun jsonEscape(raw: String): String =
    raw.replace("\\", "\\\\")
      .replace("\"", "\\\"")
      .replace("\n", "\\n")
      .replace("\r", "\\r")
      .replace("\t", "\\t")
}
