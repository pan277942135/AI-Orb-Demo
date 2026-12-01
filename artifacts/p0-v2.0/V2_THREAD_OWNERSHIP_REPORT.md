# Thread Ownership and Queue Budget

| Worker/owner | Capacity | Work | GL ownership |
|---|---:|---|---|
| `WaterWorldAssetStaging` | 1 running + 1 queued | Scene staging, profile, unique mesh/texture bytes and fingerprints | No GL names. Completes before production renderer initialization. |
| `OrbGlyphSourceCapture` | 1 running + 1 queued | Capture request coordinator, CPU mask decode/analyze, atlas/union construction and bounded progress submission | Waits only off GL. A job is cancelled by its attempt lease. |
| `OrbGlyphPboWait` | 2 workers + queue capacity 2 | Waits for bridge readback results and bounded look-ahead | GL only submits and polls; workers never call GLES. |
| `OrbGlyphCpuPreparation` | 1 running + 1 queued | 32,768-particle CPU build | No GL names; result is generation-checked. |
| `OrbGlyphMaskEvidence` | 1 running + 2 queued | PNG evidence writes; queue saturation spills inline only on the CPU capture worker | Never GL. Pixel buffer copies are bounded by queue slots. |
| `OrbGlyphCaptureProgressEvidence` | 1 running + 1 queued | Coalesced latest progress JSON snapshot | Never GL; finish flushes the last snapshot. |
| `OrbGlyphEvidenceWriter` | 1 running + 32 queued | JSON manifests, lineage report, capture metadata and Evidence files | Never GL. Rejection marks Evidence failed/partial without gating business state. |
| `OrbGlyphEvidenceFinalizer` | 1 running + 4 queued | Final package metadata and checksum manifest | Never GL; bounded deadline; terminal state is already delivered. |
| `EvidencePackaging` | 1 running + 2 queued | Evidence ZIP creation | Never GL. Saturation leaves the source directory available for explicit export. |
| `TransitionAttemptJournal` | 1 running + 2 queued | Atomic, coalesced stage-boundary journal writes | Never GL. A pending latest entry replaces older queued progress. |
| `OrbGlyphSourceEvidenceCopy` | 1 running + 1 queued | Cached source artifact copies | Never GL; rejection is recorded as partial-copy evidence. |
| `TransitionAttemptWatchdog` | 1 scheduled task | Heartbeat and preparation timeout observation | Does not release or mutate GL resources. Canceled tasks are removed from the scheduler queue. |
| `TransitionRuntimeDiagnostics` | 512 retained events + 512 frame intervals per Attempt | In-memory stage/PBO/KF event and successful-blit interval collection | No disk I/O in callbacks; written by the bounded Evidence finalizer. Oldest samples roll off at the fixed cap. |

## Thread invariants

- GLES object creation, upload, drawing, fence polling and valid-context cleanup remain on the GL thread.
- The GL thread does not wait for a `Future`, `CountDownLatch`, file read/write, SHA calculation, PNG encode or ZIP task.
- PBO mapping/copy returns at most two bounded raw buffers. CPU mask analysis is sequential on the source worker.
- Every source/particle result is tagged with Attempt generation; readbacks include capture/session/scene/Context/snapshot/sequence identity.
- Queue saturation is explicit. There are no unbounded ad-hoc fallback threads for Evidence ZIPs or renderer preparation.
- PBO event history and frame interval samples are bounded; successful surface blit is the Present signal used by software timing. It does not prove panel scanout.

Software test: `TransitionWorkerPoolTest.saturatedSingleWorkerRejectsInsteadOfGrowingAnUnboundedQueue`. PBO queue limits and capacity reuse are covered by `TransitionPboReadbackQueueTest`.
