package app.marlboroadvance.mpvex.preferences

import app.marlboroadvance.mpvex.BuildConfig
import app.marlboroadvance.mpvex.preferences.preference.PreferenceStore

class AdvancedPreferences(
  preferenceStore: PreferenceStore,
) {
  val mpvConfStorageUri = preferenceStore.getString("mpv_conf_storage_location_uri")
  val mpvConf = preferenceStore.getString("mpv.conf")
  val inputConf = preferenceStore.getString("input.conf")

  val verboseLogging = preferenceStore.getBoolean("verbose_logging", BuildConfig.BUILD_TYPE != "release")

  val enabledStatisticsPage = preferenceStore.getInt("enabled_stats_page", 0)

  val enableRecentlyPlayed = preferenceStore.getBoolean("enable_recently_played", true)

  // [Patch Watch-Stats] 观看时长统计开关与口径设置
  val watchStatsEnabled = preferenceStore.getBoolean("watch_stats_enabled", true)
  val watchStatsCountBackground = preferenceStore.getBoolean("watch_stats_count_background", true)
  val watchStatsUseSpeedAdjusted = preferenceStore.getBoolean("watch_stats_use_speed_adjusted", false)

}
