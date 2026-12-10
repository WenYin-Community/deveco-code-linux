# 04 - 完成 HDS 适配、质量审计与最终构建

## 阶段元数据

- id: 04
- title: 04 - 完成 HDS 适配、质量审计与最终构建
- variant: fast
- designSource: figma
- instruction: references/figma/fast/stages/04-quality-and-build.md
- 必用能力: ArkTS 代码质量 skill；需要 HDS 时使用 `hmos-d2a-arkui2hds`

## 强制阶段入口 Todo 同步

读取 `stage-start.todoPayloadPath`，将 `.todos` 原样调用一次 `todowrite`；成功前不得执行阶段工作。

## 执行

读取阶段 2/3 最终代码和报告，形成 `hds-decision.json`；需要 HDS 时加载能力 `hmos-d2a-arkui2hds`（注册表 → references/capabilities/hmos-d2a-arkui2hds/INSTRUCTIONS.md），并完整执行。调用代码质量 skill，完成几何布局、HDS、系统 UI 沉浸、顶部碰撞、视口边界、安全区单位、输入法避让、坐标归一化和资源完整性审计，再执行最终构建。「系统 UI 沉浸」按 `references/system-ui-decision.md` §3 的四情况逐行核对：读 `system-ui-policy.json` 的 D/A 与 `layering` 定行；D=0 时源码不得含 `setWindowLayoutFullScreen(true)`、背景层不得进入系统栏、不得加假状态栏；T1 查背景层是否 0 起且前景层有独立安全区消费；T2 必须有 `deviation`/`blocked` 且不得用色块或固定内边距伪造。底部同样按 §3 的 `B` 核对：前景内容底边 = `max(B, R_bottom)`，兜底必须有 `foregroundClamped=true` ＋ `deviation`，且底栏背景仍须铺到屏幕底；把 `R_bottom` 当总留白判 critical。另核产物 `bottomForm`：按 §3 的形态表核对内边距的消费点——`scroll-under` 却把留白加在视口上（底部出现永久底色带）、`fixed-bar` 却加在滚动内容末尾、把 `H_bottom` 当 `B`、`B` 与 `designCanvasBarHeights.bottom` 混为一谈，均判 major；缺 `bottomForm` 判 critical。另核 `designCanvasBarHeights`：前景必须用 `Y_rel/B_rel` 换算，直接用画板绝对坐标判 major；某端没画带子（`H = 0`）时不得套 `R_top + Y − H_top`，顶部按 `max(Y, R_top)`、底部按 `max(R_bottom, 0)`。A=1 还必须查**系统栏外观可读性**：把真机截图状态栏带的图标墨色与所在背景亮度相比，浅底须深色、深底须浅色，对比低于 60 判 critical；并核对源码是在页面可见时设置 `statusBarContentColor`，只在 `EntryAbility` 写一次且工程已有背景不同的页面时判 major。不得通过删除 UI、替换占位资源或降级高阶组件来通过。

Ledger 生命周期（沿用阶段 2、3 已建立的 `<designToArktsFastRunDir>/capability-invocation-ledger.json`，不创建第二份 ledger）：

1. 调用任何 ArkTS 代码质量 skill 前，在 `<designToArktsFastRunDir>/capability-invocation-ledger.json` 写入该实际 skill 的 `invoked` 记录和唯一 `invocationId`。
2. `hds-decision.json.hdsRequired=true` 时，调用 `hmos-d2a-arkui2hds` 前在上述 ledger 记录独立的 `invoked` 生命周期；`hdsRequired=false` 时不伪造该能力调用，只在 `hds-decision.json` 记录不调用理由。
3. 每次 skill 调用成功并且输出完成校验后，使用原 `invocationId` 将对应记录更新为 `completed`，记录实际输入、输出和结果。
4. 调用失败时记录真实失败状态和错误，不得写成 `completed`。
5. 阶段 4 通过前，必用质量 skill 必须存在匹配的 completed 记录；HDS required 时 `hmos-d2a-arkui2hds` 也必须存在 completed 记录。

### 响应式布局审查

响应式审查统一在本阶段验证与修复，不要求生成期单独自检。阶段 2 的响应式生成约束让初版代码尽量响应式；本阶段用审计器统一复核，对未落实的按 `--suggest-fixes` 建议快速修复。

最终构建成功后、写阶段输出前，必须真实运行以下命令，不得代写、改写或省略报告：

```text
node scripts/layout-audit.mjs --pages-from <designToArktsFastRunDir> --out <designToArktsFastRunDir>/layout-audit.json --md --suggest-fixes
```

不使用 `--gate`。退出码 0 表示报告已写出；退出码 1/2 只在 `stage4-quality-audit.md` 记录审计失败与真实原因，不改变本阶段原有通过条件。退出 1/2 且工具未产出报告时，必须向同名 JSON 写入 `{ "schemaVersion":1,"status":"failed","error":{"exitCode":N,"message":"真实 stderr" } }`；这只是执行失败记录，不得填造 findings。

读取报告并处理：对 `severity=high` 的 finding 必须逐条处置——确认是真实响应式缺陷则修复，确认是误报则在 `stage4-quality-audit.md` 的「响应式审查」小节记录该 finding 的 `rule/file/line` 与不修理由。`medium/low` 与 pending 项只登记、不强制修复，不得把 pending 当作缺陷或当作通过依据。若读取报告后修改任何代码，必须重新执行最终构建并重跑同一命令，确保报告 `inputs[].sha256` 对应最终代码。

### 输入法避让审查（基线，无条件适用）

按 `references/input-avoidance.md` 第 1 节判定本 run 是否触发，在 `stage4-quality-audit.md` 追加「输入法避让」小节记录结论：触发结论、实现路径与真实 API、源码位置、键盘弹出前后的验证方式。确认输入控件或同屏主操作被键盘遮挡判 `critical`；命中触发条件却没有结论、写死键盘高度或用固定 padding 模拟判 `major`；设备不可用记 `unverified`，不得计入 PASS。不触发时写 `not-applicable` 与判定理由，不产生 finding。本项与 `deviceScope` 无关，default / 仅直板机 / disabled 一律适用。

### 多形态可运行性审查（强制层，无条件适用）

运行 `node scripts/mandatory-audit.mjs --pages-from <designToArktsRunDir> --out <designToArktsRunDir>/mandatory-audit.json --md`，把结果写进 `stage4-quality-audit.md` 的「多形态可运行性」小节（不新增 JSON 键）。本项与 `deviceScope` 无关，default / 仅直板机 / disabled 一律适用。**检查器只作证据记录，不阻断本阶段**：存在 critical/major 时必须原样写进报告并逐条给出处置（就地修 / 记入已知问题 / 判为检查器疑点并附代码与检查器行号），不得删除 findings；但**不得为了迎合检查器改坏实现**——禁止删除合法的重排 helper、禁止把状态驱动改成硬编码、禁止添加只写不读的状态。`not-applicable` 必须写明理由。设备不可用只能在报告里记 `unverified`；矩阵存在时检查器会核对列数声明与代码公式，不一致记 major。

## 多设备适配审查（按需执行）

仅在多设备适配已启用时在 响应式基线 layout-audit 之外并行执行一次 `node scripts/adaptation-matrix-audit.mjs --matrix <designToArktsFastRunDir>/adaptation-matrix.json --pages-from <designToArktsFastRunDir> --out <designToArktsFastRunDir>/adaptation-review.json --md`（SCENE-07 VAL 审查时追加 `--phase val`），保留 `adaptation-review.json` 与 `.md`。检查 schema/引用/路由/规则闭环/代码定位/no-change/降级；只进行一轮“检查 → 就地修代码 → 必要的一次复验”，findings 仍提醒建议，不新增阻断阈值、不改矩阵、不回退 currentStage。响应式基线不运行，Fast 的显式 SCENE-07 只在本阶段执行或标未验证，不伪造校准/final audit。

Fast 没有后续独立视觉校准，所以本阶段必须处理所有可静态发现的 critical/major 视觉与边界问题。输出：

```text
stage4-quality-audit.json
stage4-quality-audit.md
stage4-build-report.md
hds-decision.json
layout-audit.json
layout-audit.md
```

全部审计通过且构建成功后调用：

```text
workflow.mjs --mode stage-complete --run-dir <designToArktsFastRunDir> --stage 4 --result passed
```
