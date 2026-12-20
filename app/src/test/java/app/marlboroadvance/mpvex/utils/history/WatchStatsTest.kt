package app.marlboroadvance.mpvex.utils.history

import app.marlboroadvance.mpvex.database.entities.WatchSessionEntity
import app.marlboroadvance.mpvex.ui.player.WatchTimeTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class WatchStatsTest {

  private val zone = ZoneId.of("Asia/Shanghai")

  @Test
  fun tracker_excludesPauseBufferingAndBackgroundWhenDisabled() {
    var monoMs = 1_000L
    var wallMs = 1_766_145_600_000L // fixed anchor
    val tracker = WatchTimeTracker(
      monotonicNowMs = { monoMs },
      wallClockNowMs = { wallMs },
    )
    tracker.enabled = true
    tracker.countBackground = false
    tracker.useSpeedAdjusted = false

    tracker.startSession(
      mediaKey = "/Movies/S01E01.mkv",
      videoTitle = "S01E01.mkv",
      filePath = "/Movies/Show/S01E01.mkv",
      videoDurationMs = 100_000L,
      initialSpeed = 1.5,
      isCurrentlyPaused = false,
    )

    // 正常播放 10 秒
    monoMs += 10_000L
    wallMs += 10_000L
    tracker.onPauseChanged(true)

    // 暂停 30 秒不应计入
    monoMs += 30_000L
    wallMs += 30_000L
    tracker.onPauseChanged(false)

    // 播放 5 秒后开始缓冲
    monoMs += 5_000L
    wallMs += 5_000L
    tracker.onBufferingChanged(true)

    // 缓冲 20 秒不应计入
    monoMs += 20_000L
    wallMs += 20_000L
    tracker.onBufferingChanged(false)

    // 切后台（countBackground = false）15 秒不应计入
    tracker.onForegroundChanged(false)
    monoMs += 15_000L
    wallMs += 15_000L
    tracker.onForegroundChanged(true)

    // 播放 5 秒
    monoMs += 5_000L
    wallMs += 5_000L

    val saved = tracker.finishSession()
    assertNotNull(saved)
    assertEquals(20_000L, saved!!.watchedDurationMs)
    assertEquals("Show", saved.folderName)
    assertEquals(1.5, saved.avgSpeed, 0.01)
    assertFalse(saved.completed)
  }

  @Test
  fun tracker_supportsSpeedAdjustedModeAndShortSessionFilter() {
    var monoMs = 0L
    val tracker = WatchTimeTracker(monotonicNowMs = { monoMs }, wallClockNowMs = { 1_766_145_600_000L })
    tracker.useSpeedAdjusted = true

    // 短于 3 秒的误触会话应被过滤
    tracker.startSession("short", "short.mkv", "/Movies/short.mkv")
    monoMs += 1_000L
    assertNull(tracker.finishSession())

    // 2.0x 倍速播放 10 秒 -> 按倍速折算应为 20 秒
    tracker.startSession("long", "long.mkv", "/Movies/long.mkv", videoDurationMs = 100_000L, initialSpeed = 2.0)
    monoMs += 10_000L
    tracker.updateVideoMeta(durationMs = 100_000L, positionMs = 95_000L, speed = 2.0)
    val saved = tracker.finishSession()
    assertNotNull(saved)
    assertEquals(20_000L, saved!!.watchedDurationMs)
    assertTrue(saved.completed)
  }

  @Test
  fun calculator_computesStreaksTrendsFoldersAndExports() {
    val today = LocalDate.of(2026, 12, 19)
    val nowMs = today.atTime(21, 0).atZone(zone).toInstant().toEpochMilli()

    fun makeSession(id: Long, date: LocalDate, hour: Int, key: String, folder: String, mins: Long, completed: Boolean): WatchSessionEntity {
      val startMs = date.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
      val durMs = mins * 60_000L
      return WatchSessionEntity(
        id = id,
        mediaKey = key,
        videoTitle = key.substringAfterLast('/'),
        folderName = folder,
        filePath = key,
        startTimeMs = startMs,
        endTimeMs = startMs + durMs,
        watchedDurationMs = durMs,
        videoDurationMs = durMs,
        avgSpeed = 1.0,
        completed = completed,
        dayKey = date.format(WatchStatsCalculator.DAY_KEY_FORMATTER),
        hourOfDay = hour,
      )
    }

    val sessions = listOf(
      makeSession(1, today, 20, "/Shows/EP1.mkv", "Shows", 60, true),
      makeSession(2, today.minusDays(1), 21, "/Shows/EP2.mkv", "Shows", 30, false),
      makeSession(3, today.minusDays(2), 22, "/Docs/Doc1.mkv", "Docs", 90, true),
      // 上周数据用于环比验证
      makeSession(4, today.minusDays(8), 20, "/Docs/Doc2.mkv", "Docs", 90, true),
    )

    val weekSnap = WatchStatsCalculator.compute(sessions, WatchStatsRange.WEEK, nowMs, zone)
    assertEquals(180 * 60_000L, weekSnap.totalDurationMs)
    assertEquals(100, weekSnap.deltaPercent) // 180 vs 90 -> +100%
    assertEquals(3, weekSnap.uniqueVideoCount)
    assertEquals(2, weekSnap.completedVideoCount)
    assertEquals(67, weekSnap.completionRatePercent)
    assertEquals(3, weekSnap.currentStreakDays)
    assertEquals(3, weekSnap.longestStreakDays)
    assertEquals(7, weekSnap.trendBars.size)
    assertEquals(84, weekSnap.heatmapDays.size)
    assertEquals(4, weekSnap.activeDaysInHeatmap) // today, -1, -2, -8 均在近 12 周内
    assertEquals(2, weekSnap.folderStats.size)
    assertEquals("Shows", weekSnap.folderStats[0].folderName)
    assertEquals(50, weekSnap.folderStats[0].sharePercent)

    val csv = WatchStatsCalculator.exportToCsv(sessions)
    assertTrue(csv.contains("videoTitle,folderName"))
    assertTrue(csv.contains("\"EP1.mkv\""))

    val json = WatchStatsCalculator.exportToJson(sessions)
    assertTrue(json.contains("\"videoTitle\":\"EP1.mkv\""))
    assertTrue(json.contains("\"watchedDurationMs\":3600000"))
  }

  @Test
  fun formatAndFolderName_produceReadableOutput() {
    assertEquals("0m", WatchStatsCalculator.formatDurationCompact(0L))
    assertEquals("< 1m", WatchStatsCalculator.formatDurationCompact(20_000L))
    assertEquals("45m", WatchStatsCalculator.formatDurationCompact(45 * 60_000L))
    assertEquals("2h", WatchStatsCalculator.formatDurationCompact(120 * 60_000L))
    assertEquals("2h 15m", WatchStatsCalculator.formatDurationCompact(135 * 60_000L))
    assertEquals("Network Streams", WatchStatsCalculator.extractFolderName("https://example.com/v.mp4", "v.mp4"))
    assertEquals("SMB / WebDAV", WatchStatsCalculator.extractFolderName("smb://nas/movies/a.mkv", "a.mkv"))
    assertEquals("External Files", WatchStatsCalculator.extractFolderName("content://media/external/video/media/1", "a.mkv"))
  }

  @Test
  fun mergeImportedSessions_deduplicatesAndKeepsLongerDuration() {
    fun row(id: Long, key: String, startMs: Long, durMs: Long, completed: Boolean = false) = WatchSessionEntity(
      id = id,
      mediaKey = key,
      videoTitle = key.substringAfterLast('/'),
      folderName = "Movies",
      filePath = key,
      startTimeMs = startMs,
      endTimeMs = startMs + durMs,
      watchedDurationMs = durMs,
      videoDurationMs = durMs,
      avgSpeed = 1.0,
      completed = completed,
      dayKey = "2026-12-20",
      hourOfDay = 20,
    )

    val existing = listOf(
      row(10L, "/Movies/A.mkv", 1_000L, 60_000L),
      row(11L, "/Movies/B.mkv", 2_000L, 120_000L),
    )
    val imported = listOf(
      row(99L, "/Movies/A.mkv", 1_000L, 60_000L), // exact duplicate -> skip
      row(98L, "/Movies/B.mkv", 2_000L, 180_000L, completed = true), // longer -> update keeping id=11
      row(97L, "/Movies/C.mkv", 3_000L, 45_000L), // new -> insert with id=0
    )

    val result = WatchStatsCalculator.mergeImportedSessions(existing, imported)
    assertEquals(1, result.skippedCount)
    assertEquals(2, result.toUpsert.size)

    val updatedB = result.toUpsert.first { it.mediaKey == "/Movies/B.mkv" }
    assertEquals(11L, updatedB.id)
    assertEquals(180_000L, updatedB.watchedDurationMs)
    assertTrue(updatedB.completed)

    val newC = result.toUpsert.first { it.mediaKey == "/Movies/C.mkv" }
    assertEquals(0L, newC.id)
    assertEquals(45_000L, newC.watchedDurationMs)
  }
}
