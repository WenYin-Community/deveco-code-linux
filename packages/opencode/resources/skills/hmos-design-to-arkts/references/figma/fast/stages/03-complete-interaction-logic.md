# 03 - 补全 ArkTS 业务交互逻辑

## 阶段元数据

- id: 03
- title: 03 - 补全 ArkTS 业务交互逻辑
- variant: fast
- designSource: figma
- instruction: references/figma/fast/stages/03-complete-interaction-logic.md
- 加载能力 `hmos-d2a-arkts-logic-completer`（注册表 → references/capabilities/hmos-d2a-arkts-logic-completer/INSTRUCTIONS.md），并完整执行

## 强制阶段入口 Todo 同步

读取 `stage-start.todoPayloadPath`，将 `.todos` 原样调用一次 `todowrite`；成功前不得执行阶段工作。

## 执行

读取需求澄清、`stage2/generated-ui-manifest.json`、自动采用的组件方案和实际 ETS 文件；在 `<designToArktsFastRunDir>/capability-invocation-ledger.json` 记录并加载能力 `hmos-d2a-arkts-logic-completer`（注册表 → references/capabilities/hmos-d2a-arkts-logic-completer/INSTRUCTIONS.md），并完整执行。只补充阶段 2 尚未实现的业务状态、事件、导航、数据和动效，不重新设计静态结构，不创建重复状态源。保持首帧稳定，写入 `stage3-interaction-report.md` 并完成必要构建/类型检查。

能力缺失或业务逻辑无法构建时 blocked；不得用主 Agent 手写替代。满足条件后调用：

```text
workflow.mjs --mode stage-complete --run-dir <designToArktsFastRunDir> --stage 3 --result passed
```

## 输入法避让（基线，无条件适用）

与 `deviceScope` 无关，任何 run 都适用，不依赖 `adaptation-matrix.json`。加载 `references/input-avoidance.md`：命中第 1 节任一触发条件时，在本阶段完成键盘避让实现，并在 `stage3-interaction-report.md` 写入「输入法避让」小节，依次记录触发结论、实现路径与真实 API、源码位置、键盘弹出前后的验证方式。未命中时写 `not-applicable` 与判定理由。不得写死键盘高度或用固定 padding 模拟，不得在键盘弹出时隐藏主操作；设备不可用时只能记 `unverified`，不得写成 PASS。

## 多形态可运行性（强制层，无条件适用）

与 `deviceScope` 无关，任何 run 都适用，不依赖 `adaptation-matrix.json`。按 `references/multidevice-mandatory.md` 逐项实现并留证：宽度自适应、高度/宽高比自适应、安全区避让、键盘避让、窗口尺寸变化后状态连续。在 `stage3-interaction-report.md` 追加「多形态可运行性」小节，逐项记录要求编号、实现位置、重排触发方式与状态保持方式；不适用项写 `not-applicable` 与理由。不得写死画板宽高、不得在启动时缓存窗口宽度、不得整画布缩放、不得因 resize 重建承载 `@State` 的子树。设备不可用时只能记 `unverified`，不得写成 PASS。

## 多设备交互契约（按需）

仅在多设备适配已启用时读取 `adaptation-matrix.json` 与其中 interactionContract，按真实场景规则保留 selection、input、scroll、focus、navigation、data 六类状态；响应式基线不要求矩阵。确认后不得新增场景、改写矩阵或整页重建这些状态；rule ID 仅定位真实实现，`no-change` 不强制增量，unknown/degraded 不生成推测实现。
