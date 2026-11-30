# Water World Transition Architecture Contract

## Frozen graph

```text
TransitionScene
├── EnvironmentKeep: BaseBackground + BackgroundBokeh + ForegroundBokeh + B01-B09
├── OrbCore: GlassBack + WaterInterior + CoreVolume3D + FarEcology + CausticsLighting + NearEcology + GlassFront
├── FourFish: WW_FISH_01..04, independent sources
├── FiveResident: G01, G02, A01, A02, C01; 13 independent segments
└── TransitionOutput: source-separated particle groups + EnergyStreams + GlyphPath/SDF/Material (Phase 2)
```

## Draw and pass closure

Current Main DrawBindings contain 56 objects across 11 canonical passes. The verified split is 29 + 4 + 13 + 10 = 56. CoreVolume3D is a separate 04_WATER_INTERIOR sub-pass and is excluded from that count.

## Capture contract

Masks are isolated through the renderer's pooled diagnostic FBO and written as 1254x1254, 8-bit grayscale, anti-aliased PNG. GL bottom-left rows are flipped to PNG top-left. Source Alpha, Projected Coverage, Scene Visible and Contribution are different semantics. Scene Visible remains UNKNOWN until depth-correct isolation is proven.

## Phase boundary

This freezes sources and interfaces only. Runtime transition geometry, new animation timing, particle counts, and glyph material remain Phase 2 decisions.
