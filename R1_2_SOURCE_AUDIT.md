# Work P0 V2.0 R1.2 Source Audit

Task: `ORB_GLYPH_P0_V2_0_R1_2_GLES_API36_SIX_ROUND_CLOSURE`

The target defect is the missing default precision declaration for `sampler3D` in the density-slice diagnostic fragment shader. The shader now declares `precision highp sampler3D;` immediately after the float precision declaration. Its 3D texture lookup, alpha channel, centered Z coordinate, UV coordinates, and output remain unchanged.

## Production path audit

The Water World transition's required GLES programs are admitted on the owning GL thread before the T0 source-capture request is submitted:

- 12 Water World render-graph programs from `WaterWorldShaders`.
- 2 Core Volume programs: the existing volume renderer and one reusable density-slice diagnostic program.
- 3 transition-mask capture programs.
- 4 OrbGlyph animation programs: object dissolve, particle, energy stream, and final glyph.

The combined readiness list is frozen at 21 unique program labels. The prewarm request rejects a missing, duplicate, failed, or wrong-context receipt. The ReadyBundle adds gate `G21_REQUIRED_SHADER_PROGRAMS_ADMITTED` and includes shader source fingerprints in its identity.

## Resource and failure audit

`GlShaderProgram` and `WaterWorldProgram` compile transactionally. Vertex and fragment shaders are deleted in `finally`; an uncommitted program is deleted on link failure. An OrbGlyph admission failure releases its candidate program and retains the compiler or linker log. The density-slice program is reused for all 32 slices and checks its owner context generation before every draw.

A failed prewarm is reflected in the pending attempt journal and closes a pending click immediately. Pre-GL failure packaging runs on the evidence executor. Shader, prewarm, source-capture, and animation reports are copied into each attempt's export directory; missing input reports receive an explicit staging result.

Each Core Volume capture record now includes its exact slice index, centered Z coordinate, live 3D texture ID, diagnostic shader program ID, PBO/Fence readback mode and status, raw-mask SHA-256, GL status, and duration.

## Frozen boundaries

No source texture, alpha interpretation, mask, frozen archive, or 3200 ms animation duration was changed. Runtime acceptance is not claimed by this source audit; it is recorded only by the API36 hosted-run evidence and exact-source CI artifact.
