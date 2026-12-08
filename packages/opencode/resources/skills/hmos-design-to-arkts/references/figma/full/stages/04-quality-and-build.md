# 04 - 完成 HDS 适配、质量审计与最终构建

## 阶段元数据

- id: 04
- title: 04 - 完成 HDS 适配、质量审计与最终构建
- variant: full
- designSource: figma
- instruction: references/figma/full/stages/04-quality-and-build.md
- 必用能力: ArkTS 代码质量 skill；需要 HDS 时使用 `hmos-d2a-arkui2hds`
- 子 Agent: 可用于审计，但主 Agent 负责最终产物和 `<designToArktsRunDir>/capability-invocation-ledger.json`

## 强制阶段入口 Todo 同步

读取 `stage-start.todoPayloadPath`，将 `.todos` 原样调用一次 `todowrite`；成功前不得执行阶段工作。

## 执行

1. 读取阶段 2/3 最终代码、组件分析、资源 manifest、初次构建报告和需求澄清。
2. 根据项目依赖、设计语义和用户偏好写入 `hds-decision.json`。需要 HDS 时加载能力 `hmos-d2a-arkui2hds`（注册表 → references/capabilities/hmos-d2a-arkui2hds/INSTRUCTIONS.md），并完整执行并在 `<designToArktsRunDir>/capability-invocation-ledger.json` 记录 completed；不需要时记录可审计理由。
3. 调用 ArkTS 代码质量 skill，修复类型、状态、生命周期、资源、路由和 API 使用问题，不得通过删除真实 UI、替换占位块或降级组件来通过构建。
4. 独立执行几何布局、HDS、系统 UI 沉浸、顶部碰撞、视口边界、安全区单位和坐标归一化审计。假状态栏、假 Home Indicator、整页绝对定位和缺失真实资源均视为阻塞问题。
   **「系统 UI 沉浸」按 `references/system-ui-decision.md` §3 的四情况逐行核对，不得只看口号**：
   - 读 `system-ui-policy.json` 的 D/A 与 `layering`，确认落在 T1–T4 中的哪一行；
   - **D=0**：源码不得出现 `setWindowLayoutFullScreen(true)` 或透明系统栏配置；背景层不得进入系统栏；不得加假状态栏/dock/额外留白；
   - **T1**：背景层从屏幕 0 起绘制，前景层有独立的安全区消费；`expandSafeArea` 只出现在背景层；
   - **T2**：必须存在 `deviation` 或 `blocked` 记录，且不得用纯色块/同色带/固定内边距伪造顶带；
   - **通用**：背景层与前景层是不同容器；避让值来自运行时读取而非硬编码。
   - **底部**：前景内容底边 = `max(B, R_bottom)`；取到 `R_bottom` 而非 `B` 时必须有 `foregroundClamped=true` ＋ `deviation`；底栏背景仍须铺到屏幕底；
   - **底部形态（A=1 必查）**：读产物 `bottomForm` 并按 §3 的形态表核对内边距的消费点——`scroll-under` 却把留白加在视口上（底部出现永久底色带）、`fixed-bar` 却加在滚动内容末尾、把 `H_bottom` 当 `B`、`B` 与 `designCanvasBarHeights.bottom` 混为一谈，均判 major；产物缺 `bottomForm` 判 critical；
   - **系统栏归一化**：产物 `designCanvasBarHeights` 与源码里的避让量能对上——用 `Y_rel`/`B_rel`（`Y−H_top`、`B−H_bottom`）换算，源码直接使用画板绝对坐标判 major；
   - **兜底方向**：`R_bottom` 是下限不是目标值——把 `R_bottom` 当总留白会让底栏贴上 Home 条，判 critical。
   - **某端没画带子（`H = 0`）**：该端不得套 `R_top + Y − H_top`；顶部按 `max(Y, R_top)`、底部按 `max(R_bottom, 0)` 落地，多算或漏算一个系统栏高度都判 major；
   - **系统栏外观可读性（A=1 必查）**：截取真机截图的状态栏带，把图标墨色与它所在背景的亮度相比——浅底必须深色图标、深底必须浅色图标，**对比低于 60 判 critical**（图标存在但看不见等于没有）；同时核对源码是在**页面可见时**设置 `statusBarContentColor`，只在 `EntryAbility` 写一次而工程里已有背景不同的页面，判 major。
5. 执行最终构建/类型检查，失败时正向定位并做局部修复后重跑。
6. 输出 `stage4-quality-audit.json`、`stage4-quality-audit.md`、`stage4-build-report.md`、`hds-decision.json` 和所需审计报告。

所有 critical/major 问题清零、HDS 决策落实、资源完整且最终构建通过后，调用 `stage-complete --stage 4 --result passed`；否则 blocked。
