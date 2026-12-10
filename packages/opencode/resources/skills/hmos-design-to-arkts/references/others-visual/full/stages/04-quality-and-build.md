# 04 - 完成 HDS 适配、质量审计与最终构建

## 阶段元数据

- id: 04
- title: 04 - 完成 HDS 适配、质量审计与最终构建
- variant: full
- designSource: others-visual
- instruction: references/others-visual/full/stages/04-quality-and-build.md
- 必用能力: ArkTS 代码质量 skill；需要 HDS 时使用 `hmos-d2a-arkui2hds`
- 子 Agent: 可用于质量审计，但主 Agent 负责最终产物和 `<designToArktsRunDir>/capability-invocation-ledger.json`

## 强制阶段入口 Todo 同步

读取 `stage-start.todoPayloadPath`，将 `.todos` 原样调用一次 `todowrite`；成功前不得执行阶段工作。

## 目标

在阶段 2 的静态布局与阶段 3 的业务交互之上完成 HDS 适配、质量审计和最终构建，不重新设计页面结构，也不通过降级实现通过审计。

## 执行

1. 读取阶段 2/3 的最终代码、`design-doc.md`、`component-tree.md`、`system-ui-policy.json`、`viewport-boundary-spec.json`、`stage2/image-assets-manifest.json`、`stage2/initial-build-report.json`、`stage3-interaction-report.md` 和 `requirement-clarification.json`。
2. 读取 `design-doc.md` 的 HDS 组件替换映射，根据项目依赖、设计语义和用户偏好写入 `<designToArktsRunDir>/hds-decision.json`。`hdsRequired=true` 时必须加载能力 `hmos-d2a-arkui2hds`（注册表 → references/capabilities/hmos-d2a-arkui2hds/INSTRUCTIONS.md），并完整执行，在 `<designToArktsRunDir>/capability-invocation-ledger.json` 记录同一 `invocationId` 的 invoked 与 completed；不需要时记录可审计的不调用理由，不得伪造该能力调用。
3. 调用 DevEco Code 当前可用的 ArkTS/HarmonyOS 代码质量 skill 执行静态检查：调用前在 ledger 写入该实际 skill 的 `invoked` 与唯一 `invocationId`，成功并通过输出校验后使用同一 id 更新为 `completed`，失败时记录真实失败状态。修复类型、状态、生命周期、资源、路由和 API 使用问题，不得通过删除真实 UI、替换占位块或降级组件来通过构建。
4. 独立执行几何布局、HDS、系统 UI 沉浸、顶部碰撞、视口边界、安全区单位、输入法避让和坐标归一化审计。假状态栏、假 Home Indicator、整页绝对定位和缺失真实资源均视为阻塞问题。
5. 执行最终构建/类型检查：失败时正向定位并做局部修复后重跑；缺少 `devecocli` 等构建工具时按权限边界报告/请求授权，不得静默全局安装。
6. 最终构建成功后、写阶段报告前，必须真实运行以下响应式基线初跑，不得代写、改写或省略报告：

   ```text
   node scripts/layout-audit.mjs --pages-from <designToArktsRunDir> --out <designToArktsRunDir>/layout-audit.json --md
   ```

   不使用 `--gate`。退出码 0 表示报告已写出；退出码 1/2 只在 `stage4-quality-audit.md` 记录审计失败与真实原因，不改变本阶段原有通过条件。退出 1/2 且工具未产出报告时，必须向同名 JSON 写入 `{ "schemaVersion":1,"status":"failed","error":{"exitCode":N,"message":"真实 stderr" } }`；这只是执行失败记录，不得填造 findings。报告 findings 仅作响应式修复参考；若读取报告后修改任何代码，必须重新执行最终构建并重跑同一命令，确保报告 `inputs[].sha256` 对应最终代码。
7. 写入 `stage4-quality-audit.json`、`stage4-quality-audit.md`、`stage4-build-report.md`、`<designToArktsRunDir>/hds-decision.json`、`layout-audit.json`、`layout-audit.md` 和所需审计报告；把相关能力调用记录更新为 completed。

### 输入法避让审查（基线，无条件适用）

按 `references/input-avoidance.md` 第 1 节判定本 run 是否触发，在 `stage4-quality-audit.md` 追加「输入法避让」小节记录结论：触发结论、实现路径与真实 API、源码位置、键盘弹出前后的验证方式。确认输入控件或同屏主操作被键盘遮挡判 `critical`；命中触发条件却没有结论、写死键盘高度或用固定 padding 模拟判 `major`；设备不可用记 `unverified`，不得计入 PASS。不触发时写 `not-applicable` 与判定理由，不产生 finding。本项与 `deviceScope` 无关，default / 仅直板机 / disabled 一律适用。

### 多形态可运行性审查（强制层，无条件适用）

运行 `node scripts/mandatory-audit.mjs --pages-from <designToArktsRunDir> --out <designToArktsRunDir>/mandatory-audit.json --md`，把结果写进 `stage4-quality-audit.md` 的「多形态可运行性」小节（不新增 JSON 键）。本项与 `deviceScope` 无关，default / 仅直板机 / disabled 一律适用。**检查器只作证据记录，不阻断本阶段**：存在 critical/major 时必须原样写进报告并逐条给出处置（就地修 / 记入已知问题 / 判为检查器疑点并附代码与检查器行号），不得删除 findings；但**不得为了迎合检查器改坏实现**——禁止删除合法的重排 helper、禁止把状态驱动改成硬编码、禁止添加只写不读的状态。`not-applicable` 必须写明理由。设备不可用只能在报告里记 `unverified`；矩阵存在时检查器会核对列数声明与代码公式，不一致记 major。

## 多设备适配审查（按需执行）

仅在多设备适配已启用时在 响应式基线 layout-audit 之外并行执行一次 `node scripts/adaptation-matrix-audit.mjs --matrix <designToArktsRunDir>/adaptation-matrix.json --pages-from <designToArktsRunDir> --out <designToArktsRunDir>/adaptation-review.json --md`（SCENE-07 VAL 审查时追加 `--phase val`），保留 `adaptation-review.json` 与 `.md`。检查 schema/引用/路由/规则闭环/代码定位/no-change/降级；只进行一轮“检查 → 就地修代码 → 必要的一次复验”，findings 仍提醒建议，不新增阻断阈值、不改矩阵、不回退 currentStage。响应式基线不运行，Fast 的显式 SCENE-07 只在本阶段执行或标未验证，不伪造校准/final audit。

## 必需产物

```text
<designToArktsRunDir>/
├── stage4-quality-audit.json
├── stage4-quality-audit.md
├── stage4-build-report.md
├── hds-decision.json
├── layout-audit.json
├── layout-audit.md
└── capability-invocation-ledger.json
```

## 完成条件

- `hds-decision.json` 已写入且字段可用于审计；`hdsRequired=true` 时 `hmos-d2a-arkui2hds` 在 ledger 中为 completed，`hdsRequired=false` 时有可审计的不调用理由。
- 实际使用的 ArkTS 代码质量 skill 在 ledger 中为 completed，无伪装完成记录。
- 质量审计所有 critical/major 问题清零；几何布局、HDS、系统 UI、视口边界、安全区单位和坐标归一化审计通过；无假状态栏、假 Home Indicator、整页绝对定位或缺失真实资源。
- 最终构建/类型检查通过，`stage4-build-report.md` 与实际执行的命令和结果一致。
- 实现仍未偏离已确认设计：字号/圆角/色板与 stage1/visual-spec.json 对得上（阶段 4 只修缺陷，不调视觉；视觉调整属于阶段 5 且必须在其报告里逐条记录）。

所有 critical/major 问题清零、HDS 决策落实、资源完整且最终构建通过后，调用：

```text
workflow.mjs --mode stage-complete --run-dir <designToArktsRunDir> --stage 4 --result passed
```

无法继续时使用稳定 reason code 完成 blocked，不得切换设计源链路。
