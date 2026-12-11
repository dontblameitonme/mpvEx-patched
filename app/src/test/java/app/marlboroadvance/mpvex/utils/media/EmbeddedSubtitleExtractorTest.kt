package app.marlboroadvance.mpvex.utils.media

import app.marlboroadvance.mpvex.utils.media.EmbeddedSubtitleExtractor.ByteArraySeekableSource
import app.marlboroadvance.mpvex.utils.media.EmbeddedSubtitleExtractor.ContainerType
import app.marlboroadvance.mpvex.utils.media.EmbeddedSubtitleExtractor.EmbeddedSubCodec
import app.marlboroadvance.mpvex.utils.media.EmbeddedSubtitleExtractor.ExportFormatMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.Deflater

class EmbeddedSubtitleExtractorTest {

  @Test
  fun normalizeLanguage_distinguishesChineseScriptsAndCommonLanguages() {
    val chs = EmbeddedSubtitleExtractor.normalizeLanguage("chi", "zh-Hans", "简体中文")
    assertEquals("zh-hans", chs.canonicalKey)
    assertEquals("简体中文", chs.displayName)

    val cht = EmbeddedSubtitleExtractor.normalizeLanguage("chi", "zh-Hant", "繁體中文")
    assertEquals("zh-hant", cht.canonicalKey)
    assertEquals("繁体中文", cht.displayName)

    val genericZh = EmbeddedSubtitleExtractor.normalizeLanguage("chi", "", "Chinese")
    assertEquals("chi", genericZh.canonicalKey)
    assertEquals("中文", genericZh.displayName)

    val eng = EmbeddedSubtitleExtractor.normalizeLanguage("eng", "en-US", "English (SDH)")
    assertEquals("eng", eng.canonicalKey)
    assertEquals("英语", eng.displayName)
  }

  @Test
  fun pickBestTrackForLanguage_prefersNonForcedDialogueTrack() {
    val forcedTrack = EmbeddedSubtitleExtractor.EmbeddedSubtitleTrack(
      trackNumber = 2L,
      streamIndex = 0,
      codec = EmbeddedSubCodec.SRT,
      rawCodecId = "S_TEXT/UTF8",
      languageCode = "eng",
      languageIetf = "en",
      canonicalLangKey = "eng",
      displayLanguage = "英语",
      title = "Forced",
      isDefault = false,
      isForced = true,
    )
    val sdhTrack = forcedTrack.copy(trackNumber = 3L, streamIndex = 1, title = "English (SDH)", isForced = false)
    val mainTrack = forcedTrack.copy(trackNumber = 4L, streamIndex = 2, title = "English", isForced = false, isDefault = true)

    val picked = EmbeddedSubtitleExtractor.pickBestTrackForLanguage(listOf(forcedTrack, sdhTrack, mainTrack))
    assertEquals(4L, picked?.trackNumber)
  }

  @Test
  fun inspectAndExtractMatroska_handlesSrtAssZlibAndGraphicTracks() {
    val assHeader = "[Script Info]\nScriptType: v4.00+\n\n[V4+ Styles]\n" +
      "Format: Name, Fontname, Fontsize\nStyle: Default,Arial,50\n\n[Events]\n" +
      "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"

    val mkvBytes = buildSyntheticMkv(
      assHeader = assHeader,
      unknownSizeClusters = false,
      tracksAtEnd = false,
    )

    val inspected = EmbeddedSubtitleExtractor.inspect(ByteArraySeekableSource(mkvBytes))
    assertEquals(ContainerType.MATROSKA, inspected.containerType)
    assertEquals(3, inspected.tracks.size)

    val chsAss = inspected.tracks[0]
    assertEquals(2L, chsAss.trackNumber)
    assertEquals(EmbeddedSubCodec.ASS, chsAss.codec)
    assertEquals("zh-hans", chsAss.canonicalLangKey)
    assertTrue(chsAss.exportable)

    val engSrt = inspected.tracks[1]
    assertEquals(3L, engSrt.trackNumber)
    assertEquals(EmbeddedSubCodec.SRT, engSrt.codec)
    assertEquals("eng", engSrt.canonicalLangKey)
    assertEquals(0, engSrt.compressionAlgo) // zlib compressed
    assertTrue(engSrt.exportable)

    val jpnPgs = inspected.tracks[2]
    assertEquals(4L, jpnPgs.trackNumber)
    assertEquals(EmbeddedSubCodec.GRAPHIC, jpnPgs.codec)
    assertFalse(jpnPgs.exportable)

    // 1. 保留原格式导出 ASS + SRT
    val keepResult = EmbeddedSubtitleExtractor.extractTracks(
      source = ByteArraySeekableSource(mkvBytes),
      tracks = listOf(chsAss, engSrt),
      formatMode = ExportFormatMode.KEEP_ORIGINAL,
    )
    val assOut = keepResult[2L]
    assertNotNull(assOut)
    assertTrue(assOut!!.contains("[Script Info]"))
    assertTrue(assOut.contains("Dialogue: 0,0:00:01.00,0:00:03.50,Default,,0,0,0,,{\\pos(500,200)}你好世界\\N测试"))

    val srtOut = keepResult[3L]
    assertNotNull(srtOut)
    assertTrue(srtOut!!.contains("00:00:01,000 --> 00:00:03,500"))
    assertTrue(srtOut.contains("Hello World!"))

    // 2. 统一转为标准 SRT（清理 ASS 特效并过滤纯矢量绘图行）
    val srtConverted = EmbeddedSubtitleExtractor.extractTracks(
      source = ByteArraySeekableSource(mkvBytes),
      tracks = listOf(chsAss),
      formatMode = ExportFormatMode.CONVERT_TO_SRT,
    )[2L]!!
    assertFalse(srtConverted.contains("Dialogue:"))
    assertFalse(srtConverted.contains("\\pos"))
    assertFalse(srtConverted.contains("m 0 0 l 100 100"))
    assertTrue(srtConverted.contains("00:00:01,000 --> 00:00:03,500"))
    assertTrue(srtConverted.contains("你好世界\n测试"))
  }

  @Test
  fun inspectAndExtractMatroska_handlesTracksAtEndViaSeekHeadAndUnknownSizeClusters() {
    val mkvBytes = buildSyntheticMkv(
      assHeader = "[Script Info]\nScriptType: v4.00+\n",
      unknownSizeClusters = true,
      tracksAtEnd = true,
    )

    val inspected = EmbeddedSubtitleExtractor.inspect(ByteArraySeekableSource(mkvBytes))
    assertEquals(ContainerType.MATROSKA, inspected.containerType)
    assertEquals(3, inspected.tracks.size)

    val extracted = EmbeddedSubtitleExtractor.extractTracks(
      source = ByteArraySeekableSource(mkvBytes),
      tracks = listOf(inspected.tracks[1]),
      formatMode = ExportFormatMode.CONVERT_TO_SRT,
    )
    val engSrt = extracted[3L]!!
    assertTrue(engSrt.contains("Hello World!"))
    assertTrue(engSrt.contains("Second cluster cue"))
  }

  @Test
  fun inspectAndExtractMp4_handlesTx3gTracks() {
    val mp4Bytes = buildSyntheticMp4Tx3g()

    val inspected = EmbeddedSubtitleExtractor.inspect(ByteArraySeekableSource(mp4Bytes))
    assertEquals(ContainerType.MP4, inspected.containerType)
    assertEquals(1, inspected.tracks.size)

    val track = inspected.tracks.first()
    assertEquals(2L, track.trackNumber)
    assertEquals("eng", track.canonicalLangKey)
    assertEquals(EmbeddedSubCodec.SRT, track.codec)
    assertTrue(track.exportable)

    val extracted = EmbeddedSubtitleExtractor.extractTracks(
      source = ByteArraySeekableSource(mp4Bytes),
      tracks = listOf(track),
      formatMode = ExportFormatMode.KEEP_ORIGINAL,
    )
    val srt = extracted[2L]!!
    assertTrue(srt.contains("00:00:01,000 --> 00:00:03,000"))
    assertTrue(srt.contains("First MP4 Subtitle"))
    assertTrue(srt.contains("00:00:04,000 --> 00:00:06,500"))
    assertTrue(srt.contains("Second MP4 Subtitle"))
  }

  // =========================================================================
  // Synthetic Binary Test Fixtures (EBML / Matroska & ISO-BMFF / MP4)
  // =========================================================================

  private fun buildSyntheticMkv(
    assHeader: String,
    unknownSizeClusters: Boolean,
    tracksAtEnd: Boolean,
  ): ByteArray {
    val ebmlHeader = elem(0x1A45DFA3, byteArrayOf())

    val info = elem(0x1549A966, uintElem(0x2AD7B1, 1_000_000L, 3))

    val videoTrack = elem(
      0xAE,
      uintElem(0xD7, 1, 1) +
        uintElem(0x83, 1, 1) +
        strElem(0x86, "V_MPEG4/ISO/AVC")
    )
    val assSubTrack = elem(
      0xAE,
      uintElem(0xD7, 2, 1) +
        uintElem(0x83, 17, 1) +
        uintElem(0x88, 1, 1) +
        strElem(0x22B59C, "chi") +
        strElem(0x22B59D, "zh-Hans") +
        strElem(0x536E, "简体中文") +
        strElem(0x86, "S_TEXT/ASS") +
        elem(0x63A2, assHeader.toByteArray(StandardCharsets.UTF_8))
    )
    val zlibEncoding = elem(
      0x6D80,
      elem(
        0x6240,
        elem(0x5034, uintElem(0x4254, 0, 1))
      )
    )
    val engSubTrack = elem(
      0xAE,
      uintElem(0xD7, 3, 1) +
        uintElem(0x83, 17, 1) +
        strElem(0x22B59C, "eng") +
        strElem(0x536E, "English") +
        strElem(0x86, "S_TEXT/UTF8") +
        zlibEncoding
    )
    val pgsSubTrack = elem(
      0xAE,
      uintElem(0xD7, 4, 1) +
        uintElem(0x83, 17, 1) +
        strElem(0x22B59C, "jpn") +
        strElem(0x86, "S_HDMV/PGS")
    )
    val tracksElem = elem(0x1654AE6B, videoTrack + assSubTrack + engSubTrack + pgsSubTrack)

    // Cluster 1 at 1000ms
    val videoDummyBlock = elem(0xA3, buildSimpleBlock(1, 0, ByteArray(128) { 0x5A }))
    val assDialogueBlock = buildBlockGroup(
      trackNum = 2,
      relTime = 0,
      payload = "0,0,Default,,0,0,0,,{\\pos(500,200)}你好世界\\N测试".toByteArray(StandardCharsets.UTF_8),
      durationTicks = 2500,
    )
    val assDrawingBlock = buildBlockGroup(
      trackNum = 2,
      relTime = 500,
      payload = "1,0,Default,,0,0,0,,{\\p1}m 0 0 l 100 100{\\p0}".toByteArray(StandardCharsets.UTF_8),
      durationTicks = 1000,
    )
    val engZlibBlock1 = buildBlockGroup(
      trackNum = 3,
      relTime = 0,
      payload = zlibCompress("Hello World!".toByteArray(StandardCharsets.UTF_8)),
      durationTicks = 2500,
    )
    val pgsBlock = buildBlockGroup(
      trackNum = 4,
      relTime = 0,
      payload = byteArrayOf(0x16, 0x00),
      durationTicks = 1000,
    )
    val c1Body = uintElem(0xE7, 1000, 2) + videoDummyBlock + assDialogueBlock + assDrawingBlock + engZlibBlock1 + pgsBlock
    val cluster1 = if (unknownSizeClusters) elemUnknown(0x1F43B675, c1Body) else elem(0x1F43B675, c1Body)

    // Cluster 2 at 5000ms
    val engZlibBlock2 = buildBlockGroup(
      trackNum = 3,
      relTime = 0,
      payload = zlibCompress("Second cluster cue".toByteArray(StandardCharsets.UTF_8)),
      durationTicks = 1500,
    )
    val c2Body = uintElem(0xE7, 5000, 2) + engZlibBlock2
    val cluster2 = if (unknownSizeClusters) elemUnknown(0x1F43B675, c2Body) else elem(0x1F43B675, c2Body)

    val segmentBody = if (!tracksAtEnd) {
      info + tracksElem + cluster1 + cluster2
    } else {
      // 将 Tracks 放到两个 Cluster 后面，并用 SeekHead 指向它
      val placeholderSeekHead = elem(0x114D9B74, ByteArray(32))
      val tracksOffset = (placeholderSeekHead.size + info.size + cluster1.size + cluster2.size).toLong()
      val seekEntry = elem(
        0x4DBB,
        uintElem(0x53AB, 0x1654AE6BL, 4) + uintElem(0x53AC, tracksOffset, 4)
      )
      val realSeekHead = elem(0x114D9B74, seekEntry)
      // 根据实际 SeekHead 大小重算 tracksOffset
      val adjustedOffset = (realSeekHead.size + info.size + cluster1.size + cluster2.size).toLong()
      val adjustedSeekHead = elem(
        0x114D9B74,
        elem(0x4DBB, uintElem(0x53AB, 0x1654AE6BL, 4) + uintElem(0x53AC, adjustedOffset, 4))
      )
      adjustedSeekHead + info + cluster1 + cluster2 + tracksElem
    }

    val segment = if (unknownSizeClusters) elemUnknown(0x18538067, segmentBody) else elem(0x18538067, segmentBody)
    return ebmlHeader + segment
  }

  private fun buildBlockGroup(trackNum: Int, relTime: Int, payload: ByteArray, durationTicks: Long): ByteArray {
    val block = elem(0xA1, buildSimpleBlock(trackNum, relTime, payload))
    val dur = uintElem(0x9B, durationTicks, 2)
    return elem(0xA0, block + dur)
  }

  private fun buildSimpleBlock(trackNum: Int, relTime: Int, payload: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(0x80 or trackNum) // 1-byte VINT
    out.write((relTime ushr 8) and 0xFF)
    out.write(relTime and 0xFF)
    out.write(0x00) // flags (no lacing)
    out.write(payload)
    return out.toByteArray()
  }

  private fun elem(id: Int, payload: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(idBytes(id))
    out.write(vintSize(payload.size.toLong()))
    out.write(payload)
    return out.toByteArray()
  }

  private fun elemUnknown(id: Int, payload: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(idBytes(id))
    out.write(byteArrayOf(0x01, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
    out.write(payload)
    return out.toByteArray()
  }

  private fun uintElem(id: Int, value: Long, byteCount: Int): ByteArray {
    val payload = ByteArray(byteCount)
    for (i in 0 until byteCount) {
      val shift = (byteCount - 1 - i) * 8
      payload[i] = ((value ushr shift) and 0xFF).toByte()
    }
    return elem(id, payload)
  }

  private fun strElem(id: Int, text: String): ByteArray = elem(id, text.toByteArray(StandardCharsets.UTF_8))

  private fun idBytes(id: Int): ByteArray {
    val u = id.toLong() and 0xFFFFFFFFL
    val list = mutableListOf<Byte>()
    for (shift in 24 downTo 0 step 8) {
      val b = ((u ushr shift) and 0xFF).toInt()
      if (b != 0 || list.isNotEmpty()) list.add(b.toByte())
    }
    return list.toByteArray()
  }

  private fun vintSize(size: Long): ByteArray {
    return when {
      size < 0x7FL -> byteArrayOf((0x80L or size).toByte())
      size < 0x3FFFL -> byteArrayOf((0x40L or (size ushr 8)).toByte(), (size and 0xFF).toByte())
      else -> byteArrayOf(
        (0x10L or (size ushr 24)).toByte(),
        ((size ushr 16) and 0xFF).toByte(),
        ((size ushr 8) and 0xFF).toByte(),
        (size and 0xFF).toByte(),
      )
    }
  }

  private fun zlibCompress(input: ByteArray): ByteArray {
    val deflater = Deflater()
    deflater.setInput(input)
    deflater.finish()
    val out = ByteArrayOutputStream()
    val buf = ByteArray(1024)
    while (!deflater.finished()) {
      val n = deflater.deflate(buf)
      out.write(buf, 0, n)
    }
    deflater.end()
    return out.toByteArray()
  }

  private fun buildSyntheticMp4Tx3g(): ByteArray {
    val ftyp = mp4Box("ftyp", "isom".toByteArray() + ByteArray(8))

    // Samples placed inside mdat after header: we compute stco offset after building mdat
    val s0 = byteArrayOf(0x00, 0x00) // 0-1s empty
    val s1 = tx3gSample("First MP4 Subtitle") // 1-3s
    val s2 = byteArrayOf(0x00, 0x00) // 3-4s empty
    val s3 = tx3gSample("Second MP4 Subtitle") // 4-6.5s
    val sampleData = s0 + s1 + s2 + s3

    fun buildMoov(chunkOffset: Int): ByteArray {
      // Video track (id 1, handler vide) - should be ignored
      val videTrak = mp4Box(
        "trak",
        mp4Box("tkhd", fullBox(0, ByteArray(8) + uint32Be(1) + ByteArray(72))) +
          mp4Box(
            "mdia",
            mp4Box("mdhd", fullBox(0, ByteArray(8) + uint32Be(1000) + uint32Be(7000) + uint16Be(0x55C4) + uint16Be(0))) +
              mp4Box("hdlr", fullBox(0, ByteArray(4) + "vide".toByteArray() + ByteArray(12)))
          )
      )

      // Subtitle track (id 2, handler sbtl, lang eng)
      val packedEng = ((('e'.code - 0x60) shl 10) or (('n'.code - 0x60) shl 5) or ('g'.code - 0x60))
      val tx3gEntry = mp4Box("tx3g", ByteArray(30))
      val stsd = mp4Box("stsd", fullBox(0, uint32Be(1) + tx3gEntry))
      val stts = mp4Box(
        "stts",
        fullBox(
          0,
          uint32Be(4) +
            uint32Be(1) + uint32Be(1000) +
            uint32Be(1) + uint32Be(2000) +
            uint32Be(1) + uint32Be(1000) +
            uint32Be(1) + uint32Be(2500)
        )
      )
      val stsc = mp4Box("stsc", fullBox(0, uint32Be(1) + uint32Be(1) + uint32Be(4) + uint32Be(1)))
      val stsz = mp4Box(
        "stsz",
        fullBox(
          0,
          uint32Be(0) + uint32Be(4) +
            uint32Be(s0.size) + uint32Be(s1.size) + uint32Be(s2.size) + uint32Be(s3.size)
        )
      )
      val stco = mp4Box("stco", fullBox(0, uint32Be(1) + uint32Be(chunkOffset)))
      val stbl = mp4Box("stbl", stsd + stts + stsc + stsz + stco)

      val subTrak = mp4Box(
        "trak",
        mp4Box("tkhd", fullBox(0, ByteArray(8) + uint32Be(2) + ByteArray(72))) +
          mp4Box(
            "mdia",
            mp4Box("mdhd", fullBox(0, ByteArray(8) + uint32Be(1000) + uint32Be(6500) + uint16Be(packedEng) + uint16Be(0))) +
              mp4Box("hdlr", fullBox(0, ByteArray(4) + "sbtl".toByteArray() + ByteArray(12))) +
              mp4Box("minf", mp4Box("stbl", stsd + stts + stsc + stsz + stco))
          )
      )
      return mp4Box("moov", videTrak + subTrak)
    }

    val moovSize = buildMoov(0).size
    val mdatDataOffset = ftyp.size + moovSize + 8
    val moov = buildMoov(mdatDataOffset)
    val mdat = mp4Box("mdat", sampleData)
    return ftyp + moov + mdat
  }

  private fun tx3gSample(text: String): ByteArray {
    val bytes = text.toByteArray(StandardCharsets.UTF_8)
    return byteArrayOf(((bytes.size ushr 8) and 0xFF).toByte(), (bytes.size and 0xFF).toByte()) + bytes
  }

  private fun mp4Box(type: String, payload: ByteArray): ByteArray =
    uint32Be(8 + payload.size) + type.toByteArray(StandardCharsets.US_ASCII) + payload

  private fun fullBox(version: Int, payload: ByteArray): ByteArray =
    byteArrayOf(version.toByte(), 0, 0, 0) + payload

  private fun uint32Be(v: Int): ByteArray = byteArrayOf(
    ((v ushr 24) and 0xFF).toByte(),
    ((v ushr 16) and 0xFF).toByte(),
    ((v ushr 8) and 0xFF).toByte(),
    (v and 0xFF).toByte(),
  )

  private fun uint16Be(v: Int): ByteArray = byteArrayOf(
    ((v ushr 8) and 0xFF).toByte(),
    (v and 0xFF).toByte(),
  )
}
