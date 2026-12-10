# 03 - 补全 ArkTS 业务交互逻辑

## 阶段元数据

- id: 03
- title: 03 - 补全 ArkTS 业务交互逻辑
- variant: full
- designSource: others-visual
- instruction: references/others-visual/full/stages/03-complete-interaction-logic.md
- 加载能力 `hmos-d2a-arkts-logic-completer`（注册表 → references/capabilities/hmos-d2a-arkts-logic-completer/INSTRUCTIONS.md），并完整执行

## 强制阶段入口 Todo 同步

读取 `stage-start.todoPayloadPath`，将 `.todos` 原样调用一次 `todowrite`；成功前不得执行阶段工作。

## 目标

在阶段 2 已确认的 `component-tree.md`、`design-doc.md` 和静态布局上补全需求明确或可安全推断的状态、事件、导航、数据和动效，不重新设计页面结构。

## 执行

1. 读取 `requirement-clarification.json`、`stage2/generated-ui-manifest.json`、`stage2/component-confirmation.json`、`stage2/implementation-report.md`、`design-doc.md`、`component-tree.md` 和阶段 2 已实现的 ETS 文件。
2. 在 `<designToArktsRunDir>/capability-invocation-ledger.json` 记录并加载能力 `hmos-d2a-arkts-logic-completer`（注册表 → references/capabilities/hmos-d2a-arkts-logic-completer/INSTRUCTIONS.md），并完整执行；缺失或调用失败时阻塞，不得以主 Agent 手写替代。
3. 区分阶段 2 已实现的基础组件状态与尚未实现的业务行为，避免重复绑定事件或创建两套状态源。
4. 补全列表数据、选中态、输入、点击、页面跳转、加载/空/错误态和必要动效；真实接口未提供时遵循 `requirement-clarification.json` 中的数据策略。
5. 保持首帧稳定，异步数据不得导致首帧结构跳变；不破坏内容组件与 Index 注册结构的边界，不改写已确认的 `design-doc.md`、`component-tree.md` 与只读的 `stage1/visual-spec.json`。
6. 执行构建/类型检查，写入 `stage3-interaction-report.md`，记录功能映射、修改文件、未实现项和构建/类型检查结果；把 `<designToArktsRunDir>/capability-invocation-ledger.json` 中该能力记录更新为 completed。

## 输入法避让（基线，无条件适用）

与 `deviceScope` 无关，任何 run 都适用，不依赖 `adaptation-matrix.json`。加载 `references/input-avoidance.md`：命中第 1 节任一触发条件时，在本阶段完成键盘避让实现，并在 `stage3-interaction-report.md` 写入「输入法避让」小节，依次记录触发结论、实现路径与真实 API、源码位置、键盘弹出前后的验证方式。未命中时写 `not-applicable` 与判定理由。不得写死键盘高度或用固定 padding 模拟，不得在键盘弹出时隐藏主操作；设备不可用时只能记 `unverified`，不得写成 PASS。

## 多形态可运行性（强制层，无条件适用）

与 `deviceScope` 无关，任何 run 都适用，不依赖 `adaptation-matrix.json`。按 `references/multidevice-mandatory.md` 逐项实现并留证：宽度自适应、高度/宽高比自适应、安全区避让、键盘避让、窗口尺寸变化后状态连续。在 `stage3-interaction-report.md` 追加「多形态可运行性」小节，逐项记录要求编号、实现位置、重排触发方式与状态保持方式；不适用项写 `not-applicable` 与理由。不得写死画板宽高、不得在启动时缓存窗口宽度、不得整画布缩放、不得因 resize 重建承载 `@State` 的子树。设备不可用时只能记 `unverified`，不得写成 PASS。

## 多设备交互契约（按需）

仅在多设备适配已启用时读取 `adaptation-matrix.json` 与其中 interactionContract，按真实场景规则保留 selection、input、scroll、focus、navigation、data 六类状态；响应式基线不要求矩阵。确认后不得新增场景、改写矩阵或整页重建这些状态；rule ID 仅定位真实实现，`no-change` 不强制增量，unknown/degraded 不生成推测实现。

## 必需产物

```text
<designToArktsRunDir>/
├── stage3-interaction-report.md
└── capability-invocation-ledger.json
```

## 完成条件

- `hmos-d2a-arkts-logic-completer` 在 `<designToArktsRunDir>/capability-invocation-ledger.json` 中为 completed。
- 需求功能映射完整、无重复状态源；交互逻辑已覆盖选中态、输入、点击、跳转及各数据态。
- 页面结构、已确认的组件树与 Index 注册关系未被重设，首帧结构稳定。
- 构建/类型检查通过，`stage3-interaction-report.md` 与实际代码一致。

满足条件后调用：

```text
workflow.mjs --mode stage-complete --run-dir <designToArktsRunDir> --stage 3 --result passed
```

能力缺失、业务逻辑无法构建或需求输入不合法时使用稳定 reason code 完成 blocked，不得切换设计源链路。
