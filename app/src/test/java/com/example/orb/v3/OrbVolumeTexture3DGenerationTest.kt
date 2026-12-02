package com.example.orb.v3

import android.content.Context
import android.content.res.AssetManager
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OrbVolumeTexture3DGenerationTest {
  @Test
  fun lateDecodeFromReleasedSceneGenerationCannotReplaceCurrentReport() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val decoded = OrbWebpAssetLoader.loadAll(context.assets)
    val firstDecodeStarted = CountDownLatch(1)
    val allowFirstDecodeToReturn = CountDownLatch(1)
    val decodeCalls = AtomicInteger()
    val firstDecoderThread = AtomicReference<Thread>()
    val decoder: (AssetManager) -> DecodedOrbV3Assets = {
      if (decodeCalls.incrementAndGet() == 1) {
        firstDecoderThread.set(Thread.currentThread())
        firstDecodeStarted.countDown()
        check(allowFirstDecodeToReturn.await(15, TimeUnit.SECONDS))
      }
      decoded
    }
    val reportDirectory = File(context.cacheDir, "orb_v3_generation_${System.nanoTime()}")
    val texture = OrbVolumeTexture3D(decoder)

    try {
      texture.configureRuntimeEvidence(reportDirectory, sceneGeneration = 1L, contextGeneration = 1L)
      texture.preloadAsync(context.assets)
      assertTrue("first generation decoder did not start", firstDecodeStarted.await(5, TimeUnit.SECONDS))

      texture.release()
      texture.configureRuntimeEvidence(reportDirectory, sceneGeneration = 2L, contextGeneration = 2L)
      texture.preloadAsync(context.assets)

      val report = File(reportDirectory, "core_volume_decode_report.json")
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
      while (!report.isFile || JSONObject(report.readText()).optLong("assetGeneration") != 2L) {
        check(System.nanoTime() < deadline) { "second generation decode report was not written" }
        Thread.sleep(10)
      }

      allowFirstDecodeToReturn.countDown()
      firstDecoderThread.get()?.join(15_000)
      assertFalse("old decoder thread did not finish", firstDecoderThread.get()?.isAlive == true)
      assertEquals(2L, JSONObject(report.readText()).getLong("assetGeneration"))
      assertFalse("stale report overwrote current generation", File(reportDirectory, "diagnostic_history").exists())
    } finally {
      allowFirstDecodeToReturn.countDown()
      texture.release()
      reportDirectory.deleteRecursively()
    }
  }
}
