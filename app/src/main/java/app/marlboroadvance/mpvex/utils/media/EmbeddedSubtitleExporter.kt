package app.marlboroadvance.mpvex.utils.media

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import app.marlboroadvance.mpvex.domain.media.model.Video
import app.marlboroadvance.mpvex.utils.media.EmbeddedSubtitleExtractor.ContainerType
import app.marlboroadvance.mpvex.utils.media.EmbeddedSubtitleExtractor.EmbeddedSubtitleTrack
import app.marlboroadvance.mpvex.utils.media.EmbeddedSubtitleExtractor.ExportFormatMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * [Patch Subtitle-Export] 批量/单选内嵌字幕扫描与导出协调器。
 *
 * 职责：
 * 1. 并发扫描所选视频的内嵌字幕轨道（仅读取容器头部与 Track 表，速度极快）；
 * 2. 为多选场景汇总跨文件的可用语言列表，为单选场景提供逐条轨道清单；
 * 3. 按用户配置的导出位置（视频同级目录 / 自定义本地目录 / SAF 目录）、格式（原格式 / 统一标准 SRT）
 *    与冲突策略（跳过 / 自动编号 / 覆盖）执行单遍 Cluster 抽取与写入，并触发媒体库刷新。
 */
object EmbeddedSubtitleExporter {
  private const val TAG = "EmbeddedSubExporter"
  private const val SCAN_CONCURRENCY = 4
  private const val MAX_RENAME_ATTEMPTS = 999

  enum class ConflictPolicy {
    SKIP,
    RENAME,
    OVERWRITE,
  }

  sealed class OutputDestination {
    data object SameAsVideo : OutputDestination()
    data class LocalDirectory(val path: String) : OutputDestination()
    data class SafDirectory(val treeUri: Uri, val displayName: String) : OutputDestination()
  }

  data class VideoInspectionResult(
    val video: Video,
    val containerType: ContainerType,
    val tracks: List<EmbeddedSubtitleTrack>,
    val error: String? = null,
  )

  data class AggregatedLanguage(
    val canonicalLangKey: String,
    val displayName: String,
    val sortPriority: Int,
    val fileCount: Int,
    val exportableFileCount: Int,
    val graphicOnlyFileCount: Int,
    val codecs: List<String>,
    val sampleTitles: List<String>,
  )

  data class ExportPreviewItem(
    val video: Video,
    val langDisplay: String,
    val targetDisplayPath: String?,
    val isSkip: Boolean,
    val skipReason: String? = null,
  )

  enum class ItemOutcomeStatus { SUCCESS, SKIPPED, FAILED }

  data class ExportOutcomeItem(
    val videoName: String,
    val label: String,
    val status: ItemOutcomeStatus,
    val detail: String,
  )

  data class ExportProgress(
    val currentFileIndex: Int = 0,
    val totalFiles: Int = 0,
    val currentFileName: String = "",
    val currentFileProgress: Float = 0f,
    val overallProgress: Float = 0f,
    val successCount: Int = 0,
    val skippedCount: Int = 0,
    val failedCount: Int = 0,
    val isRunning: Boolean = false,
    val isComplete: Boolean = false,
    val isCancelled: Boolean = false,
    val outcomes: List<ExportOutcomeItem> = emptyList(),
  )

  // =========================================================================
  // Scanning & Aggregation
  // =========================================================================

  suspend fun inspectVideos(
    context: Context,
    videos: List<Video>,
    onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> },
  ): List<VideoInspectionResult> = withContext(Dispatchers.IO) {
    if (videos.isEmpty()) return@withContext emptyList()
    val semaphore = Semaphore(SCAN_CONCURRENCY)
    val completed = AtomicInteger(0)
    val total = videos.size

    coroutineScope {
      videos.map { video ->
        async {
          semaphore.withPermit {
            val res = runCatching {
              val inspected = EmbeddedSubtitleExtractor.inspect(context, video.uri, video.path)
              // 如果容器不是 MKV/MP4，但可能有内嵌轨道，用 MediaInfo 补充只读信息以便给出精确提示
              if (inspected.containerType == ContainerType.UNSUPPORTED && video.hasEmbeddedSubtitles) {
                val miData = MediaInfoOps.getMediaInfo(context, video.uri, video.displayName).getOrNull()
                val fallbackTracks = miData?.textStreams.orEmpty().map { ts ->
                  val norm = EmbeddedSubtitleExtractor.normalizeLanguage(ts.language, "", ts.title)
                  EmbeddedSubtitleTrack(
                    trackNumber = (ts.streamIndex + 1).toLong(),
                    streamIndex = ts.streamIndex,
                    codec = EmbeddedSubtitleExtractor.EmbeddedSubCodec.UNKNOWN,
                    rawCodecId = ts.codecId.ifBlank { ts.format },
                    languageCode = ts.language,
                    languageIetf = "",
                    canonicalLangKey = norm.canonicalKey,
                    displayLanguage = norm.displayName,
                    title = ts.title,
                    isDefault = ts.defaultStream.equals("Yes", ignoreCase = true),
                    isForced = ts.forcedStream.equals("Yes", ignoreCase = true),
                  )
                }
                VideoInspectionResult(video, ContainerType.UNSUPPORTED, fallbackTracks)
              } else {
                VideoInspectionResult(video, inspected.containerType, inspected.tracks)
              }
            }.getOrElse { e ->
              if (e is CancellationException) throw e
              Log.w(TAG, "Failed inspecting ${video.displayName}: ${e.message}")
              VideoInspectionResult(video, ContainerType.UNSUPPORTED, emptyList(), e.message)
            }
            val done = completed.incrementAndGet()
            onProgress(done, total)
            res
          }
        }
      }.awaitAll()
    }
  }

  fun aggregateLanguages(inspections: List<VideoInspectionResult>): List<AggregatedLanguage> {
    data class Acc(
      val canonicalKey: String,
      val displayName: String,
      val priority: Int,
      var fileCount: Int = 0,
      var exportableFileCount: Int = 0,
      var graphicOnlyFileCount: Int = 0,
      val codecs: LinkedHashSet<String> = linkedSetOf(),
      val titles: LinkedHashSet<String> = linkedSetOf(),
    )

    val byLang = linkedMapOf<String, Acc>()
    for (insp in inspections) {
      val tracksByLang = insp.tracks.groupBy { it.canonicalLangKey }
      for ((key, tracks) in tracksByLang) {
        val first = tracks.first()
        val norm = EmbeddedSubtitleExtractor.normalizeLanguage(first.languageCode, first.languageIetf, first.title)
        val acc = byLang.getOrPut(key) {
          Acc(key, first.displayLanguage, norm.sortPriority)
        }
        acc.fileCount += 1
        val hasExportable = tracks.any { it.exportable }
        if (hasExportable) {
          acc.exportableFileCount += 1
        } else if (tracks.any { it.codec == EmbeddedSubtitleExtractor.EmbeddedSubCodec.GRAPHIC }) {
          acc.graphicOnlyFileCount += 1
        }
        for (t in tracks) {
          acc.codecs.add(t.codec.displayName)
          if (t.title.isNotBlank() && acc.titles.size < 3) acc.titles.add(t.title)
        }
      }
    }

    return byLang.values
      .map {
        AggregatedLanguage(
          canonicalLangKey = it.canonicalKey,
          displayName = it.displayName,
          sortPriority = it.priority,
          fileCount = it.fileCount,
          exportableFileCount = it.exportableFileCount,
          graphicOnlyFileCount = it.graphicOnlyFileCount,
          codecs = it.codecs.toList(),
          sampleTitles = it.titles.toList(),
        )
      }
      .sortedWith(compareBy<AggregatedLanguage>({ it.sortPriority }, { -it.exportableFileCount }, { it.displayName }))
  }

  // =========================================================================
  // Track Matching & Preview
  // =========================================================================

  internal data class PlannedTrackExport(
    val track: EmbeddedSubtitleTrack,
    val fileName: String,
  )

  internal fun resolveTracksForVideo(
    inspection: VideoInspectionResult,
    selectedTrackNumbersForSingle: Set<Long>,
    selectedLanguagesForMulti: Set<String>,
    isSingleVideoMode: Boolean,
    primaryTrackOnlyPerLanguage: Boolean,
    formatMode: ExportFormatMode,
  ): Pair<List<PlannedTrackExport>, List<ExportOutcomeItem>> {
    val video = inspection.video
    val baseName = video.displayName.substringBeforeLast('.')
    val skips = mutableListOf<ExportOutcomeItem>()

    if (inspection.error != null) {
      skips.add(
        ExportOutcomeItem(
          videoName = video.displayName,
          label = "读取失败",
          status = ItemOutcomeStatus.FAILED,
          detail = inspection.error,
        )
      )
      return emptyList<PlannedTrackExport>() to skips
    }

    if (inspection.containerType == ContainerType.UNSUPPORTED) {
      skips.add(
        ExportOutcomeItem(
          videoName = video.displayName,
          label = "不支持的容器",
          status = ItemOutcomeStatus.SKIPPED,
          detail = "当前仅支持 MKV / WebM / MP4 / M4V / MOV 内嵌字幕提取",
        )
      )
      return emptyList<PlannedTrackExport>() to skips
    }

    val chosenTracks = mutableListOf<EmbeddedSubtitleTrack>()
    if (isSingleVideoMode) {
      for (t in inspection.tracks) {
        if (t.trackNumber in selectedTrackNumbersForSingle) {
          if (t.exportable) {
            chosenTracks.add(t)
          } else {
            skips.add(
              ExportOutcomeItem(
                videoName = video.displayName,
                label = "${t.displayLanguage} (#${t.trackNumber})",
                status = ItemOutcomeStatus.SKIPPED,
                detail = "${t.codec.displayName} 为非文本字幕或已加密，无法导出为文本",
              )
            )
          }
        }
      }
    } else {
      for (langKey in selectedLanguagesForMulti) {
        val matching = inspection.tracks.filter { it.canonicalLangKey == langKey }
        if (matching.isEmpty()) {
          skips.add(
            ExportOutcomeItem(
              videoName = video.displayName,
              label = langKey,
              status = ItemOutcomeStatus.SKIPPED,
              detail = "视频内不含该语言字幕",
            )
          )
          continue
        }
        val exportable = matching.filter { it.exportable }
        if (exportable.isEmpty()) {
          val reason = if (matching.any { it.codec == EmbeddedSubtitleExtractor.EmbeddedSubCodec.GRAPHIC }) {
            "仅包含图形字幕（如 PGS/VobSub），无法导出文本"
          } else {
            "该轨道格式不支持导出文本"
          }
          skips.add(
            ExportOutcomeItem(
              videoName = video.displayName,
              label = matching.first().displayLanguage,
              status = ItemOutcomeStatus.SKIPPED,
              detail = reason,
            )
          )
          continue
        }
        if (primaryTrackOnlyPerLanguage) {
          EmbeddedSubtitleExtractor.pickBestTrackForLanguage(exportable)?.let { chosenTracks.add(it) }
        } else {
          chosenTracks.addAll(exportable)
        }
      }
    }

    // 为同视频中同语言/同后缀的多条导出轨去重命名（避免互相覆盖）
    val usedNames = hashSetOf<String>()
    val planned = chosenTracks.map { track ->
      val langTag = toFilenameLangTag(track)
      val ext = track.targetExtension(formatMode)
      var candidate = "$baseName.$langTag.$ext"
      if (!usedNames.add(candidate.lowercase(Locale.ROOT))) {
        val titleSlug = sanitizeFileSegment(track.title).take(24)
        candidate = if (titleSlug.isNotEmpty()) {
          "$baseName.$langTag.$titleSlug.$ext"
        } else {
          "$baseName.$langTag.t${track.trackNumber}.$ext"
        }
        var n = 2
        while (!usedNames.add(candidate.lowercase(Locale.ROOT))) {
          candidate = "$baseName.$langTag.t${track.trackNumber}_$n.$ext"
          n++
        }
      }
      PlannedTrackExport(track, candidate)
    }
    return planned to skips
  }

  fun buildPreview(
    inspections: List<VideoInspectionResult>,
    selectedTrackNumbersForSingle: Set<Long>,
    selectedLanguagesForMulti: Set<String>,
    primaryTrackOnlyPerLanguage: Boolean,
    formatMode: ExportFormatMode,
    destination: OutputDestination,
    limit: Int = 30,
  ): Pair<Int, List<ExportPreviewItem>> {
    val isSingle = inspections.size == 1
    val items = mutableListOf<ExportPreviewItem>()
    var totalReady = 0

    for (insp in inspections) {
      val (planned, skips) = resolveTracksForVideo(
        inspection = insp,
        selectedTrackNumbersForSingle = selectedTrackNumbersForSingle,
        selectedLanguagesForMulti = selectedLanguagesForMulti,
        isSingleVideoMode = isSingle,
        primaryTrackOnlyPerLanguage = primaryTrackOnlyPerLanguage,
        formatMode = formatMode,
      )
      totalReady += planned.size

      if (items.size < limit) {
        for (p in planned) {
          if (items.size >= limit) break
          val dirPrefix = when (destination) {
            is OutputDestination.SameAsVideo -> File(insp.video.path).parent?.let { "$it/" } ?: ""
            is OutputDestination.LocalDirectory -> "${destination.path.trimEnd('/', '\\')}/"
            is OutputDestination.SafDirectory -> "${destination.displayName}/"
          }
          items.add(
            ExportPreviewItem(
              video = insp.video,
              langDisplay = p.track.displayLanguage,
              targetDisplayPath = "$dirPrefix${p.fileName}",
              isSkip = false,
            )
          )
        }
        for (s in skips) {
          if (items.size >= limit) break
          items.add(
            ExportPreviewItem(
              video = insp.video,
              langDisplay = s.label,
              targetDisplayPath = null,
              isSkip = true,
              skipReason = s.detail,
            )
          )
        }
      }
    }
    return totalReady to items
  }

  // =========================================================================
  // Execution
  // =========================================================================

  suspend fun exportBatch(
    context: Context,
    inspections: List<VideoInspectionResult>,
    selectedTrackNumbersForSingle: Set<Long>,
    selectedLanguagesForMulti: Set<String>,
    primaryTrackOnlyPerLanguage: Boolean,
    formatMode: ExportFormatMode,
    destination: OutputDestination,
    conflictPolicy: ConflictPolicy,
    cancelled: AtomicBoolean,
    onProgress: (ExportProgress) -> Unit,
  ): ExportProgress = withContext(Dispatchers.IO) {
    val isSingle = inspections.size == 1
    val totalVideos = inspections.size
    val outcomes = mutableListOf<ExportOutcomeItem>()
    val writtenLocalPaths = mutableListOf<String>()
    var successCount = 0
    var skippedCount = 0
    var failedCount = 0

    fun emit(index: Int, name: String, filePct: Float, running: Boolean, complete: Boolean) {
      val overall = if (totalVideos > 0) {
        ((index.toFloat() + filePct.coerceIn(0f, 1f)) / totalVideos).coerceIn(0f, 1f)
      } else {
        1f
      }
      onProgress(
        ExportProgress(
          currentFileIndex = (index + 1).coerceAtMost(totalVideos),
          totalFiles = totalVideos,
          currentFileName = name,
          currentFileProgress = filePct,
          overallProgress = if (complete) 1f else overall,
          successCount = successCount,
          skippedCount = skippedCount,
          failedCount = failedCount,
          isRunning = running,
          isComplete = complete,
          isCancelled = cancelled.get(),
          outcomes = outcomes.toList(),
        )
      )
    }

    val safRootDoc: DocumentFile? = (destination as? OutputDestination.SafDirectory)?.let {
      DocumentFile.fromTreeUri(context, it.treeUri)
    }

    for ((idx, insp) in inspections.withIndex()) {
      if (cancelled.get()) break
      val video = insp.video
      emit(idx, video.displayName, 0f, running = true, complete = false)

      val (planned, preSkips) = resolveTracksForVideo(
        inspection = insp,
        selectedTrackNumbersForSingle = selectedTrackNumbersForSingle,
        selectedLanguagesForMulti = selectedLanguagesForMulti,
        isSingleVideoMode = isSingle,
        primaryTrackOnlyPerLanguage = primaryTrackOnlyPerLanguage,
        formatMode = formatMode,
      )
      for (s in preSkips) {
        outcomes.add(s)
        if (s.status == ItemOutcomeStatus.FAILED) failedCount++ else skippedCount++
      }

      if (planned.isEmpty()) {
        emit(idx, video.displayName, 1f, running = true, complete = false)
        continue
      }

      val extracted = runCatching {
        EmbeddedSubtitleExtractor.extractTracks(
          context = context,
          uri = video.uri,
          filePath = video.path,
          tracks = planned.map { it.track },
          formatMode = formatMode,
          onProgress = { pct ->
            if (!cancelled.get()) {
              emit(idx, video.displayName, pct, running = true, complete = false)
            }
          },
        )
      }.getOrElse { e ->
        if (e is CancellationException) throw e
        Log.e(TAG, "Extraction failed for ${video.displayName}", e)
        for (p in planned) {
          failedCount++
          outcomes.add(
            ExportOutcomeItem(
              videoName = video.displayName,
              label = p.track.displayLanguage,
              status = ItemOutcomeStatus.FAILED,
              detail = "提取失败: ${e.message ?: "未知错误"}",
            )
          )
        }
        emptyMap()
      }

      for (p in planned) {
        if (cancelled.get()) break
        val content = extracted[p.track.trackNumber]
        if (content.isNullOrBlank()) {
          skippedCount++
          outcomes.add(
            ExportOutcomeItem(
              videoName = video.displayName,
              label = p.track.displayLanguage,
              status = ItemOutcomeStatus.SKIPPED,
              detail = "该字幕轨内容为空",
            )
          )
          continue
        }

        val writeRes = writeSubtitleOutput(
          context = context,
          video = video,
          fileName = p.fileName,
          content = content,
          destination = destination,
          safRootDoc = safRootDoc,
          conflictPolicy = conflictPolicy,
        )
        when (writeRes) {
          is WriteResult.Written -> {
            successCount++
            writeRes.localPath?.let { writtenLocalPaths.add(it) }
            outcomes.add(
              ExportOutcomeItem(
                videoName = video.displayName,
                label = p.track.displayLanguage,
                status = ItemOutcomeStatus.SUCCESS,
                detail = writeRes.displayPath,
              )
            )
          }
          is WriteResult.Skipped -> {
            skippedCount++
            outcomes.add(
              ExportOutcomeItem(
                videoName = video.displayName,
                label = p.track.displayLanguage,
                status = ItemOutcomeStatus.SKIPPED,
                detail = writeRes.reason,
              )
            )
          }
          is WriteResult.Failed -> {
            failedCount++
            outcomes.add(
              ExportOutcomeItem(
                videoName = video.displayName,
                label = p.track.displayLanguage,
                status = ItemOutcomeStatus.FAILED,
                detail = writeRes.reason,
              )
            )
          }
        }
      }
      emit(idx, video.displayName, 1f, running = true, complete = false)
    }

    if (writtenLocalPaths.isNotEmpty()) {
      runCatching {
        MediaScannerConnection.scanFile(context, writtenLocalPaths.toTypedArray(), null, null)
      }
    }

    val finalProgress = ExportProgress(
      currentFileIndex = totalVideos,
      totalFiles = totalVideos,
      currentFileName = "",
      currentFileProgress = 1f,
      overallProgress = 1f,
      successCount = successCount,
      skippedCount = skippedCount,
      failedCount = failedCount,
      isRunning = false,
      isComplete = true,
      isCancelled = cancelled.get(),
      outcomes = outcomes,
    )
    onProgress(finalProgress)
    finalProgress
  }

  private sealed class WriteResult {
    data class Written(val displayPath: String, val localPath: String?) : WriteResult()
    data class Skipped(val reason: String) : WriteResult()
    data class Failed(val reason: String) : WriteResult()
  }

  private fun writeSubtitleOutput(
    context: Context,
    video: Video,
    fileName: String,
    content: String,
    destination: OutputDestination,
    safRootDoc: DocumentFile?,
    conflictPolicy: ConflictPolicy,
  ): WriteResult {
    return try {
      when (destination) {
        is OutputDestination.SameAsVideo, is OutputDestination.LocalDirectory -> {
          val dir = if (destination is OutputDestination.SameAsVideo) {
            File(video.path).parentFile
              ?: return WriteResult.Failed("无法获取视频所在目录（请尝试指定输出目录）")
          } else {
            File((destination as OutputDestination.LocalDirectory).path)
          }
          if (!dir.exists() && !dir.mkdirs()) {
            return WriteResult.Failed("无法创建目标目录: ${dir.absolutePath}")
          }
          val initialFile = File(dir, fileName)
          val targetFile = when {
            !initialFile.exists() -> initialFile
            conflictPolicy == ConflictPolicy.SKIP -> return WriteResult.Skipped("已跳过（同名文件已存在）: ${initialFile.name}")
            conflictPolicy == ConflictPolicy.OVERWRITE -> initialFile
            else -> uniqueLocalFile(initialFile)
          }
          FileOutputStream(targetFile, false).use { out ->
            out.write(content.toByteArray(StandardCharsets.UTF_8))
            out.flush()
          }
          WriteResult.Written(targetFile.absolutePath, targetFile.absolutePath)
        }
        is OutputDestination.SafDirectory -> {
          val root = safRootDoc ?: return WriteResult.Failed("无法访问所选导出目录（SAF 授权失效）")
          val existing = root.findFile(fileName)
          val targetDoc = when {
            existing == null -> root.createFile("application/octet-stream", fileName)
            conflictPolicy == ConflictPolicy.SKIP -> return WriteResult.Skipped("已跳过（同名文件已存在）: $fileName")
            conflictPolicy == ConflictPolicy.OVERWRITE -> existing
            else -> {
              val uniqueName = uniqueSafName(root, fileName)
              root.createFile("application/octet-stream", uniqueName)
            }
          } ?: return WriteResult.Failed("无法在目标目录创建文件: $fileName")

          context.contentResolver.openOutputStream(targetDoc.uri, "wt")?.use { out ->
            out.write(content.toByteArray(StandardCharsets.UTF_8))
            out.flush()
          } ?: return WriteResult.Failed("无法写入文件: ${targetDoc.name}")

          WriteResult.Written("${destination.displayName}/${targetDoc.name ?: fileName}", null)
        }
      }
    } catch (e: Exception) {
      Log.e(TAG, "Failed writing subtitle $fileName: ${e.message}", e)
      WriteResult.Failed("写入失败（可能是存储写入权限不足，可授予全盘管理权限或改用自定义目录）: ${e.message}")
    }
  }

  private fun uniqueLocalFile(file: File): File {
    val name = file.nameWithoutExtension
    val ext = file.extension
    val parent = file.parentFile ?: return file
    for (i in 1..MAX_RENAME_ATTEMPTS) {
      val candidateName = if (ext.isNotEmpty()) "${name}_$i.$ext" else "${name}_$i"
      val f = File(parent, candidateName)
      if (!f.exists()) return f
    }
    return File(parent, "${name}_${System.currentTimeMillis()}.$ext")
  }

  private fun uniqueSafName(root: DocumentFile, fileName: String): String {
    val dot = fileName.lastIndexOf('.')
    val base = if (dot > 0) fileName.substring(0, dot) else fileName
    val ext = if (dot > 0) fileName.substring(dot) else ""
    for (i in 1..MAX_RENAME_ATTEMPTS) {
      val candidate = "${base}_$i$ext"
      if (root.findFile(candidate) == null) return candidate
    }
    return "${base}_${System.currentTimeMillis()}$ext"
  }

  internal fun toFilenameLangTag(track: EmbeddedSubtitleTrack): String = when (track.canonicalLangKey) {
    "zh-hans" -> "chs"
    "zh-hant" -> "cht"
    "chi" -> "chi"
    else -> sanitizeFileSegment(track.canonicalLangKey).ifBlank { "und" }
  }

  private fun sanitizeFileSegment(raw: String): String =
    raw.trim()
      .replace(Regex("""[\\/:*?"<>|\s]+"""), "_")
      .trim('_')
}
