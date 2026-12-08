package com.example.waterworld.transition

import java.security.MessageDigest
import kotlin.math.abs

/** Validates the actual in-memory particle/source join before any attempt may become runnable. */
internal object TransitionParticleLineageValidator {
    const val LEGACY_CONTRACT_VERSION = "LEGACY_FIXED_TIMING_V1"

    data class Receipt(
        val particleCount: Int,
        val sourceObjectCount: Int,
        val sourceGroupCount: Int,
        val sourceMaskCount: Int,
        val residentSegmentCount: Int,
        val volumeSliceCount: Int,
        val energyStreamCount: Int,
        val validationSha256: String,
        val contractVersion: String = LEGACY_CONTRACT_VERSION,
        val sourceResourceId: String = "legacy_fixed_timing",
        val sourceResourceSha256: String = "",
        val resourceManifestSha256: String = "",
        val attemptId: String? = null,
    )

    fun validate(
        sources: TransitionSourceCaptureBundle,
        data: TransitionParticleBufferData,
        expectedParticleCount: Int = TransitionSourceRegistry.INITIAL_PARTICLE_BUDGET,
        visualResources: OrbGlyphVisualExecutionResources? = null,
        attemptId: String? = null,
    ): Receipt {
        val contractVersion = visualResources?.resourceVersion ?: LEGACY_CONTRACT_VERSION
        val defaultResourceId = visualResources?.let { "object_dissolve_behavior" } ?: "legacy_fixed_timing"
        val defaultResourceSha = visualResources?.productionHashesById?.get(defaultResourceId)
            ?: sha256(LEGACY_CONTRACT_VERSION)

        fun diagnostic(
            failedField: String,
            expectedValue: Any?,
            actualValue: Any?,
            objectId: String? = null,
            resourceId: String = defaultResourceId,
            resourceSha: String = visualResources?.productionHashesById?.get(resourceId) ?: defaultResourceSha,
        ): Map<String, Any?> = mapOf(
            "validatorName" to "TransitionParticleLineageValidator",
            "failedField" to failedField,
            "objectId" to objectId,
            "expectedValue" to expectedValue,
            "actualValue" to actualValue,
            "contractVersion" to contractVersion,
            "sourceResourceId" to resourceId,
            "sourceResourceSha256" to resourceSha,
            "attemptId" to attemptId,
        )

        fun invalid(detail: String): Nothing {
            val parts = detail.split(':', limit = 3)
            val field = parts.firstOrNull().orEmpty()
            val objectId = parts.getOrNull(1)
            throw TransitionParticleLineageValidationException(
                diagnostics = diagnostic(field, "production lineage contract", detail, objectId),
                message = "SOURCE_LINEAGE_VALIDATION_FAILED:$detail",
            )
        }

        fun contractFailure(
            code: String,
            field: String,
            expected: Any?,
            actual: Any?,
            objectId: String? = null,
            resourceId: String = defaultResourceId,
        ): Nothing {
            val resourceSha = visualResources?.productionHashesById?.get(resourceId) ?: defaultResourceSha
            val details = diagnostic(field, expected, actual, objectId, resourceId, resourceSha)
            val objectPart = objectId?.let { ":$it" }.orEmpty()
            throw TransitionParticleLineageValidationException(
                diagnostics = details + ("failureCode" to code),
                message = "SOURCE_LINEAGE_VALIDATION_FAILED:$code$objectPart:$field:expected=$expected:actual=$actual",
            )
        }

        if (sources.drawBindingCount != 56 || sources.sourceMaskCount != 82) invalid("sourceCounts")
        if (sources.groups.size != TransitionSourceRegistry.PARTICLE_GROUP_COUNT) invalid("groupCount")
        if (data.particleCount != expectedParticleCount || data.particleLineage.size != expectedParticleCount) invalid("particleBudget")
        if (data.vertexFloats.size != expectedParticleCount * TransitionParticleBufferData.FLOATS_PER_PARTICLE) invalid("vertexBufferSize")
        if (data.particleCountByGroup.size != TransitionSourceRegistry.PARTICLE_GROUP_COUNT ||
            data.particleCountByGroup.values.sum() != expectedParticleCount ||
            data.particleCountByGroup.values.any { it < TransitionSourceRegistry.MIN_PARTICLES_PER_GROUP }
        ) invalid("groupParticleBudget")

        val groups = sources.groups.associateBy { it.spec.particleGroupId }
        if (groups.size != TransitionSourceRegistry.PARTICLE_GROUP_COUNT) invalid("duplicateGroupId")
        val sourceObjects = sources.groups.flatMap { it.objectSources }
        val sourceMasks = sourceObjects.flatMap { source ->
            source.sourceMaskIds.map { maskId -> maskId to source }
        }.toMap()
        if (sourceMasks.size != sourceObjects.sumOf { it.sourceMaskIds.size }) invalid("duplicateSourceMaskId")

        val sourceObjectsById = sourceObjects.filter { it.sourceCategory != TransitionSourceCategory.CORE_VOLUME }
            .associateBy { it.sourceObjectId }
        if (sourceObjectsById.size != sourceObjects.count { it.sourceCategory != TransitionSourceCategory.CORE_VOLUME }) {
            invalid("duplicateSourceObjectId")
        }
        val streamsByGroup = data.streams.associateBy { it.sourceGroupId }
        if (streamsByGroup.size != data.streams.size) invalid("duplicateEnergyStreamGroup")

        if (visualResources != null) {
            if (visualResources.resourceVersion != OrbGlyphVisualExecutionResources.EXPECTED_VERSION) {
                contractFailure(
                    "PRODUCTION_RESOURCE_VERSION_MISMATCH", "resourceVersion",
                    OrbGlyphVisualExecutionResources.EXPECTED_VERSION, visualResources.resourceVersion,
                )
            }
            validateProductionCaptureContract(
                sources = sources,
                groups = groups,
                sourceObjects = sourceObjects,
                sourceObjectsById = sourceObjectsById,
                sourceMasks = sourceMasks,
                resources = visualResources,
                contractFailure = ::contractFailure,
            )
        }

        val dissolves = data.objectDissolves
        val dissolveByObject = dissolves.associateBy { it.sourceObjectId }
        if (dissolves.size != 46 || dissolveByObject.size != 46) invalid("dissolveObjectCount")
        if (dissolves.count { it.sourceSegmentId != null } != 13) invalid("residentSegmentCount")

        val dissolveIds = dissolveByObject.keys
        if (visualResources != null && dissolveIds != visualResources.objectBehaviorById.keys) {
            contractFailure(
                "DISSOLVE_TRACK_OBJECT_SET_MISMATCH", "objectIds",
                visualResources.objectBehaviorById.keys.sorted(), dissolveIds.sorted(),
            )
        }
        if (visualResources != null && dissolves.map { it.objectIndex }.toSet() != (0 until 46).toSet()) {
            contractFailure(
                "DISSOLVE_TRACK_OBJECT_INDEX_MISMATCH", "objectIndex",
                (0 until 46).toList(), dissolves.map { it.objectIndex },
            )
        }

        dissolves.forEach { dissolve ->
            val source = sourceObjectsById[dissolve.sourceObjectId]
                ?: invalid("unknownDissolveObject:${dissolve.sourceObjectId}")
            if (visualResources == null) {
                if (dissolve.sourceGroupId != source.sourceGroupId || dissolve.sourceMaskId !in source.sourceMaskIds) {
                    invalid("dissolveSourceMismatch:${dissolve.sourceObjectId}")
                }
                if (dissolve.sourceSegmentId != source.sourceSegmentId) invalid("dissolveSegmentMismatch:${dissolve.sourceObjectId}")
                if (dissolve.sourceMaskId != source.sourceMaskIds.firstOrNull() ||
                    dissolve.renderOrder != source.renderOrder ||
                    !dissolve.releaseStartMs.isFinite() || dissolve.releaseStartMs !in 320f..720f ||
                    dissolve.dissolveDurationMs != 420f
                ) invalid("dissolveTrack:${dissolve.sourceObjectId}")
            } else {
                validateProductionDissolve(
                    dissolve = dissolve,
                    source = source,
                    stream = streamsByGroup[source.sourceGroupId],
                    resources = visualResources,
                    contractFailure = ::contractFailure,
                )
            }
        }

        val sliceSources = sourceObjects.filter { it.sourceCategory == TransitionSourceCategory.CORE_VOLUME }
            .associateBy { it.sliceIndex }
        if (sliceSources.size != 32 || sliceSources.keys != (0..31).toSet()) invalid("sourceVolumeSlices")
        if (data.streams.size != TransitionSourceRegistry.PARTICLE_GROUP_COUNT ||
            data.streams.map { it.streamId }.distinct().size != TransitionSourceRegistry.PARTICLE_GROUP_COUNT ||
            data.streams.map { it.sourceGroupId }.distinct().size != TransitionSourceRegistry.PARTICLE_GROUP_COUNT ||
            data.streams.map { it.sourceGroupId }.toSet() != groups.keys
        ) invalid("energyStreamCount")
        data.streams.forEach { stream ->
            val group = groups[stream.sourceGroupId] ?: invalid("streamGroup:${stream.streamId}")
            if (stream.sourceObjectId != group.spec.sourceObjectId ||
                stream.sourceSegmentIds != group.segmentIds || stream.deterministicSeed != group.spec.deterministicSeed ||
                (stream.targetGlyphRange.size != 4 || !stream.targetGlyphRange.all(Float::isFinite)) ||
                !stream.sourcePositionX.isFinite() || !stream.sourcePositionY.isFinite() ||
                !stream.controlPointAX.isFinite() || !stream.controlPointAY.isFinite() ||
                !stream.controlPointBX.isFinite() || !stream.controlPointBY.isFinite() ||
                !stream.flowWidth.isFinite() || stream.flowWidth <= 0f || !stream.flowOpacity.isFinite()
            ) invalid("streamLineage:${stream.streamId}")
            if (visualResources == null) {
                if (!stream.releaseStartMs.isFinite() || stream.releaseStartMs !in 320f..720f ||
                    !stream.travelDurationMs.isFinite() || stream.travelDurationMs !in 500f..1100f
                ) invalid("streamTiming:${stream.streamId}")
            } else {
                validateProductionStream(stream, group, visualResources, ::contractFailure)
            }
        }

        val particleByGroup = HashMap<String, Int>()
        val particleByObject = HashMap<String, Int>()
        val canonical = StringBuilder(expectedParticleCount * 32)
        data.particleLineage.forEachIndexed { index, particle ->
            val source = sourceMasks[particle.sourceMaskId] ?: invalid("mask:${particle.sourceMaskId}")
            if (particle.sourceObjectId != source.sourceObjectId || particle.sourceGroupId != source.sourceGroupId ||
                particle.sourceSegmentId != source.sourceSegmentId ||
                particle.sourceSampleCount != source.sampleCount ||
                particle.deterministicSeed != source.deterministicSeed ||
                particle.sourceSampleIndex !in 0 until particle.sourceSampleCount
            ) invalid("sampleJoin:$index")
            val sliceIndex = source.sliceIndex
            if (particle.sourceSliceIndex != sliceIndex) invalid("sliceJoin:$index")
            val sourceOffset = particle.sourceSampleIndex * TransitionSourceGroup.POINT_FLOATS
            if (sourceOffset + 3 >= source.sourcePoints.size ||
                particle.sourceX != source.sourcePoints[sourceOffset] ||
                particle.sourceY != source.sourcePoints[sourceOffset + 1] ||
                particle.sourceZ != source.sourcePoints[sourceOffset + 2]
            ) invalid("sampleCoordinateJoin:$index")
            if (sliceIndex != null && kotlin.math.abs(particle.sourceZ - (sliceIndex + 0.5f) / 32f) > 0.000001f) {
                invalid("sliceDepthMismatch:$index")
            }
            if (particle.sourceObjectId != TransitionSourceCaptureCoordinator.CORE_VOLUME_OBJECT_ID &&
                particle.sourceObjectId !in dissolveByObject
            ) invalid("dissolveJoin:$index")
            if (!particle.sourceX.isFinite() || !particle.sourceY.isFinite() || !particle.sourceZ.isFinite() ||
                !particle.targetGlyphX.isFinite() || !particle.targetGlyphY.isFinite() ||
                !particle.releaseTimeMs.isFinite() || particle.releaseTimeMs < 0f ||
                particle.authoredPathId?.isBlank() == true || particle.targetStrokeId?.isBlank() == true ||
                particle.sourceX !in 0f..TransitionSourceRegistry.CANVAS_SIZE.toFloat() ||
                particle.sourceY !in 0f..TransitionSourceRegistry.CANVAS_SIZE.toFloat() ||
                particle.sourceZ !in 0f..1f ||
                particle.targetGlyphX !in data.targetRect.left..data.targetRect.right ||
                particle.targetGlyphY !in data.targetRect.top..data.targetRect.bottom
            ) invalid("nonFiniteOrOutOfBounds:$index")
            if (visualResources != null) {
                validateProductionParticle(particle, source, data, visualResources, streamsByGroup, ::contractFailure)
            }
            particleByGroup[particle.sourceGroupId] = (particleByGroup[particle.sourceGroupId] ?: 0) + 1
            if (particle.sourceObjectId != TransitionSourceCaptureCoordinator.CORE_VOLUME_OBJECT_ID) {
                particleByObject[particle.sourceObjectId] = (particleByObject[particle.sourceObjectId] ?: 0) + 1
            }
            canonical.append(index).append('|').append(particle.sourceObjectId).append('|')
                .append(particle.sourceGroupId).append('|').append(particle.sourceMaskId).append('|')
                .append(particle.sourceSampleIndex).append('|').append(particle.sourceSliceIndex ?: -1).append('|')
                .append(particle.releaseTimeMs).append('|').append(particle.authoredPathId ?: "").append('|')
                .append(particle.targetStrokeId ?: "").append('\n')
        }
        if (particleByGroup != data.particleCountByGroup) invalid("reportedGroupCounts")
        if (particleByGroup.keys != groups.keys) invalid("missingParticleGroups")
        if (dissolveByObject.keys.any { (particleByObject[it] ?: 0) <= 0 }) invalid("emptyDissolveObject")
        if (data.particleLineage.mapNotNull { it.sourceSliceIndex }.toSet() != (0..31).toSet()) invalid("particleVolumeSlices")

        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return Receipt(
            particleCount = data.particleLineage.size,
            sourceObjectCount = dissolveByObject.size,
            sourceGroupCount = particleByGroup.size,
            sourceMaskCount = data.particleLineage.map { it.sourceMaskId }.distinct().size,
            residentSegmentCount = dissolves.count { it.sourceSegmentId != null },
            volumeSliceCount = data.particleLineage.mapNotNull { it.sourceSliceIndex }.distinct().size,
            energyStreamCount = data.streams.size,
            validationSha256 = digest,
            contractVersion = contractVersion,
            sourceResourceId = if (visualResources == null) "legacy_fixed_timing" else "object_dissolve_behavior",
            sourceResourceSha256 = visualResources?.productionHashesById?.get("object_dissolve_behavior")
                ?: sha256(LEGACY_CONTRACT_VERSION),
            resourceManifestSha256 = visualResources?.manifestSha256.orEmpty(),
            attemptId = attemptId,
        )
    }

    /** Reuses the production source/atlas contract for prewarm admission without scanning pixels. */
    internal fun validatePrewarmCaptureSources(
        sources: TransitionSourceCaptureBundle,
        visualResources: OrbGlyphVisualExecutionResources,
        attemptId: String,
    ) {
        val defaultResourceId = "object_dissolve_behavior"
        val defaultResourceSha = visualResources.productionHashesById[defaultResourceId]
            ?: sha256(visualResources.resourceVersion)

        fun contractFailure(
            code: String,
            field: String,
            expected: Any?,
            actual: Any?,
            objectId: String? = null,
            resourceId: String = defaultResourceId,
        ): Nothing {
            val resourceSha = visualResources.productionHashesById[resourceId] ?: defaultResourceSha
            val details = mapOf(
                "validatorName" to "TransitionParticleLineageValidator",
                "failedField" to field,
                "objectId" to objectId,
                "expectedValue" to expected,
                "actualValue" to actual,
                "contractVersion" to visualResources.resourceVersion,
                "sourceResourceId" to resourceId,
                "sourceResourceSha256" to resourceSha,
                "attemptId" to attemptId,
                "failureCode" to code,
            )
            val objectPart = objectId?.let { ":$it" }.orEmpty()
            throw TransitionParticleLineageValidationException(
                diagnostics = details,
                message = "SOURCE_LINEAGE_VALIDATION_FAILED:$code$objectPart:$field:expected=$expected:actual=$actual",
            )
        }

        if (visualResources.resourceVersion != OrbGlyphVisualExecutionResources.EXPECTED_VERSION) {
            contractFailure(
                "PRODUCTION_RESOURCE_VERSION_MISMATCH", "resourceVersion",
                OrbGlyphVisualExecutionResources.EXPECTED_VERSION, visualResources.resourceVersion,
            )
        }
        if (sources.drawBindingCount != 56 || sources.sourceMaskCount != 82) {
            contractFailure(
                "SOURCE_CAPTURE_COUNT_MISMATCH", "drawBindingOrMaskCount", "56 bindings/82 masks",
                "${sources.drawBindingCount} bindings/${sources.sourceMaskCount} masks",
            )
        }
        if (sources.groups.size != TransitionSourceRegistry.PARTICLE_GROUP_COUNT) {
            contractFailure(
                "SOURCE_GROUP_CONTRACT_MISMATCH", "groupCount",
                TransitionSourceRegistry.PARTICLE_GROUP_COUNT, sources.groups.size, null, "source_path_bindings",
            )
        }

        val groups = sources.groups.associateBy { it.spec.particleGroupId }
        if (groups.size != sources.groups.size) {
            contractFailure(
                "SOURCE_GROUP_CONTRACT_MISMATCH", "duplicateGroupId", "unique particle group IDs",
                sources.groups.map { it.spec.particleGroupId }, null, "source_path_bindings",
            )
        }
        val sourceObjects = sources.groups.flatMap { it.objectSources }
        val sourceMasks = sourceObjects.flatMap { source -> source.sourceMaskIds.map { it to source } }.toMap()
        if (sourceMasks.size != sourceObjects.sumOf { it.sourceMaskIds.size }) {
            contractFailure(
                "SOURCE_MASK_CONTRACT_MISMATCH", "duplicateSourceMaskId", "unique source mask IDs",
                sourceObjects.flatMap { it.sourceMaskIds }, null, "source_path_bindings",
            )
        }
        val sourceObjectsById = sourceObjects.filter { it.sourceCategory != TransitionSourceCategory.CORE_VOLUME }
            .associateBy { it.sourceObjectId }
        if (sourceObjectsById.size != sourceObjects.count { it.sourceCategory != TransitionSourceCategory.CORE_VOLUME }) {
            contractFailure(
                "DISSOLVE_TRACK_OBJECT_SET_MISMATCH", "duplicateSourceObjectId", "unique dissolve object IDs",
                sourceObjects.filter { it.sourceCategory != TransitionSourceCategory.CORE_VOLUME }.map { it.sourceObjectId },
                null, "object_dissolve_behavior",
            )
        }

        validateProductionCaptureContract(
            sources = sources,
            groups = groups,
            sourceObjects = sourceObjects,
            sourceObjectsById = sourceObjectsById,
            sourceMasks = sourceMasks,
            resources = visualResources,
            contractFailure = ::contractFailure,
        )
    }

    private fun validateProductionCaptureContract(
        sources: TransitionSourceCaptureBundle,
        groups: Map<String, TransitionSourceGroup>,
        sourceObjects: List<TransitionSourceObject>,
        sourceObjectsById: Map<String, TransitionSourceObject>,
        sourceMasks: Map<String, TransitionSourceObject>,
        resources: OrbGlyphVisualExecutionResources,
        contractFailure: (String, String, Any?, Any?, String?, String) -> Nothing,
    ) {
        val expectedGroupIds = resources.bindingsByGroupId.keys
        if (groups.keys != expectedGroupIds) {
            contractFailure("SOURCE_GROUP_CONTRACT_MISMATCH", "groupIds", expectedGroupIds.sorted(), groups.keys.sorted(), null, "source_path_bindings")
        }
        for ((groupId, binding) in resources.bindingsByGroupId) {
            val group = groups.getValue(groupId)
            if (binding.sourceGroupId != groupId ||
                group.spec.sourceObjectIds.toSet() != binding.sourceObjectIds.toSet() ||
                group.spec.sourceObjectIds.size != binding.sourceObjectIds.size ||
                group.objectSources.filter { it.sourceCategory != TransitionSourceCategory.CORE_VOLUME }
                    .map { it.sourceObjectId }.toSet() != binding.sourceObjectIds.toSet()
            ) {
                contractFailure(
                    "SOURCE_GROUP_CONTRACT_MISMATCH", "sourceObjectIds", binding.sourceObjectIds.sorted(),
                    group.objectSources.filter { it.sourceCategory != TransitionSourceCategory.CORE_VOLUME }.map { it.sourceObjectId }.sorted(),
                    group.spec.sourceObjectId, "source_path_bindings",
                )
            }
            if (group.objectSources.any { it.sourceGroupId != groupId }) {
                contractFailure("SOURCE_GROUP_CONTRACT_MISMATCH", "sourceGroupId", groupId,
                    group.objectSources.map { it.sourceGroupId }.distinct(), group.spec.sourceObjectId, "source_path_bindings")
            }
        }
        if (sourceObjectsById.keys != resources.objectBehaviorById.keys) {
            contractFailure(
                "DISSOLVE_TRACK_OBJECT_SET_MISMATCH", "capturedObjectIds",
                resources.objectBehaviorById.keys.sorted(), sourceObjectsById.keys.sorted(), null, "object_dissolve_behavior",
            )
        }
        if (sources.dissolveObjectIds.size != 46 || sources.dissolveObjectIds.distinct().size != 46 ||
            sources.dissolveObjectIds.toSet() != resources.objectBehaviorById.keys
        ) {
            contractFailure(
                "DISSOLVE_TRACK_OBJECT_SET_MISMATCH", "captureDissolveObjectIds",
                resources.objectBehaviorById.keys.sorted(), sources.dissolveObjectIds.sorted(), null, "object_dissolve_behavior",
            )
        }
        if (sourceObjects.count { it.sourceCategory == TransitionSourceCategory.CORE_VOLUME } != 32) {
            contractFailure("VOLUME_SLICE_CONTRACT_MISMATCH", "sliceCount", 32,
                sourceObjects.count { it.sourceCategory == TransitionSourceCategory.CORE_VOLUME }, null, "source_path_bindings")
        }
        val volumeSources = sourceObjects.filter { it.sourceCategory == TransitionSourceCategory.CORE_VOLUME }
        if (volumeSources.mapNotNull { it.sliceIndex }.toSet() != (0..31).toSet() ||
            volumeSources.any { source ->
                source.sourceObjectId != TransitionSourceCaptureCoordinator.CORE_VOLUME_OBJECT_ID ||
                    source.maskType != "CORE_VOLUME_DENSITY_SLICE" ||
                    source.coordinateSpace != TransitionSourceRegistry.MAPPED_VOLUME_COORDINATE_SPACE ||
                    source.sourceMaskIds != listOf("core-volume-z${source.sliceIndex?.toString()?.padStart(2, '0')}") ||
                    source.sourcePoints.isEmpty() || source.sourcePoints.size % TransitionSourceGroup.POINT_FLOATS != 0
            }
        ) {
            contractFailure("VOLUME_SLICE_CONTRACT_MISMATCH", "sliceIdentityCoordinateOrMask", "32 mapped scene-space slices", "invalid volume slice set", null, "source_path_bindings")
        }

        val captureRecords = sources.masks.associateBy { it.optString("captureId") }
        val expectedMaskIds = sourceMasks.keys
        if (sources.masks.size != 82 || captureRecords.size != 82 ||
            captureRecords.keys != expectedMaskIds
        ) {
            contractFailure("SOURCE_MASK_CONTRACT_MISMATCH", "captureIds", expectedMaskIds.sorted(), captureRecords.keys.sorted(), null, "source_path_bindings")
        }
        sourceObjects.forEach { source ->
            val behavior = sourceObjectsById[source.sourceObjectId]
                ?.let { resources.objectBehaviorById[it.sourceObjectId] }
            if (source.sourceCategory != TransitionSourceCategory.CORE_VOLUME && behavior != null &&
                (source.sourceGroupId != behavior.sourceGroupId || source.maskType != behavior.maskType ||
                    source.sourceSegmentId != source.sourceObjectId.takeIf { source.sourceCategory == TransitionSourceCategory.RESIDENT })
            ) {
                contractFailure(
                    "SOURCE_MASK_CONTRACT_MISMATCH", "objectGroupMaskOrSegment",
                    mapOf("sourceGroupId" to behavior.sourceGroupId, "maskType" to behavior.maskType,
                        "sourceSegmentId" to source.sourceObjectId.takeIf { source.sourceCategory == TransitionSourceCategory.RESIDENT }),
                    mapOf("sourceGroupId" to source.sourceGroupId, "maskType" to source.maskType, "sourceSegmentId" to source.sourceSegmentId),
                    source.sourceObjectId, "object_dissolve_behavior",
                )
            }
            if (source.sourceMaskIds.isEmpty() || source.sourceMaskIds.distinct().size != source.sourceMaskIds.size) {
                contractFailure("SOURCE_MASK_CONTRACT_MISMATCH", "sourceMaskIds", "unique, non-empty IDs", source.sourceMaskIds,
                    source.sourceObjectId, if (behavior == null) "source_path_bindings" else "object_dissolve_behavior")
            }
            source.sourceMaskIds.forEachIndexed { index, maskId ->
                val row = captureRecords[maskId]
                val expectedType = if (maskId.endsWith("-alpha")) "SOURCE_ALPHA_MASK" else source.maskType
                if (row == null || row.optString("sourceObjectId") != source.sourceObjectId ||
                    row.optString("maskType") != expectedType || row.optString("status") != "COMPLETE" ||
                    (source.sliceIndex != null && row.optInt("sliceIndex", -1) != source.sliceIndex)
                ) {
                    contractFailure(
                        "SOURCE_MASK_CONTRACT_MISMATCH", "captureIdentityTypeStatusOrSlice",
                        mapOf("captureId" to maskId, "sourceObjectId" to source.sourceObjectId,
                            "maskType" to expectedType, "status" to "COMPLETE", "sliceIndex" to source.sliceIndex),
                        row?.let { mapOf("captureId" to it.optString("captureId"),
                            "sourceObjectId" to it.optString("sourceObjectId"), "maskType" to it.optString("maskType"),
                            "status" to it.optString("status"), "sliceIndex" to it.optInt("sliceIndex", -1)) },
                        source.sourceObjectId, if (behavior == null) "source_path_bindings" else "object_dissolve_behavior",
                    )
                }
                if (index == 0 && source.sourceCategory != TransitionSourceCategory.CORE_VOLUME &&
                    expectedType != source.maskType
                ) {
                    contractFailure("SOURCE_MASK_CONTRACT_MISMATCH", "primaryMaskType", source.maskType,
                        expectedType, source.sourceObjectId, "object_dissolve_behavior")
                }
            }
        }

        if (sources.coreVolumeSliceCount != 32 || sources.coreVolumeSlices.size != 32) {
            contractFailure("VOLUME_SLICE_CONTRACT_MISMATCH", "captureSliceCount", 32, sources.coreVolumeSlices.size, null, "source_path_bindings")
        }
        if (sources.residentUnions.size != 5 || sources.residentUnions.sumOf { it.segmentIds.size } != 13 ||
            sources.residentUnions.flatMap { it.segmentIds }.toSet() !=
            sourceObjects.filter { it.sourceCategory == TransitionSourceCategory.RESIDENT }.map { it.sourceSegmentId }.toSet()
        ) {
            contractFailure("RESIDENT_SEGMENT_CONTRACT_MISMATCH", "residentUnions", "5 unions/13 unique segments",
                "${sources.residentUnions.size} unions/${sources.residentUnions.sumOf { it.segmentIds.size }} segments", null, "source_path_bindings")
        }

        val expectedObjectIds = resources.objectBehaviorById.keys
        val atlas = sources.objectMaskAtlas
        if (atlas.layers.size != 46 || atlas.layersByObjectId.keys != expectedObjectIds ||
            atlas.roundTripDifferencePixelCount != 0L
        ) {
            contractFailure("OBJECT_MASK_ATLAS_CONTRACT_MISMATCH", "atlasObjectIdsOrRoundTrip",
                mapOf("objectIds" to expectedObjectIds.sorted(), "roundTripDifferencePixelCount" to 0),
                mapOf("objectIds" to atlas.layersByObjectId.keys.sorted(), "roundTripDifferencePixelCount" to atlas.roundTripDifferencePixelCount),
                null, "object_dissolve_behavior")
        }
        sourceObjectsById.forEach { (objectId, source) ->
            val layer = atlas.layersByObjectId[objectId]
            if (layer == null || layer.sourceCategory != source.sourceCategory ||
                layer.sourceGroupId != source.sourceGroupId || layer.sourceSegmentId != source.sourceSegmentId ||
                layer.maskId != source.sourceMaskIds.firstOrNull() || layer.maskType != source.maskType ||
                layer.renderOrder != source.renderOrder || layer.deterministicSeed != source.deterministicSeed ||
                layer.depthTest != source.depthTest || layer.depthWrite != source.depthWrite ||
                layer.blendMode != source.blendMode || layer.sampleCount != source.sampleCount ||
                layer.maskSha256 != layer.decodedMaskSha256 || layer.roundTripDifferencePixelCount != 0L
            ) {
                contractFailure(
                    "OBJECT_MASK_ATLAS_CONTRACT_MISMATCH", "layerIdentityMaskOrDrawState",
                    mapOf("sourceObjectId" to source.sourceObjectId, "sourceGroupId" to source.sourceGroupId,
                        "sourceSegmentId" to source.sourceSegmentId, "maskId" to source.sourceMaskIds.firstOrNull(),
                        "maskType" to source.maskType, "renderOrder" to source.renderOrder,
                        "deterministicSeed" to source.deterministicSeed, "depthTest" to source.depthTest,
                        "depthWrite" to source.depthWrite, "blendMode" to source.blendMode),
                    layer?.let { mapOf("sourceObjectId" to it.sourceObjectId, "sourceGroupId" to it.sourceGroupId,
                        "sourceSegmentId" to it.sourceSegmentId, "maskId" to it.maskId, "maskType" to it.maskType,
                        "renderOrder" to it.renderOrder, "deterministicSeed" to it.deterministicSeed,
                        "depthTest" to it.depthTest, "depthWrite" to it.depthWrite, "blendMode" to it.blendMode,
                        "maskSha256" to it.maskSha256, "decodedMaskSha256" to it.decodedMaskSha256) },
                    objectId, "object_dissolve_behavior",
                )
            }
        }
    }

    private fun validateProductionDissolve(
        dissolve: TransitionObjectDissolve,
        source: TransitionSourceObject,
        stream: TransitionEnergyStream?,
        resources: OrbGlyphVisualExecutionResources,
        contractFailure: (String, String, Any?, Any?, String?, String) -> Nothing,
    ) {
        val behavior = resources.objectBehaviorById[dissolve.sourceObjectId]
            ?: contractFailure("DISSOLVE_TRACK_OBJECT_ID_MISMATCH", "objectId", resources.objectBehaviorById.keys.sorted(),
                dissolve.sourceObjectId, dissolve.sourceObjectId, "object_dissolve_behavior")
        val binding = resources.bindingsByGroupId[behavior.sourceGroupId]
            ?: contractFailure("DISSOLVE_TRACK_SOURCE_GROUP_MISMATCH", "sourceGroupId", behavior.sourceGroupId,
                "missing resource binding", dissolve.sourceObjectId, "source_path_bindings")
        if (dissolve.sourceGroupId != source.sourceGroupId || dissolve.sourceGroupId != behavior.sourceGroupId ||
            binding.sourceGroupId != dissolve.sourceGroupId || dissolve.sourceMaskId != source.sourceMaskIds.firstOrNull() ||
            dissolve.sourceMaskId !in source.sourceMaskIds || dissolve.sourceSegmentId != source.sourceSegmentId ||
            source.maskType != behavior.maskType || dissolve.renderOrder != source.renderOrder ||
            dissolve.depthTest != source.depthTest || dissolve.depthWrite != source.depthWrite || dissolve.blendMode != source.blendMode
        ) {
            contractFailure(
                "DISSOLVE_TRACK_IDENTITY_MISMATCH", "sourceGroupMaskSegmentRenderOrderOrBlend",
                mapOf("sourceGroupId" to behavior.sourceGroupId, "sourceMaskId" to source.sourceMaskIds.firstOrNull(),
                    "sourceSegmentId" to source.sourceSegmentId, "maskType" to behavior.maskType,
                    "renderOrder" to source.renderOrder, "depthTest" to source.depthTest,
                    "depthWrite" to source.depthWrite, "blendMode" to source.blendMode),
                mapOf("sourceGroupId" to dissolve.sourceGroupId, "sourceMaskId" to dissolve.sourceMaskId,
                    "sourceSegmentId" to dissolve.sourceSegmentId, "maskType" to source.maskType,
                    "renderOrder" to dissolve.renderOrder, "depthTest" to dissolve.depthTest,
                    "depthWrite" to dissolve.depthWrite, "blendMode" to dissolve.blendMode),
                dissolve.sourceObjectId, "object_dissolve_behavior",
            )
        }
        val times = resources.keyframeMs
        val timelineStart = times.firstOrNull()?.toFloat() ?: 0f
        val timelineEnd = times.lastOrNull()?.toFloat() ?: 3200f
        val expectedDuration = behavior.releaseEndMs - behavior.releaseStartMs
        val actualEnd = dissolve.releaseStartMs + dissolve.dissolveDurationMs
        if (!behavior.releaseStartMs.isFinite() || !behavior.releaseEndMs.isFinite() ||
            behavior.releaseStartMs < timelineStart || behavior.releaseEndMs <= behavior.releaseStartMs ||
            behavior.releaseEndMs > timelineEnd || !dissolve.releaseStartMs.isFinite() ||
            !dissolve.dissolveDurationMs.isFinite() || dissolve.releaseStartMs < timelineStart ||
            dissolve.dissolveDurationMs <= 0f || !actualEnd.isFinite() || actualEnd > timelineEnd ||
            dissolve.releaseStartMs != behavior.releaseStartMs || dissolve.dissolveDurationMs != expectedDuration ||
            abs(actualEnd - behavior.releaseEndMs) > 0.001f ||
            !dissolve.residualVisibility.isFinite() || dissolve.residualVisibility != behavior.residualVisibility
        ) {
            contractFailure(
                "DISSOLVE_TRACK_CONTRACT_MISMATCH", "releaseStartMsOrDuration",
                mapOf("releaseStartMs" to behavior.releaseStartMs, "releaseEndMs" to behavior.releaseEndMs,
                    "durationMs" to expectedDuration, "residualVisibility" to behavior.residualVisibility,
                    "timeline" to listOf(timelineStart, timelineEnd)),
                mapOf("releaseStartMs" to dissolve.releaseStartMs, "durationMs" to dissolve.dissolveDurationMs,
                    "computedEndMs" to actualEnd, "residualVisibility" to dissolve.residualVisibility),
                dissolve.sourceObjectId, "object_dissolve_behavior",
            )
        }
        val direction = stream?.let { TransitionSourceRegistry.resolveFrontDirection(behavior.dissolveFrontDirection, it.authoredCenterlinePx) }
            ?: contractFailure("DISSOLVE_TRACK_CONTRACT_MISMATCH", "directionField", behavior.dissolveFrontDirection,
                "missing source stream", dissolve.sourceObjectId, "object_dissolve_behavior")
        if (!dissolve.frontDirectionX.isFinite() || !dissolve.frontDirectionY.isFinite() ||
            abs(dissolve.frontDirectionX - direction[0]) > 0.00001f || abs(dissolve.frontDirectionY - direction[1]) > 0.00001f
        ) {
            contractFailure("DISSOLVE_TRACK_CONTRACT_MISMATCH", "directionField", direction.toList(),
                listOf(dissolve.frontDirectionX, dissolve.frontDirectionY), dissolve.sourceObjectId, "object_dissolve_behavior")
        }
        if (dissolve.objectIndex !in 0 until resources.objectBehaviorById.size) {
            contractFailure("DISSOLVE_TRACK_CONTRACT_MISMATCH", "objectIndex", "0..45", dissolve.objectIndex,
                dissolve.sourceObjectId, "object_dissolve_behavior")
        }
        // P0-1: both authored curves must be attached to the runtime track, and the track must point at
        // the correct row of the GPU curve LUT, otherwise the dissolve falls back to a linear wipe.
        val expectedRow = resources.objectCurveRow(behavior.objectId)
        val retentionProblems = behavior.shapeRetentionCurve.validate()
        val releaseProblems = behavior.particleReleaseCurve.validate()
        if (retentionProblems.isNotEmpty() || releaseProblems.isNotEmpty()) {
            contractFailure(
                "DISSOLVE_CURVE_INVALID", "shapeRetentionCurveOrParticleReleaseCurve",
                emptyList<String>(),
                mapOf("shapeRetention" to retentionProblems, "particleRelease" to releaseProblems),
                dissolve.sourceObjectId, "object_dissolve_behavior",
            )
        }
        if (dissolve.shapeRetentionCurve !== behavior.shapeRetentionCurve ||
            dissolve.particleReleaseCurve !== behavior.particleReleaseCurve ||
            dissolve.curveRow != expectedRow
        ) {
            contractFailure(
                "DISSOLVE_CURVE_LUT_BINDING_MISMATCH", "curveRow",
                mapOf("curveRow" to expectedRow, "objectId" to behavior.objectId),
                mapOf(
                    "curveRow" to dissolve.curveRow,
                    "hasShapeRetentionCurve" to (dissolve.shapeRetentionCurve != null),
                    "hasParticleReleaseCurve" to (dissolve.particleReleaseCurve != null),
                ),
                dissolve.sourceObjectId, "object_dissolve_behavior",
            )
        }
    }

    private fun validateProductionStream(
        stream: TransitionEnergyStream,
        group: TransitionSourceGroup,
        resources: OrbGlyphVisualExecutionResources,
        contractFailure: (String, String, Any?, Any?, String?, String) -> Nothing,
    ) {
        val binding = resources.bindingsByGroupId[stream.sourceGroupId]
            ?: contractFailure("ENERGY_STREAM_CONTRACT_MISMATCH", "sourceGroupId", resources.bindingsByGroupId.keys.sorted(),
                stream.sourceGroupId, null, "source_path_bindings")
        val path = resources.pathsById[binding.pathId]
            ?: contractFailure("ENERGY_STREAM_CONTRACT_MISMATCH", "authoredPathId", binding.pathId,
                "missing authored path", null, "authored_energy_paths")
        val timelineEnd = resources.keyframeMs.lastOrNull()?.toFloat() ?: 3200f
        val expectedTravel = (binding.travelStartMs + binding.travelEndMs) * 0.5f
        val expectedScale = TransitionSourceRegistry.CANVAS_SIZE.toFloat() /
            OrbGlyphVisualExecutionResources.CANVAS_SIZE
        val expectedPath = buildExpectedDynamicPath(path, stream.targetGlyphRange, stream.sourcePositionX, stream.sourcePositionY, expectedScale)
        val expectedWidths = path.widthProfilePx.map { it * expectedScale }.toFloatArray()
        val expectedStart = binding.releaseStartMs
        val expectedEnd = path.releaseEndMs
        val expectedFrontStart = path.releaseStartMs
        val expectedGroupSources = resources.bindingsByGroupId[group.spec.particleGroupId]?.sourceObjectIds.orEmpty().toSet()
        if (binding.sourceGroupId != group.spec.particleGroupId ||
            group.spec.sourceObjectIds.toSet() != expectedGroupSources ||
            stream.sourceObjectId != group.spec.sourceObjectId || stream.sourceSegmentIds != group.segmentIds ||
            stream.sourceBounds != group.bounds || !stream.sourceColor.contentEquals(group.sourceColor.copyOf(3)) ||
            stream.deterministicSeed != group.spec.deterministicSeed || stream.authoredPathId != binding.pathId ||
            !binding.releaseStartMs.isFinite() || !binding.releaseEndMs.isFinite() ||
            binding.releaseStartMs < 0f || binding.releaseEndMs < binding.releaseStartMs || binding.releaseEndMs > timelineEnd ||
            !binding.travelStartMs.isFinite() || !binding.travelEndMs.isFinite() ||
            binding.travelStartMs <= 0f || binding.travelEndMs < binding.travelStartMs || binding.travelEndMs > timelineEnd ||
            !path.releaseStartMs.isFinite() || !path.releaseEndMs.isFinite() ||
            path.releaseStartMs < 0f || path.releaseEndMs <= path.releaseStartMs || path.releaseEndMs > timelineEnd ||
            stream.releaseStartMs != expectedStart || stream.travelDurationMs != expectedTravel ||
            !stream.releaseStartMs.isFinite() || !stream.travelDurationMs.isFinite() ||
            stream.releaseStartMs < 0f || stream.travelDurationMs <= 0f ||
            stream.releaseStartMs + stream.travelDurationMs > timelineEnd ||
            stream.frontStartMs != expectedFrontStart || stream.frontEndMs != expectedEnd ||
            !stream.frontStartMs.isFinite() || !stream.frontEndMs.isFinite() || stream.frontEndMs <= stream.frontStartMs ||
            stream.authoredCenterlinePx.size != expectedPath.size || !stream.authoredCenterlinePx.all(Float::isFinite) ||
            !stream.authoredCenterlinePx.contentEquals(expectedPath) ||
            !stream.authoredWidthProfilePx.contentEquals(expectedWidths) ||
            !stream.authoredOpacityProfile.contentEquals(path.opacityProfile) ||
            !stream.authoredColorProfile.contentEquals(path.colorProfile) ||
            !stream.authoredPhaseVisibility.contentEquals(path.phaseVisibility) ||
            stream.authoredDepthOrder != path.depthOrder ||
            stream.flowWidth != (path.sampleWidth(0.5f) * expectedScale).coerceAtLeast(1f) ||
            stream.flowOpacity != path.sampleOpacity(0.5f)
        ) {
            contractFailure(
                "ENERGY_STREAM_CONTRACT_MISMATCH", "bindingPathOrTiming",
                mapOf("sourceGroupId" to binding.sourceGroupId, "pathId" to binding.pathId,
                    "releaseWindowMs" to listOf(binding.releaseStartMs, binding.releaseEndMs),
                    "travelWindowMs" to listOf(binding.travelStartMs, binding.travelEndMs),
                    "releaseFrontMs" to listOf(path.releaseStartMs, path.releaseEndMs),
                    "timelineEndMs" to timelineEnd),
                mapOf("sourceGroupId" to stream.sourceGroupId, "pathId" to stream.authoredPathId,
                    "releaseStartMs" to stream.releaseStartMs, "travelDurationMs" to stream.travelDurationMs,
                    "frontStartMs" to stream.frontStartMs, "frontEndMs" to stream.frontEndMs),
                stream.sourceObjectId, "source_path_bindings",
            )
        }
    }

    private fun validateProductionParticle(
        particle: TransitionParticleLineage,
        source: TransitionSourceObject,
        data: TransitionParticleBufferData,
        resources: OrbGlyphVisualExecutionResources,
        streamsByGroup: Map<String, TransitionEnergyStream>,
        contractFailure: (String, String, Any?, Any?, String?, String) -> Nothing,
    ) {
        val binding = resources.bindingsByGroupId[source.sourceGroupId]
            ?: contractFailure("PARTICLE_LINEAGE_CONTRACT_MISMATCH", "sourceGroupId", resources.bindingsByGroupId.keys.sorted(),
                source.sourceGroupId, source.sourceObjectId, "source_path_bindings")
        val timelineEnd = resources.keyframeMs.lastOrNull()?.toFloat() ?: 3200f
        if (particle.releaseTimeMs > timelineEnd) {
            contractFailure("PARTICLE_LINEAGE_CONTRACT_MISMATCH", "releaseTimeMs", "0..$timelineEnd", particle.releaseTimeMs,
                particle.sourceObjectId, "object_dissolve_behavior")
        }
        val stream = streamsByGroup[source.sourceGroupId]
            ?: contractFailure("PARTICLE_LINEAGE_CONTRACT_MISMATCH", "energyStream", source.sourceGroupId, "missing", particle.sourceObjectId, "source_path_bindings")
        if (particle.authoredPathId != binding.pathId) {
            contractFailure("PARTICLE_LINEAGE_CONTRACT_MISMATCH", "authoredPathId", binding.pathId,
                particle.authoredPathId, particle.sourceObjectId, "source_path_bindings")
        }
        if (source.sourceCategory != TransitionSourceCategory.CORE_VOLUME) {
            val behavior = resources.objectBehaviorById[particle.sourceObjectId]
                ?: contractFailure("PARTICLE_LINEAGE_CONTRACT_MISMATCH", "objectId", resources.objectBehaviorById.keys.sorted(),
                    particle.sourceObjectId, particle.sourceObjectId, "object_dissolve_behavior")
            val direction = TransitionSourceRegistry.resolveFrontDirection(behavior.dissolveFrontDirection, stream.authoredCenterlinePx)
            val expectedRelease = TransitionSourceRegistry.timeAtDissolveFront(
                particle.sourceX, particle.sourceY, source.bounds, direction, behavior, binding.releaseStartMs,
            )
            if (abs(particle.releaseTimeMs - expectedRelease) > 0.001f) {
                contractFailure("PARTICLE_LINEAGE_CONTRACT_MISMATCH", "releaseTimeMs", expectedRelease,
                    particle.releaseTimeMs, particle.sourceObjectId, "object_dissolve_behavior")
            }
        } else if (particle.releaseTimeMs != stream.releaseStartMs) {
            contractFailure("PARTICLE_LINEAGE_CONTRACT_MISMATCH", "volumeReleaseTimeMs", stream.releaseStartMs,
                particle.releaseTimeMs, particle.sourceObjectId, "source_path_bindings")
        }
        if (particle.targetStrokeId != null && resources.crucianGlyphStrokes.none { it.id == particle.targetStrokeId }) {
            contractFailure("PARTICLE_LINEAGE_CONTRACT_MISMATCH", "targetStrokeId",
                resources.crucianGlyphStrokes.map { it.id }, particle.targetStrokeId, particle.sourceObjectId, "crucian_glyph_strokes")
        }
        if (particle.targetGlyphX !in data.targetRect.left..data.targetRect.right ||
            particle.targetGlyphY !in data.targetRect.top..data.targetRect.bottom
        ) {
            contractFailure("PARTICLE_LINEAGE_CONTRACT_MISMATCH", "targetGlyphBounds",
                listOf(data.targetRect.left, data.targetRect.top, data.targetRect.right, data.targetRect.bottom),
                listOf(particle.targetGlyphX, particle.targetGlyphY), particle.sourceObjectId, "crucian_glyph_strokes")
        }
    }

    private fun buildExpectedDynamicPath(
        path: VisualEnergyPath,
        targetRange: FloatArray,
        sourceX: Float,
        sourceY: Float,
        canvasScale: Float,
    ): FloatArray {
        val targetCenterX = (targetRange[0] + targetRange[2]) * 0.5f * TransitionSourceRegistry.CANVAS_SIZE
        val targetCenterY = (targetRange[1] + targetRange[3]) * 0.5f * TransitionSourceRegistry.CANVAS_SIZE
        val sourceShiftX = sourceX - path.entryAnchor[0] * canvasScale
        val sourceShiftY = sourceY - path.entryAnchor[1] * canvasScale
        val targetShiftX = targetCenterX - path.targetAnchor[0] * canvasScale
        val targetShiftY = targetCenterY - path.targetAnchor[1] * canvasScale
        return FloatArray(path.centerlinePx.size) { index ->
            val pointIndex = index / 2
            val t = pointIndex.toFloat() / (path.sampleCount - 1).coerceAtLeast(1)
            val shift = if (index % 2 == 0) sourceShiftX * (1f - t) + targetShiftX * t
            else sourceShiftY * (1f - t) + targetShiftY * t
            path.centerlinePx[index] * canvasScale + shift
        }
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

internal class TransitionParticleLineageValidationException(
    val diagnostics: Map<String, Any?>,
    message: String,
) : IllegalStateException(message)
