# 03 补全 ArkTS 业务交互逻辑

本阶段复用 `references/figma/full/stages/03-complete-interaction-logic.md` 的执行规范，完整读取并执行；阶段入口 Todo 仅同步一次。

当前上下文为 designSource=lanhu、variant=full。该规范提到的“阶段 2 已完成能力”对应 hmos-d2a-lanhu-to-arkui；读取本次蓝湖生成的 stage2/generated-ui-manifest.json、组件方案、accepted 记录和 ETS，不读取 Figma JSX 或调用 Anchor。交互补全仍完整执行同一个 hmos-d2a-arkts-logic-completer，产物和 ledger 沿用 stage3-interaction-report.md。

仅在多设备适配已启用时读取本蓝湖 run 的 `adaptation-matrix.json` 与 interactionContract，保留 selection、input、scroll、focus、navigation、data；确认后不得新增场景或改矩阵，响应式基线不读外部包。
