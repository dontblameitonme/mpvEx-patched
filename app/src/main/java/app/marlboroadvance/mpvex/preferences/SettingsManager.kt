package app.marlboroadvance.mpvex.preferences

import android.content.Context
import android.net.Uri
import android.util.Xml
import app.marlboroadvance.mpvex.database.MpvExDatabase
import app.marlboroadvance.mpvex.database.entities.WatchSessionEntity
import app.marlboroadvance.mpvex.domain.network.NetworkConnection
import app.marlboroadvance.mpvex.domain.network.NetworkProtocol
import app.marlboroadvance.mpvex.preferences.preference.PreferenceStore
import app.marlboroadvance.mpvex.utils.history.WatchStatsCalculator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlSerializer
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale


class SettingsManager(
  private val context: Context,
  private val preferenceStore: PreferenceStore,
  private val database: MpvExDatabase,
) {
  companion object {
    private const val TAG_ROOT = "mpvExSettings"
    private const val TAG_PREFERENCES = "preferences"
    private const val TAG_PREFERENCE = "preference"
    private const val TAG_DATABASE = "database"
    private const val TAG_NETWORK_CONNECTIONS = "networkConnections"
    private const val TAG_NETWORK_CONNECTION = "networkConnection"
    private const val TAG_WATCH_SESSIONS = "watchSessions"
    private const val TAG_WATCH_SESSION = "watchSession"
    
    private const val ATTR_KEY = "key"
    private const val ATTR_TYPE = "type"
    private const val ATTR_VALUE = "value"
    private const val ATTR_EXPORT_DATE = "exportDate"
    private const val ATTR_VERSION = "version"

    private const val TYPE_STRING = "string"
    private const val TYPE_INT = "int"
    private const val TYPE_LONG = "long"
    private const val TYPE_FLOAT = "float"
    private const val TYPE_BOOLEAN = "boolean"
    private const val TYPE_STRING_SET = "stringSet"
    private const val STRING_SET_SEPARATOR = "|||"
  }


  suspend fun exportSettings(outputUri: Uri): Result<ExportStats> =
    withContext(Dispatchers.IO) {
      try {
        context.contentResolver.openOutputStream(outputUri)?.use { outputStream ->
          val stats = writeSettingsToXml(outputStream)
          Result.success(stats)
        } ?: Result.failure(Exception("Failed to open output stream"))
      } catch (e: Exception) {
        Result.failure(e)
      }
    }


  suspend fun importSettings(inputUri: Uri): Result<ImportStats> =
    withContext(Dispatchers.IO) {
      try {
        context.contentResolver.openInputStream(inputUri)?.use { inputStream ->
          val stats = readSettingsFromXml(inputStream)
          Result.success(stats)
        } ?: Result.failure(Exception("Failed to open input stream"))
      } catch (e: Exception) {
        Result.failure(e)
      }
    }


  private suspend fun writeSettingsToXml(outputStream: OutputStream): ExportStats {
    val serializer: XmlSerializer = Xml.newSerializer()
    serializer.setOutput(outputStream, "UTF-8")
    serializer.startDocument("UTF-8", true)
    serializer.setFeature("http://xmlpull.org/v1/doc/features.html#indent-output", true)

    serializer.startTag(null, TAG_ROOT)
    serializer.attribute(
      null,
      ATTR_EXPORT_DATE,
      SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date()),
    )

    var exportedCount = 0
    val exportedKeys = mutableListOf<String>()

    serializer.startTag(null, TAG_PREFERENCES)
    val allPreferences = preferenceStore.getAll()
    for ((key, value) in allPreferences) {
      if (value != null) {
        writePreference(serializer, key, value)
        exportedCount++
        exportedKeys.add("pref:$key")
      }
    }
    serializer.endTag(null, TAG_PREFERENCES)

    serializer.startTag(null, TAG_DATABASE)

    val networkConnections = database.networkConnectionDao().getAllConnectionsList()
    serializer.startTag(null, TAG_NETWORK_CONNECTIONS)
    networkConnections.forEach { connection ->
      writeNetworkConnection(serializer, connection)
      exportedCount++
      exportedKeys.add("network:${connection.name}")
    }
    serializer.endTag(null, TAG_NETWORK_CONNECTIONS)

    // [Patch Watch-Stats] 备份观看时长会话记录
    val watchSessions = database.watchSessionDao().getAllSessions()
    serializer.startTag(null, TAG_WATCH_SESSIONS)
    watchSessions.forEach { session ->
      writeWatchSession(serializer, session)
      exportedCount++
      exportedKeys.add("watchSession:${session.dayKey}:${session.videoTitle}")
    }
    serializer.endTag(null, TAG_WATCH_SESSIONS)

    serializer.endTag(null, TAG_DATABASE)

    serializer.endTag(null, TAG_ROOT)
    serializer.endDocument()
    serializer.flush()

    return ExportStats(
      totalExported = exportedCount,
      exportedKeys = exportedKeys,
      watchSessionsExported = watchSessions.size,
    )
  }


  private fun writePreference(
    serializer: XmlSerializer,
    key: String,
    value: Any,
  ) {
    serializer.startTag(null, TAG_PREFERENCE)
    serializer.attribute(null, ATTR_KEY, key)

    when (value) {
      is String -> {
        serializer.attribute(null, ATTR_TYPE, TYPE_STRING)
        serializer.attribute(null, ATTR_VALUE, value)
      }
      is Int -> {
        serializer.attribute(null, ATTR_TYPE, TYPE_INT)
        serializer.attribute(null, ATTR_VALUE, value.toString())
      }
      is Long -> {
        serializer.attribute(null, ATTR_TYPE, TYPE_LONG)
        serializer.attribute(null, ATTR_VALUE, value.toString())
      }
      is Float -> {
        serializer.attribute(null, ATTR_TYPE, TYPE_FLOAT)
        serializer.attribute(null, ATTR_VALUE, value.toString())
      }
      is Boolean -> {
        serializer.attribute(null, ATTR_TYPE, TYPE_BOOLEAN)
        serializer.attribute(null, ATTR_VALUE, value.toString())
      }
      is Set<*> -> {
        @Suppress("UNCHECKED_CAST")
        val stringSet = value as? Set<String>
        if (stringSet != null) {
          serializer.attribute(null, ATTR_TYPE, TYPE_STRING_SET)
          // Encode string set by joining with separator
          serializer.attribute(null, ATTR_VALUE, stringSet.joinToString(STRING_SET_SEPARATOR))
        }
      }
    }

    serializer.endTag(null, TAG_PREFERENCE)
  }


  private fun writeNetworkConnection(
    serializer: XmlSerializer,
    connection: NetworkConnection,
  ) {
    serializer.startTag(null, TAG_NETWORK_CONNECTION)
    serializer.attribute(null, "id", connection.id.toString())
    serializer.attribute(null, "name", connection.name)
    serializer.attribute(null, "protocol", connection.protocol.name)
    serializer.attribute(null, "host", connection.host)
    serializer.attribute(null, "port", connection.port.toString())
    serializer.attribute(null, "username", connection.username)
    serializer.attribute(null, "password", connection.password)
    serializer.attribute(null, "path", connection.path)
    serializer.attribute(null, "isAnonymous", connection.isAnonymous.toString())
    serializer.attribute(null, "lastConnected", connection.lastConnected.toString())
    serializer.attribute(null, "autoConnect", connection.autoConnect.toString())
    serializer.endTag(null, TAG_NETWORK_CONNECTION)
  }

  private fun writeWatchSession(
    serializer: XmlSerializer,
    session: WatchSessionEntity,
  ) {
    serializer.startTag(null, TAG_WATCH_SESSION)
    serializer.attribute(null, "mediaKey", session.mediaKey)
    serializer.attribute(null, "videoTitle", session.videoTitle)
    serializer.attribute(null, "folderName", session.folderName)
    serializer.attribute(null, "filePath", session.filePath)
    serializer.attribute(null, "startTimeMs", session.startTimeMs.toString())
    serializer.attribute(null, "endTimeMs", session.endTimeMs.toString())
    serializer.attribute(null, "watchedDurationMs", session.watchedDurationMs.toString())
    serializer.attribute(null, "videoDurationMs", session.videoDurationMs.toString())
    serializer.attribute(null, "avgSpeed", session.avgSpeed.toString())
    serializer.attribute(null, "completed", session.completed.toString())
    serializer.attribute(null, "dayKey", session.dayKey)
    serializer.attribute(null, "hourOfDay", session.hourOfDay.toString())
    serializer.endTag(null, TAG_WATCH_SESSION)
  }

  private suspend fun readSettingsFromXml(inputStream: InputStream): ImportStats {
    val parser: XmlPullParser = Xml.newPullParser()
    parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
    parser.setInput(inputStream, "UTF-8")

    val stats = ImportStats()
    var eventType = parser.eventType

    val networkConnections = mutableListOf<NetworkConnection>()
    val watchSessions = mutableListOf<WatchSessionEntity>()

    while (eventType != XmlPullParser.END_DOCUMENT) {
      when (eventType) {
        XmlPullParser.START_TAG -> {
          when (parser.name) {
            TAG_ROOT -> {
              val version = parser.getAttributeValue(null, ATTR_VERSION)
              stats.version = version ?: "unknown"
            }
            TAG_PREFERENCE -> {
              try {
                readPreference(parser)
                stats.imported++
              } catch (e: Exception) {
                stats.failed++
                stats.errors.add("Failed to import preference: ${e.message}")
              }
            }
            TAG_NETWORK_CONNECTION -> {
              try {
                networkConnections.add(readNetworkConnection(parser))
                stats.imported++
              } catch (e: Exception) {
                stats.failed++
                stats.errors.add("Failed to import network connection: ${e.message}")
              }
            }
            TAG_WATCH_SESSION -> {
              try {
                readWatchSession(parser)?.let { watchSessions.add(it) }
              } catch (e: Exception) {
                stats.failed++
                stats.errors.add("Failed to import watch session: ${e.message}")
              }
            }
          }
        }
      }
      eventType = parser.next()
    }

    // Insert all database data
    try {
      if (networkConnections.isNotEmpty()) {
        database.networkConnectionDao().insertAll(networkConnections)
      }
      if (watchSessions.isNotEmpty()) {
        val existingSessions = database.watchSessionDao().getAllSessions()
        val mergeResult = WatchStatsCalculator.mergeImportedSessions(existingSessions, watchSessions)
        if (mergeResult.toUpsert.isNotEmpty()) {
          database.watchSessionDao().insertAll(mergeResult.toUpsert)
        }
        stats.watchSessionsImported = mergeResult.toUpsert.size
        stats.watchSessionsSkipped = mergeResult.skippedCount
        stats.imported += mergeResult.toUpsert.size
      }
    } catch (e: Exception) {
      stats.failed++
      stats.errors.add("Failed to insert database data: ${e.message}")
    }

    return stats
  }


  private fun readPreference(parser: XmlPullParser) {
    val key = parser.getAttributeValue(null, ATTR_KEY) ?: return
    val type = parser.getAttributeValue(null, ATTR_TYPE) ?: return
    val valueStr = parser.getAttributeValue(null, ATTR_VALUE) ?: return

    // Get the SharedPreferences editor from the Android context
    val sharedPrefs =
      androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
    val editor = sharedPrefs.edit()

    when (type) {
      TYPE_STRING -> editor.putString(key, valueStr)
      TYPE_INT -> editor.putInt(key, valueStr.toIntOrNull() ?: 0)
      TYPE_LONG -> editor.putLong(key, valueStr.toLongOrNull() ?: 0L)
      TYPE_FLOAT -> editor.putFloat(key, valueStr.toFloatOrNull() ?: 0f)
      TYPE_BOOLEAN -> editor.putBoolean(key, valueStr.toBoolean())
      TYPE_STRING_SET -> {
        val stringSet =
          if (valueStr.isEmpty()) {
            emptySet()
          } else {
            valueStr.split(STRING_SET_SEPARATOR).toSet()
          }
        editor.putStringSet(key, stringSet)
      }
    }

    editor.apply()
  }


  private fun readNetworkConnection(parser: XmlPullParser): NetworkConnection {
    return NetworkConnection(
      id = 0, // Will be auto-generated
      name = parser.getAttributeValue(null, "name") ?: "",
      protocol =
        NetworkProtocol.valueOf(
          parser.getAttributeValue(null, "protocol") ?: "SMB",
        ),
      host = parser.getAttributeValue(null, "host") ?: "",
      port = parser.getAttributeValue(null, "port")?.toIntOrNull() ?: 445,
      username = parser.getAttributeValue(null, "username") ?: "",
      password = parser.getAttributeValue(null, "password") ?: "",
      path = parser.getAttributeValue(null, "path") ?: "/",
      isAnonymous = parser.getAttributeValue(null, "isAnonymous")?.toBoolean() ?: false,
      lastConnected = parser.getAttributeValue(null, "lastConnected")?.toLongOrNull() ?: 0L,
      autoConnect = parser.getAttributeValue(null, "autoConnect")?.toBoolean() ?: false,
    )
  }

  private fun readWatchSession(parser: XmlPullParser): WatchSessionEntity? {
    val mediaKey = parser.getAttributeValue(null, "mediaKey") ?: return null
    val videoTitle = parser.getAttributeValue(null, "videoTitle") ?: mediaKey
    val startTimeMs = parser.getAttributeValue(null, "startTimeMs")?.toLongOrNull() ?: return null
    val watchedDurationMs = parser.getAttributeValue(null, "watchedDurationMs")?.toLongOrNull() ?: 0L
    if (watchedDurationMs <= 0L) return null
    val endTimeMs = parser.getAttributeValue(null, "endTimeMs")?.toLongOrNull() ?: (startTimeMs + watchedDurationMs)
    val filePath = parser.getAttributeValue(null, "filePath") ?: mediaKey
    val folderName = parser.getAttributeValue(null, "folderName")
      ?.takeIf { it.isNotBlank() }
      ?: WatchStatsCalculator.extractFolderName(filePath, videoTitle)
    val dayKey = parser.getAttributeValue(null, "dayKey")
      ?.takeIf { it.isNotBlank() }
      ?: WatchStatsCalculator.toDayKey(startTimeMs)
    val hourOfDay = parser.getAttributeValue(null, "hourOfDay")?.toIntOrNull()?.coerceIn(0, 23)
      ?: WatchStatsCalculator.toHourOfDay(startTimeMs)
    return WatchSessionEntity(
      id = 0L,
      mediaKey = mediaKey,
      videoTitle = videoTitle,
      folderName = folderName,
      filePath = filePath,
      startTimeMs = startTimeMs,
      endTimeMs = endTimeMs,
      watchedDurationMs = watchedDurationMs,
      videoDurationMs = parser.getAttributeValue(null, "videoDurationMs")?.toLongOrNull() ?: 0L,
      avgSpeed = parser.getAttributeValue(null, "avgSpeed")?.toDoubleOrNull() ?: 1.0,
      completed = parser.getAttributeValue(null, "completed")?.toBoolean() ?: false,
      dayKey = dayKey,
      hourOfDay = hourOfDay,
    )
  }

  fun getDefaultExportFilename(): String {
    val dateFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())
    return "mpvEx_settings_${dateFormat.format(Date())}.xml"
  }

  data class ImportStats(
    var imported: Int = 0,
    var failed: Int = 0,
    var version: String = "unknown",
    var watchSessionsImported: Int = 0,
    var watchSessionsSkipped: Int = 0,
    val errors: MutableList<String> = mutableListOf(),
  )

  data class ExportStats(
    val totalExported: Int,
    val exportedKeys: List<String>,
    val watchSessionsExported: Int = 0,
  )
}
