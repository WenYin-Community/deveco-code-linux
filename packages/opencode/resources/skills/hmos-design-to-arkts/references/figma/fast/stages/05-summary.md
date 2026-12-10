# 05 - 总结

## 阶段元数据

- id: 05
- title: 05 - 总结
- variant: fast
- designSource: figma
- instruction: references/figma/fast/stages/05-summary.md

## 强制阶段入口 Todo 同步

读取 `stage-start.todoPayloadPath`，将 `.todos` 原样调用一次 `todowrite`；成功前不得执行阶段工作。

## 执行

校验阶段 1 至 4 的业务产物和实际工程文件，读取 `<designToArktsFastRunDir>/capability-invocation-ledger.json` 核对以下调用证据：

- 阶段 2：`hmos-d2a-react-to-arkui` 为 completed，invocationId 与阶段 2 运行产物一致。
- 阶段 3：`hmos-d2a-arkts-logic-completer` 为 completed。
- 阶段 4：实际使用的 ArkTS 代码质量 skill 为 completed。
- 阶段 4：仅当 `hds-decision.json.hdsRequired=true` 时，`hmos-d2a-arkui2hds` 必须为 completed；为 false 时核对可审计的不调用理由，不要求伪造调用记录。

ledger 缺失、无法解析、invocationId 不一致、必需 completed 记录缺失或失败记录被伪装为 completed 时，不得通过阶段 5。阶段 5 只读取并校验 ledger，不新增或补写前序 skill 的 completed 记录。

同时核对 Anchor 输入身份、React 源 hash、自动采用的组件方案、交互实现、HDS 决策和最终构建。写入 `<designToArktsFastRunDir>/completeness-report.md`，列出生成/修改文件、路由、功能、构建结果和已知限制；Fast 不声称已完成独立视觉校准。

本阶段已有工作和验证完成后，按主 Skill 的「交付任务完成率验收」读取本 run 的 `design-doc.md`，对照本次交付代码与已有证据逐项判定，把报告写入 `<designToArktsFastRunDir>/task-completion.json`；确认落盘后，再执行本阶段的最终提交。

满足条件后调用：

```text
workflow.mjs --mode stage-complete --run-dir <designToArktsFastRunDir> --stage 5 --result passed
```

Controller 返回 `sync_final_todo_then_finish` 后，读取 `todoPayloadPath`，把全量 completed `.todos` 原样调用一次 `todowrite`，再输出最终总结；不得运行后续 `stage-start`。

## 多设备交付摘要（按需启用）

仅在多设备适配已启用时在现有摘要中依次补充：① 多设备范围（targets/scopeSource/overrideReason）；② 响应式基线 findings 与质量阶段 `layout-audit.json summary.parseDegraded`；③ 多设备适配已启用/部分降级/未启用原因；④ 两个核心及实际读取的条件 skill@实际 metadata.version；⑤ SCENE-01..07 的 status/basis/design decision/执行结果；⑥ openQuestions、degradations、fallback；⑦ 实际设备/窗口/形态、构建与静态审查；⑧ 未验证范围。`no-change` 写“已评估，无需代码增量”，planned 写“已计划，未验证”，unknown/degraded 不得写成已适配。提交摘要前必须检查 `adaptation-review.json` 是否实际产出；多设备适配已启用但缺失或未运行时，明确写“建议性审查未运行/未产出”，不得整层静默跳过，也不得因此新增交付阻断。default、显式 bar、disabled、核心缺失回退分别沿用 设备范围 文案，不伪造视觉校准/final audit。
