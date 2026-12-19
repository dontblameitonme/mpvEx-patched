package app.marlboroadvance.mpvex.ui.preferences

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.marlboroadvance.mpvex.database.dao.WatchSessionDao
import app.marlboroadvance.mpvex.database.entities.WatchSessionEntity
import app.marlboroadvance.mpvex.preferences.AdvancedPreferences
import app.marlboroadvance.mpvex.preferences.preference.collectAsState
import app.marlboroadvance.mpvex.presentation.Screen
import app.marlboroadvance.mpvex.ui.utils.LocalBackStack
import app.marlboroadvance.mpvex.utils.history.FolderWatchStat
import app.marlboroadvance.mpvex.utils.history.VideoWatchStat
import app.marlboroadvance.mpvex.utils.history.WatchHeatmapDay
import app.marlboroadvance.mpvex.utils.history.WatchStatsCalculator
import app.marlboroadvance.mpvex.utils.history.WatchStatsRange
import app.marlboroadvance.mpvex.utils.history.WatchStatsSnapshot
import app.marlboroadvance.mpvex.utils.history.WatchTrendBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.koin.compose.koinInject
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class WatchDetailTab(val label: String) {
  FOLDERS("按文件夹/剧集"),
  VIDEOS("视频排行"),
  SESSIONS("观看记录"),
}

/**
 * [Patch Watch-Stats] 观看时长统计页面。
 * 入口位于设置页（PreferencesScreen）顶部区域。
 */
@Serializable
object WatchStatsScreen : Screen {
  @OptIn(ExperimentalMaterial3Api::class)
  @Composable
  override fun Content() {
    val context = LocalContext.current
    val backstack = LocalBackStack.current
    val scope = rememberCoroutineScope()

    val watchSessionDao = koinInject<WatchSessionDao>()
    val advancedPreferences = koinInject<AdvancedPreferences>()

    val allSessions by watchSessionDao.observeAllSessions().collectAsState(initial = emptyList())
    val statsEnabled by advancedPreferences.watchStatsEnabled.collectAsState()

    var selectedRange by remember { mutableStateOf(WatchStatsRange.WEEK) }
    var selectedDetailTab by remember { mutableStateOf(WatchDetailTab.FOLDERS) }
    var selectedBarIndex by remember { mutableIntStateOf(-1) }
    var selectedHeatmapDay by remember { mutableStateOf<WatchHeatmapDay?>(null) }

    var showSettingsDialog by remember { mutableStateOf(false) }
    var showClearConfirmDialog by remember { mutableStateOf(false) }

    val snapshot = remember(allSessions, selectedRange) {
      WatchStatsCalculator.compute(allSessions, selectedRange)
    }

    val effectiveBarIndex = remember(snapshot.trendBars, selectedBarIndex) {
      if (selectedBarIndex in snapshot.trendBars.indices) {
        selectedBarIndex
      } else {
        val peakIdx = snapshot.trendBars.indexOfFirst { it.durationMs == snapshot.peakDurationMs && it.durationMs > 0L }
        if (peakIdx >= 0) peakIdx else (snapshot.trendBars.lastIndex.coerceAtLeast(0))
      }
    }

    Scaffold(
      topBar = {
        TopAppBar(
          title = {
            Column {
              Text(
                text = "观看统计",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.primary,
              )
              Text(
                text = if (statsEnabled) "仅统计真实有效播放时长" else "统计已暂停记录",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          },
          navigationIcon = {
            IconButton(onClick = backstack::removeLastOrNull) {
              Icon(
                Icons.AutoMirrored.Outlined.ArrowBack,
                contentDescription = "返回",
                tint = MaterialTheme.colorScheme.secondary,
              )
            }
          },
          actions = {
            IconButton(onClick = { showSettingsDialog = true }) {
              Icon(
                Icons.Outlined.Settings,
                contentDescription = "统计设置",
                tint = MaterialTheme.colorScheme.secondary,
              )
            }
          },
        )
      },
    ) { padding ->
      LazyColumn(
        modifier = Modifier
          .fillMaxSize()
          .padding(padding),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        // 周期切换栏
        item {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            WatchStatsRange.entries.forEach { range ->
              FilterChip(
                selected = selectedRange == range,
                onClick = {
                  selectedRange = range
                  selectedBarIndex = -1
                },
                label = { Text(range.label) },
              )
            }
          }
          Spacer(modifier = Modifier.height(2.dp))
          Text(
            text = snapshot.rangeLabel,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }

        // 空状态提示（仍保留框架与设置功能）
        if (allSessions.isEmpty()) {
          item {
            Card(
              colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
              modifier = Modifier.fillMaxWidth(),
            ) {
              Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                Icon(
                  Icons.Outlined.BarChart,
                  contentDescription = null,
                  tint = MaterialTheme.colorScheme.primary,
                )
                Column {
                  Text(
                    text = "暂无观看统计记录",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                  )
                  Text(
                    text = "开始播放视频后会自动累计有效时长（暂停、缓冲和快进跳过不计入）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                }
              }
            }
          }
        }

        // 2x2 核心指标卡
        item {
          Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              KpiCard(
                title = "累计观看时长",
                value = WatchStatsCalculator.formatDurationCompact(snapshot.totalDurationMs),
                subtitle = snapshot.deltaPercent?.let { d ->
                  if (d >= 0) "较上周期 +$d%" else "较上周期 $d%"
                } ?: "当前统计区间累计",
                highlightPositive = (snapshot.deltaPercent ?: 0) > 0,
                modifier = Modifier.weight(1f),
              )
              KpiCard(
                title = "观看视频 / 完播",
                value = "${snapshot.uniqueVideoCount} / ${snapshot.completedVideoCount}",
                subtitle = "完播率 ${snapshot.completionRatePercent}%",
                modifier = Modifier.weight(1f),
              )
            }
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              KpiCard(
                title = "日均观看",
                value = WatchStatsCalculator.formatDurationCompact(snapshot.dailyAvgMs),
                subtitle = if (snapshot.peakDurationMs > 0L) {
                  "峰值 ${snapshot.peakLabel} · ${WatchStatsCalculator.formatDurationCompact(snapshot.peakDurationMs)}"
                } else {
                  "峰值暂无"
                },
                modifier = Modifier.weight(1f),
              )
              KpiCard(
                title = "连续观看",
                value = "${snapshot.currentStreakDays} 天",
                subtitle = "最长 ${snapshot.longestStreakDays} 天 · 均速 ${String.format(Locale.US, "%.2f", snapshot.avgSpeed)}x",
                modifier = Modifier.weight(1f),
              )
            }
          }
        }

        // 观看趋势柱状图
        item {
          WatchTrendCard(
            snapshot = snapshot,
            selectedBarIndex = effectiveBarIndex,
            onSelectBar = { selectedBarIndex = it },
          )
        }

        // 近 12 周活跃热力图
        item {
          WatchHeatmapCard(
            days = snapshot.heatmapDays,
            activeDays = snapshot.activeDaysInHeatmap,
            selectedDay = selectedHeatmapDay,
            onSelectDay = { selectedHeatmapDay = it },
          )
        }

        // 24 小时观看时段分布
        item {
          WatchHourlyCard(
            hourlyMs = snapshot.hourlyDistributionMs,
            peakHourRangeLabel = snapshot.peakHourRangeLabel,
          )
        }

        // 明细切换 Tab
        item {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            WatchDetailTab.entries.forEach { tab ->
              FilterChip(
                selected = selectedDetailTab == tab,
                onClick = { selectedDetailTab = tab },
                label = { Text(tab.label) },
              )
            }
          }
        }

        // 明细列表内容
        when (selectedDetailTab) {
          WatchDetailTab.FOLDERS -> {
            if (snapshot.folderStats.isEmpty()) {
              item { EmptyDetailHint("当前周期内暂无分类统计") }
            } else {
              items(snapshot.folderStats, key = { "folder_${it.folderName}" }) { item ->
                FolderStatRow(item)
              }
            }
          }
          WatchDetailTab.VIDEOS -> {
            if (snapshot.videoStats.isEmpty()) {
              item { EmptyDetailHint("当前周期内暂无视频排行") }
            } else {
              val maxMs = snapshot.videoStats.firstOrNull()?.durationMs?.coerceAtLeast(1L) ?: 1L
              itemsIndexed(snapshot.videoStats.take(30), key = { _, it -> "vid_${it.mediaKey}" }) { index, item ->
                VideoStatRow(rank = index + 1, item = item, maxMs = maxMs)
              }
            }
          }
          WatchDetailTab.SESSIONS -> {
            if (snapshot.sessionsInRange.isEmpty()) {
              item { EmptyDetailHint("当前周期内暂无观看记录") }
            } else {
              items(snapshot.sessionsInRange.take(50), key = { "sess_${it.id}" }) { session ->
                SessionStatRow(session)
              }
            }
          }
        }

        item { Spacer(modifier = Modifier.height(16.dp)) }
      }
    }

    if (showSettingsDialog) {
      WatchStatsSettingsDialog(
        preferences = advancedPreferences,
        hasData = allSessions.isNotEmpty(),
        onDismiss = { showSettingsDialog = false },
        onExportJson = {
          scope.launch {
            val res = exportWatchStatsFile(context, allSessions, asJson = true)
            Toast.makeText(context, res, Toast.LENGTH_LONG).show()
          }
        },
        onExportCsv = {
          scope.launch {
            val res = exportWatchStatsFile(context, allSessions, asJson = false)
            Toast.makeText(context, res, Toast.LENGTH_LONG).show()
          }
        },
        onRequestClear = {
          showSettingsDialog = false
          showClearConfirmDialog = true
        },
      )
    }

    if (showClearConfirmDialog) {
      AlertDialog(
        onDismissRequest = { showClearConfirmDialog = false },
        title = { Text("清空观看统计？") },
        text = { Text("此操作会删除所有历史观看时长记录，且无法恢复。不会影响视频文件与播放进度。") },
        confirmButton = {
          Button(
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            onClick = {
              showClearConfirmDialog = false
              scope.launch(Dispatchers.IO) {
                watchSessionDao.clearAll()
                withContext(Dispatchers.Main) {
                  Toast.makeText(context, "已清空全部观看统计记录", Toast.LENGTH_SHORT).show()
                }
              }
            },
          ) {
            Text("清空")
          }
        },
        dismissButton = {
          TextButton(onClick = { showClearConfirmDialog = false }) {
            Text("取消")
          }
        },
      )
    }
  }
}

@Composable
private fun KpiCard(
  title: String,
  value: String,
  subtitle: String,
  highlightPositive: Boolean = false,
  modifier: Modifier = Modifier,
) {
  Card(
    modifier = modifier,
    shape = RoundedCornerShape(16.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        text = value,
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.Bold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        text = subtitle,
        style = MaterialTheme.typography.labelSmall,
        color = if (highlightPositive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WatchTrendCard(
  snapshot: WatchStatsSnapshot,
  selectedBarIndex: Int,
  onSelectBar: (Int) -> Unit,
) {
  val bars = snapshot.trendBars
  val maxMs = bars.maxOfOrNull { it.durationMs }?.coerceAtLeast(1L) ?: 1L
  val activeBar: WatchTrendBar? = bars.getOrNull(selectedBarIndex)

  Card(
    shape = RoundedCornerShape(16.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    modifier = Modifier.fillMaxWidth(),
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column {
          Text(
            text = "${snapshot.range.label}观看趋势",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
          )
          Text(
            text = "点击任意柱条查看对应明细",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        if (activeBar != null) {
          Surface(
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.secondaryContainer,
          ) {
            Text(
              text = "${activeBar.key} · ${WatchStatsCalculator.formatDurationCompact(activeBar.durationMs)}",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSecondaryContainer,
              modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            )
          }
        }
      }

      // 柱状图主体
      val scrollable = bars.size > 7
      val rowModifier = Modifier
        .fillMaxWidth()
        .height(148.dp)
        .let { if (scrollable) it.horizontalScroll(rememberScrollState()) else it }

      Row(
        modifier = rowModifier,
        horizontalArrangement = Arrangement.spacedBy(if (scrollable) 10.dp else 6.dp),
        verticalAlignment = Alignment.Bottom,
      ) {
        bars.forEachIndexed { idx, bar ->
          val fraction = if (bar.durationMs > 0L) {
            (bar.durationMs.toFloat() / maxMs).coerceIn(0.08f, 1f)
          } else {
            0.025f
          }
          val isSelected = idx == selectedBarIndex
          val itemModifier = if (scrollable) {
            Modifier.width(34.dp).fillMaxHeight()
          } else {
            Modifier.weight(1f).fillMaxHeight()
          }
          Column(
            modifier = itemModifier
              .clip(RoundedCornerShape(8.dp))
              .clickable { onSelectBar(idx) }
              .padding(top = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Bottom,
          ) {
            Text(
              text = WatchStatsCalculator.formatDurationShortAxis(bar.durationMs),
              style = MaterialTheme.typography.labelSmall,
              color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Box(
              modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
              contentAlignment = Alignment.BottomCenter,
            ) {
              Box(
                modifier = Modifier
                  .width(if (scrollable) 22.dp else 28.dp)
                  .fillMaxHeight(fraction)
                  .clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
                  .background(
                    if (isSelected) {
                      MaterialTheme.colorScheme.primary
                    } else {
                      MaterialTheme.colorScheme.primary.copy(alpha = 0.30f)
                    },
                  ),
              )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
              text = bar.key,
              style = MaterialTheme.typography.labelSmall,
              fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
              color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              textAlign = TextAlign.Center,
            )
          }
        }
      }

      // 选中柱条详情
      if (activeBar != null) {
        Surface(
          shape = RoundedCornerShape(10.dp),
          color = MaterialTheme.colorScheme.surface,
          modifier = Modifier.fillMaxWidth(),
        ) {
          Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Text(activeBar.key, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
              Text(
                text = if (activeBar.sessionCount > 0) "${activeBar.sessionCount} 次播放" else "暂无记录",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            if (activeBar.items.isNotEmpty()) {
              FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
              ) {
                activeBar.items.forEach { (title, ms) ->
                  Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                  ) {
                    Text(
                      text = "${title.take(22)} · ${WatchStatsCalculator.formatDurationCompact(ms)}",
                      style = MaterialTheme.typography.labelSmall,
                      modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                      maxLines = 1,
                      overflow = TextOverflow.Ellipsis,
                    )
                  }
                }
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun WatchHeatmapCard(
  days: List<WatchHeatmapDay>,
  activeDays: Int,
  selectedDay: WatchHeatmapDay?,
  onSelectDay: (WatchHeatmapDay) -> Unit,
) {
  Card(
    shape = RoundedCornerShape(16.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    modifier = Modifier.fillMaxWidth(),
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column {
          Text("近 12 周活跃度", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
          Text(
            text = "共活跃 $activeDays 天",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Text("少", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
          listOf(0f, 0.30f, 0.62f, 1f).forEach { alpha ->
            Box(
              modifier = Modifier
                .size(10.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(
                  if (alpha == 0f) {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                  } else {
                    MaterialTheme.colorScheme.primary.copy(alpha = alpha)
                  },
                ),
            )
          }
          Text("多", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
      }

      // 12 列 × 7 行热力网格
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
      ) {
        val weeks = days.chunked(7)
        weeks.forEach { weekDays ->
          Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            weekDays.forEach { day ->
              val isSelected = selectedDay?.dayKey == day.dayKey
              val cellColor = when {
                day.durationMs <= 0L -> MaterialTheme.colorScheme.surfaceContainerHighest
                day.durationMs < 30 * 60_000L -> MaterialTheme.colorScheme.primary.copy(alpha = 0.30f)
                day.durationMs < 90 * 60_000L -> MaterialTheme.colorScheme.primary.copy(alpha = 0.62f)
                else -> MaterialTheme.colorScheme.primary
              }
              Box(
                modifier = Modifier
                  .size(18.dp)
                  .clip(RoundedCornerShape(4.dp))
                  .background(cellColor)
                  .then(
                    if (isSelected) {
                      Modifier.border(1.5.dp, MaterialTheme.colorScheme.onSurface, RoundedCornerShape(4.dp))
                    } else {
                      Modifier
                    },
                  )
                  .clickable { onSelectDay(day) },
              )
            }
          }
        }
      }

      Text(
        text = selectedDay?.let {
          if (it.durationMs > 0L) {
            "${it.dayKey}：观看 ${WatchStatsCalculator.formatDurationCompact(it.durationMs)}"
          } else {
            "${it.dayKey}：无观看记录"
          }
        } ?: "点击任意方格查看当日观看时长",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
private fun WatchHourlyCard(
  hourlyMs: LongArray,
  peakHourRangeLabel: String,
) {
  val maxMs = hourlyMs.maxOrNull()?.coerceAtLeast(1L) ?: 1L
  Card(
    shape = RoundedCornerShape(16.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    modifier = Modifier.fillMaxWidth(),
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text("观看时段分布", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        Text(
          text = "常看：$peakHourRangeLabel",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .height(72.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.Bottom,
      ) {
        hourlyMs.forEachIndexed { _, ms ->
          val frac = if (ms > 0L) (ms.toFloat() / maxMs).coerceIn(0.10f, 1f) else 0.04f
          Box(
            modifier = Modifier
              .weight(1f)
              .fillMaxHeight(frac)
              .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
              .background(
                if (ms == maxMs && ms > 0L) {
                  MaterialTheme.colorScheme.primary
                } else {
                  MaterialTheme.colorScheme.primary.copy(alpha = if (ms > 0L) 0.45f else 0.14f)
                },
              ),
          )
        }
      }
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        listOf("00", "06", "12", "18", "23").forEach { lbl ->
          Text(lbl, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
      }
    }
  }
}

@Composable
private fun FolderStatRow(item: FolderWatchStat) {
  Card(
    shape = RoundedCornerShape(14.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    modifier = Modifier.fillMaxWidth(),
  ) {
    Column(
      modifier = Modifier.padding(12.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = item.folderName,
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.SemiBold,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
          text = "${WatchStatsCalculator.formatDurationCompact(item.durationMs)} · ${item.sharePercent}%",
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.primary,
        )
      }
      LinearProgressIndicator(
        progress = { (item.sharePercent / 100f).coerceIn(0f, 1f) },
        modifier = Modifier
          .fillMaxWidth()
          .height(6.dp)
          .clip(RoundedCornerShape(3.dp)),
      )
      Text(
        text = "${item.videoCount} 个视频 · ${item.completedVideoCount} 个完播",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
private fun VideoStatRow(rank: Int, item: VideoWatchStat, maxMs: Long) {
  Card(
    shape = RoundedCornerShape(14.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    modifier = Modifier.fillMaxWidth(),
  ) {
    Row(
      modifier = Modifier.padding(12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Text(
        text = rank.toString(),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Bold,
        color = if (rank <= 3) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.width(22.dp),
        textAlign = TextAlign.Center,
      )
      Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(
            text = item.videoTitle,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
          )
          Spacer(modifier = Modifier.width(8.dp))
          Text(
            text = WatchStatsCalculator.formatDurationCompact(item.durationMs),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
          )
        }
        LinearProgressIndicator(
          progress = { (item.durationMs.toFloat() / maxMs).coerceIn(0f, 1f) },
          modifier = Modifier
            .fillMaxWidth()
            .height(5.dp)
            .clip(RoundedCornerShape(3.dp)),
        )
        Text(
          text = buildString {
            append(item.folderName)
            append(" · ${item.watchCount} 次")
            if (item.completed) append(" · 已完播")
          },
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

@Composable
private fun SessionStatRow(session: WatchSessionEntity) {
  val timeFormatter = remember { DateTimeFormatter.ofPattern("HH:mm", Locale.US) }
  val startText = remember(session.startTimeMs) {
    Instant.ofEpochMilli(session.startTimeMs).atZone(ZoneId.systemDefault()).format(timeFormatter)
  }
  val endText = remember(session.endTimeMs) {
    Instant.ofEpochMilli(session.endTimeMs).atZone(ZoneId.systemDefault()).format(timeFormatter)
  }

  Card(
    shape = RoundedCornerShape(14.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    modifier = Modifier.fillMaxWidth(),
  ) {
    Row(
      modifier = Modifier.padding(12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(2.dp),
      ) {
        Text(
          text = session.videoTitle,
          style = MaterialTheme.typography.bodyMedium,
          fontWeight = FontWeight.Medium,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = buildString {
            append("${session.dayKey} $startText–$endText")
            append(" · ${String.format(Locale.US, "%.2f", session.avgSpeed)}x")
            if (session.completed) append(" · 完播")
          },
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      Spacer(modifier = Modifier.width(8.dp))
      Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
      ) {
        Text(
          text = WatchStatsCalculator.formatDurationCompact(session.watchedDurationMs),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.onSecondaryContainer,
          modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
      }
    }
  }
}

@Composable
private fun EmptyDetailHint(text: String) {
  Text(
    text = text,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    textAlign = TextAlign.Center,
    modifier = Modifier
      .fillMaxWidth()
      .padding(vertical = 24.dp),
  )
}

@Composable
private fun WatchStatsSettingsDialog(
  preferences: AdvancedPreferences,
  hasData: Boolean,
  onDismiss: () -> Unit,
  onExportJson: () -> Unit,
  onExportCsv: () -> Unit,
  onRequestClear: () -> Unit,
) {
  val enabled by preferences.watchStatsEnabled.collectAsState()
  val countBg by preferences.watchStatsCountBackground.collectAsState()
  val speedAdjusted by preferences.watchStatsUseSpeedAdjusted.collectAsState()

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("统计设置", fontWeight = FontWeight.Bold) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SettingSwitchRow(
          title = "启用观看时长统计",
          subtitle = "关闭后暂停记录新的播放会话",
          checked = enabled,
          onCheckedChange = { preferences.watchStatsEnabled.set(it) },
        )
        SettingSwitchRow(
          title = "计入后台播放时长",
          subtitle = "切后台或锁屏继续播放音频时累计",
          checked = countBg,
          onCheckedChange = { preferences.watchStatsCountBackground.set(it) },
        )
        SettingSwitchRow(
          title = "按倍速折算时长",
          subtitle = "关闭按真实流逝秒数统计，开启按视频进度计算",
          checked = speedAdjusted,
          onCheckedChange = { preferences.watchStatsUseSpeedAdjusted.set(it) },
        )
        HorizontalDivider()
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          OutlinedButton(
            onClick = onExportJson,
            enabled = hasData,
            modifier = Modifier.weight(1f),
          ) {
            Icon(Icons.Outlined.FileDownload, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(4.dp))
            Text("导出 JSON")
          }
          OutlinedButton(
            onClick = onExportCsv,
            enabled = hasData,
            modifier = Modifier.weight(1f),
          ) {
            Icon(Icons.Outlined.FileDownload, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(4.dp))
            Text("导出 CSV")
          }
        }
        TextButton(
          onClick = onRequestClear,
          enabled = hasData,
          modifier = Modifier.fillMaxWidth(),
          colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
        ) {
          Icon(Icons.Outlined.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(modifier = Modifier.width(4.dp))
          Text("清空历史统计数据")
        }
      }
    },
    confirmButton = {
      Button(onClick = onDismiss) {
        Text("完成")
      }
    },
  )
}

@Composable
private fun SettingSwitchRow(
  title: String,
  subtitle: String,
  checked: Boolean,
  onCheckedChange: (Boolean) -> Unit,
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .clickable { onCheckedChange(!checked) }
      .padding(vertical = 2.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Column(modifier = Modifier.weight(1f)) {
      Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
      Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Spacer(modifier = Modifier.width(8.dp))
    Switch(checked = checked, onCheckedChange = onCheckedChange)
  }
}

private suspend fun exportWatchStatsFile(
  context: Context,
  sessions: List<WatchSessionEntity>,
  asJson: Boolean,
): String = withContext(Dispatchers.IO) {
  runCatching {
    val ext = if (asJson) "json" else "csv"
    val mime = if (asJson) "application/json" else "text/csv"
    val fileName = "mpvex_watch_stats_${System.currentTimeMillis()}.$ext"
    val content = if (asJson) {
      WatchStatsCalculator.exportToJson(sessions)
    } else {
      WatchStatsCalculator.exportToCsv(sessions)
    }
    val bytes = content.toByteArray(StandardCharsets.UTF_8)

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
        put(MediaStore.Downloads.MIME_TYPE, mime)
        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
      }
      val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ?: error("无法创建下载目录文件")
      context.contentResolver.openOutputStream(uri)?.use { out ->
        out.write(bytes)
        out.flush()
      } ?: error("无法写入文件")
      "已导出至 Download/$fileName"
    } else {
      val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
      if (!dir.exists()) dir.mkdirs()
      val file = File(dir, fileName)
      file.writeBytes(bytes)
      "已导出至 ${file.absolutePath}"
    }
  }.getOrElse { e ->
    "导出失败: ${e.message}"
  }
}
