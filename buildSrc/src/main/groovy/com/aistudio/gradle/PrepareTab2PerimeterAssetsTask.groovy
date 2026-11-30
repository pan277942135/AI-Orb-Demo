package com.aistudio.gradle

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

import javax.imageio.ImageIO
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

@CacheableTask
abstract class PrepareTab2PerimeterAssetsTask extends DefaultTask {
  @InputFile
  @PathSensitive(PathSensitivity.NONE)
  abstract RegularFileProperty getArchiveFile()

  @InputFile
  @PathSensitive(PathSensitivity.NONE)
  abstract RegularFileProperty getMasterFile()

  @OutputDirectory
  abstract DirectoryProperty getOutputDirectory()

  @Input
  abstract ListProperty<String> getAssetPaths()

  @Input
  abstract Property<String> getExpectedArchiveSha256()

  @Input
  abstract Property<String> getExpectedMasterSha256()

  @TaskAction
  void prepareAssets() {
    File archive = archiveFile.get().asFile
    File master = masterFile.get().asFile
    File outputRoot = outputDirectory.get().asFile
    String expectedArchiveSha = expectedArchiveSha256.get()
    String expectedMasterSha = expectedMasterSha256.get()

    String actualArchiveSha = computeSha256(archive.bytes)
    String actualMasterSha = computeSha256(master.bytes)
    if (actualArchiveSha != expectedArchiveSha) {
      throw new IllegalStateException("TAB2_V25_RESOURCE_ZIP_SHA_MISMATCH: expected=${expectedArchiveSha} actual=${actualArchiveSha}")
    }
    if (actualMasterSha != expectedMasterSha) {
      throw new IllegalStateException("TAB2_V25_MASTER_SHA_MISMATCH: expected=${expectedMasterSha} actual=${actualMasterSha}")
    }

    outputRoot.deleteDir()
    Map<String, Object> files = new LinkedHashMap<>()
    new ZipFile(archive).withCloseable { ZipFile zip ->
      assetPaths.get().each { String entryName ->
        def entry = zip.getEntry(entryName)
        if (entry == null) {
          throw new IllegalStateException("TAB2_V25_RESOURCE_MISSING: ${entryName}")
        }
        byte[] bytes = zip.getInputStream(entry).withCloseable { input -> input.bytes }
        Map<String, Object> descriptor = new LinkedHashMap<>()
        descriptor.put("asset_path", "tab2_perimeter/${entryName}")
        descriptor.put("sha256", computeSha256(bytes))
        descriptor.put("size_bytes", bytes.length)

        if (entryName.endsWith(".png")) {
          def image = ImageIO.read(new ByteArrayInputStream(bytes))
          if (image == null) {
            throw new IllegalStateException("TAB2_V25_PNG_DECODE_FAILED: ${entryName}")
          }
          int expectedWidth = entryName == "textures/L4_DROPLET_ATLAS_RGBA.png" ? 512 : 2048
          int expectedHeight = entryName == "textures/L4_DROPLET_ATLAS_RGBA.png" ? 512 : 128
          String expectedChannels = entryName.contains("_RGBA") ? "RGBA" : "RGB"
          if (image.width != expectedWidth || image.height != expectedHeight) {
            throw new IllegalStateException("TAB2_V25_PNG_DIMENSIONS_INVALID: ${entryName} ${image.width}x${image.height}, expected ${expectedWidth}x${expectedHeight}")
          }
          if (image.colorModel.hasAlpha() != (expectedChannels == "RGBA")) {
            throw new IllegalStateException("TAB2_V25_PNG_CHANNELS_INVALID: ${entryName} expected=${expectedChannels}")
          }
          descriptor.put("width", image.width)
          descriptor.put("height", image.height)
          descriptor.put("channels", expectedChannels)
        }

        File target = new File(outputRoot, "tab2_perimeter/${entryName}")
        target.parentFile.mkdirs()
        target.bytes = bytes
        files.put(entryName, descriptor)
      }
    }

    File motionFile = new File(outputRoot, "tab2_perimeter/motion/KF01_KF06.json")
    Map motion = new JsonSlurper().parse(motionFile) as Map
    def relativeSpeed = motion.get("relative_speed")
    if (relativeSpeed == null) {
      throw new IllegalStateException("TAB2_V25_MOTION_SPEEDS_MISSING")
    }
    Map<String, Object> manifest = new LinkedHashMap<>()
    manifest.put("schema", "TAB2_PERIMETER_V25_ASSET_MANIFEST_V1")
    manifest.put("repository", "pan277942135/AI-Orb-Demo")
    manifest.put("archive_sha256", expectedArchiveSha)
    manifest.put("master_sha256", expectedMasterSha)
    manifest.put("files", files)
    manifest.put("relative_speed", relativeSpeed)
    manifest.put("loop_contract", "continuous_closed_perimeter_two_opposed_phases")

    File manifestFile = new File(outputRoot, "tab2_perimeter/manifest.json")
    manifestFile.parentFile.mkdirs()
    manifestFile.setText(JsonOutput.prettyPrint(JsonOutput.toJson(manifest)), "UTF-8")
  }

  static String computeSha256(byte[] bytes) {
    MessageDigest.getInstance("SHA-256").digest(bytes).collect { byte value ->
      String.format("%02x", value & 0xff)
    }.join()
  }
}
