package com.example.waterworld

import android.content.res.AssetManager
import android.graphics.BitmapFactory
import android.opengl.GLES30
import android.opengl.GLUtils
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import com.example.orb.v3.OrbV3AssetManifest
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

            val manifest = OrbV3AssetManifest.loadFromAssets(assetManager)
            require(manifest.volume.slices.size == 32 && manifest.volume.slices.map { it.zIndex } == (0..31).toList())
            val core = TransitionAssetFingerprintRegistry.stageCoreVolume(
                manifest.volume.slices.map { slice ->
                    TransitionAssetFingerprintRegistry.CoreVolumeSliceSource(slice.zIndex, slice.path, slice.sha256)
                },
            ) { path -> assetManager.open(path) }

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

            val contractBytes = assetManager.open("transition_contracts/particle_source_contract.json").use { it.readBytes() }
            val contractSha = sha256(contractBytes)
            val contractText = contractBytes.toString(Charsets.UTF_8)
            val registry = TransitionAssetFingerprintRegistry.staged(
                drawSourceSha256 = meshShaByObject,
                orderedCoreVolumeSliceSha256 = core.sliceSha256,
                coreVolumeSourceSha256 = core.aggregateSha256,
                textureSha256ByPath = actualTextureFingerprints,
                sourceContractSha256 = contractSha,
            )
            return StagedTransitionAssets(meshAssets.toMap(), textureAssets.toMap(), registry, contractText, contractSha)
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
