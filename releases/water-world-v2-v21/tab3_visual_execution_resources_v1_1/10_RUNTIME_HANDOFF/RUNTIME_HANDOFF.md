# Runtime handoff (RT01–RT08 all pending)

This package records an offline authored design. Use the existing `TransitionSceneSnapshot`, `TransitionMaskCapturePipeline`, `TransitionGlCaptureBridge`, `TransitionPboReadbackQueue`, and `OrbGlyphEvidenceExporter` flow from the source Main runtime. Capture masks against the immutable T0 scene snapshot on the GL thread and require full capture identity equality, completed FBO, `GL_NO_ERROR`, PBO/fence `READBACK_COMPLETE`, and one exact exported `runtimeBuildCommit`.

RT01 is specifically blocked until Water Contribution Mask bytes and their SHA-256 can be tied to `captureId`, `snapshotFingerprint`, `sceneGeneration`, `glContextGeneration`, `frameId`, and `bindingFingerprintSha256` from the same current scene. Search of the repository evidence ZIPs found no such current capture. Do not substitute the V1.0 proxy. RT02–RT08 require the production renderer and device/GPU evidence; none was run here.
