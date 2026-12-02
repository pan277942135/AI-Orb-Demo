package com.example.waterworld

import android.content.res.AssetManager
import android.graphics.BitmapFactory
import android.opengl.GLES30
import android.opengl.GLUtils
import org.json.JSONObject
import android.os.Build
import java.io.File
import java.security.MessageDigest
import com.example.orb.v3.OrbV3AssetManifest
import com.example.orb.v3.OrbV3AssetPathResolver
import com.example.orb.v3.OrbV3AssetValidationReport
import com.example.orb.v3.OrbWebpAssetLoader
import com.example.BuildConfig
import com.example.waterworld.transition.TransitionAssetFingerprintRegistry
import com.example.waterworld.transition.TransitionAssetStageCache

/** Reads an extracted, hash-verified scene package. No master image may be bound as albedo. */
internal class WaterWorldAssetLoader(private val root: File) {
    data class JsonAsset(val json: JSONObject, val sha256: String)
    data class StagedTexture(val bytes: ByteArray, val sha256: String)
    data class StagedTransitionAssets(
        val meshAssetsByPath: Map<String, JsonAsset>,
        val textureAssetsByPath: Map<String, StagedTexture>,
        val fingerprintRegistry: TransitionAssetFingerprintRegistry,
        val particleSourceContract: String,
        val particleSourceContractSha256: String,
        val orbV3Validation: OrbV3AssetValidationReport,
    )

    private fun path(relative: String): File {
        val file = File(root, relative).canonicalFile
        require(file.path.startsWith(root.canonicalPath + File.separator))
        return file
    }
    fun json(relative: String): JSONObject = jsonWithFingerprint(relative).json

    /** Parse and fingerprint the same staged bytes, so capture never reopens a source asset. */
    fun jsonWithFingerprint(relative: String): JsonAsset {
        val bytes = path(relative).readBytes()
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return JsonAsset(JSONObject(bytes.toString(Charsets.UTF_8)), sha)
    }

    fun stagedTexture(relative: String, expectedSha256: String): StagedTexture {
        val bytes = path(relative).readBytes()
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        require(sha == expectedSha256) { "Scene texture identity mismatch: $relative" }
        return StagedTexture(bytes, sha)
    }

    companion object {
        /** Runs from WaterWorldAssetStaging before the GL renderer starts. */
        fun stageTransitionAssets(
            root: File,
            assetManager: AssetManager,
            scene: WaterWorldSceneBindings.LoadedScene,
        ): StagedTransitionAssets {
            require(scene.bindings.size == 56)
            val loader = WaterWorldAssetLoader(root)
            val meshAssets = LinkedHashMap<String, JsonAsset>()
            val meshCache = TransitionAssetStageCache { path ->
                loader.jsonWithFingerprint(path).also { meshAssets[path] = it }
            }
            scene.bindings.forEach { meshCache.get(it.meshPath) }
            val meshShaByObject = scene.bindings.associate { binding ->
                binding.objectId to checkNotNull(meshAssets[binding.meshPath]).sha256
            }

            val orbV3Validation = OrbWebpAssetLoader.validateAll(assetManager)
            val manifest = orbV3Validation.manifest
            val core = TransitionAssetFingerprintRegistry.stageCoreVolumeFromValidatedAssets(
                manifest.volume.slices.map { slice ->
                    TransitionAssetFingerprintRegistry.CoreVolumeSliceSource(
                        slice.zIndex,
                        OrbV3AssetPathResolver.validateVolumeSlice(slice.zIndex, slice.path),
                        slice.sha256,
                    )
                },
                orbV3Validation,
            )

            val textureFingerprints = LinkedHashMap<String, String>()
            fun addTexture(path: String, sha256: String) {
                val previous = textureFingerprints.putIfAbsent(path, sha256)
                require(previous == null || previous == sha256) { "TEXTURE_FINGERPRINT_CONFLICT:$path" }
            }
            scene.bindings.forEach { binding ->
                val path = binding.texturePath
                val sha = binding.textureSha256
                if (path != null && sha != null) addTexture(path, sha)
            }
            with(scene.opticalConfig) {
                listOf(waterNormalTex, waterDepthTex, causticsHeightTex, glassShellMaskTex).forEach {
                    addTexture(it.path, it.sha256)
                }
            }
            val textureAssets = LinkedHashMap<String, StagedTexture>()
            val textureCache = TransitionAssetStageCache { path ->
                val expected = checkNotNull(textureFingerprints[path]) { "TEXTURE_FINGERPRINT_MISSING:$path" }
                loader.stagedTexture(path, expected).also { textureAssets[path] = it }
            }
            textureFingerprints.keys.forEach(textureCache::get)
            val actualTextureFingerprints = textureAssets.mapValues { it.value.sha256 }
            val registryTextureFingerprints = LinkedHashMap(actualTextureFingerprints)
            orbV3Validation.entries.filter { it.sliceIndex == null }.forEach { entry ->
                val previous = registryTextureFingerprints.putIfAbsent(entry.assetPath, entry.sha256)
                require(previous == null || previous == entry.sha256) {
                    "TEXTURE_FINGERPRINT_CONFLICT:${entry.assetPath}"
                }
            }

            val contractBytes = assetManager.open("transition_contracts/particle_source_contract.json").use { it.readBytes() }
            val contractSha = sha256(contractBytes)
            val contractText = contractBytes.toString(Charsets.UTF_8)
            val registry = TransitionAssetFingerprintRegistry.staged(
                drawSourceSha256 = meshShaByObject,
                orderedCoreVolumeSliceSha256 = core.sliceSha256,
                coreVolumeSourceSha256 = core.aggregateSha256,
                textureSha256ByPath = registryTextureFingerprints,
                sourceContractSha256 = contractSha,
            )
            val staged = StagedTransitionAssets(
                meshAssetsByPath = meshAssets.toMap(),
                textureAssetsByPath = textureAssets.toMap(),
                fingerprintRegistry = registry,
                particleSourceContract = contractText,
                particleSourceContractSha256 = contractSha,
                orbV3Validation = orbV3Validation,
            )
            writeValidationReports(root, scene, staged, core.aggregateSha256)
            return staged
        }

        private fun writeValidationReports(
            root: File,
            scene: WaterWorldSceneBindings.LoadedScene,
            staged: StagedTransitionAssets,
            coreAggregateSha256: String,
        ) {
            check(root.isDirectory || root.mkdirs()) { "ASSET_STAGE_REPORT_DIRECTORY_FAILED:${root.path}" }
            val report = staged.orbV3Validation
            File(root, "orb_v3_asset_validation.json")
                .writeText(report.toJson(BuildConfig.BUILD_REVISION).toString(2) + "\n")
            File(root, "asset_stage_report.json").writeText(JSONObject()
                .put("schemaVersion", 1)
                .put("buildRevision", BuildConfig.BUILD_REVISION)
                .put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
                .put("apiLevel", Build.VERSION.SDK_INT)
                .put("glVendor", "NOT_AVAILABLE_BEFORE_GL_CONTEXT")
                .put("glRenderer", "NOT_AVAILABLE_BEFORE_GL_CONTEXT")
                .put("drawBindingCount", scene.bindings.size)
                .put("stagedMeshCount", staged.meshAssetsByPath.size)
                .put("stagedSceneTextureCount", staged.textureAssetsByPath.size)
                .put("coreVolumeSliceCount", staged.fingerprintRegistry.coreVolumeSliceSha256.size)
                .put("v3MapCount", report.entries.count { it.sliceIndex == null })
                .put("webpAssetCount", report.entries.size)
                .put("failedCount", 0)
                .put("coreVolumeAggregateSha256", coreAggregateSha256)
                .put("registrySha256", staged.fingerprintRegistry.registrySha256)
                .put("particleSourceContractSha256", staged.fingerprintRegistry.sourceContractSha256)
                .put("elapsedMs", report.elapsedMs)
                .put("status", "PASS")
                .toString(2) + "\n")
        }

        internal fun writeAssetStageFailureReport(root: File, failure: Throwable, generation: Long) {
            runCatching {
                check(root.isDirectory || root.mkdirs())
                val sourceFailure = failure as? com.example.orb.v3.OrbV3AssetFailure
                val structured = if (sourceFailure != null) {
                  if (sourceFailure.generation == null) sourceFailure.withGeneration(generation) else sourceFailure
                } else com.example.orb.v3.OrbV3AssetFailure(
                      stage = "ASSET_STAGE",
                      errorCode = "TRANSITION_ASSET_REGISTRY_INVALID",
                      actualValue = failure.message,
                      retryable = failure is java.io.IOException,
                      cause = failure,
                      generation = generation,
                  )
                val json = structured.toJson()
                    .put("buildRevision", BuildConfig.BUILD_REVISION)
                    .put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
                    .put("apiLevel", Build.VERSION.SDK_INT)
                    .put("glVendor", "NOT_AVAILABLE_BEFORE_GL_CONTEXT")
                    .put("glRenderer", "NOT_AVAILABLE_BEFORE_GL_CONTEXT")
                    .put("status", "FAILED")
                File(root, "asset_stage_report.json").writeText(json.toString(2) + "\n")
                File(root, "orb_v3_asset_validation.json").writeText(JSONObject()
                    .put("schemaVersion", 1)
                    .put("buildRevision", BuildConfig.BUILD_REVISION)
                    .put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
                    .put("apiLevel", Build.VERSION.SDK_INT)
                    .put("glVendor", "NOT_AVAILABLE_BEFORE_GL_CONTEXT")
                    .put("glRenderer", "NOT_AVAILABLE_BEFORE_GL_CONTEXT")
                    .put("expectedCount", 35)
                    .put("validatedCount", 0)
                    .put("failedCount", 1)
                    .put("status", "FAILED")
                    .put("error", structured.toJson())
                    .toString(2) + "\n")
            }
        }

        private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
    var uploadedTextureBytes: Long = 0L
        private set

    fun resetUploadedStats() {
        uploadedTextureBytes = 0L
    }

    fun texture(relative: String, expectedSha: String, staged: StagedTexture? = null): Int {
        require(!relative.contains("master", ignoreCase = true))
        val bytes = staged?.also {
            require(it.sha256 == expectedSha) { "Staged scene texture identity mismatch: $relative" }
        }?.bytes ?: run {
            val loaded = path(relative).readBytes()
            val actual = MessageDigest.getInstance("SHA-256").digest(loaded)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            require(actual == expectedSha) { "Scene texture identity mismatch: $relative" }
            loaded
        }
        val options = BitmapFactory.Options().apply { inScaled = false; inPremultiplied = false }
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
        val texBytes = bitmap.width.toLong() * bitmap.height.toLong() * 4L
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        try {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
            check(GLES30.glGetError() == GLES30.GL_NO_ERROR) { "Scene texture upload failed: $relative" }
            uploadedTextureBytes += texBytes
            return ids[0]
        } catch (failure: Throwable) {
            GLES30.glDeleteTextures(1, ids, 0)
            throw failure
        } finally { bitmap.recycle() }
    }
}
