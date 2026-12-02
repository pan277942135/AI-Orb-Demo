# Work P0 V2.0 R1.1 Source Audit

## Source lock

- Repository: pan277942135/AI-Orb-Demo
- Branch: main
- Starting Main SHA: 8407164e01fef0681eaa47a3640ea5189bb4d633
- Starting worktree: clean
- Frozen V3 resource bytes and ORB_V3_ASSET_MANIFEST.json were verified without modification.
- Existing Android workflow: .github/workflows/water-world-work16-android.yml; filtered CI policy retained and expanded with R1.1 coverage.

## Production call chain

1. WaterWorldPreviewActivity.startBackgroundScenePreparation extracts or reuses the Water World scene, loads WaterWorldSceneBindings and MotionProfile, then invokes WaterWorldAssetLoader.stageTransitionAssets.
2. Asset staging validates the 56 bindings, all source meshes and scene texture identities, the particle source contract, and all 35 Orb V3 WebP resources. It builds the TransitionAssetFingerprintRegistry before returning StagedTransitionAssets.
3. The Activity assigns PreparedScene only after every staging operation succeeds and the active preparation generation still matches. A staging failure produces asset_stage_report.json and does not publish a partial scene.
4. WaterWorldStaticRenderer.initialize consumes PreparedScene assets, creates the render graph, configures OrbFluidVolumeRenderer diagnostics, and starts OrbVolumeTexture3D.preloadAsync. The decoder verifies and decodes the same encoded bytes before copying RGBA8888 into direct buffers.
5. The GL render loop calls uploadReadyAssetsIfNeeded. It advances from loading to reuploading as needed and sets Core Volume ready only after the real GL_TEXTURE_3D and all three real 2D maps have valid handles and pass GL error checks.
6. WaterWorldPreviewActivity does not set PageState.READY while required Core Volume is loading or failed. On the first presented final scene, it renders the deterministic T0 snapshot off-screen and starts the existing TransitionSourceRuntime capture flow.
7. TransitionSourceRuntime plans 50 non-volume masks and 32 spatial Core Volume alpha slices. TransitionGlCaptureBridge binds the requests to the one T0 snapshot and their scene/GL generations; TransitionMaskCapturePipeline and the PBO/Fence readback queue enforce identity and bounded in-flight work.
8. OrbGlyphTransitionRenderer validates the 82 source masks, 56 draw bindings, 46 dissolve objects, 13 resident segments, 32 Core Volume slices and lossless atlas round-trip before upload. It reports CAPTURING_MASKS, UPLOADING_ATLAS and READY separately. READY is not evidence that an Android GPU run occurred; device-generated prewarm_runtime_manifest.json is required for that claim.

## Fallback initialization

WaterWorldStaticRenderer.initialize has a fallback for construction without StagedTransitionAssets. It independently loads the strict V3 Manifest, validates every V3 WebP through AssetManager, stages the 32 Slice fingerprints, registers the three map identities, and then constructs the registry. It now uses the same resolver as the primary path.

## Path and AssetManager semantics

- The Manifest stores only relative paths such as volume/fluid_color_z00.webp and optics/caustics.webp.
- AssetManager.open requires the full APK asset path under orb_v3/.
- OrbV3AssetPathResolver is the single conversion point and rejects absolute paths, traversal, repeated roots and non-canonical Slice/Map identities.
- The old primary and fallback callers passed relative Slice paths into a registry that requires orb_v3/volume/fluid_color_zNN.webp. This was the CORE_VOLUME_SLICE_PATH_MISMATCH:0 root cause.
- The resolver also pins Z index 0..31 to the matching filename and pins each map ID to its frozen path.

## Fingerprint rules

- During full 35-file staging validation, each Slice is opened once; its SHA256 is checked against the Manifest and the legacy aggregate is updated with that same byte array. The primary and fallback Registry construction consumes this validated ordered record without reopening the Slice files.
- The legacy Core Volume aggregate remains SHA256 of each ordered full asset path UTF-8 byte sequence followed by that Slice's file bytes, for z00 through z31.
- The Registry SHA canonical input remains resource version, sorted draw identities, sorted texture identities, Core Volume aggregate and particle source contract identity.
- The registry now includes the three Orb V3 map paths and descriptor SHA values as texture identities. Core Slice fingerprints and aggregate semantics are unchanged.
- After PreparedScene staging, GPU initialization opens the immutable packaged assets again to decode the direct RGBA upload buffers; it checks bytes and SHA from that same encoded buffer before decoding. This separate runtime read supplies upload pixels and rejects any identity drift.

## Resource and GL lifecycle

- Runtime decoding is asynchronous and generation-scoped; decoded results and their reports publish under the same lock used by release/invalidation, so an old generation cannot race past the generation check and overwrite a newer scene's result.
- Decode validates the descriptor byte count, SHA256, bounded RIFF/WEBP envelope, VP8L lossless chunk, decoded dimensions and ARGB_8888 output.
- The loader preserves inScaled=false and inPremultiplied=false. It allocates no 32-Bitmap set: each Bitmap is recycled immediately after one Slice/Map is copied.
- Volume and map data retain their existing direct-buffer upload architecture and linear-vs-sRGB channel contract.
- SRGB upload no longer silently falls back to GL_RGBA8. A failed upload stays failed and cannot satisfy READY.
- Context loss drops GL handles without deleting them against a dead context, retains CPU-decoded buffers, increments GL context generation, and permits re-upload after context recreation. Renderer release invalidates pending decoder work and clears retained buffers.
- Transient `IOException` decode failures are retried on the GL-loop handoff at most three times; deterministic contract/SHA failures remain blocked. Each replaced persistent report is copied to `diagnostic_history/` before the current generation is written, preserving retry and context-loss evidence.
- Runtime reports are written under the staged app-private scene root: asset_stage_report.json, orb_v3_asset_validation.json, core_volume_decode_report.json and core_volume_upload_report.json. OrbGlyph writes prewarm_runtime_manifest.json under its evidence directory.

## PreparedScene and prewarm contract

- PreparedScene publication follows full scene, mesh, texture, optical config, motion profile, particle-source contract, 32 Slice fingerprint, 3 Map identity and registry construction.
- The render loop gates the PageState on the Core Volume lifecycle before announcing READY.
- T0 is generated from the deterministic static reference frame and rendered to the off-screen source target. Capture requests retain the same snapshot identity, scene generation and GL context generation.
- The 82 capture plan and existing PBO/Fence path are retained. Only runtime evidence can prove real capture completion, atlas GPU upload and identity validity.
- In this hosted session there is no attached API 36 Android GPU; actual GPU upload, 82 GPU captures, atlas GPU round-trip and visual acceptance remain NOT_RUN.

## Test coverage gap and changes

Before R1.1, tests verified individual manifest files and decoder behavior, but CI did not include AIOrbV3ReferenceAndAssetTest or AIOrbV3VolumeShaderAndLoaderTest and had no production Water World staging integration test. The previous loader also did not compare runtime encoded sizes or hashes before decoding.

R1.1 adds strict resolver and Manifest negative tests, real Robolectric AssetManager staging through the production loader, path/index and missing boundary tests, and exact APK asset identity verification. CI keeps the prior filters and explicitly adds the required V3 and transition tests. The complete unfiltered local suite is reported separately from filtered CI.

## Changed files

- .github/workflows/water-world-work16-android.yml
- R1_1_SOURCE_AUDIT.md
- R1_1_LOCAL_TEST_REPORT.md
- tools/water-world-scene-assembly/package_p0_v2_0_r1_1.py
- app/src/main/java/com/example/orb/v3/OrbV3AssetFailure.kt
- app/src/main/java/com/example/orb/v3/OrbV3AssetManifest.kt
- app/src/main/java/com/example/orb/v3/OrbV3AssetPathResolver.kt
- app/src/main/java/com/example/orb/v3/OrbV3RuntimeReportWriter.kt
- app/src/main/java/com/example/orb/v3/OrbVolumeTexture3D.kt
- app/src/main/java/com/example/orb/v3/OrbWebpAssetLoader.kt
- app/src/main/java/com/example/orb/scene/OrbFluidVolumeRenderer.kt
- app/src/main/java/com/example/waterworld/WaterWorldAssetLoader.kt
- app/src/main/java/com/example/waterworld/WaterWorldPreviewActivity.kt
- app/src/main/java/com/example/waterworld/WaterWorldStaticRenderer.kt
- app/src/main/java/com/example/waterworld/transition/OrbGlyphTransitionRenderer.kt
- app/src/main/java/com/example/waterworld/transition/TransitionAssetFingerprintRegistry.kt
- app/src/test/java/com/example/orb/v3/OrbV3AssetPathResolverTest.kt
- app/src/test/java/com/example/orb/v3/OrbV3AssetManifestContractTest.kt
- app/src/test/java/com/example/orb/v3/OrbVolumeTexture3DGenerationTest.kt
- app/src/test/java/com/example/waterworld/WaterWorldAssetStagingIntegrationTest.kt
- app/src/test/java/com/example/waterworld/transition/TransitionAssetFingerprintRegistryTest.kt
