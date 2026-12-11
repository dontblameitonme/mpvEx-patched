package app.marlboroadvance.mpvex.ui.browser.dialogs

import android.content.Intent
import android.net.Uri
import android.os.Environment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import app.marlboroadvance.mpvex.domain.media.model.Video
import app.marlboroadvance.mpvex.utils.media.CopyPasteOps
import app.marlboroadvance.mpvex.utils.media.EmbeddedSubtitleExporter
import app.marlboroadvance.mpvex.utils.media.EmbeddedSubtitleExporter.AggregatedLanguage
import app.marlboroadvance.mpvex.utils.media.EmbeddedSubtitleExporter.ConflictPolicy
import app.marlboroadvance.mpvex.utils.media.EmbeddedSubtitleExporter.ExportProgress
import app.marlboroadvance.mpvex.utils.media.EmbeddedSubtitleExporter.ItemOutcomeStatus
import app.marlboroadvance.mpvex.utils.media.EmbeddedSubtitleExporter.OutputDestination
import app.marlboroadvance.mpvex.utils.media.EmbeddedSubtitleExporter.VideoInspectionResult
import app.marlboroadvance.mpvex.utils.media.EmbeddedSubtitleExtractor.ExportFormatMode
import app.marlboroadvance.mpvex.utils.media.OpenDocumentTreeContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

private enum class ExportDialogStep {
  SCANNING,
  CONFIGURE,
  EXPORTING,
  DONE,
}

/**
 * [Patch Subtitle-Export] 导出内封指定语言字幕对话框（支持单选与批量多选视频）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExportSubtitlesDialog(
  isOpen: Boolean,
  videos: List<Video>,
  onDismiss: () -> Unit,
  onExportCompleted: () -> Unit = onDismiss,
) {
  if (!isOpen || videos.isEmpty()) return

  val context = LocalContext.current
  val scope = rememberCoroutineScope()

  var step by remember(isOpen, videos) { mutableStateOf(ExportDialogStep.SCANNING) }
  var scanCompleted by remember(isOpen, videos) { mutableIntStateOf(0) }
  var inspections by remember(isOpen, videos) { mutableStateOf<List<VideoInspectionResult>>(emptyList()) }
  var aggregatedLanguages by remember(isOpen, videos) { mutableStateOf<List<AggregatedLanguage>>(emptyList()) }

  // 单选时直接勾选轨道号；多选时勾选标准语言 Key
  var selectedTrackNumbers by remember(isOpen, videos) { mutableStateOf<Set<Long>>(emptySet()) }
  var selectedLangKeys by remember(isOpen, videos) { mutableStateOf<Set<String>>(emptySet()) }

  var primaryTrackOnly by remember(isOpen) { mutableStateOf(true) }
  var formatMode by remember(isOpen) { mutableStateOf(ExportFormatMode.KEEP_ORIGINAL) }
  var conflictPolicy by remember(isOpen) { mutableStateOf(ConflictPolicy.SKIP) }
  var destination by remember(isOpen) { mutableStateOf<OutputDestination>(OutputDestination.SameAsVideo) }

  var showLocalFolderPicker by remember(isOpen) { mutableStateOf(false) }
  var showPreview by remember(isOpen) { mutableStateOf(false) }

  val cancelFlag = remember(isOpen, videos) { AtomicBoolean(false) }
  var exportProgress by remember(isOpen, videos) { mutableStateOf(ExportProgress()) }

  val safTreeLauncher = rememberLauncherForActivityResult(OpenDocumentTreeContract()) { uri: Uri? ->
    if (uri != null) {
      runCatching {
        context.contentResolver.takePersistableUriPermission(
          uri,
          Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
      }
      val docName = DocumentFile.fromTreeUri(context, uri)?.name ?: uri.lastPathSegment ?: "已选目录"
      destination = OutputDestination.SafDirectory(uri, docName)
    }
  }

  // 启动扫描所选视频内嵌字幕轨道
  LaunchedEffect(isOpen, videos) {
    if (!isOpen || videos.isEmpty()) return@LaunchedEffect
    step = ExportDialogStep.SCANNING
    scanCompleted = 0
    val results = EmbeddedSubtitleExporter.inspectVideos(context, videos) { done, _ ->
      scanCompleted = done
    }
    inspections = results
    val agg = EmbeddedSubtitleExporter.aggregateLanguages(results)
    aggregatedLanguages = agg

    // 默认预选：若含中/英文本轨则优先预选中/英，否则预选第一条可导出轨
    if (results.size == 1) {
      val exportableTracks = results.first().tracks.filter { it.exportable }
      val preferred = exportableTracks.filter {
        it.canonicalLangKey in setOf("zh-hans", "zh-hant", "chi", "eng")
      }.groupBy { it.canonicalLangKey }.values.mapNotNull { list ->
        list.firstOrNull { !it.isForced } ?: list.firstOrNull()
      }
      selectedTrackNumbers = if (preferred.isNotEmpty()) {
        preferred.map { it.trackNumber }.toSet()
      } else {
        exportableTracks.firstOrNull()?.let { setOf(it.trackNumber) } ?: emptySet()
      }
    } else {
      val exportableLangs = agg.filter { it.exportableFileCount > 0 }
      val preferred = exportableLangs.filter {
        it.canonicalLangKey in setOf("zh-hans", "zh-hant", "chi", "eng")
      }
      selectedLangKeys = if (preferred.isNotEmpty()) {
        preferred.map { it.canonicalLangKey }.toSet()
      } else {
        exportableLangs.firstOrNull()?.let { setOf(it.canonicalLangKey) } ?: emptySet()
      }
    }
    step = ExportDialogStep.CONFIGURE
  }

  if (showLocalFolderPicker) {
    FolderPickerDialog(
      isOpen = true,
      currentPath = videos.firstOrNull()?.let { File(it.path).parent }
        ?: Environment.getExternalStorageDirectory().absolutePath,
      onDismiss = { showLocalFolderPicker = false },
      onFolderSelected = { chosenPath ->
        showLocalFolderPicker = false
        destination = OutputDestination.LocalDirectory(chosenPath)
      },
    )
    return
  }

  val isSingleVideo = inspections.size == 1
  val (readyTaskCount, previewItems) = remember(
    inspections,
    selectedTrackNumbers,
    selectedLangKeys,
    primaryTrackOnly,
    formatMode,
    destination,
    step,
  ) {
    if (step != ExportDialogStep.CONFIGURE) {
      0 to emptyList()
    } else {
      EmbeddedSubtitleExporter.buildPreview(
        inspections = inspections,
        selectedTrackNumbersForSingle = selectedTrackNumbers,
        selectedLanguagesForMulti = selectedLangKeys,
        primaryTrackOnlyPerLanguage = primaryTrackOnly,
        formatMode = formatMode,
        destination = destination,
      )
    }
  }

  AlertDialog(
    onDismissRequest = {
      if (step != ExportDialogStep.EXPORTING) onDismiss()
    },
    icon = {
      Icon(
        imageVector = Icons.Filled.Subtitles,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
      )
    },
    title = {
      Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
          text = "导出内封字幕",
          style = MaterialTheme.typography.headlineSmall,
          fontWeight = FontWeight.Bold,
        )
        Text(
          text = if (videos.size == 1) {
            videos.first().displayName
          } else {
            "已选择 ${videos.size} 个视频文件"
          },
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    },
    text = {
      when (step) {
        ExportDialogStep.SCANNING -> {
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Text(
              text = "正在扫描内嵌字幕轨道 ($scanCompleted / ${videos.size})...",
              style = MaterialTheme.typography.bodyMedium,
            )
            LinearProgressIndicator(
              progress = { (scanCompleted.toFloat() / videos.size.coerceAtLeast(1)).coerceIn(0f, 1f) },
              modifier = Modifier.fillMaxWidth(),
            )
          }
        }

        ExportDialogStep.CONFIGURE -> {
          val scrollState = rememberScrollState()
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .heightIn(max = 460.dp)
              .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            // 1. 语言/轨道选择
            if (isSingleVideo) {
              val insp = inspections.first()
              Text(
                text = "选择要导出的内嵌字幕轨 (${insp.tracks.size})",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
              )
              if (insp.tracks.isEmpty()) {
                InfoBanner(
                  text = insp.error ?: "该视频未检测到内嵌字幕轨道，或容器格式不支持提取。",
                  isWarning = true,
                )
              } else {
                insp.tracks.forEach { track ->
                  val checked = track.trackNumber in selectedTrackNumbers
                  val titlePart = if (track.title.isNotBlank()) " · ${track.title}" else ""
                  val badgeText = buildString {
                    append(track.codec.displayName)
                    if (track.isDefault) append(" · 默认")
                    if (track.isForced) append(" · 强制")
                  }
                  SelectableOptionRow(
                    checked = checked,
                    enabled = track.exportable,
                    title = "#${track.streamIndex + 1} ${track.displayLanguage}$titlePart",
                    subtitle = if (track.exportable) {
                      "${track.languageIetf.ifBlank { track.languageCode }.ifBlank { "und" }} · $badgeText"
                    } else {
                      "$badgeText（不支持导出文本）"
                    },
                    onToggle = {
                      selectedTrackNumbers = if (checked) {
                        selectedTrackNumbers - track.trackNumber
                      } else {
                        selectedTrackNumbers + track.trackNumber
                      }
                    },
                  )
                }
              }
            } else {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Text(
                  text = "选择要批量导出的语言",
                  style = MaterialTheme.typography.labelLarge,
                  color = MaterialTheme.colorScheme.primary,
                  fontWeight = FontWeight.SemiBold,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                  TextButton(
                    onClick = {
                      selectedLangKeys = aggregatedLanguages
                        .filter { it.exportableFileCount > 0 && it.canonicalLangKey in setOf("zh-hans", "zh-hant", "chi", "eng") }
                        .map { it.canonicalLangKey }
                        .toSet()
                    },
                  ) {
                    Text("中英", style = MaterialTheme.typography.labelMedium)
                  }
                  TextButton(
                    onClick = {
                      selectedLangKeys = if (selectedLangKeys.isNotEmpty()) {
                        emptySet()
                      } else {
                        aggregatedLanguages.filter { it.exportableFileCount > 0 }.map { it.canonicalLangKey }.toSet()
                      }
                    },
                  ) {
                    Text(
                      if (selectedLangKeys.isNotEmpty()) "清空" else "全选",
                      style = MaterialTheme.typography.labelMedium,
                    )
                  }
                }
              }

              if (aggregatedLanguages.isEmpty()) {
                InfoBanner(text = "所选视频均未检测到可识别的内嵌字幕轨道。", isWarning = true)
              } else {
                aggregatedLanguages.forEach { lang ->
                  val hasExportable = lang.exportableFileCount > 0
                  val checked = lang.canonicalLangKey in selectedLangKeys
                  val subtitle = buildString {
                    append("${lang.fileCount}/${inspections.size} 个文件包含")
                    append(" · ${lang.codecs.joinToString("/")}")
                    if (lang.graphicOnlyFileCount > 0) {
                      append("（${lang.graphicOnlyFileCount} 个为图形轨将跳过）")
                    }
                  }
                  SelectableOptionRow(
                    checked = checked,
                    enabled = hasExportable,
                    title = "${lang.displayName} [${lang.canonicalLangKey}]",
                    subtitle = subtitle,
                    onToggle = {
                      selectedLangKeys = if (checked) {
                        selectedLangKeys - lang.canonicalLangKey
                      } else {
                        selectedLangKeys + lang.canonicalLangKey
                      }
                    },
                  )
                }

                Row(
                  modifier = Modifier
                    .fillMaxWidth()
                    .clickable { primaryTrackOnly = !primaryTrackOnly }
                    .padding(vertical = 4.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                  Column(modifier = Modifier.weight(1f)) {
                    Text("同语言多轨仅导出主轨", style = MaterialTheme.typography.bodyMedium)
                    Text(
                      "自动跳过同语言的 Forced/SDH 等辅助轨，只保留完整对话主轨",
                      style = MaterialTheme.typography.bodySmall,
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                  }
                  Switch(checked = primaryTrackOnly, onCheckedChange = { primaryTrackOnly = it })
                }
              }
            }

            HorizontalDivider()

            // 2. 导出规则设置
            Text(
              text = "导出规则",
              style = MaterialTheme.typography.labelLarge,
              color = MaterialTheme.colorScheme.primary,
              fontWeight = FontWeight.SemiBold,
            )

            // 导出目录
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
              Text("导出位置", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
              FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
              ) {
                FilterChip(
                  selected = destination is OutputDestination.SameAsVideo,
                  onClick = { destination = OutputDestination.SameAsVideo },
                  label = { Text("视频同级目录") },
                )
                FilterChip(
                  selected = destination !is OutputDestination.SameAsVideo,
                  onClick = {
                    if (CopyPasteOps.canUseDirectFileOperations()) {
                      showLocalFolderPicker = true
                    } else {
                      safTreeLauncher.launch(null)
                    }
                  },
                  leadingIcon = {
                    Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                  },
                  label = {
                    val text = when (val d = destination) {
                      is OutputDestination.LocalDirectory -> File(d.path).name.ifBlank { d.path }
                      is OutputDestination.SafDirectory -> d.displayName
                      else -> "选择目录..."
                    }
                    Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                  },
                )
              }
            }

            // 输出格式
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
              Text("输出格式", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
              FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                  selected = formatMode == ExportFormatMode.KEEP_ORIGINAL,
                  onClick = { formatMode = ExportFormatMode.KEEP_ORIGINAL },
                  label = { Text("保留原格式 (SRT/ASS)") },
                )
                FilterChip(
                  selected = formatMode == ExportFormatMode.CONVERT_TO_SRT,
                  onClick = { formatMode = ExportFormatMode.CONVERT_TO_SRT },
                  label = { Text("统一转为标准 SRT") },
                )
              }
            }

            // 同名文件处理
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
              Text("同名文件处理", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
              FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                  selected = conflictPolicy == ConflictPolicy.SKIP,
                  onClick = { conflictPolicy = ConflictPolicy.SKIP },
                  label = { Text("跳过") },
                )
                FilterChip(
                  selected = conflictPolicy == ConflictPolicy.RENAME,
                  onClick = { conflictPolicy = ConflictPolicy.RENAME },
                  label = { Text("自动编号") },
                )
                FilterChip(
                  selected = conflictPolicy == ConflictPolicy.OVERWRITE,
                  onClick = { conflictPolicy = ConflictPolicy.OVERWRITE },
                  label = { Text("覆盖") },
                )
              }
            }

            // 3. 文件预览（折叠切换）
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .clickable { showPreview = !showPreview }
                .padding(vertical = 4.dp),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                text = "预计生成 $readyTaskCount 个字幕文件",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
              )
              Text(
                text = if (showPreview) "收起预览" else "查看预览",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
              )
            }

            if (showPreview && previewItems.isNotEmpty()) {
              Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
              ) {
                Column(
                  modifier = Modifier.padding(10.dp),
                  verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                  previewItems.forEach { item ->
                    val line = if (!item.isSkip) {
                      "✓ ${item.targetDisplayPath}"
                    } else {
                      "⊘ ${item.video.displayName} (${item.langDisplay}): ${item.skipReason}"
                    }
                    Text(
                      text = line,
                      style = MaterialTheme.typography.bodySmall,
                      color = if (item.isSkip) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                      } else {
                        MaterialTheme.colorScheme.onSurface
                      },
                      maxLines = 2,
                      overflow = TextOverflow.Ellipsis,
                    )
                  }
                }
              }
            }
          }
        }

        ExportDialogStep.EXPORTING -> {
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            Text(
              text = "正在导出 (${exportProgress.currentFileIndex} / ${exportProgress.totalFiles})",
              style = MaterialTheme.typography.labelLarge,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
              text = exportProgress.currentFileName,
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.SemiBold,
              maxLines = 2,
              overflow = TextOverflow.Ellipsis,
            )
            LinearProgressIndicator(
              progress = { exportProgress.overallProgress },
              modifier = Modifier.fillMaxWidth(),
            )
            Text(
              text = "成功 ${exportProgress.successCount} · 跳过 ${exportProgress.skippedCount} · 失败 ${exportProgress.failedCount}",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }

        ExportDialogStep.DONE -> {
          val scrollState = rememberScrollState()
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .heightIn(max = 400.dp)
              .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Card(
              colors = CardDefaults.cardColors(
                containerColor = if (exportProgress.failedCount > 0) {
                  MaterialTheme.colorScheme.errorContainer
                } else {
                  MaterialTheme.colorScheme.primaryContainer
                },
              ),
              modifier = Modifier.fillMaxWidth(),
            ) {
              Row(
                modifier = Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                Icon(
                  imageVector = if (exportProgress.failedCount > 0) Icons.Filled.Error else Icons.Filled.CheckCircle,
                  contentDescription = null,
                )
                Text(
                  text = buildString {
                    if (exportProgress.isCancelled) append("已取消 · ") else append("导出完成 · ")
                    append("成功 ${exportProgress.successCount}，跳过 ${exportProgress.skippedCount}")
                    if (exportProgress.failedCount > 0) append("，失败 ${exportProgress.failedCount}")
                  },
                  style = MaterialTheme.typography.bodyMedium,
                  fontWeight = FontWeight.SemiBold,
                )
              }
            }

            exportProgress.outcomes.forEach { outcome ->
              val tag = when (outcome.status) {
                ItemOutcomeStatus.SUCCESS -> "✓ 成功"
                ItemOutcomeStatus.SKIPPED -> "⊘ 跳过"
                ItemOutcomeStatus.FAILED -> "✕ 失败"
              }
              val color = when (outcome.status) {
                ItemOutcomeStatus.SUCCESS -> MaterialTheme.colorScheme.primary
                ItemOutcomeStatus.SKIPPED -> MaterialTheme.colorScheme.onSurfaceVariant
                ItemOutcomeStatus.FAILED -> MaterialTheme.colorScheme.error
              }
              Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
              ) {
                Text(
                  text = "$tag · ${outcome.videoName} [${outcome.label}]",
                  style = MaterialTheme.typography.bodySmall,
                  fontWeight = FontWeight.Medium,
                  color = color,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                Text(
                  text = outcome.detail,
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  maxLines = 2,
                  overflow = TextOverflow.Ellipsis,
                )
              }
            }
          }
        }
      }
    },
    confirmButton = {
      when (step) {
        ExportDialogStep.SCANNING -> Unit
        ExportDialogStep.CONFIGURE -> {
          Button(
            enabled = readyTaskCount > 0,
            onClick = {
              cancelFlag.set(false)
              step = ExportDialogStep.EXPORTING
              scope.launch {
                try {
                  val res = EmbeddedSubtitleExporter.exportBatch(
                    context = context,
                    inspections = inspections,
                    selectedTrackNumbersForSingle = selectedTrackNumbers,
                    selectedLanguagesForMulti = selectedLangKeys,
                    primaryTrackOnlyPerLanguage = primaryTrackOnly,
                    formatMode = formatMode,
                    destination = destination,
                    conflictPolicy = conflictPolicy,
                    cancelled = cancelFlag,
                    onProgress = { exportProgress = it },
                  )
                  exportProgress = res
                  step = ExportDialogStep.DONE
                } catch (_: CancellationException) {
                  step = ExportDialogStep.DONE
                }
              }
            },
          ) {
            Text("开始导出 ($readyTaskCount)")
          }
        }
        ExportDialogStep.EXPORTING -> {
          OutlinedButton(onClick = { cancelFlag.set(true) }) {
            Text("取消导出")
          }
        }
        ExportDialogStep.DONE -> {
          Button(onClick = onExportCompleted) {
            Text("完成")
          }
        }
      }
    },
    dismissButton = {
      when (step) {
        ExportDialogStep.SCANNING, ExportDialogStep.CONFIGURE -> {
          TextButton(onClick = onDismiss) {
            Text("取消")
          }
        }
        ExportDialogStep.EXPORTING, ExportDialogStep.DONE -> Unit
      }
    },
  )
}

@Composable
private fun SelectableOptionRow(
  checked: Boolean,
  enabled: Boolean,
  title: String,
  subtitle: String,
  onToggle: () -> Unit,
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .clickable(enabled = enabled, onClick = onToggle)
      .padding(vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Checkbox(
      checked = checked,
      onCheckedChange = if (enabled) { { onToggle() } } else null,
      enabled = enabled,
    )
    Spacer(modifier = Modifier.width(4.dp))
    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = title,
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
        color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        text = subtitle,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.5f),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
private fun InfoBanner(text: String, isWarning: Boolean) {
  Surface(
    shape = RoundedCornerShape(10.dp),
    color = if (isWarning) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
    modifier = Modifier.fillMaxWidth(),
  ) {
    Row(
      modifier = Modifier.padding(10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Icon(Icons.Filled.Info, contentDescription = null, modifier = Modifier.size(18.dp))
      Text(text, style = MaterialTheme.typography.bodySmall)
    }
  }
}
