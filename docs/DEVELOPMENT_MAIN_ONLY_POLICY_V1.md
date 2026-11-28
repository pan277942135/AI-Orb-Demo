# Main-Only Development Policy V1

**Repository:** `pan277942135/AI-Orb-Demo`  
**Effective Main commit:** `ea0dccc0e53ab512140f5f5755ff1931e44f9595`  
**Status:** FROZEN — Main-only development

## 1. 唯一开发主线

- `main` 是本项目唯一有效、持续推进的开发分支，也是唯一事实来源。
- 所有后续功能、修复、资源、测试、合同和文档直接在 Main 上修改、提交和交付。
- 不创建、不切换、不使用长期或临时 feature / fix / release / task 分支。
- 日常开发不创建 Pull Request；不把已完成工作留在独立分支等待合并。
- 禁止 Force Push、历史重写和覆盖 Main 上的新提交。

## 2. 每轮固定执行流程

1. 获取远端最新 `main`，记录起始完整 SHA。
2. 在 Main 工作区完成本轮修改。
3. 运行与修改范围对应的单元测试、静态检查和构建。
4. 将代码直接提交到 Main，并以普通 fast-forward / 非强制更新方式推送。
5. 对最终 Main Exact-HEAD 运行 CI。
6. APK、Evidence ZIP、日志、截图和 SHA-256 必须全部对应同一个最终 Main Commit。
7. 重新读取远端 Main，确认其 SHA 与最终交付 SHA 一致。
8. 如真实设备/GPU 验收未运行，明确标记 NOT_RUN / BLOCKED，不得将源码或 CPU 测试视为硬件视觉 PASS。

## 3. 历史分支迁移规则

现存非 Main 分支全部视为历史工作来源，不是后续开发目标：

- 先比较分支与最新 Main 的 ahead / behind、提交图、文件差异和测试证据。
- 已经包含在 Main 的变更不重复合入。
- 仅选择性移植确认有效、仍有价值且尚未进入 Main 的独有成果。
- 对过期、冲突、重复、实验性或失败的代码，不得整体合并或覆盖 Main；先定位根因并在 Main 上完成适配。
- 每个历史分支必须记录：源分支、源 HEAD、独有提交、独有文件、已移植内容、未移植原因。
- 未完成审计的历史分支不得宣称已全部清理或全部合入。

## 4. 权限与阻塞

如果仓库权限、保护规则或 CI 环境不允许直接更新 Main：

- 报告 `MAIN_PUSH_BLOCKED` 及具体证据。
- 保留当前修改和补丁。
- 不得自行创建新分支或 PR 绕过 Main-only 规则。
- 等待用户处理权限或仓库规则后继续。

## 5. 交付定义

每轮完成必须提供：

- 起始 Main SHA 和最终 Main SHA。
- 修改文件与实际修复点。
- 测试命令、结果和失败原因。
- Exact-HEAD CI 链接及结论。
- APK 文件大小、SHA-256 和可访问下载入口。
- Evidence ZIP 与 SHA-256。
- 未完成项、真实设备验收状态及明确阻塞。

**本文件与根目录 `AGENTS.md` 是后续 Work 的 Main-only 执行依据。旧合同中要求新建分支或 PR 的条款，以本冻结规则为准。**
