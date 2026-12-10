package com.example.waterworld.transition

/**
 * Single authoritative identity list for the 22 production shader programs required before the
 * orb-glyph transition may reach READY.
 *
 * All consumers — shader prewarm, A18 admission, G21, ReadyBundle identity, runtime diagnostics
 * and evidence export — MUST derive their expected count and labels from this object. There is no
 * separate "21" legacy constant: the count was raised to 22 when the 43-stroke crystal program
 * (`OrbGlyph.StrokeCrystal`) became a production gate (G22), and every consumer uses this one list.
 *
 * Order is the canonical admission order: 12 core + 2 volume + 3 mask + 5 glyph.
 */
internal object OrbGlyphShaderIdentity {
    const val CORE_COUNT = 12
    const val VOLUME_COUNT = 2
    const val MASK_COUNT = 3
    const val GLYPH_COUNT = 5
    const val COUNT: Int = CORE_COUNT + VOLUME_COUNT + MASK_COUNT + GLYPH_COUNT // 22

    val CORE_LABELS: List<String> = listOf(
        "WaterWorld.OPAQUE",
        "WaterWorld.TRANSPARENT",
        "WaterWorld.RESIDENT_RIBBON",
        "WaterWorld.WATER",
        "WaterWorld.GLASS",
        "WaterWorld.CAUSTICS",
        "WaterWorld.BLOOM_BRIGHT",
        "WaterWorld.BLOOM_BLUR",
        "WaterWorld.BLOOM_COMPOSITE",
        "WaterWorld.PARTICLE_BOKEH",
        "WaterWorld.BOKEH_ORB",
        "WaterWorld.PRESENT",
    )

    val VOLUME_LABELS: List<String> = listOf(
        "OrbFluidVolumeRenderer",
        "OrbFluidVolumeDensitySliceDiagnostic",
    )

    val MASK_LABELS: List<String> = listOf(
        "TransitionMask.Mesh",
        "TransitionMask.Resident",
        "TransitionMask.Fullscreen",
    )

    val GLYPH_LABELS: List<String> = listOf(
        "OrbGlyph.ObjectDissolveStencil",
        "OrbGlyph.Particle",
        "OrbGlyph.EnergyStream",
        "OrbGlyph.FinalGlyph",
        "OrbGlyph.StrokeCrystal",
    )

    val ALL_LABELS: List<String> = CORE_LABELS + VOLUME_LABELS + MASK_LABELS + GLYPH_LABELS

    init {
        require(COUNT == 22) { "SHADER_IDENTITY_COUNT_MUST_BE_22" }
        require(CORE_LABELS.size == CORE_COUNT) { "CORE_SHADER_LABELS_MISMATCH" }
        require(VOLUME_LABELS.size == VOLUME_COUNT) { "VOLUME_SHADER_LABELS_MISMATCH" }
        require(MASK_LABELS.size == MASK_COUNT) { "MASK_SHADER_LABELS_MISMATCH" }
        require(GLYPH_LABELS.size == GLYPH_COUNT) { "GLYPH_SHADER_LABELS_MISMATCH" }
        require(ALL_LABELS.size == COUNT) { "SHADER_IDENTITY_ALL_LABELS_MISMATCH" }
        require(ALL_LABELS.toSet().size == COUNT) { "SHADER_IDENTITY_DUPLICATE_LABEL" }
    }
}
