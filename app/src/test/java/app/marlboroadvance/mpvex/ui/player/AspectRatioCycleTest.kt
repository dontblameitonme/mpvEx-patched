package app.marlboroadvance.mpvex.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AspectRatioCycleTest {
  @Test
  fun parseEnabledModes_preservesOrderAndIgnoresUnknownAndFallsBackWhenEmpty() {
    assertEquals(
      listOf(VideoAspect.Fit, VideoAspect.Stretch),
      AspectRatioCycle.parseEnabledModes(setOf("Stretch", "Unknown", "Fit")),
    )
    assertEquals(
      AspectRatioCycle.DEFAULT_ORDER,
      AspectRatioCycle.parseEnabledModes(emptySet()),
    )
    assertEquals(
      AspectRatioCycle.DEFAULT_ORDER,
      AspectRatioCycle.parseEnabledModes(setOf("INVALID")),
    )
  }

  @Test
  fun toggleMode_addsRemovesAndPreventsEmptySelection() {
    val added = AspectRatioCycle.toggleMode(setOf("Fit"), VideoAspect.Stretch)
    assertEquals(setOf("Fit", "Stretch"), added)

    val removed = AspectRatioCycle.toggleMode(setOf("Fit", "Stretch"), VideoAspect.Fit)
    assertEquals(setOf("Stretch"), removed)

    val refused = AspectRatioCycle.toggleMode(setOf("Crop"), VideoAspect.Crop)
    assertNull(refused)
  }

  @Test
  fun nextStep_defaultAllModesWithCustomRatioCyclesInLegacyOrder() {
    val all = AspectRatioCycle.DEFAULT_KEYS
    assertEquals(
      AspectCycleStep.SwitchTo(VideoAspect.Custom, notifyCustomCropMissing = false),
      AspectRatioCycle.nextStep(VideoAspect.Fit, all, hasCustomCropRatio = true),
    )
    assertEquals(
      AspectCycleStep.SwitchTo(VideoAspect.Crop, notifyCustomCropMissing = false),
      AspectRatioCycle.nextStep(VideoAspect.Custom, all, hasCustomCropRatio = true),
    )
    assertEquals(
      AspectCycleStep.SwitchTo(VideoAspect.Stretch, notifyCustomCropMissing = false),
      AspectRatioCycle.nextStep(VideoAspect.Crop, all, hasCustomCropRatio = true),
    )
    assertEquals(
      AspectCycleStep.SwitchTo(VideoAspect.Fit, notifyCustomCropMissing = false),
      AspectRatioCycle.nextStep(VideoAspect.Stretch, all, hasCustomCropRatio = true),
    )
  }

  @Test
  fun nextStep_skipsUnsetCustomAndNotifies() {
    val all = AspectRatioCycle.DEFAULT_KEYS
    assertEquals(
      AspectCycleStep.SwitchTo(VideoAspect.Crop, notifyCustomCropMissing = true),
      AspectRatioCycle.nextStep(VideoAspect.Fit, all, hasCustomCropRatio = false),
    )

    val subset = setOf("Fit", "Custom", "Stretch")
    assertEquals(
      AspectCycleStep.SwitchTo(VideoAspect.Stretch, notifyCustomCropMissing = true),
      AspectRatioCycle.nextStep(VideoAspect.Fit, subset, hasCustomCropRatio = false),
    )
  }

  @Test
  fun nextStep_respectsCustomSubsetAndUnselectedCurrentMode() {
    val subset = setOf("Fit", "Stretch")
    assertEquals(
      AspectCycleStep.SwitchTo(VideoAspect.Stretch, notifyCustomCropMissing = false),
      AspectRatioCycle.nextStep(VideoAspect.Fit, subset, hasCustomCropRatio = true),
    )
    assertEquals(
      AspectCycleStep.SwitchTo(VideoAspect.Fit, notifyCustomCropMissing = false),
      AspectRatioCycle.nextStep(VideoAspect.Stretch, subset, hasCustomCropRatio = true),
    )
    // Current mode is outside the enabled subset -> jumps to first enabled mode
    assertEquals(
      AspectCycleStep.SwitchTo(VideoAspect.Fit, notifyCustomCropMissing = false),
      AspectRatioCycle.nextStep(VideoAspect.Crop, subset, hasCustomCropRatio = true),
    )
  }

  @Test
  fun nextStep_handlesSingleModeAndOnlyCustomUnset() {
    assertEquals(
      AspectCycleStep.SwitchTo(VideoAspect.Crop, notifyCustomCropMissing = false),
      AspectRatioCycle.nextStep(VideoAspect.Crop, setOf("Crop"), hasCustomCropRatio = false),
    )
    assertEquals(
      AspectCycleStep.CustomCropNotSet,
      AspectRatioCycle.nextStep(VideoAspect.Fit, setOf("Custom"), hasCustomCropRatio = false),
    )
  }
}
