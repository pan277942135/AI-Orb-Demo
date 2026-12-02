package com.example.waterworld.transition

import java.security.MessageDigest
import java.io.InputStream
import com.example.orb.v3.OrbV3AssetFailure
import com.example.orb.v3.OrbV3AssetValidationReport
import com.example.orb.v3.OrbV3AssetPathResolver

/** Immutable source identities assembled while scene and volume assets are staged. */
internal class TransitionAssetFingerprintRegistry private constructor(
    private val drawSourceSha256: Map<String, String>,
    val coreVolumeSourceSha256: String,
    val coreVolumeSliceSha256: List<String>,
    val textureSha256ByPath: Map<String, String>,
    val sourceContractSha256: String,
    val resourceVersion: String,
    val registrySha256: String,
) {
    data class CoreVolumeSliceSource(val index: Int, val path: String, val expectedSha256: String)
    data class StagedCoreVolumeFingerprints(val sliceSha256: List<String>, val aggregateSha256: String)

    init {
        require(drawSourceSha256.size == 56 && drawSourceSha256.values.all(::isSha256))
        require(coreVolumeSliceSha256.size == 32 && coreVolumeSliceSha256.all(::isSha256))
        require(isSha256(coreVolumeSourceSha256))
        require(sourceContractSha256.isEmpty() || isSha256(sourceContractSha256))
        require(isSha256(registrySha256))
    }

    fun sourceSha256(objectId: String): String =
        if (objectId == TransitionSourceCaptureCoordinator.CORE_VOLUME_OBJECT_ID) coreVolumeSourceSha256
        else checkNotNull(drawSourceSha256[objectId]) { "ASSET_FINGERPRINT_MISSING:$objectId" }

    /** Production Capture lookup: registry-only, with no file access or digest construction. */
    fun sourceSha256ForCapture(request: com.example.waterworld.TransitionMaskCaptureRequest): String =
        sourceSha256(request.objectId)

    fun sliceSha256(index: Int): String = coreVolumeSliceSha256.getOrElse(index) {
        error("ASSET_FINGERPRINT_SLICE_MISSING:$index")
    }

    companion object {
        /** Reads each CoreVolume source once while preserving the pre-V2 path+bytes aggregate digest. */
        fun stageCoreVolume(
            sources: List<CoreVolumeSliceSource>,
            open: (String) -> InputStream,
        ): StagedCoreVolumeFingerprints {
            if (sources.size != 32) {
                throw OrbV3AssetFailure(
                    stage = "FINGERPRINT_REGISTRY",
                    errorCode = "MANIFEST_SLICE_COUNT_MISMATCH",
                    expectedValue = "32",
                    actualValue = sources.size.toString(),
                )
            }
            if (sources.map { it.index } != (0..31).toList()) {
                throw OrbV3AssetFailure(
                    stage = "FINGERPRINT_REGISTRY",
                    errorCode = "MANIFEST_SLICE_INDEX_INVALID",
                    expectedValue = (0..31).joinToString(","),
                    actualValue = sources.map { it.index }.joinToString(","),
                )
            }
            val aggregate = MessageDigest.getInstance("SHA-256")
            val sliceHashes = ArrayList<String>(32)
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            sources.forEach { source ->
                val expectedPath = OrbV3AssetPathResolver.resolveVolumeSlicePath(source.index)
                if (source.path != expectedPath) {
                    throw OrbV3AssetFailure(
                        stage = "FINGERPRINT_REGISTRY",
                        errorCode = "CORE_VOLUME_SLICE_PATH_MISMATCH",
                        assetPath = source.path,
                        sliceIndex = source.index,
                        expectedValue = expectedPath,
                        actualValue = source.path,
                    )
                }
                aggregate.update(source.path.toByteArray(Charsets.UTF_8))
                val sliceDigest = MessageDigest.getInstance("SHA-256")
                try {
                    open(source.path).use { input ->
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            sliceDigest.update(buffer, 0, count)
                            aggregate.update(buffer, 0, count)
                        }
                    }
                } catch (failure: Throwable) {
                    throw OrbV3AssetFailure(
                        stage = "FINGERPRINT_REGISTRY",
                        errorCode = "CORE_VOLUME_SLICE_MISSING",
                        assetPath = source.path,
                        sliceIndex = source.index,
                        expectedValue = "readable asset",
                        actualValue = failure.message,
                        retryable = failure is java.io.IOException,
                        cause = failure,
                    )
                }
                val actual = sliceDigest.digest().toHex()
                if (actual != source.expectedSha256) {
                    throw OrbV3AssetFailure(
                        stage = "FINGERPRINT_REGISTRY",
                        errorCode = "CORE_VOLUME_SLICE_SHA_MISMATCH",
                        assetPath = source.path,
                        sliceIndex = source.index,
                        expectedValue = source.expectedSha256,
                        actualValue = actual,
                    )
                }
                sliceHashes += actual
            }
            return StagedCoreVolumeFingerprints(sliceHashes.toList(), aggregate.digest().toHex())
        }

        /** Reuses the ordered path+bytes aggregate computed during strict one-read asset validation. */
        fun stageCoreVolumeFromValidatedAssets(
            sources: List<CoreVolumeSliceSource>,
            validation: OrbV3AssetValidationReport,
        ): StagedCoreVolumeFingerprints {
            if (sources.size != 32) {
                throw OrbV3AssetFailure(
                    stage = "FINGERPRINT_REGISTRY",
                    errorCode = "MANIFEST_SLICE_COUNT_MISMATCH",
                    expectedValue = "32",
                    actualValue = sources.size.toString(),
                )
            }
            if (sources.map { it.index } != (0..31).toList()) {
                throw OrbV3AssetFailure(
                    stage = "FINGERPRINT_REGISTRY",
                    errorCode = "MANIFEST_SLICE_INDEX_INVALID",
                    expectedValue = (0..31).joinToString(","),
                    actualValue = sources.map { it.index }.joinToString(","),
                )
            }
            val verified = validation.entries.filter { it.sliceIndex != null }
            if (verified.size != 32 || verified.mapNotNull { it.sliceIndex } != (0..31).toList()) {
                throw OrbV3AssetFailure(
                    stage = "FINGERPRINT_REGISTRY",
                    errorCode = "MANIFEST_SLICE_COUNT_MISMATCH",
                    expectedValue = "validated z00..z31",
                    actualValue = verified.map { it.sliceIndex }.joinToString(","),
                )
            }
            sources.zip(verified).forEach { (source, entry) ->
                val expectedPath = OrbV3AssetPathResolver.resolveVolumeSlicePath(source.index)
                if (source.path != expectedPath || entry.assetPath != expectedPath) {
                    throw OrbV3AssetFailure(
                        stage = "FINGERPRINT_REGISTRY",
                        errorCode = "CORE_VOLUME_SLICE_PATH_MISMATCH",
                        assetPath = source.path,
                        sliceIndex = source.index,
                        expectedValue = expectedPath,
                        actualValue = "source=${source.path};validated=${entry.assetPath}",
                    )
                }
                if (entry.sha256 != source.expectedSha256) {
                    throw OrbV3AssetFailure(
                        stage = "FINGERPRINT_REGISTRY",
                        errorCode = "CORE_VOLUME_SLICE_SHA_MISMATCH",
                        assetPath = source.path,
                        sliceIndex = source.index,
                        expectedValue = source.expectedSha256,
                        actualValue = entry.sha256,
                    )
                }
            }
            if (!validation.coreVolumeAggregateSha256.matches(Regex("[0-9a-f]{64}"))) {
                throw OrbV3AssetFailure(
                    stage = "FINGERPRINT_REGISTRY",
                    errorCode = "TRANSITION_ASSET_REGISTRY_INVALID",
                    expectedValue = "64-character lowercase SHA256 aggregate",
                    actualValue = validation.coreVolumeAggregateSha256,
                )
            }
            return StagedCoreVolumeFingerprints(
                sliceSha256 = verified.map { it.sha256 },
                aggregateSha256 = validation.coreVolumeAggregateSha256,
            )
        }

        fun staged(
            drawSourceSha256: Map<String, String>,
            orderedCoreVolumeSliceSha256: List<String>,
            coreVolumeSourceSha256: String? = null,
            textureSha256ByPath: Map<String, String> = emptyMap(),
            sourceContractSha256: String = "",
            resourceVersion: String = "water-world-v2-1",
        ): TransitionAssetFingerprintRegistry {
            val canonical = orderedCoreVolumeSliceSha256.mapIndexed { index, sha ->
                "%02d:%s".format(index, sha)
            }.joinToString("\n")
            val volumeSha = coreVolumeSourceSha256 ?: MessageDigest.getInstance("SHA-256")
                .digest(canonical.toByteArray(Charsets.UTF_8)).toHex()
            require(isSha256(volumeSha))
            require(textureSha256ByPath.values.all(::isSha256))
            require(sourceContractSha256.isEmpty() || isSha256(sourceContractSha256))
            val registryCanonical = "resource:$resourceVersion\n" +
                drawSourceSha256.toSortedMap().entries.joinToString("\n") { (id, sha) -> "mesh:$id:$sha" } +
                "\n" + textureSha256ByPath.toSortedMap().entries.joinToString("\n") { (path, sha) -> "texture:$path:$sha" } +
                "\ncore:$volumeSha\nsource_contract:$sourceContractSha256"
            val registrySha = MessageDigest.getInstance("SHA-256")
                .digest(registryCanonical.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            return TransitionAssetFingerprintRegistry(
                drawSourceSha256 = drawSourceSha256.toMap(),
                coreVolumeSourceSha256 = volumeSha,
                coreVolumeSliceSha256 = orderedCoreVolumeSliceSha256.toList(),
                textureSha256ByPath = textureSha256ByPath.toMap(),
                sourceContractSha256 = sourceContractSha256,
                resourceVersion = resourceVersion,
                registrySha256 = registrySha,
            )
        }

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

        private fun isSha256(value: String): Boolean = value.matches(Regex("[0-9a-f]{64}"))
    }
}

/** Per-initialization memo that avoids rereading one mesh referenced by multiple DrawBindings. */
internal class TransitionAssetStageCache<V>(private val load: (String) -> V) {
    private val values = LinkedHashMap<String, V>()
    var loadCount: Int = 0
        private set

    fun get(path: String): V = values[path] ?: load(path).also {
        values[path] = it
        loadCount++
    }
}
