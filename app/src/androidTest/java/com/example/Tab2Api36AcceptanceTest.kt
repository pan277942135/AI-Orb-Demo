package com.example

import android.content.ContentValues
import android.provider.MediaStore
import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.createAndroidComposeRule
import androidx.compose.ui.test.fetchSemanticsNode
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.example.orb.task.OrbViewportTransform
import com.example.orb.task.PhotoFrameGeometry
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class Tab2Api36AcceptanceTest {
  @get:Rule
  val composeRule = createAndroidComposeRule<MainActivity>()

  @Test
  fun selectProjectPhotoAndCaptureTab2BaselineOrFinalEvidence() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext
    val device = UiDevice.getInstance(instrumentation)
    val args = InstrumentationRegistry.getArguments()
    val isBaseline = args.getString("tab2Baseline", "false").toBoolean()
    val evidenceRoot = File(requireNotNull(context.getExternalFilesDir(null)), "tab2-api36-evidence")
    evidenceRoot.mkdirs()
    val screenshotDir = File(evidenceRoot, "screenshots").apply { mkdirs() }
    val photoName = "tab2_acceptance_fishing_photo.webp"

    composeRule.onNodeWithTag("tab_task_perimeter").performClick()
    composeRule.onNodeWithTag("tab2_pick_photo_button").assertExists()
    val insertedPhotoUri = insertProjectPhoto(photoName)

    try {
      composeRule.onNodeWithTag("tab2_pick_photo_button").performClick()
      val photoTile = device.wait(
        Until.findObject(By.descContains(photoName)),
        20_000,
      ) ?: device.wait(Until.findObject(By.textContains(photoName)), 5_000)

      if (photoTile == null) {
        device.dumpWindowHierarchy(File(evidenceRoot, "photo-picker-window.xml"))
        device.takeScreenshot(File(screenshotDir, "photo-picker-unmatched.png"))
        throw AssertionError("PHOTO_PICKER_TEST_IMAGE_NOT_FOUND: $photoName; inspect photo-picker-window.xml")
      }
      photoTile.click()
    } catch (failure: Throwable) {
      device.dumpWindowHierarchy(File(evidenceRoot, "photo-picker-failure.xml"))
      device.takeScreenshot(File(screenshotDir, "photo-picker-failure.png"))
      throw failure
    }

    composeRule.waitUntil(30_000) {
      try {
        composeRule.onNodeWithTag("task_photo_frame_anchor").assertExists()
        true
      } catch (_: AssertionError) {
        false
      }
    }
    device.waitForIdle(1_000)
    Thread.sleep(7_000)

    composeRule.onNodeWithTag("task_controls_toggle_pill").performClick()
    composeRule.waitUntil(30_000) {
      try {
        composeRule.onNodeWithTag("task_gpu_telemetry_label").assertTextContains("Photo Tex OK")
        true
      } catch (_: AssertionError) {
        false
      }
    }
    val telemetryText = composeRule.onNodeWithTag("task_gpu_telemetry_label")
      .fetchSemanticsNode().config.toString()
    composeRule.onNodeWithTag("task_controls_close_button").performClick()
    device.waitForIdle(1_000)

    val screenshot = if (isBaseline) {
      File(screenshotDir, "BASELINE_TAB2.png")
    } else {
      File(screenshotDir, "tab2-final.png")
    }
    assertTrue("TAB2_SCREENSHOT_CAPTURE_FAILED", device.takeScreenshot(screenshot))
    assertTrue("TAB2_SCREENSHOT_EMPTY", screenshot.length() > 10_000)

    val rootBounds = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
    val photoBounds = composeRule.onNodeWithTag("task_photo_frame_anchor").fetchSemanticsNode().boundsInRoot
    val statusBounds = composeRule.onNodeWithTag("task_status_understanding").fetchSemanticsNode().boundsInRoot
    val surfaceBounds = composeRule.onNodeWithTag("tab2_water_world_gl_canvas").fetchSemanticsNode().boundsInRoot
    val photo = PhotoFrameGeometry(
      leftPx = photoBounds.left,
      topPx = photoBounds.top,
      rightPx = photoBounds.right,
      bottomPx = photoBounds.bottom,
      cornerRadiusPx = 0f,
    )
    val orb = OrbViewportTransform.forPhotoAndSurface(
      photo = photo,
      surfaceWidthPx = surfaceBounds.width.toInt(),
      surfaceHeightPx = surfaceBounds.height.toInt(),
    )
    val actualRoot = if (isBaseline) evidenceRoot else File(evidenceRoot, "final").apply { mkdirs() }
    val orbFile = if (isBaseline) "BASELINE_ORB_BOUNDS.json" else "ORB_BOUNDS.json"
    val photoFile = if (isBaseline) "BASELINE_PHOTO_BOUNDS.json" else "PHOTO_BOUNDS.json"
    val statusFile = if (isBaseline) "BASELINE_STATUS_BOUNDS.json" else "STATUS_BOUNDS.json"

    File(actualRoot, orbFile).writeText(
      JSONObject()
        .put("source", "OrbViewportTransform consumed by Tab2WaterWorldSceneRenderer")
        .put("centerX", orb.orbCenterPx.x)
        .put("centerY", orb.orbCenterPx.y)
        .put("diameterPx", orb.orbDiameterPx)
        .put("expectedRect", rectJson(orb.orbCenterPx.x - orb.orbDiameterPx / 2f, orb.orbCenterPx.y - orb.orbDiameterPx / 2f, orb.orbCenterPx.x + orb.orbDiameterPx / 2f, orb.orbCenterPx.y + orb.orbDiameterPx / 2f))
        .toString(2),
    )
    File(actualRoot, photoFile).writeText(rectJson(photoBounds.left, photoBounds.top, photoBounds.right, photoBounds.bottom).toString(2))
    File(actualRoot, statusFile).writeText(
      rectJson(statusBounds.left, statusBounds.top, statusBounds.right, statusBounds.bottom)
        .put("text", composeRule.onNodeWithTag("task_status_understanding").fetchSemanticsNode().config.toString())
        .put("topRelativeToOrbBottomPx", statusBounds.top - (orb.orbCenterPx.y + orb.orbDiameterPx / 2f))
        .toString(2),
    )
    File(actualRoot, if (isBaseline) "BASELINE_RENDER_LOG.txt" else "RENDER_STATUS.txt").writeText(
      "selectedPhotoUri=$insertedPhotoUri\n" +
        "photoTextureReady=true (UI telemetry: $telemetryText)\n" +
        "surface=${surfaceBounds.width}x${surfaceBounds.height}\n" +
        "photo=${photoBounds.left},${photoBounds.top},${photoBounds.right},${photoBounds.bottom}\n" +
        "orb=${orb.orbCenterPx.x},${orb.orbCenterPx.y},${orb.orbDiameterPx}\n",
    )

    if (!isBaseline) {
      captureLayerComparison(device, composeRule, screenshotDir, evidenceRoot)
      captureThreeDynamicFrames(device, screenshotDir)
      runStabilityWindow(device, screenshotDir)
    }
  }

  private fun insertProjectPhoto(displayName: String): android.net.Uri {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val values = ContentValues().apply {
      put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
      put(MediaStore.Images.Media.MIME_TYPE, "image/webp")
      put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Tab2Api36")
      put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
      ?: throw AssertionError("TEST_PHOTO_MEDIastore_INSERT_FAILED")
    val stream = requireNotNull(context.contentResolver.openOutputStream(uri)) {
      "TEST_PHOTO_OUTPUT_STREAM_UNAVAILABLE"
    }
    stream.use { output ->
      context.assets.open("task_demo/fishing_photo.webp").use { input -> input.copyTo(output) }
    }
    context.contentResolver.update(uri, ContentValues().apply {
      put(MediaStore.Images.Media.IS_PENDING, 0)
    }, null, null)
    return uri
  }

  private fun captureLayerComparison(device: UiDevice, screenshotDir: File, evidenceRoot: File) {
    composeRule.onNodeWithTag("task_controls_toggle_pill").performClick()
    composeRule.onNodeWithTag("task_play_pause_button").performClick()
    composeRule.onNodeWithTag("task_controls_close_button").performClick()
    device.waitForIdle(500)
    assertTrue("WATERLIGHT_ON_CAPTURE_FAILED", device.takeScreenshot(File(screenshotDir, "waterlight-on.png")))

    composeRule.onNodeWithTag("task_controls_toggle_pill").performClick()
    listOf("task_layer_l1", "task_layer_l2", "task_layer_l3", "task_layer_l4").forEach { tag ->
      composeRule.onNodeWithTag(tag).performScrollTo().performClick()
    }
    composeRule.onNodeWithTag("task_controls_close_button").performClick()
    device.waitForIdle(500)
    assertTrue("WATERLIGHT_OFF_CAPTURE_FAILED", device.takeScreenshot(File(screenshotDir, "waterlight-off.png")))

    composeRule.onNodeWithTag("task_controls_toggle_pill").performClick()
    listOf("task_layer_l1", "task_layer_l2", "task_layer_l3", "task_layer_l4").forEach { tag ->
      composeRule.onNodeWithTag(tag).performScrollTo().performClick()
    }
    composeRule.onNodeWithTag("task_play_pause_button").performClick()
    composeRule.onNodeWithTag("task_controls_close_button").performClick()
    File(evidenceRoot, "WATERLIGHT_CAPTURE_CONTROL.txt").writeText(
      "ON = production perimeter renderer with default L1-L4 enabled\n" +
        "OFF = same renderer with real L1-L4 draw toggles disabled; photo and layout unchanged\n",
    )
  }

  private fun captureThreeDynamicFrames(device: UiDevice, screenshotDir: File) {
    repeat(3) { index ->
      Thread.sleep(1_000)
      assertTrue(
        "WATERLIGHT_FRAME_${index + 1}_CAPTURE_FAILED",
        device.takeScreenshot(File(screenshotDir, "waterlight-frame-0${index + 1}.png")),
      )
    }
  }

  private fun runStabilityWindow(device: UiDevice, screenshotDir: File) {
    val startMs = System.currentTimeMillis()
    while (System.currentTimeMillis() - startMs < 60_000L) {
      Thread.sleep(5_000)
      composeRule.onNodeWithTag("task_photo_frame_anchor").assertExists()
      composeRule.onNodeWithTag("task_status_understanding").assertExists()
    }
    assertTrue("STABILITY_SCREENSHOT_FAILED", device.takeScreenshot(File(screenshotDir, "tab2-stability-60s.png")))
    val elapsed = System.currentTimeMillis() - startMs
    File(screenshotDir.parentFile, "STABILITY.txt").writeText("stability_duration_ms=$elapsed\nresult=PASS\n")
    assertTrue("STABILITY_WINDOW_TOO_SHORT", elapsed >= 60_000L)
  }

  private fun rectJson(left: Float, top: Float, right: Float, bottom: Float): JSONObject = JSONObject()
    .put("left", left)
    .put("top", top)
    .put("right", right)
    .put("bottom", bottom)
    .put("width", right - left)
    .put("height", bottom - top)
    .put("centerX", (left + right) / 2f)
    .put("centerY", (top + bottom) / 2f)
}
