# 09 - 总结

## 阶段元数据

- id: 09
- title: 总结
- variant: fast
- designSource: pixso
- instruction: references/pixso/fast/stages/09-summary.md
- 子 Agent: 无

## 强制阶段入口 Todo 同步

在本阶段执行任何工作前：

1. 读取成功的 `stage-start` 调用返回的 `todoPayloadPath`。
2. 原样调用一次 `todowrite`，传入 `todo-payload.json.todos`，不得修改。
3. 不得翻译、摘要、重建、追加、删除或重排 Todo 项。
4. 不得运行 `status` 来准备本次同步；`stage-start` 已经刷新过 payload。
5. 只有 `todowrite` 成功后，才可以加载所需能力、查看项目文件、修改代码、构建、截图或发送阶段进度回复。

必须始终执行本次同步。不要试图判断 UI 是否已经包含相同的 Todo 列表。在阶段入口完整重放一次列表是有意为之且幂等的。

## 目标

完成工作流总结，写入完整性报告并向用户汇报。

## 必需输入

- 阶段 1 至阶段 8 的 gate 均已通过（`status=passed`）

## 执行步骤

写入 `<designToArktsFastRunDir>/completeness-report.md`，并向用户简洁汇报：

- 输入来源和 DSL 路径。
- 阶段 2 pixso-arkts 代码、imageIds、资源下载和集成编译结果。
- repo-understand、最佳实践、hmos-d2a-solution-design、组件树生成结果。
- 最终代码文件、资源文件、路由变更。
- 启动页策略：`EntryAbility → pages/Index 稳定导航壳 → 已注册页面` 链路、本次页面注册位置、历史页面保留情况及默认页前后值。
- HDS 决策和 HDS 审计结果。
- 构建结果。
- 已知残留风险。

## 交付任务完成率验收

在调用最终 `stage-complete` 前，按主 Skill 的「交付任务完成率验收」读取本 run 的 `design-doc.md`，对照本次交付代码与已有证据逐项判定，把报告写入 run 根目录的 `task-completion.json`；确认落盘后再提交阶段 9。验收只读工程文件、复用已有验证证据，不引入新的构建或评分循环；没有可信验收范围时写 `{"tasks":[]}`。

## 多设备交付摘要（按需启用）

仅在多设备适配已启用时在现有摘要中依次补充：① 多设备范围（targets/scopeSource/overrideReason）；② 响应式基线 findings 与质量阶段 `layout-audit.json summary.parseDegraded`；③ 多设备适配已启用/部分降级/未启用原因；④ 两个核心及实际读取的条件 skill@实际 metadata.version；⑤ SCENE-01..07 的 status/basis/design decision/执行结果；⑥ openQuestions、degradations、fallback；⑦ 实际设备/窗口/形态、构建与静态审查；⑧ 未验证范围。`no-change` 写“已评估，无需代码增量”，planned 写“已计划，未验证”，unknown/degraded 不得写成已适配。提交摘要前必须检查 `adaptation-review.json` 是否实际产出；多设备适配已启用但缺失或未运行时，明确写“建议性审查未运行/未产出”，不得整层静默跳过，也不得因此新增交付阻断。default、显式 bar、disabled、核心缺失回退分别沿用 设备范围 文案，不伪造视觉校准/final audit。

## 必需产物

`<designToArktsFastRunDir>/completeness-report.md`

## 完成条件

### 通过条件

Controller 接受 `--result passed` 的条件：

- 所有前序阶段（1-8）已完成。
- `completeness-report.md` 已生成且非空。


以下业务条件是阶段 9 生成总结报告时的检查清单，不是 gate 前置条件，也不是 `status=completed` 的输入：

- 阶段 1 实例解绑 DSL 获取完成并保存到当前运行目录。
- 阶段 2 已运行 `call-pixso-arkts.mjs` 单 DSL 脚本，生成 `.ets`、`.imageIds.json`、`.raw.json`、`.result.json` 和运行 manifest，资源已下载/补齐，代码已集成原项目并编译通过。
- 阶段 3 hmos-d2a-repo-understand 已执行并有 ledger 证据。
- 阶段 4 hmos-d2a-arkui-component-best-practices 已执行。
- 阶段 5 hmos-d2a-solution-design 已执行，组件树已生成，且已生成 `system-ui-coordinate-normalization.json` 和 `safe-area-unit-contract.json`。
- 阶段 6 承接审计证明未丢弃阶段 2 骨架，且坐标归一化和安全区单位契约已落入最终源码。
- 阶段 6 启动页策略已落地：`EntryAbility` 和 `main_pages.json` 仍以 `pages/Index` 为启动入口，Index 是稳定导航壳，本次独立目标组件已注册且未声明冲突的启动 `@Entry`；首次运行已设置合理默认页，后续运行未覆盖历史页面或静默改变默认页，模板 Hello World 不再作为默认内容显示。
- 阶段 7 hmos-d2a-arkts-logic-completer 已执行。
- 阶段 8 代码质量、HDS 检视、构建、几何审计、系统 UI 沉浸式审计、top-overlap、edge-band、safe-area-unit 和 coordinate-normalization 审计通过。
- 阶段 9 总结已写入。

`status=completed` 是 `stage-complete` 的结果，不是阶段 9 的输入或 gate 前置条件。

### 阻塞或失败条件

- 任一前序阶段 gate 未通过（`status` 不为 `passed`）。
- `completeness-report.md` 缺失或为空。

满足全部完成条件，且 `task-completion.json` 已落盘后，调用：

```text
workflow.mjs --mode stage-complete --run-dir <runDir> --stage 9 --result passed
```

Gate 由 Controller 自动生成。不得自行创建、修改或覆盖 stage gate。

### 允许返工范围

保持当前 `currentStage` 不变，可以修正前序阶段产生的实现或业务产物，然后重新执行当前阶段检查。不得直接修改 `workflow-state.json`，也不得重新调用旧阶段的 `stage-start`。
## 禁止事项

- 不得在所有 gate 未 `passed` 时标记 `completed`。

## 强制最终 Todo 同步

在最终 `stage-complete` 成功后：

1. 要求 `nextRequiredAction` 等于 `sync_final_todo_then_finish`。
2. 读取返回的 `todoPayloadPath`。
3. 原样调用一次 `todowrite`，传入 `.todos`，不得修改。
4. 校验每个提交的 Todo 项状态均为 `completed`。
5. 只有 `todowrite` 成功后，才可以发送最终完成回复。
