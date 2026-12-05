package com.example.waterworld.transition

/** Validates the actual in-memory particle/source join before any attempt may become runnable. */
internal object TransitionParticleLineageValidator {
    data class Receipt(
        val particleCount: Int,
        val sourceObjectCount: Int,
        val sourceGroupCount: Int,
        val sourceMaskCount: Int,
        val residentSegmentCount: Int,
        val volumeSliceCount: Int,
        val energyStreamCount: Int,
        val validationSha256: String,
    )

    fun validate(
        sources: TransitionSourceCaptureBundle,
        data: TransitionParticleBufferData,
        expectedParticleCount: Int = TransitionSourceRegistry.INITIAL_PARTICLE_BUDGET,
    ): Receipt {
        fun invalid(detail: String): Nothing = error("SOURCE_LINEAGE_VALIDATION_FAILED:$detail")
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

        val dissolves = data.objectDissolves
        val dissolveByObject = dissolves.associateBy { it.sourceObjectId }
        if (dissolves.size != 46 || dissolveByObject.size != 46) invalid("dissolveObjectCount")
        if (dissolves.count { it.sourceSegmentId != null } != 13) invalid("residentSegmentCount")
        dissolves.forEach { dissolve ->
            val source = sourceObjects.firstOrNull { it.sourceObjectId == dissolve.sourceObjectId && it.sourceCategory != TransitionSourceCategory.CORE_VOLUME }
                ?: invalid("unknownDissolveObject:${dissolve.sourceObjectId}")
            if (dissolve.sourceGroupId != source.sourceGroupId || dissolve.sourceMaskId !in source.sourceMaskIds) {
                invalid("dissolveSourceMismatch:${dissolve.sourceObjectId}")
            }
            if (dissolve.sourceSegmentId != source.sourceSegmentId) invalid("dissolveSegmentMismatch:${dissolve.sourceObjectId}")
            if (dissolve.sourceMaskId != source.sourceMaskIds.firstOrNull() ||
                dissolve.renderOrder != source.renderOrder ||
                !dissolve.releaseStartMs.isFinite() || dissolve.releaseStartMs !in 320f..720f ||
                dissolve.dissolveDurationMs != 420f
            ) invalid("dissolveTrack:${dissolve.sourceObjectId}")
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
            if (!stream.releaseStartMs.isFinite() || stream.releaseStartMs !in 320f..720f ||
                !stream.travelDurationMs.isFinite() || stream.travelDurationMs !in 500f..1100f
            ) invalid("streamTiming:${stream.streamId}")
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

        val digest = java.security.MessageDigest.getInstance("SHA-256")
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
        )
    }
}
