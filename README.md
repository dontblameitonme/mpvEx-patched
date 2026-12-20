![banner](fastlane/metadata/android/en-US/images/featureGraphic.png)

# mpvExtended (Patched Edition)

> This repository is a custom patched edition of [mpvExtended](https://github.com/marlboro-advance/mpvEx), adding bilingual subtitle splitting with independent secondary styling, flowing single-track bilingual layout, height-scaled volume gesture sensitivity, synchronized dual-subtitle delay and speed, 0.1 fine-tuning dialogs, embedded subtitle export, watch duration statistics, and startup/rendering optimizations.

## Changes

### 1. Bilingual Subtitle Splitting & Independent Styling
- [BilingualSubtitleParser.kt](app/src/main/java/app/marlboroadvance/mpvex/utils/media/BilingualSubtitleParser.kt): Synthesizes secondary subtitles as ASS with a dedicated `Style: Secondary` header and applies preferences via `sub-ass-style-overrides` (`Secondary.*`) together with `secondary-sub-ass-override=scale`, working around libmpv's lack of standalone `secondary-sub-font`/`color`/`font-size` properties.
- [SecondarySubtitleSettingsCard.kt](app/src/main/java/app/marlboroadvance/mpvex/ui/player/controls/components/panels/SecondarySubtitleSettingsCard.kt): Connects font, size, bold, italic, alignment, border style/size, shadow, scale, line spacing (`-40.0` to `+40.0`, step `0.2`), color pickers, and reset actions to `applySecondarySubStyleOverrides`.

### 2. Flowing Single-Track Bilingual Subtitles & Mode Toggle
- [BilingualSubtitleParser.kt](app/src/main/java/app/marlboroadvance/mpvex/utils/media/BilingualSubtitleParser.kt): Combines bilingual entries into one ASS track using `\N{\rSecondary}` so libass stacks multi-line primary and secondary text without overlap while preserving independent `Secondary.*` styling.
- [SubtitleTracksSheet.kt](app/src/main/java/app/marlboroadvance/mpvex/ui/player/controls/components/sheets/SubtitleTracksSheet.kt), [PlayerViewModel.kt](app/src/main/java/app/marlboroadvance/mpvex/ui/player/PlayerViewModel.kt), [SubtitlesPreferences.kt](app/src/main/java/app/marlboroadvance/mpvex/preferences/SubtitlesPreferences.kt): Adds a single/dual subtitle mode toggle with separate selection memory and a default startup mode setting. Also supports collapsing embedded subtitles (collapsed by default) and exporting embedded subtitles individually or in batch by language.
- Normalizes ASS canvas coordinates to 1080p, strips disruptive override tags, sanitizes control characters, and handles dynamic `MarginV` for multi-line separation.

### 3. Synchronized Delay & Speed
- [SubtitleDelayPanel.kt](app/src/main/java/app/marlboroadvance/mpvex/ui/player/controls/components/panels/SubtitleDelayPanel.kt): Applies delay, speed, and reset actions to both primary (`sub-delay`, `sub-speed`) and secondary (`secondary-sub-delay`, `secondary-sub-speed`) tracks together.

### 4. 0.1 Fine-Tuning for Subtitle Position & Spacing
- [FineTuneDialog.kt](app/src/main/java/app/marlboroadvance/mpvex/presentation/components/FineTuneDialog.kt) and [SliderItem.kt](app/src/main/java/app/marlboroadvance/mpvex/presentation/components/SliderItem.kt): Adds long-press on sliders to open a numeric dialog with `±` toggle, repeating `[-1.0]`, `[-0.1]`, `[+0.1]`, `[+1.0]` buttons, and reset.
- [BilingualSubtitleParser.kt](app/src/main/java/app/marlboroadvance/mpvex/utils/media/BilingualSubtitleParser.kt): Converts fractional `sub-pos` offsets into `Secondary.MarginV` pixel offsets, working around mpv's integer-only `sub-pos`.

### 5. Height-Based Volume Gesture Sensitivity
- [GestureHandler.kt](app/src/main/java/app/marlboroadvance/mpvex/ui/player/controls/GestureHandler.kt): Replaces the hardcoded `0.017f` sensitivity with scaling based on `size.height * 0.6f` for device volume, mpv boost, and brightness.

### 6. Watch Statistics & Performance
- Adds watch duration statistics with a top-level settings entry, English localization, and inclusion in settings backup.
- [SubtitleOps.kt](app/src/main/java/app/marlboroadvance/mpvex/utils/media/SubtitleOps.kt): Moves subtitle file I/O, regex splitting, and polling off `Dispatchers.Main` onto `Dispatchers.IO`.
- [MPVView.kt](app/src/main/java/app/marlboroadvance/mpvex/ui/player/MPVView.kt) and [PlayerActivity.kt](app/src/main/java/app/marlboroadvance/mpvex/ui/player/PlayerActivity.kt): Removes redundant `sid` and `secondary-sid` observers that triggered extra synchronous JNI calls.
- Defers font scanning in `SecondarySubtitleSettingsCard` until expansion via `LaunchedEffect(isExpanded)`.
- [ControlsButton.kt](app/src/main/java/app/marlboroadvance/mpvex/ui/player/controls/components/ControlsButton.kt): Passes `ImageVector` directly to `Icon` instead of wrapping in `rememberVectorPainter`.
