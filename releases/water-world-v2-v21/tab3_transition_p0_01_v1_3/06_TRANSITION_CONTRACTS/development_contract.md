# Transition 开发合同冻结

本目录为 Phase 1 架构、来源和数据接口冻结。Phase 2 才能实现 Transition Runtime、Orb 解体、液态鱼、Resident 解体、Energy Stream 与 Glyph Formation。

## 固定来源

- Draw Binding: `0518a3a179be9801a37256bc4f626e5be4303d438183be51e0652da55af3ebf7`；56 个对象来自当前真实 Render Binding。
- 场景对象数量：29 Core + 4 Fish + 13 Resident Segment + 10 Environment。
- Core Volume：独立 32 个 SPATIAL_Z_SLICE_NOT_TIME_FRAME WebP，继续复用 `drawVolumeOnly` / GL_TEXTURE_3D。
- T=0 Mask 使用同一不可变 WaterWorldDynamicFrameSnapshot；SCENE_VISIBLE 在无深度隔离证据时保持 UNKNOWN。
- 玻璃、水体、Caustics 与 Core Volume 使用 CONTRIBUTION_MASK；不得把它们称作普通轮廓。
- Four Fish 保留四份独立 Source Alpha 和 Render Coverage；Resident 保留 13 份 Segment Mask，五份 Group Union 只由实捕 Segment 像素最大值合成。
- ParticleGroupSource 的 count/seed 均未冻结；不得把来源汇成不可追踪的统一粒子池。
- 六帧母版只确定视觉顺序；`time_ms` 全部为 null。历史 MVP 2300ms checkpoints 不映射到母版。
- 15 类 Species 与现有 seeded selector 冻结；字体资产和预览通过 OFL 审计，但运行时字体变更属于 Phase 2。

## Phase 1 禁止边界

不修改正常 Orb 参数、11 Pass 顺序、光学正常输出、鱼/Resident 网格、2300ms 旧 MVP、4096 粒子、页面布局，不开发新解体动画或字形材质。

Mask capture 状态：`NOT_CAPTURED`。
