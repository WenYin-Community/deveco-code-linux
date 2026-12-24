# 05 - 视觉还原度校准

## 阶段元数据

- id: 05
- title: 05 - 视觉还原度校准
- variant: full
- designSource: figma
- instruction: references/figma/full/stages/05-visual-calibration.md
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

根据 `<designToArktsRunDir>/requirement-clarification.json` 中的 `visualCalibration` 配置选择执行分支：

- `visualCalibration.enabled=false`：跳过视觉校准，只生成 skipped 报告。
- `visualCalibration.enabled=true` 或字段不存在：调用 `hmos-d2a-arkui-scoring-workflow`，通过“评分发现问题 → 修改实现 → 构建部署 → 重新截图评分”改善页面还原度。首次评分建立基线，后续评分验证实际修改。最多进行 `maxRounds` 次有效评分，不要求凑满轮数上限；达标或达到次数上限时汇总结果，无法继续时按现有流程报告 blocked。

两个分支都不得在阶段开始、轮次之间或阶段结束前询问用户是否继续。

## 必需输入

- Controller 已将当前阶段推进到阶段 5，阶段 4 已完成。
- `<designToArktsRunDir>/requirement-clarification.json`。
- 启用视觉校准时，还必须具备：
  - 本地设计稿或参考图路径；
  - ArkTS 工程路径；
  - 目标页面、路由、预览页或启动入口；
  - 系统 UI 策略或顶部、底部忽略区域配置；
  - 可用的 ArkUI、DevEco、模拟器、预览器或设备工具；
  - `<designToArktsRunDir>/capability-invocation-ledger.json`；
  - `<designToArktsRunDir>/viewport-boundary-spec.json#responsiveStrategy`，只读；页面级宽度或结构修复必须保持节点级 `responsive` / `breakpointOverrides`，不得为单设备评分撤销它们。

## 分支一：禁用视觉校准

当 `visualCalibration.enabled=false` 时：

1. 不加载或调用评分能力，不执行评分、图片对比或修复。
2. 写入 `<designToArktsRunDir>/stage5-visual-calibration-report.json`：

```json
{
  "status": "skipped",
  "reason": "visualCalibration.disabled",
  "roundsCompleted": 0
}
```

3. 直接进入“阶段完成”部分。

跳过分支不得要求 `capabilityInvocations`、`rounds`、评分产物、`completionReason` 或校准 checks。

## 分支二：执行视觉校准

当 `visualCalibration.enabled=true` 或字段不存在时，按以下顺序执行：

1. 读取 `visualCalibration.scoreThreshold`；字段不存在时按本次 run 锁定的 `workflow-state.json.designSource` 取缺省值：`figma` 为 `90`，其余来源为 `80`。这份阶段文档也被 MasterGo、蓝湖、HTML、截图来源复用，适配路径不得因为文件位于 `figma/` 目录就采用 90。读取 `visualCalibration.maxRounds`；字段不存在时使用默认值 `5`。
2. 校验启用分支的全部必需输入。缺少输入时停止，不得用人工目测或自然语言评分替代。
3. 在任何评分脚本、图片对比或 `compare_images` 调用前，向 `<designToArktsRunDir>/capability-invocation-ledger.json` 追加：

```json
{
  "capability": "hmos-d2a-arkui-scoring-workflow",
  "status": "invoked"
}
```

4. 加载能力 `hmos-d2a-arkui-scoring-workflow`（注册表 → references/capabilities/hmos-d2a-arkui-scoring-workflow/INSTRUCTIONS.md），并完整执行，传入本阶段必需输入、本次 run 实际的 `designSource`、已解析的评分阈值和轮数上限。只读取能力文件、只提及能力名称或直接调用内部评分脚本都不算执行。
5. 由 `hmos-d2a-arkui-scoring-workflow` 按其流程负责构建和部署应用、启动应用并进入目标页面、确认页面稳定后使用 `hdc` 保存实际截图；修复后重新执行这些动作，再进行评分。找不到 `hdc` 且已配置 `DEVECO_HOME` 时，优先检查：
   - Windows：`${env:DEVECO_HOME}\sdk\default\openharmony\toolchains`
   - macOS：`$DEVECO_HOME/sdk/default/openharmony/toolchains`
6. 每次评分由 `hmos-d2a-arkui-scoring-workflow` 加载能力 `hmos-d2a-ui-reconstruction-score`（注册表 → references/capabilities/hmos-d2a-ui-reconstruction-score/INSTRUCTIONS.md），并完整执行，返回评分和经核实、去重、可定位的可操作问题：本次 run 为 `figma` 时不设条数上限，其他来源仍最多三个。评分子能力只评估本次输入，不修改代码，也不自行开始下一轮。每次评分仍按原有要求：
   - 在评分前记录带轮次的 `status=invoked` 调用；
   - 使用独立截图和独立输出目录；
   - 独立生成并成功解析 `score.json` 和 `metrics.json`；
   - 由评分子能力对本轮参考图和实现截图调用 `compare_images`，并在同轮把同一对原图作为附件带入当前会话各读一次做双图复核（附件不可用或模型不支持时简记原因），合并后返回评分和可操作问题：`figma` 不限条数，其他来源 0—3 个；
   - 仅 `designSource=figma` 且 `variant=full`：父能力将以下检查并入评分子能力每轮已有双图复核与问题合并，从首轮执行。先确认页面状态可比。选适用的 2—3 个锚点，在相同原点与尺度下比较业务起点、列表周期或底部距离，关注末项露出；可量时在已有证据简记“参考→实现、单位/基准”，估算标约值，不可量时只写可见关系。多处等距偏移查容器，逐行扩大查周期。忽略系统栏本身，单独查业务标题、按钮是否碰撞、裁切及主标题字重、截断、重要蒙层是否异常；不凭低分带或设备差异下结论。
   - 仅 `designSource=figma` 且 `variant=full`：首轮及涉及列表的修复验证轮，取同状态下双方共同可见、等高同类的首项、相邻项和末个完整项。以相同宽度归一化，分别量相同锚点，简记首项偏差、重复周期和累计偏差。多项等量偏移先查父容器及安全区；偏差逐行扩大先查行高、间距、分隔线占位和窄屏适配；只有局部偏差才修单项。对照设计标题中心与实际标题中心。可量才报数，估计值注明约数，不可比时说明原因，不以设备不同直接排除业务缺陷。
   - 仅 `designSource=figma` 且 `variant=full`：同一次复核按位置逐槽比对首屏主图、连续封面和关键图标的可辨内容与顺序，再看裁切、缩放、蒙层及状态。按已有 `issueId` 和证据写清区域/槽位、期望与实见，区分“缺失/错配/近似替代”和“内容正确、展示异常”。工具空列表不覆盖同轮已核实的观察。证据冲突或无法辨认时注明不确定，不推断缺图。合并去重，仅返回可信可操作问题，无问题可为空；沿用附件不可用时的原流程。
   - 产物有效且本轮对比与分析全部完成后，才把该轮调用更新为 `status=completed`，随后进入第 7 步。
7. 第 6 步的完整评估完成后读取该轮 `score.json` 的 `aggregate.final_baseline_score`，按以下顺序决定下一步：
   - 达到评分阈值：以 `completionReason=score-threshold-reached` 结束，不再修改代码。
   - 未达到阈值且当前轮次小于 `maxRounds`：先由父能力阅读问题并检查相关源码，按优先级选择可有效修复的问题实际处理；`figma` 至少完成 1 项且不设上限，其他来源仍为 1—3 个。随后重新构建、部署、进入相同目标页面和状态、重新截图，再调用下一轮评分。同一批修复只消耗下一轮的一次评分。具体动作遵循父能力的“下一轮准入”。没有实际修改时，不得直接重新评分。 **不得为了提高单机分数把页面根宽度收缩为设计稿宽度、撤销弹性布局或改变已确认的 `breakpointOverrides`；只能以损害其他宽度的可用性换取分数时，选择其他问题或保留真实低分。**
     - **Figma 素材补取**（仅 `designSource=figma` 且 `variant=full`）：本轮确认缺图、错图或图标被近似替代时，先完成当轮 `compare_images` 和原有双图复核流程，取得结果后再选择修复，禁止先改代码再补跑前轮视觉分析。先核对 `stage4-quality-audit.json.assetRecovery` 与本阶段已有修复证据，按实际补取调用去重累计，常规阶段 1 转换和两次页面截图不计。用本轮截图验证已接入的槽位；对新确认的缺图或错图，先核实绑定或记录下述补取处置，再处理其他样式。新补取在已有修复记录中保留目标节点、调用标识和实际结果路径，恢复时接续。改占位文字、描边、字号不能关闭缺图问题；不可拖到末轮再用“轮次耗尽”解释早先未处理。未恢复项如实列入残留。父能力在修复前核对 `source/figma/page.jsx`、`source/figma/anchor-warnings.json`、`stage2/image-assets-manifest.json`、工程引用与已有 Anchor 缓存。已有正确素材就修绑定；仅裁切、遮挡、缩放、着色或状态错误就修展示，不请求素材。确无正确素材且能在同一文件的目标节点子树内唯一定位时，必须用现有 Anchor MCP 定向补取：优先 `figma_to_code_convert` 提取真实资源；已知转换降级的独立纯图标或插画可直接用 `figma_to_code_fetch_screenshot` 导出该节点。本页本次 run 阶段 4 与阶段 5 合计最多 2 次补取调用（含失败，恢复时接续计数），同一节点不重复请求，优先主图或可复用图标。使用 runDir 下独立工作目录，沿用阶段 1 的资源校验，不覆盖原输入或参考图，不裁剪参考图或贴整块 UI。把合格素材接入工程，与其他修复合并构建，在下一轮原有截图核验。用已有问题与修复记录注明节点、尝试、绑定和结果；无法定位、失败或预算用尽时写明原因。下载未接入不算修复，必需资源缺失或无有效修复沿用原阻塞规则。
     - **Figma 同轮修复**（仅 `designSource=figma` 且 `variant=full`）：父能力复用本轮已核实的问题和同一坐标系下的已有证据。先处理真实素材、缺组件、状态与业务内容遮挡。按槽位查绑定，确认缺失、错配或近似替代时执行上一条“Figma 素材补取”；仅展示异常修展示。优先修影响多处的布局根因及显著标题缺陷，再处理轻微色差。下一轮在已有证据中按 `issueId` 对照同一锚点或槽位，核实原偏差是否消失及有无新裁切，不能仅凭总分上升判定已修复。多块同向等距偏移先查父容器起点及安全区，偏差随行数扩大先查列表周期，局部偏差再查尺寸、文字和样式。把同一原因的 issueId 归为一次修复，合并互不冲突的改动，共用下一轮构建、部署和评分。用已有 repair 记录预期变化及新截图中的实际结果。分数持平或下降时复核假设，避免重复逐项 offset 或试改无关样式，不改变原有终止与阻塞条件。 仅 `designSource=figma` 且 `variant=full`：先处理缺图/错绑、缺组件与裁切，再处理整体布局、行周期、标题位置及显著文字，最后处理轻微装饰。合并互不冲突的修复，共用一次构建和复评。若最近连续两次有效复评各自相对前一轮的提分均小于 0.5 分（含持平或下降），先按 issueId 复核实际画面和未解决项，切换到有证据的其他根因；不得继续靠同类微调凑轮次。不得因分数持平撤销已经验证有效的修复。无有效修复沿用原准入及阻塞规则，不新增提前成功、评分或轮次。
   - 第 `maxRounds` 次有效评分仍未达到阈值：以 `completionReason=max-rounds-reached` 结束，汇报残留问题；不追加下一轮评分，不在最后一次评分后留下新的未验证修改。
   - 无法确定有效修复或无法完成构建、部署、截图时：先定位具体原因；仍无法继续则按本阶段已有 blocked 流程停止。不把未执行的评分计为完成，不为凑满轮数上限而重复评分。
8. 仅在达标或完成第 `maxRounds` 次有效评分后，将 `<designToArktsRunDir>/capability-invocation-ledger.json` 中父能力的调用记录更新为 `status=completed`，按原有格式汇总并写入 `<designToArktsRunDir>/stage5-visual-calibration-report.json`。阻塞时不得把父能力标为 completed，也不得使用 `max-rounds-reached` 代替阻塞原因。汇报时区分“本轮实际验证的修改”和“下一步计划修改的内容”，不把建议当作已完成动作。

不得增加超出 `maxRounds` 的评分轮次。`compare_images` 是评分子能力内每轮必做的视觉分析步骤；同轮还包含一次主模型双图复核（见 `references/runtime-contract.md` 的「双路视觉复核」，每轮每对只做一次）。两者都只能在本轮已加载该能力后执行，不参与最终脚本分数，也不能单独代表任一级能力已完整执行。即使脚本分数已达标或初步观察没有明显问题，也先完成本轮对比、复核和分析，再决定结束；问题列表允许为空。遗漏或失败按评分子能力的“本轮未完成时”处理，无法继续则沿用本阶段 blocked 流程，不把未完成轮次计为有效评分。

## 多设备校准保护与条件验证

仅在多设备适配已启用时只读 `adaptation-matrix.json`，保护其 tier、sceneDecisions、rules 和 interactionContract；不得为单设备评分撤销响应式或矩阵策略。SCENE-07=planned 时才在本 VAL 阶段 Read 入口 `references/multi-device-verification.md` 并按真实设备执行，结果写入 adaptation review（VAL 复跑时追加 `--phase val`）/既有校准证据，不回写矩阵；设备不可用记 unverified/device-unavailable，不伪造 hidumper/hilog/截图。未命中时不读该资料。原 `layout-audit-final.json/md` 收尾复跑及 `summary.parseDegraded` 消费不变。

## 必需产物

### 禁用分支报告

`stage5-visual-calibration-report.json` 必须包含：

- `status: "skipped"`
- `reason: "visualCalibration.disabled"`
- `roundsCompleted: 0`

### 启用分支报告

`stage5-visual-calibration-report.json` 必须包含：

- `status: "completed"`；
- `roundsCompleted`：1 至 `maxRounds` 的整数；
- `completionReason`：`score-threshold-reached` 或 `max-rounds-reached`；
- `capabilityInvocations`；
- `rounds`；
- `checks`；

`capabilityInvocations` 必须包含：

- 一条 `{ "capability": "hmos-d2a-arkui-scoring-workflow", "status": "completed" }`；
- round 1 至 `roundsCompleted` 各一条 `{ "capability": "hmos-d2a-ui-reconstruction-score", "round": N, "status": "completed" }`。

`rounds` 必须包含 round 1 至 `roundsCompleted` 的连续记录。每条记录至少包含：

- `round`；
- `score`，其值必须等于该轮脚本文件中的 `aggregate.final_baseline_score`。子能力的分析 `overall` 不作为阶段阈值或结束原因的依据，不覆盖脚本产物；
- `scoreJson` 和 `metricsJson`，使用相对 `<designToArktsRunDir>` 的路径，解析后不得越出运行目录；
- 本轮评分摘要、问题摘要和修复摘要。修复摘要描述本轮评分实际验证过的修改；Round 1 标明“基线，无前置修复”。下一步准备修改的内容单独叙述，不写成已经完成的修复。

`checks` 必须将以下项目设为 `true`：

- `hmos-d2a-ui-reconstruction-score-invoked`
- `score-artifacts-present`
- `no-direct-compare-images-bypass`
- `calibration-completed`

结束原因必须与最后一轮证据一致：

- `score-threshold-reached`：最后一轮 `score` 大于或等于评分阈值；
- `max-rounds-reached`：`roundsCompleted=maxRounds`，且第 `maxRounds` 轮 `score` 仍低于评分阈值（`maxRounds` 缺省 5）。

报告写入路径：`<designToArktsRunDir>/stage5-visual-calibration-report.json`。

## 响应式基线收尾复跑

无论 `visualCalibration.enabled=true` 还是 `false`，在已写入 `stage5-visual-calibration-report.json` 后、调用 `stage-complete` 前，必须真实运行以下命令，不得代写、改写或省略报告：

```text
node scripts/layout-audit.mjs --pages-from <designToArktsRunDir> --out <designToArktsRunDir>/layout-audit-final.json --md
```

这是一次**纯静态复跑**，作用是「校准后又把布局改坏了也提醒一下」：不带证据、不做对账，只列出校准后的最终静态候选。退出码 0 表示报告已写出；退出码 1/2 只在校准报告记录审计失败与真实原因，不改变本阶段原有通过条件。退出 1/2 且工具未产出报告时，必须向同名 JSON 写入 `{ "schemaVersion":1,"status":"failed","error":{"exitCode":N,"message":"真实 stderr" } }`；这只是执行失败记录，不得填造 findings。运行后不得再静默改码；若继续修复，必须重新构建并重跑本步骤。

运行后必须按 UTF-8 成功解析 `layout-audit-final.json`（或使用 Read 工具读取，失败时先修正读取方式，不得直接跳过），再进入 `stage-complete`。在阶段结果或最终摘要中用一句话记录：findings 数、`summary.parseDegraded` 与主要 degradation、是否存在需人工关注的候选、实际校准设备/窗口，以及其他断点仅有静态策略覆盖而未做实机验证。只报告当前状态，不计算 `layoutAuditDelta`，不要求处理所有 finding，也不改变阶段通过条件。

## 阶段完成

Controller 是否允许 `--result passed`，按当前分支判断：

- 禁用分支：skipped 报告满足对应格式。
- 启用分支：completed 报告满足全部调用、轮次、评分产物、结束原因和 checks 要求。
- 当前分支任一必需条件不满足：不得请求 `passed`；先修复证据，无法继续时将阶段设为 `blocked`。

满足当前分支的全部完成条件后，调用：

```text
workflow.mjs --mode stage-complete --run-dir <designToArktsRunDir> --stage 5 --result passed
```

无法继续时，根据原因选择稳定 reason code：

- 构建失败：`build_failed`
- 评分能力或必需的 `compare_images` 工具不存在或不可用：`dependency_unavailable`
- 必需输入无效：`invalid_input`
- 参考图、截图或其它资源缺失：`missing_asset`
- 能力、评分脚本或 `compare_images` 执行失败：`external_tool_failed`
- JSON、报告或评分证据缺失、无法解析或不一致：`evidence_invalid`

然后调用：

```text
workflow.mjs --mode stage-complete --run-dir <designToArktsRunDir> --stage 5 --result blocked --reason-code <stable_reason_code>
```

Gate 由 Controller 自动生成。不得自行创建、修改或覆盖 stage gate。

## 允许返工范围

阶段 5 尚未完成时，可以保持 `currentStage=5`，修正阶段 2 至 4 产生的实现或业务产物，然后重新构建、部署、进入相同目标页面和状态、重新截图和评分。不得直接修改 `workflow-state.json`，也不得自行把 `currentStage` 回退到之前的阶段。

## 禁止事项

- 不得降级为直接图片对比、人工目测或自然语言评分。
- 不得在本阶段使用 `verify_ui` 工具替代评分工作流。
- 不得只使用 `compare_images`，或只执行 `hmos-d2a-ui-reconstruction-score`，而不完整执行 `hmos-d2a-arkui-scoring-workflow`。
- 不得在评分采样期间修改页面代码。
- 不得复用上一轮的截图、`score.json` 或 `metrics.json` 伪造新轮次。
- 不得为了提高评分而关闭全屏或沉浸式配置、伪造系统栏或掩盖安全区问题。
- 不得询问是否继续、是否结束或是否进入下一阶段，也不得追加第 6 轮。
