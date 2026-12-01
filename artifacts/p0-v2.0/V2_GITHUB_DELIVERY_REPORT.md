# V2.0 GitHub Exact-HEAD Delivery

Status: `PENDING_FINAL_COMMIT_AND_EXACT_HEAD_ACTIONS_RUN`.

- Starting Main SHA: `4acbe1971bbb25063d8e453e3e02e6f4ab8d77f4`.
- Final Main SHA, commit, push status, Workflow run ID, Artifact IDs and download URLs will be filled after the final code commit and manual `workflow_dispatch` run.
- The dedicated Debug APK and Evidence Artifact are configured as separate exact-SHA GitHub Actions Artifacts with 90-day retention.
- CI checkout uses `${{ github.sha }}` and does not launch an Android Emulator, connected AndroidTest or API 36 GPU workflow.
- The local full Unit/Robolectric suite retains the historical frozen visual baseline failure in `AIOrbV32ReferenceFittingTest.v32_04_stageACameraAndStageEOpticsHardGatesPassInVisualLoss`; the filtered CI suite excludes that known baseline test and reports all remaining tests separately.
- Device GPU, actual capture, frame-rate, memory and visual acceptance remain `NOT_RUN_DEVICE_QA_PENDING`.
