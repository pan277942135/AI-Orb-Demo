package com.example.waterworld.transition

/**
 * Shared time gates for the production Orb → liquid surface → glyph composition.
 *
 * All methods consume the controller's existing 3200ms clock. This is intentionally a visual
 * schedule adapter; it does not start or own a second animation clock.
 */
internal object OrbGlyphLiquidTimeline {
    const val KF03_MS = 960f
    const val KF04_MS = 1760f
    const val KF05_MS = 2560f
    const val KF06_MS = 3200f
    const val FISH_SOURCE_PREFIX = "WW_FISH_"
    const val FINAL_MATERIAL_SUPPORT_OPACITY = 0.26f

    fun isFishSource(sourceObjectId: String, sourceGroupId: String = ""): Boolean =
        sourceObjectId.contains(FISH_SOURCE_PREFIX) || sourceGroupId.contains(FISH_SOURCE_PREFIX)

    fun fishReleaseWindow(): Pair<Float, Float> = KF03_MS to (KF04_MS - KF03_MS)

    fun effectiveDissolve(track: TransitionObjectDissolve): TransitionObjectDissolve {
        if (!isFishSource(track.sourceObjectId)) return track
        val release = fishReleaseWindow()
        return track.copy(releaseStartMs = release.first, dissolveDurationMs = release.second)
    }

    fun flowWindow(sourceIsFish: Boolean, startMs: Float, endMs: Float): Pair<Float, Float> {
        if (!sourceIsFish) return startMs to endMs
        val delayedStart = maxOf(startMs, KF03_MS)
        return delayedStart to maxOf(endMs, delayedStart + 320f)
    }

    fun particleReleaseMs(sourceObjectId: String, authoredReleaseMs: Float): Float =
        if (isFishSource(sourceObjectId)) maxOf(authoredReleaseMs, KF03_MS) else authoredReleaseMs

    fun phaseVisibility(values: FloatArray, elapsedMs: Float): Float {
        if (values.isEmpty()) return 0f
        val keys = OrbGlyphTransitionController.KeyframeId.entries.map { it.timeMs.toFloat() }
        if (elapsedMs <= keys.first()) return values.first()
        if (elapsedMs >= keys.last()) return values.last()
        for (index in 0 until keys.lastIndex) if (elapsedMs <= keys[index + 1]) {
            val t = (elapsedMs - keys[index]) / (keys[index + 1] - keys[index])
            return values[index] + (values[index + 1] - values[index]) * t
        }
        return values.last()
    }

    fun energyPhaseVisibility(stream: TransitionEnergyStream, elapsedMs: Float): Float {
        val isFish = isFishSource(stream.sourceObjectId, stream.sourceGroupId)
        if (isFish && elapsedMs < KF03_MS) return 0f
        return phaseVisibility(stream.authoredPhaseVisibility, elapsedMs)
    }

    fun shellDeformationProgress(elapsedMs: Float): Float =
        OrbGlyphTransitionController.smoothstep(0f, KF03_MS, elapsedMs)

    /**
     * Extends a fish-bound liquid path to the same spherical boundary used by the Orb membrane.
     * The sign is intentional: anchors inside the shell extend outward, while anchors outside
     * settle inward to the seam. A zero radius disables the bridge for non-shell callers.
     */
    fun shellBridgeOffset(
        sourceX: Float,
        sourceY: Float,
        shellCenterX: Float,
        shellCenterY: Float,
        shellRadius: Float,
        progress: Float,
    ): FloatArray = FloatArray(2).also { output ->
        fillShellBridgeOffset(
            sourceX, sourceY, shellCenterX, shellCenterY, shellRadius, progress, output,
        )
    }

    fun fillShellBridgeOffset(
        sourceX: Float,
        sourceY: Float,
        shellCenterX: Float,
        shellCenterY: Float,
        shellRadius: Float,
        progress: Float,
        output: FloatArray,
    ) {
        require(output.size >= 2) { "SHELL_BRIDGE_OUTPUT_TOO_SMALL:${output.size}" }
        output[0] = 0f
        output[1] = 0f
        if (shellRadius <= 0f || progress <= 0f) return
        val dx = sourceX - shellCenterX
        val dy = sourceY - shellCenterY
        val distance = kotlin.math.hypot(dx, dy)
        if (distance <= 1e-4f) return
        val p = progress.coerceIn(0f, 1f)
        // Match the same horizontal stretch and vertical compression applied to the shell mesh.
        val scaleX = 1f + SHELL_X_STRETCH * p
        val scaleY = 1f - SHELL_Y_COMPRESSION * p
        val dirX = dx / distance
        val dirY = dy / distance
        val ellipseScale = kotlin.math.sqrt(dirX * dirX / (scaleX * scaleX) + dirY * dirY / (scaleY * scaleY))
        val seamDistance = shellRadius * SHELL_FLOW_SEAM_RADIUS / ellipseScale
        val extension = (seamDistance - distance) * p
        output[0] = dirX * extension
        output[1] = dirY * extension
    }

    fun shellConnectionProgress(elapsedMs: Float): Float =
        OrbGlyphTransitionController.smoothstep(320f, KF03_MS, elapsedMs)

    fun shellOpacity(elapsedMs: Float): Float =
        OrbGlyphTransitionController.smoothstep(0f, 320f, elapsedMs) *
            (1f - OrbGlyphTransitionController.smoothstep(KF03_MS, KF05_MS, elapsedMs)) * 0.70f

    private const val SHELL_FLOW_SEAM_RADIUS = 0.96f
    private const val SHELL_X_STRETCH = 0.46f
    private const val SHELL_Y_COMPRESSION = 0.28f

    /**
     * The authored crucian tube meshes own that glyph silhouette from first reveal to KF06, so a
     * complete mask must never fade in over them. Other species retain the existing dynamic-name
     * fallback until they have authored volumetric stroke paths of their own.
     */
    fun finalMaterialSupportOpacity(elapsedMs: Float, authoredStrokeMeshOwnsGlyph: Boolean = false): Float =
        if (authoredStrokeMeshOwnsGlyph) 0f
        else if (elapsedMs >= KF05_MS) FINAL_MATERIAL_SUPPORT_OPACITY else 0f
}
