# V2.0 Runtime Diagnostics and Measurement Contract

The application-side evidence is generated per attempt by `OrbGlyphTransitionRenderer` and the Activity journal. Each attempt has an Attempt ID and monotonic generation; prewarm/capture identities add prewarm ID, scene generation, GL Context generation and snapshot fingerprint. The exact APK build SHA is carried by the CI identity, while a device-generated package records its installed revision separately. Software fixtures are never treated as hardware Capture evidence.

## Evidence already emitted by the production path

- `attempt_journal.json`: selected species, seed, stage/business/Evidence state, capture progress, current Capture/Object, Attempt/prewarm identity, error and Java/native heap sample. Writes are coalesced on a bounded journal worker.
- `prewarm_runtime_manifest.json`: prewarm identity, 82-capture count, 56 bindings, 46 independent layers, 13 resident segments, 32 slices, atlas round-trip delta and PBO metrics.
- `transition_capture_progress.json`: capture ID/Object/type/index, status transitions, wall-clock capture duration, processing state and deadline remainder. Progress snapshots coalesce asynchronously.
- `phase2_runtime_manifest.json`: terminal business/Evidence states, Capture counts, source/particle/lineage counts, Java/native heap, FBO estimate, keyframe/frame snapshots, total capture timing, PBO poll/map CPU cost and Evidence completeness.
- Per-frame runtime rows: sampled animation time/state/keyframe, frame outputs, final FBO statuses, GL error, FBO count/estimated GPU bytes, Java/native heap. Critical keyframe and final-present rows are retained.
- Per-capture records distinguish `READBACK_COMPLETE`, `PROCESSING`, `COMPLETE` and failure; PBO calls poll with timeout zero. CPU poll/map-copy time is not labeled GPU execution time.

## Measurement interpretation

| Metric | Recorded data | Status / limit |
|---|---|---|
| Prewarm duration | `PREWARM_STARTED` → `PREWARM_READY` monotonic event timestamps | Derived from device events; no physical-device sample was made here. |
| Click-to-Ready / Ready-to-Freeze / Freeze-to-Running | `READY_TO_COMMIT`, `T0_FREEZE`, and `RUNNING` events include monotonic deltas | Event metrics are emitted; no physical-device sample was made here. |
| Animation duration | Controller monotonic clock; KF01–KF06 successful-blit events and final receipt | Software contract is 3200 ms; successful blit is not display scanout. |
| Capture duration | Each capture has readback wait, CPU mask processing, total monotonic duration and status transitions | GPU execution time is not inferred from CPU wall duration. |
| Fence latency | PBO submit-to-first-signaled-poll samples; mean/P50/P95/max and sample count | Measured in device runtime; includes the bounded polling detection interval. No device sample was made here. |
| CPU mask processing | Per-capture `cpuMaskProcessingDurationNs` | Measured on the device source worker when captures run. |
| Atlas / glyph / particle build | Atlas CPU build, glyph CPU build, particle CPU build fields | Measured on runtime workers when the attempt runs. |
| GPU upload | `gpuUploadCpuSubmitNs` around GL upload calls | CPU API submission only; GPU execution/completion is never inferred from it. |
| Frame interval | Successful surface-blit callbacks retain bounded samples and output P50/P95/max | This is GL surface submit timing, not display scanout. No physical-device sample was made here. |
| Evidence queue | PNG queue high-water/capacity, inline spill/rejection counters, progress coalescing and zero dropped PNG evidence | Other fixed worker capacities/rejections are reported by worker setup and Evidence state. |
| GL file I/O | Staged registries and production source audit | No runtime file-I/O tracer ran; no claim of measured device counter=0. |
| Memory | Java/native heap, PBO allocated bytes, bounded raw-capture buffer estimate and FBO GPU estimate | PSS, mapped direct-buffer accounting, GPU-driver allocation and full CPU atlas working set remain `DEVICE_MEASUREMENT_PENDING`. |

No emulator or physical device was used. Every not-measured item above remains explicit; software timings and estimates are not presented as device measurements. A final device run should export all attempt evidence together with its APK revision and compare the monotonic event timestamps.
