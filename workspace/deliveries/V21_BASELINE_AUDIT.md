# V2.1 基线审计与修改方向建议

- Task ID：`AI_ORB_GLYPH_P0_04_V2_1_REAL_CLICK_HIFI_PREWARM_5S`
- 审计基线：`6fb6ad31c65840354a8a9ecaaee50549d289cae3`（已回滚 81bb622 的当前 main）
- 审计日期：2026-12-10
- 审计范围：只对当前 main 做只读代码审查，**未修改任何代码、未改阈值、未改冻结母版**
- 依据：用户提供的 V2.1 方案 + 真机 `Partial-Evidence` ZIP（`buildRevision=529703e`）+ 当前 main 源码

---

## 一、结论先行

V2.1 方案的阶段划分（P0-A → P0-F）方向正确，尤其是把「Shader/GPU 资源生命周期」列为第一优先级，与本次代码审查的结论一致。但有一处**关键现状判断需要修正**，否则会把修复引导到错误位置：

> **点击后并没有重新捕获 82 个 Mask，也没有重新编译 22 个 Shader。**
> 这两项在 prewarm 阶段已完成，点击时通过 `sourceRegistryCache` 命中复用。
> 真正留在点击后的昂贵工作只有三件：**粒子 CPU 构建、Particle Lineage 校验、attempt 级 GPU 上传**。
> 而真机 `ORB_GLYPH_PARTICLE_SHADER_NOT_ADMITTED` 的直接原因，是 **program 在 attempt 结束/失败/回滚时被错误释放**，不是 admission 没做。

因此我的修改方向建议是：**P0-A 的落点应从「恢复 admission 时机」收敛为「把 program 从 attempt 级释放中剥离」**，其余阶段按方案推进，但有几处顺序和边界需要调整（见第五节）。

---

## 二、代码关系图（关键路径，带行号证据）

### 2.1 点击后真实执行链

```
WaterWorldPreviewActivity.triggerOrbGlyphTransition()          :1177
  └─ glyph CPU build (resolveClickGlyphMask)                  :1247-1286
  └─ renderer.submitRequest()                                 :939
       └─ attemptOwner.begin(...)                             :964-970
       └─ controller.beginPreparing()                         :1000
       └─ (GL 帧) startSourceCapture()                        :1125/1160 → :1392
            └─ sourceRegistryProvider = captureTransitionSourceRegistry()
                 └─ sourceRegistryCache 命中 → 复用 prewarm 的 82 Mask   StaticRenderer:703-774
       └─ prepareTransitionResourcesOnGlThread()              :1229 → :1448
            └─ OrbGlyphParticleData.build()  ← 点击后重活①     :1511-1522
       └─ finishParticlePreparationOnGlThread()               :1267 → :1560
            └─ TransitionParticleLineageValidator.validate()  ← 重活② :1589
            └─ TransitionResourceUploadTransaction(stage)     ← 重活③ :1605-1637
                 └─ particleRenderer.uploadParticles()        :1607
                      └─ ensureInitialized() → 抛 NOT_ADMITTED :44-47
            └─ gates G01..G22 → OrbGlyphReadyBundleGate.evaluate() :1695-1743
```

### 2.2 Shader Admission 时机（当前是正确的）

```
WaterWorldStaticRenderer.buildTransitionShaderAdmissionSteps()  :535-601
  ├─ A15 核心程序                                              :568
  ├─ A16 密度切片                                              :575-580
  ├─ A17 过渡 Mask                                             :583-586
  └─ A18_ORB_GLYPH_SHADER_ADMISSION (5 个 glyph program)        :587-595
       └─ orbGlyphTransitionRenderer.beginRequiredProgramAdmission(i, gen) :357-370
            ├─ 0 objectDissolveRenderer
            ├─ 1 particleRenderer    → beginProgramAdmission :29-42（program ?: compileProgram）
            ├─ 2 energyStreamRenderer
            ├─ 3 finalGlyphRenderer
            └─ 4 strokeMeshRenderer
```
**A18 在 prewarm 阶段、source mask capture 之前执行，顺序符合方案 3.4，不应改动。**

---

## 三、根因确认（P0-A，带代码证据）

### 3.1 直接故障点

`OrbGlyphParticleRenderer.ensureInitialized()`（`:44-47`）：
```kotlin
if (program == null) {
    error("ORB_GLYPH_PARTICLE_SHADER_NOT_ADMITTED")
}
```
`uploadParticles()`（`:66-67`）第一步就调用它。真机证据 `GL_ERROR / ORB_GLYPH_PARTICLE_SHADER_NOT_ADMITTED` 与此完全一致。

### 3.2 结构性根因：program 被当作 attempt 级资源释放

`OrbGlyphTransitionRenderer.releaseAttemptGpuResources()`（`:1828-1833`）：
```kotlin
private fun releaseAttemptGpuResources() {
    particleRenderer.release()        // → program?.release(); program = null
    energyStreamRenderer.release()    // → program?.release(); program = null
    strokeMeshRenderer.release()      // → program?.release(); program = null
    finalGlyphRenderer.release()      // → program?.release(); program = null
}
```
被调用的 5 处：retrigger（`:959`）、cancelAttempt（`:1065`）、upload rollback（`:1633`）、prepare catch（`:1791`）、finishFailure（`:2695`）。

四个 renderer 的 `release()` 都同时释放 **program + buffer/texture**（例：`OrbGlyphParticleRenderer.release()` `:130-136`，`OrbGlyphEnergyStreamRenderer.release()` `:230-235` 等）。这就是方案 3.1 所说的「一个 release() 同时清理所有资源」——**Context 级 program 与 attempt 级 buffer 被混在一起释放**。

结果与真机证据吻合：program 被置 null，但 admission 只在 prewarm 的 A18 做过一次，点击路径没有重建，于是 `uploadParticles()` 抛错。

### 3.3 为什么 81bb622 是错的（我上一轮的修复，已回滚）

81bb622 的做法：在 `finishParticlePreparationOnGlThread()` 的 upload 前调用 `prepareRequiredPrograms()` 重新准入。

它错在时间点和副作用：
- `finishParticlePreparationOnGlThread` 处于 `CAPTURING_SOURCES` 之后的 attempt 准备阶段；
- `prepareRequiredPrograms()`（`:372-373`）→ `beginRequiredProgramAdmission().completeSynchronously()`，内部会做 `glGetError()`、`glUseProgram()`、`glUniform1i()`、sampler 绑定（见 `OrbGlyphShaders.compileProgram` `:414-441`、`WaterWorldProgram.readinessReceipt` `:64-71`）；
- 真机小鱼 coverage capture 也在这段 GL 工作附近，重新准入会消费 capture 后的 pending GL error，并污染 program / sampler 状态，正好解释用户反馈的两项回退：**解体凝字失败**（`check()` 读到被消费的 GL error 或 receipt 异常）+ **小鱼清晰度下降**（capture 后 GL 状态被污染）。

> 说明：`81bb622` 版本没有回传证据包，「小鱼清晰度变差」目前是**高可信推断**，未做数据确认。但「program 不应在 capture 后重新准入」这一点，代码证据已经充分。

### 3.4 READY 判定的两个薄弱点（对应方案 3.3）

1. `isPrewarmReadyForClick()`（`:249-274`）：校验了 identity / sceneGeneration / glContextGeneration / snapshotFingerprint / assetFingerprint / atlas 就绪 / 82 capture，**但没有校验 program 当前是否存活**。因此 program 被 release 置 null 后，按钮仍可能显示 READY。
2. `G21_REQUIRED_SHADER_PROGRAMS_ADMITTED`（`:1734-1741`）：只检查 `prewarmRequest.shaderReadinessReceipts` 的历史 receipt（`isReady` + `glContextGeneration`），**没有检查当前 program id / buffer / texture 是否仍然有效**。这正是方案 3.3 禁止的「只用历史 receipt 证明当前资源存在」。

---

## 四、方案逐项评估

### 4.1 完全认同的方向

| 方案条目 | 审计意见 |
|---|---|
| 3.1 资源三分类（Context / 场景预热 / Attempt） | 正确，正是本次根因的结构性解法 |
| 3.2 新增 `releaseAttemptResources()` / `releaseContextResources()` / `abandonContext()` | 正确，且 `abandonContext()` 已存在（`:3038-3042` + 各 renderer），可复用 |
| 3.4 Shader Admission 只在 A18、禁止 81bb622 做法 | 正确，当前 A18 位置已对，保持不动即可 |
| 4.2 把粒子构建/校验/GPU 上传移到点击前 | 正确，这是「点击即运行」的关键 |
| 5.1 统一计时口径 `READY_TIME = max(...) - Recognition_Start` | 正确，不得以 prewarmStages.totalMs() 代替 |
| 8.x 真实页面点击验收、六帧真实截图 | 正确，不接受静态图冒充 |
| 10.x 约束与 DEVICE_QA_PENDING 保留 | 正确 |

### 4.2 需要修正的现状判断（重要）

| 方案表述 | 当前代码事实 | 建议 |
|---|---|---|
| G1-3「不重新捕获 82 个 Mask」 | **当前已经做到**：`captureTransitionSourceRegistry()` 命中 `sourceRegistryCache`（StaticRenderer `:703-774`），点击时 `CACHE_HIT`，不重新 capture | 不要在 P0-B 里把力气花在「禁止重捕」上；重捕风险只在 cache key 失配时（`:707-739` 已写 `PREWARM_CACHE_MISS_AFTER_CLICK` 证据） |
| G1-5「不重新编译 Shader」 | **当前已经做到**：A18 只在 prewarm 编译，点击路径不编译 | P0-A 修复后依然保持；不要主动重建 program |
| 四、三阶段「生产流程把粒子构建…留到点击之后」 | 属实，且是当前**唯一**的大块点击后工作（`:1511`/`:1589`/`:1605-1637`） | P0-B 聚焦这三件即可，范围比方案描述的小 |
| 5.3「Mask Capture 约 12.786 秒」 | 该数字来自 CI 软件 GLES 环境（prewarm ~356s），**不是真机数据** | 真机 5 秒性能必须以真机 Evidence 实测为准，不要用 CI 数据下结论 |

### 4.3 需要调整的顺序与边界

1. **P0-A 必须最小闭环、独立真机验证**：先只做「program 生命周期分离 + READY 活性校验」，出一个 APK 让用户验证点击能否到 RUNNING/COMPLETE。不要在这一轮同时叠加 5 秒优化或视觉改动——上一轮 81bb622 的教训就是多目标叠加导致归因困难和视觉回退。
2. **P0-B 不宜把所有 GPU 上传都提前**：glyph/particle/stream/stroke 的上传依赖 attempt 的具体 `glyphMask`（按 species 选，`:1256-1259`）和 lineage attemptId。建议按方案 4.1/4.2 引入 `PREPARED_CANDIDATE`，但保留「点击后做轻量 Attempt 绑定 + 先上传」的过渡形态，先解决「点击即运行」，再逐步前移。
3. **多鱼种分支要单列**：`strokeMeshRenderer.upload(resources.requireForCrucian(), ...)`（`:1625-1629`）当前对所有鱼种都上传鲫鱼 43 笔画，与方案 7.4「鲫鱼笔画不得用于其他鱼种」冲突。建议放到 P0-E 单独处理，不要混进 P0-A/P0-B。
4. **P0-C 的 82 Mask 提速要基于实测分解**：`TransitionGlCaptureBridge.serviceOne()`（`:76-154`）当前每帧最多提交 1 个新 mask（`:114` pending.poll()），PBO 双槽位在 `MAX_IN_FLIGHT` 限制内。方案 5.3 的「批量提交 + CPU 处理重叠」方向正确，但必须先在真机上拿到「capture render / PBO submit / fence latency / map-copy / CPU mask / atlas build / GPU upload」分项耗时，禁止用估算值。

---

## 五、建议的修改方向与落点

### P0-A：Shader 与 GPU 资源生命周期（第一优先，独立闭环）

1. 在四个 renderer 中各新增 `releaseAttemptResources()`：只清理 attempt 独占的 VAO/VBO/IBO/texture/mesh/streams 与上传计数，**保留 program**。
2. 保留现有 `release()` 作为 **Context 级**释放（renderer 真正销毁时才调用：program + buffer + texture 全清）。
3. 现有 `abandonContext()`（`:3038-3042` 及各 renderer）用于 context lost：只清句柄、不 glDelete。补上幂等性与 generation 校验。
4. 将 `OrbGlyphTransitionRenderer.releaseAttemptGpuResources()`（`:1828-1833`）改为调用四个 renderer 的 `releaseAttemptResources()`；其 5 个调用点语义不变。
5. 增加 program 活性 API：给每个 renderer 暴露 `isProgramLive(expectedGen)`，检查 `program.id > 0 && program.glContextGeneration == expectedGen && use()` 前状态；`WaterWorldProgram` 需暴露 `released` 状态（当前是 private，`:21`）。
6. 强化 READY：
   - `isPrewarmReadyForClick()` 增加 5 个 program 的 `isProgramLive(glContextGeneration)` 检查；
   - `G21` 从「历史 receipt」改为「当前 program/buffer/texture 活性 + receipt 有效」的复合 gate；gateNames 保持 G01–G22 不变（避免再次 `READY_GATE_SET_MISMATCH`）。
7. **保持 A18 不动**，不在 `finishParticlePreparationOnGlThread()` 中调用 `prepareRequiredPrograms()`。
8. 补生命周期单测（方案 3.5 的 10 项），至少覆盖：首次点击、二次点击、失败后重点击、upload 失败回滚后重点击、context generation 变化后旧 program 不复用。

### P0-B：点击前 Prepared Candidate

- 引入 `PREPARING_CANDIDATE / CANDIDATE_READY / CANDIDATE_INVALID`，把粒子 CPU 构建、Lineage 校验、GPU 上传提前到按钮启用前。
- 点击合同：取 READY Candidate → 校验身份 → Attempt Lease → 轻量绑定 → T0 Present → 启动 3200ms 时钟。
- 注意 `glyphMask` 与 species 的绑定（`:1256-1259`）以及 `requireForCrucian()` 的多鱼种分支，避免前移后串味。

### P0-C：5 秒并行预热

- 先做分项耗时实测，再决定是否改 `serviceOne()` 的批量提交策略。
- 复用现有 `TransitionWorkerPool`，GL 操作仍只在 GL 线程。
- 15 种 Glyph Mask 缓存（现有 `OrbGlyphGlyphMaskPrewarmCache`）需记录 hit/miss/evict/点击后 inline build。

### P0-D / P0-E：六帧视觉与多鱼种防回归

- 严格以冻结母版 `Water World：鲫鱼凝字六帧分镜.png` + `KF01..KF06` 为唯一参照，不改视觉常量。
- KF02/KF03 保持四鱼完整、不解体；KF04 起才进入笔画凝聚。
- 多鱼种：`requireForCrucian()` 只对 `crucian_carp`；其他鱼种用通用 glyph 路径并新增真机验证。

### P0-F：交付

- 六张真实运行截图、完整录屏、Evidence ZIP、Debug APK、SHA256、CI Artifact 必须同一 HEAD。
- 保留 `DEVICE_QA_PENDING`，直到用户在 HUAWEI CMS-AL20 / Android 16 / Maleoon 935 真机完成验收。

---

## 六、验收指标（建议纳入 P0-A 出口条件）

| 指标 | 目标 |
|---|---|
| 首次真实点击 | 进入 RUNNING 并到 COMPLETE，无 GL_ERROR / NOT_ADMITTED |
| 第二次/失败后重点击 | 成功，无 program 复用错误 |
| G01–G22 | 全部 PASS，gateNames 集合不变 |
| 82 Mask / 46 对象 / 32768 粒子 / 22 Program | 生产合同不回退 |
| 静态小鱼清晰度 | 与回滚版基线对比不下降（需真机证据确认） |
| 5 秒准备 | 真机实测 `READY_TIME <= 5000ms`，10 轮 P50/P95/Max |
| 六帧视觉 | KF01–KF06 真实运行截图，符合分镜语义 |

---

## 七、已知但本轮不动的问题

1. `requireForCrucian()` 当前对所有鱼种无条件调用（`:1625-1629`）—— 放 P0-E。
2. 小鱼清晰度下降缺 81bb622 证据包，未做数据确认 —— 建议 P0-A 真机验证时一并回传对比截图。
3. 当前仓库有未跟踪文件（`diagnose_keyframes.py`、`CI-CAPTURE-DIAGNOSIS/` 等）—— 非代码污染，不纳入本轮提交。
