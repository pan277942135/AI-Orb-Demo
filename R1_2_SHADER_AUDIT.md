# Work P0 V2.0 R1.2 Shader Audit

Every transition-required production program receives a `ShaderProgramReadinessReceipt` before 82-item prewarm capture begins. The receipt records source hashes, compile and link status, required active uniforms, sampler-unit validity, GL error state, context generation, elapsed compile/link time, vendor, renderer, version, and driver log.

| Production group | Count | Admission point |
| --- | ---: | --- |
| Water World render graph | 12 | `WaterWorldShaders.readinessReceipts()` |
| Core Volume + Density Slice | 2 | `OrbFluidVolumeRenderer.prepareProductionShaderReadiness()` |
| Transition mask capture | 3 | `TransitionMaskCapture.prepareRequiredPrograms()` |
| OrbGlyph animation | 4 | `OrbGlyphTransitionRenderer.prepareRequiredPrograms()` |
| **Total** | **21** | `WaterWorldStaticRenderer.startTransitionPrewarm()` |

The Density Slice fragment now explicitly declares high precision for both `float` and `sampler3D`, removing the Huawei GLES default-precision failure. The single linked diagnostic program is created during admission and used for Z00 through Z31; it is never lazily created inside a slice draw. A mismatched GL context generation fails admission.

The hosted API36 test records the actual EGL vendor, renderer, GLES version and all 21 receipts. SwiftShader results represent Android software-renderer coverage. They do not certify Huawei device GPU behavior.
