package app.marlboroadvance.mpvex.utils.media

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.zip.Inflater
import kotlin.math.min

/**
 * [Patch Subtitle-Export] 纯 Kotlin 封装字幕扫描与无损/标准化提取引擎。
 *
 * 设计目标：
 * 1. 不依赖外部 ffmpeg CLI，不抢占全局单例 MPVLib，支持在浏览器界面对单选/批量多选视频并行扫描与提取；
 * 2. 通过 Seekable FileChannel 只读取容器头（Info / Tracks / moov）并在遍历 Cluster/Block 时按 TrackNumber 跳过视频与音频负载，
 *    几十 GB 的 4K 电影也能在极短时间内完成字幕轨道提取；
 * 3. 支持 Matroska/WebM（S_TEXT/UTF8, S_TEXT/ASS, S_TEXT/SSA, S_TEXT/WEBVTT，含 zlib 压缩与 header-stripping）
 *    与 MP4/M4V/MOV（tx3g / text）；图形字幕（PGS/VobSub/DVB）会被明确标记为不可转为文本导出。
 */
object EmbeddedSubtitleExtractor {
  private const val TAG = "EmbeddedSubExtractor"
  private const val MAX_DECOMPRESSED_BLOCK_BYTES = 4 * 1024 * 1024
  private const val DEFAULT_MISSING_DURATION_MS = 3000L

  enum class ContainerType { MATROSKA, MP4, UNSUPPORTED }

  enum class EmbeddedSubCodec(val extension: String, val displayName: String, val isTextExportable: Boolean) {
    SRT("srt", "SRT", true),
    ASS("ass", "ASS", true),
    SSA("ssa", "SSA", true),
    VTT("vtt", "VTT", true),
    GRAPHIC("sub", "图形字幕", false),
    UNKNOWN("sub", "未知", false),
  }

  enum class ExportFormatMode {
    /** 保留容器内原有封装文本格式（SRT/ASS/SSA/VTT） */
    KEEP_ORIGINAL,

    /** 统一转为标准纯文本 SRT（去除 ASS/VTT 特效标签，过滤矢量绘图行） */
    CONVERT_TO_SRT,
  }

  data class EmbeddedSubtitleTrack(
    val trackNumber: Long,
    val streamIndex: Int,
    val codec: EmbeddedSubCodec,
    val rawCodecId: String,
    val languageCode: String,
    val languageIetf: String,
    val canonicalLangKey: String,
    val displayLanguage: String,
    val title: String,
    val isDefault: Boolean,
    val isForced: Boolean,
    val codecPrivate: ByteArray = ByteArray(0),
    val compressionAlgo: Int = -1,
    val compressionSettings: ByteArray = ByteArray(0),
    val isEncrypted: Boolean = false,
  ) {
    val exportable: Boolean
      get() = codec.isTextExportable && !isEncrypted

    fun targetExtension(mode: ExportFormatMode): String =
      if (mode == ExportFormatMode.CONVERT_TO_SRT && codec.isTextExportable) "srt" else codec.extension
  }

  data class InspectedSubtitleFile(
    val containerType: ContainerType,
    val tracks: List<EmbeddedSubtitleTrack>,
  )

  interface SeekableSource : AutoCloseable {
    fun size(): Long
    fun position(): Long
    fun position(newPosition: Long)
    fun read(dst: ByteArray, offset: Int = 0, length: Int = dst.size): Int
  }

  class FileChannelSeekableSource(
    private val channel: FileChannel,
    private val closeableOwner: AutoCloseable? = null,
  ) : SeekableSource {
    private val totalSize: Long = channel.size()

    override fun size(): Long = totalSize
    override fun position(): Long = channel.position()
    override fun position(newPosition: Long) {
      channel.position(newPosition.coerceIn(0L, totalSize))
    }

    override fun read(dst: ByteArray, offset: Int, length: Int): Int {
      if (length <= 0) return 0
      val buf = ByteBuffer.wrap(dst, offset, length)
      var total = 0
      while (buf.hasRemaining()) {
        val n = channel.read(buf)
        if (n < 0) break
        total += n
      }
      return if (total == 0 && length > 0) -1 else total
    }

    override fun close() {
      runCatching { channel.close() }
      runCatching { closeableOwner?.close() }
    }
  }

  class ByteArraySeekableSource(private val data: ByteArray) : SeekableSource {
    private var pos = 0

    override fun size(): Long = data.size.toLong()
    override fun position(): Long = pos.toLong()
    override fun position(newPosition: Long) {
      pos = newPosition.coerceIn(0L, data.size.toLong()).toInt()
    }

    override fun read(dst: ByteArray, offset: Int, length: Int): Int {
      if (pos >= data.size) return -1
      val n = min(length, data.size - pos)
      System.arraycopy(data, pos, dst, offset, n)
      pos += n
      return n
    }

    override fun close() = Unit
  }

  // =========================================================================
  // Public API
  // =========================================================================

  fun inspect(file: File): InspectedSubtitleFile {
    if (!file.exists() || !file.isFile || !file.canRead()) {
      return InspectedSubtitleFile(ContainerType.UNSUPPORTED, emptyList())
    }
    return FileChannelSeekableSource(FileChannel.open(file.toPath(), StandardOpenOption.READ)).use { src ->
      inspect(src)
    }
  }

  fun inspect(context: Context, uri: Uri, filePath: String? = null): InspectedSubtitleFile {
    if (!filePath.isNullOrBlank()) {
      val f = File(filePath)
      if (f.exists() && f.isFile && f.canRead()) {
        return inspect(f)
      }
    }
    val pfd = context.contentResolver.openFileDescriptor(uri, "r")
      ?: return InspectedSubtitleFile(ContainerType.UNSUPPORTED, emptyList())
    val fis = FileInputStream(pfd.fileDescriptor)
    return FileChannelSeekableSource(fis.channel, closeableOwner = {
      runCatching { fis.close() }
      runCatching { pfd.close() }
    }).use { src ->
      inspect(src)
    }
  }

  fun inspect(source: SeekableSource): InspectedSubtitleFile {
    val container = detectContainer(source)
    source.position(0L)
    return when (container) {
      ContainerType.MATROSKA -> InspectedSubtitleFile(ContainerType.MATROSKA, inspectMatroska(source).tracks)
      ContainerType.MP4 -> InspectedSubtitleFile(ContainerType.MP4, inspectMp4(source).tracks.map { it.track })
      ContainerType.UNSUPPORTED -> InspectedSubtitleFile(ContainerType.UNSUPPORTED, emptyList())
    }
  }

  fun extractTracks(
    file: File,
    tracks: List<EmbeddedSubtitleTrack>,
    formatMode: ExportFormatMode,
    onProgress: (Float) -> Unit = {},
  ): Map<Long, String> {
    if (tracks.isEmpty()) return emptyMap()
    return FileChannelSeekableSource(FileChannel.open(file.toPath(), StandardOpenOption.READ)).use { src ->
      extractTracks(src, tracks, formatMode, onProgress)
    }
  }

  fun extractTracks(
    context: Context,
    uri: Uri,
    filePath: String? = null,
    tracks: List<EmbeddedSubtitleTrack>,
    formatMode: ExportFormatMode,
    onProgress: (Float) -> Unit = {},
  ): Map<Long, String> {
    if (tracks.isEmpty()) return emptyMap()
    if (!filePath.isNullOrBlank()) {
      val f = File(filePath)
      if (f.exists() && f.isFile && f.canRead()) {
        return extractTracks(f, tracks, formatMode, onProgress)
      }
    }
    val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return emptyMap()
    val fis = FileInputStream(pfd.fileDescriptor)
    return FileChannelSeekableSource(fis.channel, closeableOwner = {
      runCatching { fis.close() }
      runCatching { pfd.close() }
    }).use { src ->
      extractTracks(src, tracks, formatMode, onProgress)
    }
  }

  fun extractTracks(
    source: SeekableSource,
    tracks: List<EmbeddedSubtitleTrack>,
    formatMode: ExportFormatMode,
    onProgress: (Float) -> Unit = {},
  ): Map<Long, String> {
    val exportable = tracks.filter { it.exportable }
    if (exportable.isEmpty()) return emptyMap()

    val container = detectContainer(source)
    source.position(0L)
    return when (container) {
      ContainerType.MATROSKA -> extractMatroska(source, exportable, formatMode, onProgress)
      ContainerType.MP4 -> extractMp4(source, exportable, formatMode, onProgress)
      ContainerType.UNSUPPORTED -> emptyMap()
    }
  }

  fun detectContainer(source: SeekableSource): ContainerType {
    if (source.size() < 12L) return ContainerType.UNSUPPORTED
    source.position(0L)
    val header = ByteArray(12)
    if (source.read(header) < 12) return ContainerType.UNSUPPORTED
    if (header[0] == 0x1A.toByte() &&
      header[1] == 0x45.toByte() &&
      header[2] == 0xDF.toByte() &&
      header[3] == 0xA3.toByte()
    ) {
      return ContainerType.MATROSKA
    }
    if (header[4] == 'f'.code.toByte() &&
      header[5] == 't'.code.toByte() &&
      header[6] == 'y'.code.toByte() &&
      header[7] == 'p'.code.toByte()
    ) {
      return ContainerType.MP4
    }
    return ContainerType.UNSUPPORTED
  }

  // =========================================================================
  // Language Normalization & Matching
  // =========================================================================

  data class NormalizedLanguage(
    val canonicalKey: String,
    val displayName: String,
    val sortPriority: Int,
  )

  fun normalizeLanguage(langCode: String, langIetf: String, title: String): NormalizedLanguage {
    val ietf = langIetf.trim().lowercase(Locale.ROOT)
    val code = langCode.trim().lowercase(Locale.ROOT)
    val lowerTitle = title.trim().lowercase(Locale.ROOT)

    val isChineseCode = code in setOf("chi", "zho", "zh", "chs", "cht", "cmn", "yue") ||
      ietf.startsWith("zh") || ietf.startsWith("cmn") || ietf.startsWith("yue")
    val hintsSimplified = ietf.contains("hans") || ietf in setOf("zh-cn", "zh-sg", "zh-my") ||
      code == "chs" || lowerTitle.contains("简体") || lowerTitle.contains("简中") ||
      lowerTitle.contains("simplified") || Regex("""\bchs\b""").containsMatchIn(lowerTitle)
    val hintsTraditional = ietf.contains("hant") || ietf in setOf("zh-tw", "zh-hk", "zh-mo") ||
      code == "cht" || lowerTitle.contains("繁体") || lowerTitle.contains("繁中") ||
      lowerTitle.contains("traditional") || Regex("""\bcht\b""").containsMatchIn(lowerTitle)
    val hintsChineseTitle = lowerTitle.contains("中文") || lowerTitle.contains("chinese") ||
      lowerTitle.contains("双语") || lowerTitle.contains("国语") || lowerTitle.contains("中字")

    if (isChineseCode || hintsSimplified || hintsTraditional ||
      ((code.isEmpty() || code == "und") && hintsChineseTitle)
    ) {
      return when {
        hintsSimplified && !hintsTraditional -> NormalizedLanguage("zh-hans", "简体中文", 1)
        hintsTraditional && !hintsSimplified -> NormalizedLanguage("zh-hant", "繁体中文", 2)
        else -> NormalizedLanguage("chi", "中文", 3)
      }
    }

    val effective = when {
      ietf.isNotEmpty() && ietf != "und" -> ietf.substringBefore('-')
      code.isNotEmpty() && code != "und" -> code
      lowerTitle.contains("english") || lowerTitle.contains("英文") || lowerTitle.contains("英语") -> "eng"
      lowerTitle.contains("japanese") || lowerTitle.contains("日语") || lowerTitle.contains("日文") -> "jpn"
      lowerTitle.contains("korean") || lowerTitle.contains("韩语") || lowerTitle.contains("韩文") -> "kor"
      else -> "und"
    }

    return when (effective) {
      "eng", "en" -> NormalizedLanguage("eng", "英语", 4)
      "jpn", "ja" -> NormalizedLanguage("jpn", "日语", 5)
      "kor", "ko" -> NormalizedLanguage("kor", "韩语", 6)
      "fre", "fra", "fr" -> NormalizedLanguage("fre", "法语", 20)
      "ger", "deu", "de" -> NormalizedLanguage("ger", "德语", 21)
      "spa", "es" -> NormalizedLanguage("spa", "西班牙语", 22)
      "rus", "ru" -> NormalizedLanguage("rus", "俄语", 23)
      "ita", "it" -> NormalizedLanguage("ita", "意大利语", 24)
      "por", "pt" -> NormalizedLanguage("por", "葡萄牙语", 25)
      "ara", "ar" -> NormalizedLanguage("ara", "阿拉伯语", 26)
      "tha", "th" -> NormalizedLanguage("tha", "泰语", 27)
      "vie", "vi" -> NormalizedLanguage("vie", "越南语", 28)
      "ind", "id" -> NormalizedLanguage("ind", "印尼语", 29)
      "und", "" -> NormalizedLanguage("und", "未指定语言", 99)
      else -> {
        val label = Locale.forLanguageTag(effective).getDisplayLanguage(Locale.SIMPLIFIED_CHINESE)
          .takeIf { it.isNotBlank() && !it.equals(effective, ignoreCase = true) }
          ?: effective.uppercase(Locale.ROOT)
        NormalizedLanguage(effective, label, 50)
      }
    }
  }

  /** 判断轨道是否属于“辅助非对话主轨”（Forced / SDH / 剧照歌曲等），供同语言多轨时优先选主轨。 */
  fun isSecondaryVariantTrack(track: EmbeddedSubtitleTrack): Boolean {
    if (track.isForced) return true
    val t = track.title.lowercase(Locale.ROOT)
    return t.contains("forced") || t.contains("sdh") || t.contains("hearing") ||
      t.contains("signs") || t.contains("songs") || t.contains("commentary") ||
      t.contains("描述") || t.contains("强制")
  }

  /** 在同语言的多条候选轨道中按优先级挑出最适合作为主字幕的一条。 */
  fun pickBestTrackForLanguage(candidates: List<EmbeddedSubtitleTrack>): EmbeddedSubtitleTrack? {
    val exportable = candidates.filter { it.exportable }
    if (exportable.isEmpty()) return null
    return exportable.minWithOrNull(
      compareBy<EmbeddedSubtitleTrack>(
        { isSecondaryVariantTrack(it) },
        { !it.isDefault },
        { it.codec == EmbeddedSubCodec.VTT },
        { it.streamIndex },
      )
    )
  }

  // =========================================================================
  // Matroska (EBML) Implementation
  // =========================================================================

  private const val EBML_HEADER_ID = 0x1A45DFA3L
  private const val SEGMENT_ID = 0x18538067L
  private const val SEEK_HEAD_ID = 0x114D9B74L
  private const val SEEK_ID = 0x4DBBL
  private const val SEEK_TARGET_ID = 0x53ABL
  private const val SEEK_POSITION_ID = 0x53ACL
  private const val INFO_ID = 0x1549A966L
  private const val TIMECODE_SCALE_ID = 0x2AD7B1L
  private const val TRACKS_ID = 0x1654AE6BL
  private const val TRACK_ENTRY_ID = 0xAEL
  private const val TRACK_NUMBER_ID = 0xD7L
  private const val TRACK_TYPE_ID = 0x83L
  private const val FLAG_DEFAULT_ID = 0x88L
  private const val FLAG_FORCED_ID = 0x55AAL
  private const val NAME_ID = 0x536EL
  private const val LANGUAGE_ID = 0x22B59CL
  private const val LANGUAGE_IETF_ID = 0x22B59DL
  private const val CODEC_ID = 0x86L
  private const val CODEC_PRIVATE_ID = 0x63A2L
  private const val CONTENT_ENCODINGS_ID = 0x6D80L
  private const val CONTENT_ENCODING_ID = 0x6240L
  private const val CONTENT_COMPRESSION_ID = 0x5034L
  private const val CONTENT_COMP_ALGO_ID = 0x4254L
  private const val CONTENT_COMP_SETTINGS_ID = 0x4255L
  private const val CONTENT_ENCRYPTION_ID = 0x5035L
  private const val CLUSTER_ID = 0x1F43B675L
  private const val CLUSTER_TIMECODE_ID = 0xE7L
  private const val SIMPLE_BLOCK_ID = 0xA3L
  private const val BLOCK_GROUP_ID = 0xA0L
  private const val BLOCK_ID = 0xA1L
  private const val BLOCK_DURATION_ID = 0x9BL

  private val TOP_LEVEL_SEGMENT_CHILDREN = setOf(
    SEEK_HEAD_ID, INFO_ID, TRACKS_ID, CLUSTER_ID,
    0x1C53BB6BL, // Cues
    0x1941A469L, // Attachments
    0x1043A770L, // Chapters
    0x1254C367L, // Tags
  )

  private data class MatroskaMeta(
    val segmentDataOffset: Long,
    val segmentEnd: Long,
    val timecodeScaleNs: Long,
    val tracks: List<EmbeddedSubtitleTrack>,
  )

  private data class EbmlElementHeader(
    val id: Long,
    val size: Long, // -1 means unknown size
    val elementStart: Long,
    val dataStart: Long,
    val elementEnd: Long, // Long.MAX_VALUE when unknown size
  )

  private fun inspectMatroska(source: SeekableSource): MatroskaMeta {
    val fileSize = source.size()
    source.position(0L)

    var segmentDataOffset = 0L
    var segmentEnd = fileSize
    var foundSegment = false

    while (source.position() < fileSize) {
      val elem = readElementHeader(source, fileSize) ?: break
      if (elem.id == SEGMENT_ID) {
        segmentDataOffset = elem.dataStart
        segmentEnd = if (elem.size < 0L) fileSize else min(elem.elementEnd, fileSize)
        foundSegment = true
        break
      }
      if (elem.size < 0L || elem.elementEnd < elem.dataStart) break
      source.position(elem.elementEnd)
    }

    if (!foundSegment) {
      return MatroskaMeta(0L, 0L, 1_000_000L, emptyList())
    }

    var timecodeScaleNs = 1_000_000L
    var tracks = emptyList<EmbeddedSubtitleTrack>()
    var foundInfo = false
    var foundTracks = false
    val seekTargets = mutableMapOf<Long, Long>()

    source.position(segmentDataOffset)
    while (source.position() < segmentEnd) {
      val elem = readElementHeader(source, segmentEnd) ?: break
      when (elem.id) {
        INFO_ID -> {
          timecodeScaleNs = parseMatroskaInfo(source, elem.dataStart, min(elem.elementEnd, segmentEnd))
          foundInfo = true
        }
        TRACKS_ID -> {
          tracks = parseMatroskaTracks(source, elem.dataStart, min(elem.elementEnd, segmentEnd))
          foundTracks = true
        }
        SEEK_HEAD_ID -> {
          parseMatroskaSeekHead(source, elem.dataStart, min(elem.elementEnd, segmentEnd), seekTargets)
        }
        CLUSTER_ID -> {
          // 遇到第一个 Cluster 时停止顺序扫描，避免扫描大体积音视频负载；若 Tracks 位于文件末尾则查 SeekHead 跳转
          break
        }
      }
      if (foundInfo && foundTracks) break
      if (elem.size < 0L || elem.elementEnd < elem.dataStart) break
      source.position(elem.elementEnd)
    }

    if (!foundInfo) {
      seekTargets[INFO_ID]?.let { relPos ->
        val absPos = segmentDataOffset + relPos
        if (absPos in segmentDataOffset until segmentEnd) {
          source.position(absPos)
          val elem = readElementHeader(source, segmentEnd)
          if (elem != null && elem.id == INFO_ID) {
            timecodeScaleNs = parseMatroskaInfo(source, elem.dataStart, min(elem.elementEnd, segmentEnd))
          }
        }
      }
    }

    if (!foundTracks) {
      seekTargets[TRACKS_ID]?.let { relPos ->
        val absPos = segmentDataOffset + relPos
        if (absPos in segmentDataOffset until segmentEnd) {
          source.position(absPos)
          val elem = readElementHeader(source, segmentEnd)
          if (elem != null && elem.id == TRACKS_ID) {
            tracks = parseMatroskaTracks(source, elem.dataStart, min(elem.elementEnd, segmentEnd))
          }
        }
      }
    }

    return MatroskaMeta(segmentDataOffset, segmentEnd, timecodeScaleNs, tracks)
  }

  private fun parseMatroskaSeekHead(
    source: SeekableSource,
    start: Long,
    end: Long,
    targets: MutableMap<Long, Long>,
  ) {
    source.position(start)
    while (source.position() < end) {
      val elem = readElementHeader(source, end) ?: break
      if (elem.id == SEEK_ID && elem.elementEnd <= end) {
        var seekId = -1L
        var seekPos = -1L
        source.position(elem.dataStart)
        while (source.position() < elem.elementEnd) {
          val sub = readElementHeader(source, elem.elementEnd) ?: break
          when (sub.id) {
            SEEK_TARGET_ID -> seekId = readUnsignedInt(source, sub.size.toInt())
            SEEK_POSITION_ID -> seekPos = readUnsignedInt(source, sub.size.toInt())
          }
          if (sub.size < 0L) break
          source.position(sub.elementEnd)
        }
        if (seekId > 0L && seekPos >= 0L) {
          targets.putIfAbsent(seekId, seekPos)
        }
      }
      if (elem.size < 0L || elem.elementEnd < elem.dataStart) break
      source.position(elem.elementEnd)
    }
  }

  private fun parseMatroskaInfo(source: SeekableSource, start: Long, end: Long): Long {
    var scale = 1_000_000L
    source.position(start)
    while (source.position() < end) {
      val elem = readElementHeader(source, end) ?: break
      if (elem.id == TIMECODE_SCALE_ID && elem.size in 1..8) {
        val v = readUnsignedInt(source, elem.size.toInt())
        if (v > 0L) scale = v
      }
      if (elem.size < 0L || elem.elementEnd < elem.dataStart) break
      source.position(elem.elementEnd)
    }
    return scale
  }

  private fun parseMatroskaTracks(
    source: SeekableSource,
    start: Long,
    end: Long,
  ): List<EmbeddedSubtitleTrack> {
    val result = mutableListOf<EmbeddedSubtitleTrack>()
    var subIndex = 0
    source.position(start)
    while (source.position() < end) {
      val elem = readElementHeader(source, end) ?: break
      if (elem.id == TRACK_ENTRY_ID) {
        val track = parseMatroskaTrackEntry(source, elem.dataStart, min(elem.elementEnd, end), subIndex)
        if (track != null) {
          result.add(track)
          subIndex++
        }
      }
      if (elem.size < 0L || elem.elementEnd < elem.dataStart) break
      source.position(elem.elementEnd)
    }
    return result
  }

  private fun parseMatroskaTrackEntry(
    source: SeekableSource,
    start: Long,
    end: Long,
    streamIndex: Int,
  ): EmbeddedSubtitleTrack? {
    var trackNumber = -1L
    var trackType = -1L
    var codecId = ""
    var codecPrivate = ByteArray(0)
    var language = ""
    var languageIetf = ""
    var name = ""
    var isDefault = true
    var isForced = false
    var compressionAlgo = -1
    var compressionSettings = ByteArray(0)
    var isEncrypted = false

    source.position(start)
    while (source.position() < end) {
      val elem = readElementHeader(source, end) ?: break
      val sz = elem.size
      when (elem.id) {
        TRACK_NUMBER_ID -> if (sz in 1..8) trackNumber = readUnsignedInt(source, sz.toInt())
        TRACK_TYPE_ID -> if (sz in 1..8) trackType = readUnsignedInt(source, sz.toInt())
        FLAG_DEFAULT_ID -> if (sz in 1..8) isDefault = readUnsignedInt(source, sz.toInt()) != 0L
        FLAG_FORCED_ID -> if (sz in 1..8) isForced = readUnsignedInt(source, sz.toInt()) != 0L
        NAME_ID -> if (sz in 0..65536) name = readUtf8String(source, sz.toInt())
        LANGUAGE_ID -> if (sz in 0..256) language = readUtf8String(source, sz.toInt())
        LANGUAGE_IETF_ID -> if (sz in 0..256) languageIetf = readUtf8String(source, sz.toInt())
        CODEC_ID -> if (sz in 0..256) codecId = readUtf8String(source, sz.toInt())
        CODEC_PRIVATE_ID -> if (sz in 1..MAX_DECOMPRESSED_BLOCK_BYTES) codecPrivate = readBytes(source, sz.toInt())
        CONTENT_ENCODINGS_ID -> {
          val enc = parseContentEncodings(source, elem.dataStart, min(elem.elementEnd, end))
          compressionAlgo = enc.algo
          compressionSettings = enc.settings
          isEncrypted = enc.encrypted
        }
      }
      if (elem.size < 0L || elem.elementEnd < elem.dataStart) break
      source.position(elem.elementEnd)
    }

    // Matroska TrackType 0x11 (17) = subtitle
    if (trackType != 17L || trackNumber <= 0L) return null

    val codec = mapMatroskaCodec(codecId)
    val normLang = normalizeLanguage(language, languageIetf, name)
    return EmbeddedSubtitleTrack(
      trackNumber = trackNumber,
      streamIndex = streamIndex,
      codec = codec,
      rawCodecId = codecId,
      languageCode = language.trim(),
      languageIetf = languageIetf.trim(),
      canonicalLangKey = normLang.canonicalKey,
      displayLanguage = normLang.displayName,
      title = name.trim(),
      isDefault = isDefault,
      isForced = isForced,
      codecPrivate = codecPrivate,
      compressionAlgo = compressionAlgo,
      compressionSettings = compressionSettings,
      isEncrypted = isEncrypted,
    )
  }

  private data class ContentEncodingInfo(
    val algo: Int = -1,
    val settings: ByteArray = ByteArray(0),
    val encrypted: Boolean = false,
  )

  private fun parseContentEncodings(source: SeekableSource, start: Long, end: Long): ContentEncodingInfo {
    var algo = -1
    var settings = ByteArray(0)
    var encrypted = false
    source.position(start)
    while (source.position() < end) {
      val enc = readElementHeader(source, end) ?: break
      if (enc.id == CONTENT_ENCODING_ID) {
        source.position(enc.dataStart)
        val encEnd = min(enc.elementEnd, end)
        while (source.position() < encEnd) {
          val sub = readElementHeader(source, encEnd) ?: break
          when (sub.id) {
            CONTENT_COMPRESSION_ID -> {
              val compEnd = min(sub.elementEnd, encEnd)
              source.position(sub.dataStart)
              while (source.position() < compEnd) {
                val c = readElementHeader(source, compEnd) ?: break
                when (c.id) {
                  CONTENT_COMP_ALGO_ID -> if (c.size in 1..8) algo = readUnsignedInt(source, c.size.toInt()).toInt()
                  CONTENT_COMP_SETTINGS_ID -> if (c.size in 1..4096) settings = readBytes(source, c.size.toInt())
                }
                if (c.size < 0L) break
                source.position(c.elementEnd)
              }
            }
            CONTENT_ENCRYPTION_ID -> encrypted = true
          }
          if (sub.size < 0L) break
          source.position(sub.elementEnd)
        }
      }
      if (enc.size < 0L) break
      source.position(enc.elementEnd)
    }
    return ContentEncodingInfo(algo, settings, encrypted)
  }

  private fun mapMatroskaCodec(codecId: String): EmbeddedSubCodec {
    val upper = codecId.trim().uppercase(Locale.ROOT)
    return when {
      upper == "S_TEXT/UTF8" -> EmbeddedSubCodec.SRT
      upper == "S_TEXT/ASS" -> EmbeddedSubCodec.ASS
      upper == "S_TEXT/SSA" -> EmbeddedSubCodec.SSA
      upper == "S_TEXT/WEBVTT" || upper.startsWith("D_WEBVTT") -> EmbeddedSubCodec.VTT
      upper.contains("PGS") || upper.contains("VOBSUB") || upper.contains("DVBSUB") ||
        upper.contains("KATE") || upper.contains("HDMV") -> EmbeddedSubCodec.GRAPHIC
      else -> EmbeddedSubCodec.UNKNOWN
    }
  }

  private data class RawSubtitleCue(
    val startMs: Long,
    val endMs: Long?,
    val readOrder: Long,
    val text: String,
  )

  private fun extractMatroska(
    source: SeekableSource,
    targetTracks: List<EmbeddedSubtitleTrack>,
    formatMode: ExportFormatMode,
    onProgress: (Float) -> Unit,
  ): Map<Long, String> {
    val meta = inspectMatroska(source)
    if (meta.tracks.isEmpty()) return emptyMap()

    val metaByNumber = meta.tracks.associateBy { it.trackNumber }
    val activeTracks = targetTracks.mapNotNull { metaByNumber[it.trackNumber] }.filter { it.exportable }
    if (activeTracks.isEmpty()) return emptyMap()

    val trackByNumber = activeTracks.associateBy { it.trackNumber }
    val cuesByTrack = activeTracks.associate { it.trackNumber to mutableListOf<RawSubtitleCue>() }
    val targetNumbers = trackByNumber.keys
    val scaleNs = meta.timecodeScaleNs

    var lastReportedPct = -1
    var seqCounter = 0L

    source.position(meta.segmentDataOffset)
    while (source.position() < meta.segmentEnd) {
      val elem = readElementHeader(source, meta.segmentEnd) ?: break
      if (elem.id == CLUSTER_ID) {
        val clusterEnd = if (elem.size < 0L) meta.segmentEnd else min(elem.elementEnd, meta.segmentEnd)
        var clusterTimecode = 0L

        source.position(elem.dataStart)
        while (source.position() < clusterEnd) {
          val child = readElementHeader(source, clusterEnd) ?: break
          // 当 Cluster 尺寸未知时，遇到任何 Segment 顶层同级元素（含下一个 Cluster）即回退指针并结束当前 Cluster
          if (elem.size < 0L && child.id in TOP_LEVEL_SEGMENT_CHILDREN) {
            source.position(child.elementStart)
            break
          }

          when (child.id) {
            CLUSTER_TIMECODE_ID -> {
              if (child.size in 1..8) {
                clusterTimecode = readUnsignedInt(source, child.size.toInt())
              }
            }
            SIMPLE_BLOCK_ID -> {
              val blockEnd = min(child.elementEnd, clusterEnd)
              parseMatroskaBlock(
                source = source,
                blockStart = child.dataStart,
                blockEnd = blockEnd,
                targetNumbers = targetNumbers,
                trackByNumber = trackByNumber,
                clusterTimecode = clusterTimecode,
                scaleNs = scaleNs,
                blockDurationTicks = null,
                seqCounterProvider = { seqCounter++ },
                cuesByTrack = cuesByTrack,
              )
            }
            BLOCK_GROUP_ID -> {
              val groupEnd = min(child.elementEnd, clusterEnd)
              parseMatroskaBlockGroup(
                source = source,
                groupStart = child.dataStart,
                groupEnd = groupEnd,
                targetNumbers = targetNumbers,
                trackByNumber = trackByNumber,
                clusterTimecode = clusterTimecode,
                scaleNs = scaleNs,
                seqCounterProvider = { seqCounter++ },
                cuesByTrack = cuesByTrack,
              )
            }
          }

          if (child.size < 0L || child.elementEnd < child.dataStart) break
          source.position(min(child.elementEnd, clusterEnd))

          val pct = ((source.position().toDouble() / meta.segmentEnd.coerceAtLeast(1L)) * 100.0).toInt()
          if (pct != lastReportedPct) {
            lastReportedPct = pct
            onProgress((pct / 100f).coerceIn(0f, 1f))
          }
        }
      }

      if (elem.size < 0L) {
        // 未知大小的 Cluster 已经在内循环结束时将 position 停在下一个顶层元素处；若未前进则停止防止死循环
        if (source.position() <= elem.dataStart) break
        continue
      }
      if (elem.elementEnd <= elem.dataStart) break
      source.position(min(elem.elementEnd, meta.segmentEnd))
    }

    onProgress(1f)
    return activeTracks.associate { track ->
      val raw = cuesByTrack[track.trackNumber].orEmpty()
      track.trackNumber to serializeExtractedTrack(track, raw, formatMode)
    }
  }

  private fun parseMatroskaBlockGroup(
    source: SeekableSource,
    groupStart: Long,
    groupEnd: Long,
    targetNumbers: Set<Long>,
    trackByNumber: Map<Long, EmbeddedSubtitleTrack>,
    clusterTimecode: Long,
    scaleNs: Long,
    seqCounterProvider: () -> Long,
    cuesByTrack: Map<Long, MutableList<RawSubtitleCue>>,
  ) {
    var blockTrackNum: Long? = null
    var relTimecode = 0
    var frames: List<ByteArray> = emptyList()
    var durationTicks: Long? = null

    source.position(groupStart)
    while (source.position() < groupEnd) {
      val sub = readElementHeader(source, groupEnd) ?: break
      when (sub.id) {
        BLOCK_ID -> {
          val bStart = sub.dataStart
          val bEnd = min(sub.elementEnd, groupEnd)
          val trackNum = readDataVint(source, bEnd)
          if (trackNum == null || trackNum !in targetNumbers) {
            // 非目标字幕轨，直接跳出整个 BlockGroup，避免读取大负载或多余子元素
            source.position(groupEnd)
            return
          }
          if (bEnd - source.position() < 3L) {
            source.position(groupEnd)
            return
          }
          blockTrackNum = trackNum
          relTimecode = readSignedInt16(source)
          val flags = readByte(source)
          val track = trackByNumber[trackNum]
          if (track != null && source.position() <= bEnd) {
            val rawFrames = readLacedFrames(source, bEnd, flags)
            frames = rawFrames.mapNotNull { decompressPayload(it, track) }
          }
        }
        BLOCK_DURATION_ID -> {
          if (sub.size in 1..8) {
            durationTicks = readUnsignedInt(source, sub.size.toInt())
          }
        }
      }
      if (sub.size < 0L || sub.elementEnd < sub.dataStart) break
      source.position(min(sub.elementEnd, groupEnd))
    }

    val tNum = blockTrackNum ?: return
    if (frames.isEmpty()) return
    val startMs = (((clusterTimecode + relTimecode) * scaleNs) / 1_000_000L).coerceAtLeast(0L)
    val endMs = durationTicks?.let { ticks ->
      startMs + ((ticks * scaleNs) / 1_000_000L).coerceAtLeast(0L)
    }
    val list = cuesByTrack[tNum] ?: return
    for (frame in frames) {
      val text = String(frame, StandardCharsets.UTF_8)
      if (text.isNotEmpty()) {
        list.add(RawSubtitleCue(startMs = startMs, endMs = endMs, readOrder = seqCounterProvider(), text = text))
      }
    }
  }

  private fun parseMatroskaBlock(
    source: SeekableSource,
    blockStart: Long,
    blockEnd: Long,
    targetNumbers: Set<Long>,
    trackByNumber: Map<Long, EmbeddedSubtitleTrack>,
    clusterTimecode: Long,
    scaleNs: Long,
    blockDurationTicks: Long?,
    seqCounterProvider: () -> Long,
    cuesByTrack: Map<Long, MutableList<RawSubtitleCue>>,
  ) {
    source.position(blockStart)
    val trackNum = readDataVint(source, blockEnd) ?: return
    if (trackNum !in targetNumbers) return
    if (blockEnd - source.position() < 3L) return

    val relTimecode = readSignedInt16(source)
    val flags = readByte(source)
    val track = trackByNumber[trackNum] ?: return
    val rawFrames = readLacedFrames(source, blockEnd, flags)
    val startMs = (((clusterTimecode + relTimecode) * scaleNs) / 1_000_000L).coerceAtLeast(0L)
    val endMs = blockDurationTicks?.let { ticks ->
      startMs + ((ticks * scaleNs) / 1_000_000L).coerceAtLeast(0L)
    }
    val list = cuesByTrack[trackNum] ?: return
    for (raw in rawFrames) {
      val payload = decompressPayload(raw, track) ?: continue
      val text = String(payload, StandardCharsets.UTF_8)
      if (text.isNotEmpty()) {
        list.add(RawSubtitleCue(startMs = startMs, endMs = endMs, readOrder = seqCounterProvider(), text = text))
      }
    }
  }

  private fun readLacedFrames(source: SeekableSource, end: Long, flags: Int): List<ByteArray> {
    val remaining = (end - source.position()).toInt().coerceAtLeast(0)
    if (remaining == 0 || remaining > MAX_DECOMPRESSED_BLOCK_BYTES) return emptyList()

    val lacing = (flags ushr 1) and 0x03
    if (lacing == 0) {
      return listOf(readBytes(source, remaining))
    }

    val frameCount = readByte(source) + 1
    if (frameCount <= 1 || frameCount > 64) {
      val rest = (end - source.position()).toInt().coerceAtLeast(0)
      return if (rest > 0) listOf(readBytes(source, rest)) else emptyList()
    }

    val sizes = IntArray(frameCount)
    when (lacing) {
      1 -> { // Xiph lacing
        var sum = 0
        for (i in 0 until frameCount - 1) {
          var s = 0
          while (source.position() < end) {
            val b = readByte(source)
            s += b
            if (b != 255) break
          }
          sizes[i] = s
          sum += s
        }
        sizes[frameCount - 1] = ((end - source.position()).toInt() - sum).coerceAtLeast(0)
      }
      2 -> { // Fixed-size lacing
        val rem = (end - source.position()).toInt().coerceAtLeast(0)
        val each = rem / frameCount
        for (i in 0 until frameCount) sizes[i] = each
      }
      3 -> { // EBML lacing
        val first = readDataVint(source, end)?.toInt() ?: return emptyList()
        sizes[0] = first
        var prev = first
        var sum = first
        for (i in 1 until frameCount - 1) {
          val delta = readSignedVint(source, end)?.toInt() ?: break
          prev += delta
          sizes[i] = prev.coerceAtLeast(0)
          sum += sizes[i]
        }
        sizes[frameCount - 1] = ((end - source.position()).toInt() - sum).coerceAtLeast(0)
      }
    }

    return buildList(frameCount) {
      for (sz in sizes) {
        val avail = (end - source.position()).toInt()
        if (sz in 1..avail) {
          add(readBytes(source, sz))
        }
      }
    }
  }

  private fun decompressPayload(raw: ByteArray, track: EmbeddedSubtitleTrack): ByteArray? {
    return when (track.compressionAlgo) {
      -1 -> raw
      3 -> { // Header stripping: prepend ContentCompSettings
        if (track.compressionSettings.isEmpty()) raw else track.compressionSettings + raw
      }
      0 -> { // Zlib compression
        val inflater = Inflater()
        try {
          inflater.setInput(raw)
          val out = ByteArrayOutputStream(raw.size * 2)
          val buf = ByteArray(4096)
          while (!inflater.finished()) {
            val count = inflater.inflate(buf)
            if (count == 0) {
              if (inflater.needsInput() || inflater.needsDictionary()) break
            }
            if (out.size() + count > MAX_DECOMPRESSED_BLOCK_BYTES) break
            out.write(buf, 0, count)
          }
          out.toByteArray()
        } catch (e: Exception) {
          Log.w(TAG, "Zlib decompression failed on track ${track.trackNumber}: ${e.message}")
          null
        } finally {
          inflater.end()
        }
      }
      else -> null
    }
  }

  // =========================================================================
  // Serialization (Keep Original vs Convert to Standard SRT)
  // =========================================================================

  private fun serializeExtractedTrack(
    track: EmbeddedSubtitleTrack,
    rawCues: List<RawSubtitleCue>,
    formatMode: ExportFormatMode,
  ): String {
    if (rawCues.isEmpty()) return ""

    val sorted = rawCues.sortedWith(compareBy<RawSubtitleCue>({ it.startMs }, { it.readOrder }))
    val resolved = sorted.mapIndexed { idx, cue ->
      val fallbackEnd = sorted.getOrNull(idx + 1)?.startMs
        ?.takeIf { it > cue.startMs }
        ?.coerceAtMost(cue.startMs + 6000L)
        ?: (cue.startMs + DEFAULT_MISSING_DURATION_MS)
      val endMs = cue.endMs?.takeIf { it > cue.startMs } ?: fallbackEnd
      cue.copy(endMs = endMs)
    }

    if (formatMode == ExportFormatMode.CONVERT_TO_SRT ||
      track.codec == EmbeddedSubCodec.SRT
    ) {
      return serializeAsSrt(track, resolved)
    }

    return when (track.codec) {
      EmbeddedSubCodec.ASS, EmbeddedSubCodec.SSA -> serializeAsAss(track, resolved)
      EmbeddedSubCodec.VTT -> serializeAsVtt(resolved)
      else -> serializeAsSrt(track, resolved)
    }
  }

  private fun serializeAsSrt(track: EmbeddedSubtitleTrack, cues: List<RawSubtitleCue>): String {
    val sb = StringBuilder(cues.size * 64)
    var index = 1
    for (cue in cues) {
      val cleanedText = when (track.codec) {
        EmbeddedSubCodec.ASS, EmbeddedSubCodec.SSA -> {
          val dialogueText = extractAssBlockDialogueText(cue.text) ?: continue
          cleanAssDialogueToPlainText(dialogueText)
        }
        EmbeddedSubCodec.VTT -> cleanVttCueToPlainText(cue.text)
        else -> cleanSrtCueText(cue.text)
      }
      if (cleanedText.isBlank()) continue
      val endMs = cue.endMs ?: (cue.startMs + DEFAULT_MISSING_DURATION_MS)
      sb.append(index++).append('\n')
      sb.append(formatSrtTime(cue.startMs)).append(" --> ").append(formatSrtTime(endMs)).append('\n')
      sb.append(cleanedText).append("\n\n")
    }
    return sb.toString()
  }

  private fun serializeAsAss(track: EmbeddedSubtitleTrack, cues: List<RawSubtitleCue>): String {
    val header = if (track.codecPrivate.isNotEmpty()) {
      String(track.codecPrivate, StandardCharsets.UTF_8)
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .trimEnd()
    } else {
      DEFAULT_ASS_HEADER
    }

    val sb = StringBuilder(header.length + cues.size * 80)
    sb.append(header).append('\n')
    if (!header.contains("[Events]", ignoreCase = true)) {
      sb.append("\n[Events]\n")
      sb.append("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
    } else if (!header.substringAfterLast("[Events]").contains("Format:", ignoreCase = true)) {
      sb.append("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
    }

    for (cue in cues) {
      val endMs = cue.endMs ?: (cue.startMs + DEFAULT_MISSING_DURATION_MS)
      // MKV S_TEXT/ASS 块内文本格式：ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text
      val fields = cue.text.replace("\r\n", "").replace("\n", "\\N").split(',', limit = 9)
      if (fields.size >= 9) {
        val layer = fields[1].ifBlank { "0" }
        val style = fields[2].ifBlank { "Default" }
        val name = fields[3]
        val mL = fields[4].ifBlank { "0" }
        val mR = fields[5].ifBlank { "0" }
        val mV = fields[6].ifBlank { "0" }
        val effect = fields[7]
        val text = fields[8]
        sb.append("Dialogue: ")
          .append(layer).append(',')
          .append(formatAssTime(cue.startMs)).append(',')
          .append(formatAssTime(endMs)).append(',')
          .append(style).append(',')
          .append(name).append(',')
          .append(mL).append(',')
          .append(mR).append(',')
          .append(mV).append(',')
          .append(effect).append(',')
          .append(text).append('\n')
      } else {
        sb.append("Dialogue: 0,")
          .append(formatAssTime(cue.startMs)).append(',')
          .append(formatAssTime(endMs))
          .append(",Default,,0,0,0,,")
          .append(cue.text.replace("\r\n", "\\N").replace("\n", "\\N"))
          .append('\n')
      }
    }
    return sb.toString()
  }

  private fun serializeAsVtt(cues: List<RawSubtitleCue>): String {
    val sb = StringBuilder(cues.size * 64 + 16)
    sb.append("WEBVTT\n\n")
    for (cue in cues) {
      val text = cue.text.replace("\r\n", "\n").trim()
      if (text.isBlank()) continue
      val endMs = cue.endMs ?: (cue.startMs + DEFAULT_MISSING_DURATION_MS)
      sb.append(formatVttTime(cue.startMs)).append(" --> ").append(formatVttTime(endMs)).append('\n')
      sb.append(text).append("\n\n")
    }
    return sb.toString()
  }

  internal fun extractAssBlockDialogueText(mkvBlockText: String): String? {
    val fields = mkvBlockText.split(',', limit = 9)
    return if (fields.size >= 9) fields[8] else mkvBlockText
  }

  internal fun cleanAssDialogueToPlainText(rawDialogue: String): String {
    // 跳过矢量绘图命令（{\p1}...），否则转为 SRT 会输出大量数字坐标垃圾
    if (ASS_DRAWING_MODE_REGEX.containsMatchIn(rawDialogue)) {
      val strippedDrawing = ASS_DRAWING_SEGMENT_REGEX.replace(rawDialogue, "")
      if (strippedDrawing.isBlank() || strippedDrawing == rawDialogue && ASS_DRAWING_OPEN_REGEX.containsMatchIn(rawDialogue)) {
        return ""
      }
    }
    val withoutTags = ASS_OVERRIDE_TAG_REGEX.replace(rawDialogue, "")
    return withoutTags
      .replace("\\N", "\n")
      .replace("\\n", "\n")
      .replace("\\h", " ")
      .replace("\r\n", "\n")
      .lines()
      .map { it.trim() }
      .filter { it.isNotEmpty() }
      .joinToString("\n")
  }

  private fun cleanVttCueToPlainText(raw: String): String =
    VTT_TAG_REGEX.replace(raw.replace("\r\n", "\n"), "")
      .lines()
      .map { it.trim() }
      .filter { it.isNotEmpty() }
      .joinToString("\n")

  private fun cleanSrtCueText(raw: String): String =
    raw.replace("\r\n", "\n")
      .replace("\\N", "\n")
      .lines()
      .map { it.trimEnd() }
      .filter { it.isNotEmpty() }
      .joinToString("\n")

  private fun formatSrtTime(ms: Long): String {
    val safe = ms.coerceAtLeast(0L)
    val h = safe / 3_600_000L
    val m = (safe % 3_600_000L) / 60_000L
    val s = (safe % 60_000L) / 1_000L
    val millis = safe % 1_000L
    return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, millis)
  }

  private fun formatVttTime(ms: Long): String {
    val safe = ms.coerceAtLeast(0L)
    val h = safe / 3_600_000L
    val m = (safe % 3_600_000L) / 60_000L
    val s = (safe % 60_000L) / 1_000L
    val millis = safe % 1_000L
    return String.format(Locale.US, "%02d:%02d:%02d.%03d", h, m, s, millis)
  }

  private fun formatAssTime(ms: Long): String {
    val safe = ms.coerceAtLeast(0L)
    val h = safe / 3_600_000L
    val m = (safe % 3_600_000L) / 60_000L
    val s = (safe % 60_000L) / 1_000L
    val cs = (safe % 1_000L) / 10L
    return String.format(Locale.US, "%d:%02d:%02d.%02d", h, m, s, cs)
  }

  // =========================================================================
  // MP4 / MOV (ISO-BMFF tx3g / text) Implementation
  // =========================================================================

  private data class Mp4TrackMeta(
    val track: EmbeddedSubtitleTrack,
    val timescale: Long,
    val stts: List<Pair<Long, Long>>, // (sampleCount, sampleDelta)
    val stsc: List<Triple<Long, Long, Long>>, // (firstChunk, samplesPerChunk, descIndex)
    val sampleSizes: IntArray,
    val chunkOffsets: LongArray,
  )

  private data class Mp4InspectResult(val tracks: List<Mp4TrackMeta>)

  private fun inspectMp4(source: SeekableSource): Mp4InspectResult {
    val fileSize = source.size()
    source.position(0L)
    while (source.position() + 8L <= fileSize) {
      val box = readMp4BoxHeader(source, fileSize) ?: break
      if (box.type == "moov") {
        return parseMp4Moov(source, box.dataStart, min(box.end, fileSize))
      }
      if (box.end <= box.dataStart) break
      source.position(box.end)
    }
    return Mp4InspectResult(emptyList())
  }

  private fun extractMp4(
    source: SeekableSource,
    targetTracks: List<EmbeddedSubtitleTrack>,
    formatMode: ExportFormatMode,
    onProgress: (Float) -> Unit,
  ): Map<Long, String> {
    val meta = inspectMp4(source)
    val wantedIds = targetTracks.map { it.trackNumber }.toSet()
    val targets = meta.tracks.filter { it.track.trackNumber in wantedIds && it.track.exportable }
    if (targets.isEmpty()) return emptyMap()

    val result = mutableMapOf<Long, String>()
    targets.forEachIndexed { idx, mp4Track ->
      val cues = readMp4Tx3gCues(source, mp4Track)
      result[mp4Track.track.trackNumber] = serializeExtractedTrack(mp4Track.track, cues, formatMode)
      onProgress(((idx + 1).toFloat() / targets.size).coerceIn(0f, 1f))
    }
    return result
  }

  private fun readMp4Tx3gCues(source: SeekableSource, meta: Mp4TrackMeta): List<RawSubtitleCue> {
    if (meta.chunkOffsets.isEmpty() || meta.sampleSizes.isEmpty() || meta.timescale <= 0L) return emptyList()
    val cues = mutableListOf<RawSubtitleCue>()
    val totalSamples = meta.sampleSizes.size

    // 预计算每个 sample 的 (startTicks, durationTicks)
    val sampleTimes = LongArray(totalSamples)
    val sampleDurations = LongArray(totalSamples)
    var sampleIdx = 0
    var currentTick = 0L
    for ((count, delta) in meta.stts) {
      for (k in 0 until count.toInt()) {
        if (sampleIdx >= totalSamples) break
        sampleTimes[sampleIdx] = currentTick
        sampleDurations[sampleIdx] = delta
        currentTick += delta
        sampleIdx++
      }
      if (sampleIdx >= totalSamples) break
    }

    // 遍历 stsc 映射每个 chunk 里的 samples 偏移
    var curSample = 0
    var seq = 0L
    val totalChunks = meta.chunkOffsets.size
    for (chunkIdx in 0 until totalChunks) {
      if (curSample >= totalSamples) break
      val chunkOneBased = (chunkIdx + 1).toLong()
      val samplesInChunk = findSamplesPerChunk(meta.stsc, chunkOneBased).toInt()
      var offset = meta.chunkOffsets[chunkIdx]

      for (s in 0 until samplesInChunk) {
        if (curSample >= totalSamples) break
        val sz = meta.sampleSizes[curSample]
        if (sz >= 2 && sz <= MAX_DECOMPRESSED_BLOCK_BYTES) {
          source.position(offset)
          val raw = readBytes(source, sz)
          if (raw.size >= 2) {
            val textLen = ((raw[0].toInt() and 0xFF) shl 8) or (raw[1].toInt() and 0xFF)
            if (textLen > 0 && 2 + textLen <= raw.size) {
              val text = String(raw, 2, textLen, StandardCharsets.UTF_8)
              val startMs = (sampleTimes[curSample] * 1000L) / meta.timescale
              val durMs = (sampleDurations[curSample] * 1000L) / meta.timescale
              if (text.isNotBlank() && durMs > 0L) {
                cues.add(RawSubtitleCue(startMs, startMs + durMs, seq++, text))
              }
            }
          }
        }
        offset += sz
        curSample++
      }
    }
    return cues
  }

  private fun findSamplesPerChunk(stsc: List<Triple<Long, Long, Long>>, chunkOneBased: Long): Long {
    var result = 1L
    for ((firstChunk, spc, _) in stsc) {
      if (chunkOneBased >= firstChunk) {
        result = spc
      } else {
        break
      }
    }
    return result
  }

  private data class Mp4BoxHeader(val type: String, val dataStart: Long, val end: Long)

  private fun readMp4BoxHeader(source: SeekableSource, limit: Long): Mp4BoxHeader? {
    val start = source.position()
    if (start + 8L > limit) return null
    val size32 = readUint32(source)
    val type = readAscii(source, 4)
    val (headerLen, boxSize) = when (size32) {
      1L -> {
        if (start + 16L > limit) return null
        16L to readUint64(source)
      }
      0L -> 8L to (limit - start)
      else -> 8L to size32
    }
    if (boxSize < headerLen) return null
    return Mp4BoxHeader(type, start + headerLen, min(start + boxSize, limit))
  }

  private fun parseMp4Moov(source: SeekableSource, start: Long, end: Long): Mp4InspectResult {
    val tracks = mutableListOf<Mp4TrackMeta>()
    var subIndex = 0
    source.position(start)
    while (source.position() + 8L <= end) {
      val box = readMp4BoxHeader(source, end) ?: break
      if (box.type == "trak") {
        val parsed = parseMp4Trak(source, box.dataStart, box.end, subIndex)
        if (parsed != null) {
          tracks.add(parsed)
          subIndex++
        }
      }
      if (box.end <= box.dataStart) break
      source.position(box.end)
    }
    return Mp4InspectResult(tracks)
  }

  private fun parseMp4Trak(source: SeekableSource, start: Long, end: Long, streamIndex: Int): Mp4TrackMeta? {
    var trackId = -1L
    var handlerType = ""
    var timescale = 1000L
    var langCode = ""
    var langIetf = ""
    var title = ""
    var sampleFormat = ""
    var stts = emptyList<Pair<Long, Long>>()
    var stsc = emptyList<Triple<Long, Long, Long>>()
    var sampleSizes = IntArray(0)
    var chunkOffsets = LongArray(0)

    source.position(start)
    while (source.position() + 8L <= end) {
      val box = readMp4BoxHeader(source, end) ?: break
      when (box.type) {
        "tkhd" -> {
          val version = readByte(source)
          source.position(source.position() + 3L) // flags
          if (version == 1) {
            source.position(source.position() + 16L)
            trackId = readUint32(source)
          } else {
            source.position(source.position() + 8L)
            trackId = readUint32(source)
          }
        }
        "udta" -> {
          source.position(box.dataStart)
          while (source.position() + 8L <= box.end) {
            val u = readMp4BoxHeader(source, box.end) ?: break
            if (u.type == "name") {
              val len = (u.end - u.dataStart).toInt().coerceIn(0, 512)
              if (len > 0) title = String(readBytes(source, len), StandardCharsets.UTF_8).trim('\u0000', ' ')
            }
            if (u.end <= u.dataStart) break
            source.position(u.end)
          }
        }
        "mdia" -> {
          source.position(box.dataStart)
          while (source.position() + 8L <= box.end) {
            val m = readMp4BoxHeader(source, box.end) ?: break
            when (m.type) {
              "mdhd" -> {
                val version = readByte(source)
                source.position(source.position() + 3L)
                if (version == 1) {
                  source.position(source.position() + 16L)
                  timescale = readUint32(source).coerceAtLeast(1L)
                  source.position(source.position() + 8L)
                } else {
                  source.position(source.position() + 8L)
                  timescale = readUint32(source).coerceAtLeast(1L)
                  source.position(source.position() + 4L)
                }
                val packed = readUint16(source)
                langCode = decodeIso639Packed(packed)
              }
              "elng" -> {
                source.position(source.position() + 4L) // version + flags
                val len = (m.end - source.position()).toInt().coerceIn(0, 128)
                if (len > 0) langIetf = String(readBytes(source, len), StandardCharsets.UTF_8).trim('\u0000', ' ')
              }
              "hdlr" -> {
                source.position(source.position() + 8L) // version/flags + pre_defined
                handlerType = readAscii(source, 4)
              }
              "minf" -> {
                source.position(m.dataStart)
                while (source.position() + 8L <= m.end) {
                  val minfChild = readMp4BoxHeader(source, m.end) ?: break
                  if (minfChild.type == "stbl") {
                    source.position(minfChild.dataStart)
                    while (source.position() + 8L <= minfChild.end) {
                      val s = readMp4BoxHeader(source, minfChild.end) ?: break
                      when (s.type) {
                        "stsd" -> {
                          source.position(s.dataStart + 4L)
                          val entryCount = readUint32(source)
                          if (entryCount >= 1L && source.position() + 8L <= s.end) {
                            val entryBox = readMp4BoxHeader(source, s.end)
                            if (entryBox != null) sampleFormat = entryBox.type
                          }
                        }
                        "stts" -> {
                          source.position(s.dataStart + 4L)
                          val count = readUint32(source).toInt().coerceIn(0, 200_000)
                          val list = ArrayList<Pair<Long, Long>>(count)
                          repeat(count) {
                            list.add(readUint32(source) to readUint32(source))
                          }
                          stts = list
                        }
                        "stsc" -> {
                          source.position(s.dataStart + 4L)
                          val count = readUint32(source).toInt().coerceIn(0, 200_000)
                          val list = ArrayList<Triple<Long, Long, Long>>(count)
                          repeat(count) {
                            list.add(Triple(readUint32(source), readUint32(source), readUint32(source)))
                          }
                          stsc = list
                        }
                        "stsz" -> {
                          source.position(s.dataStart + 4L)
                          val uniform = readUint32(source).toInt()
                          val count = readUint32(source).toInt().coerceIn(0, 500_000)
                          sampleSizes = if (uniform > 0) {
                            IntArray(count) { uniform }
                          } else {
                            IntArray(count) { readUint32(source).toInt() }
                          }
                        }
                        "stco" -> {
                          source.position(s.dataStart + 4L)
                          val count = readUint32(source).toInt().coerceIn(0, 500_000)
                          chunkOffsets = LongArray(count) { readUint32(source) }
                        }
                        "co64" -> {
                          source.position(s.dataStart + 4L)
                          val count = readUint32(source).toInt().coerceIn(0, 500_000)
                          chunkOffsets = LongArray(count) { readUint64(source) }
                        }
                      }
                      if (s.end <= s.dataStart) break
                      source.position(s.end)
                    }
                  }
                  if (minfChild.end <= minfChild.dataStart) break
                  source.position(minfChild.end)
                }
              }
            }
            if (m.end <= m.dataStart) break
            source.position(m.end)
          }
        }
      }
      if (box.end <= box.dataStart) break
      source.position(box.end)
    }

    if (handlerType != "sbtl" && handlerType != "text") return null
    if (trackId <= 0L) return null

    val codec = when (sampleFormat.lowercase(Locale.ROOT)) {
      "tx3g", "text" -> EmbeddedSubCodec.SRT
      else -> EmbeddedSubCodec.UNKNOWN
    }
    val normLang = normalizeLanguage(langCode, langIetf, title)
    val track = EmbeddedSubtitleTrack(
      trackNumber = trackId,
      streamIndex = streamIndex,
      codec = codec,
      rawCodecId = sampleFormat,
      languageCode = langCode,
      languageIetf = langIetf,
      canonicalLangKey = normLang.canonicalKey,
      displayLanguage = normLang.displayName,
      title = title,
      isDefault = false,
      isForced = false,
    )
    return Mp4TrackMeta(track, timescale, stts, stsc, sampleSizes, chunkOffsets)
  }

  private fun decodeIso639Packed(packed: Int): String {
    val c1 = (((packed ushr 10) and 0x1F) + 0x60).toChar()
    val c2 = (((packed ushr 5) and 0x1F) + 0x60).toChar()
    val c3 = ((packed and 0x1F) + 0x60).toChar()
    val str = charArrayOf(c1, c2, c3).concatToString()
    return if (str.all { it in 'a'..'z' }) str else ""
  }

  // =========================================================================
  // Low-level Binary & VINT Helpers
  // =========================================================================

  private fun readElementHeader(source: SeekableSource, limit: Long): EbmlElementHeader? {
    val elementStart = source.position()
    if (elementStart >= limit) return null
    val id = readRawElementId(source, limit) ?: return null
    val size = readDataSizeVint(source, limit) ?: return null
    val dataStart = source.position()
    val elementEnd = if (size < 0L) Long.MAX_VALUE else dataStart + size
    return EbmlElementHeader(id, size, elementStart, dataStart, elementEnd)
  }

  private fun readRawElementId(source: SeekableSource, limit: Long): Long? {
    if (source.position() >= limit) return null
    val first = readByte(source)
    if (first <= 0) return null
    val len = Integer.numberOfLeadingZeros(first) - 24 + 1
    if (len !in 1..4 || source.position() + (len - 1) > limit) return null
    var value = first.toLong() and 0xFFL
    for (i in 1 until len) {
      val b = readByte(source)
      if (b < 0) return null
      value = (value shl 8) or (b.toLong() and 0xFFL)
    }
    return value
  }

  private fun readDataSizeVint(source: SeekableSource, limit: Long): Long? {
    if (source.position() >= limit) return null
    val first = readByte(source)
    if (first <= 0) return null
    val len = Integer.numberOfLeadingZeros(first) - 24 + 1
    if (len !in 1..8 || source.position() + (len - 1) > limit) return null
    val mask = (1 shl (8 - len)) - 1
    var value = (first and mask).toLong()
    val allOnesMask = ((1L shl (7 * len)) - 1L)
    for (i in 1 until len) {
      val b = readByte(source)
      if (b < 0) return null
      value = (value shl 8) or (b.toLong() and 0xFFL)
    }
    return if (value == allOnesMask) -1L else value
  }

  private fun readDataVint(source: SeekableSource, limit: Long): Long? {
    val size = readDataSizeVint(source, limit)
    return if (size != null && size >= 0L) size else null
  }

  private fun readSignedVint(source: SeekableSource, limit: Long): Long? {
    if (source.position() >= limit) return null
    val first = readByte(source)
    if (first <= 0) return null
    val len = Integer.numberOfLeadingZeros(first) - 24 + 1
    if (len !in 1..8 || source.position() + (len - 1) > limit) return null
    val mask = (1 shl (8 - len)) - 1
    var value = (first and mask).toLong()
    for (i in 1 until len) {
      val b = readByte(source)
      if (b < 0) return null
      value = (value shl 8) or (b.toLong() and 0xFFL)
    }
    val bias = (1L shl (7 * len - 1)) - 1L
    return value - bias
  }

  private fun readByte(source: SeekableSource): Int {
    val b = ByteArray(1)
    return if (source.read(b, 0, 1) == 1) (b[0].toInt() and 0xFF) else -1
  }

  private fun readSignedInt16(source: SeekableSource): Int {
    val b = readBytes(source, 2)
    if (b.size < 2) return 0
    return ((b[0].toInt() shl 8) or (b[1].toInt() and 0xFF))
  }

  private fun readUint16(source: SeekableSource): Int {
    val b = readBytes(source, 2)
    if (b.size < 2) return 0
    return ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
  }

  private fun readUint32(source: SeekableSource): Long {
    val b = readBytes(source, 4)
    if (b.size < 4) return 0L
    return ((b[0].toLong() and 0xFFL) shl 24) or
      ((b[1].toLong() and 0xFFL) shl 16) or
      ((b[2].toLong() and 0xFFL) shl 8) or
      (b[3].toLong() and 0xFFL)
  }

  private fun readUint64(source: SeekableSource): Long {
    val b = readBytes(source, 8)
    if (b.size < 8) return 0L
    var v = 0L
    for (i in 0 until 8) v = (v shl 8) or (b[i].toLong() and 0xFFL)
    return v
  }

  private fun readUnsignedInt(source: SeekableSource, byteCount: Int): Long {
    val b = readBytes(source, byteCount)
    var v = 0L
    for (i in b.indices) v = (v shl 8) or (b[i].toLong() and 0xFFL)
    return v
  }

  private fun readBytes(source: SeekableSource, count: Int): ByteArray {
    if (count <= 0) return ByteArray(0)
    val buf = ByteArray(count)
    val n = source.read(buf, 0, count)
    return if (n <= 0) ByteArray(0) else if (n < count) buf.copyOf(n) else buf
  }

  private fun readUtf8String(source: SeekableSource, count: Int): String {
    if (count <= 0) return ""
    val bytes = readBytes(source, count)
    return String(bytes, StandardCharsets.UTF_8).trimEnd('\u0000')
  }

  private fun readAscii(source: SeekableSource, count: Int): String =
    String(readBytes(source, count), StandardCharsets.US_ASCII)

  private val ASS_DRAWING_MODE_REGEX = Regex("""\\p[1-9]\d*""")
  private val ASS_DRAWING_OPEN_REGEX = Regex("""\\p[1-9]\d*""")
  private val ASS_DRAWING_SEGMENT_REGEX = Regex("""\{[^}]*\\p[1-9]\d*[^}]*\}[^{]*(?:\{[^}]*\\p0[^}]*\})?""")
  private val ASS_OVERRIDE_TAG_REGEX = Regex("""\{[^}]*\}""")
  private val VTT_TAG_REGEX = Regex("""<[^>]+>""")

  private const val DEFAULT_ASS_HEADER =
    "[Script Info]\nScriptType: v4.00+\nWrapStyle: 0\nPlayResX: 1920\nPlayResY: 1080\nScaledBorderAndShadow: yes\n\n" +
      "[V4+ Styles]\nFormat: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, " +
      "Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, " +
      "MarginL, MarginR, MarginV, Encoding\n" +
      "Style: Default,Arial,54,&H00FFFFFF,&H000000FF,&H00000000,&H64000000,0,0,0,0,100,100,0,0,1,2,1,2,20,20,20,1\n"
}
