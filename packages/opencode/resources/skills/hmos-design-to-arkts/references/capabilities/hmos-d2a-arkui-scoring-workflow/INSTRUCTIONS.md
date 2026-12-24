# 能力：hmos-d2a-arkui-scoring-workflow

> design-to-arkts 的 Figma/MasterGo/蓝湖/others-html/others-visual Full 阶段 5 / Pixso Full 阶段 9 专用步骤：以实际修复、构建部署和新截图驱动多轮视觉校准。仅由工作流显式调度，不响应独立请求。

## 目录

- [目标](#目标)
- [输入](#输入)
- [执行约束](#执行约束)
- [工作流](#工作流)
- [下一轮准入（第 2 至 `maxRounds` 轮评分前执行）](#下一轮准入第-2-至-maxrounds-轮评分前执行)
- [轮次证据与恢复](#轮次证据与恢复)
- [总结阶段单次交付复评](#总结阶段单次交付复评)
- [输出要求](#输出要求)
- [停止条件](#停止条件)

## 目标

通过“评分发现问题 → 定位并修改实现 → 构建部署 → 重新截图评分”改善 ArkUI 页面还原度。父能力负责实际修复及应用运行，`hmos-d2a-ui-reconstruction-score` 负责单次评分和问题分析。首次评分建立基线，后续评分验证实际修改，不以重复评分次数作为任务进展。

## 输入

- 参考图路径，通常是 Figma 预览图、设计稿截图或 `Preview.png`
- ArkUI 工程路径
- 目标页面、路由、预览页或启动入口
- 系统 UI 策略、顶部/底部忽略区域配置；未提供时移动端默认 `ignoreTopPx=44`、`ignoreBottomPx=36`
- 视觉校准评分阈值 `scoreThreshold`；未提供时按来源取缺省：`figma` 为 `90`，其他来源为 `80`；显式值在所有来源都优先
- 本次 run 的设计来源 `designSource`（如 `figma`）；它只决定问题条数上限与缺省阈值，不改变评分算法
- 视觉校准轮数上限 `maxRounds`；未提供时默认 `5`，合法区间 1—5（含 Round 1 基线轮）
- 调用方运行目录 `runDir`；轮次截图、修复证据、构建部署日志和评分产物保存在该目录内
- 可用的 ArkUI、DevEco、模拟器、预览器或设备 MCP 工具
- Figma 运行必须提供 `responsive_strategy_path=viewport-boundary-spec.json#responsiveStrategy`；其他来源存在该文件时同样只读消费。设计稿逻辑宽度只用于归一化，不得作为运行时页面宽度上限。
- 仅在多设备适配已启用时可另提供 `adaptation_matrix_path=adaptation-matrix.json`；只读并保护其 tier、场景规则与 interactionContract，不得为单设备评分撤销矩阵。SCENE-07 不在本能力中另写验证流程，只有命中且进入 VAL 才按阶段指令读取入口验证资料；Fast 不提供此阶段，不伪造 final audit。

缺少参考图、ArkUI 工程路径、目标页面信息或必要 MCP 工具时，立即终止并提示缺失项。

## 执行约束

- 基线、修复后复评和交付复评需要真实构建时，按主 Skill「构建结果标记」传 `workdir` 和本次工作流的 `d2aBuildRunDir`。构建独立执行，不接管道或过滤命令；确认成功后另行部署。复用有效产物时不额外构建。
- 推送模拟器优先使用运行中的模拟器。
- **校准窗口必须与设计基线对齐**（仅当画板逻辑宽 ≥ 600vp 或声明了非直板机目标时要求；单一手机稿不必记录）：截图前记录当轮窗口逻辑尺寸（`hdc shell wm size` 或等价接口换算），与 `design-baseline.json#canvas` 比对。折叠状态不同（展开态设计稿配合态截图）时本轮不可用，按 `calibration_window_mismatch` 结束；同状态但宽度差一档时允许评分，但报告必须写「校准窗口 ≠ 设计基线窗口，分数不作为还原依据」。
- 运行目录没有 `design-baseline.json`（历史 run）时跳过上述比对，并在报告里注明未核对窗口。
- 实现截图使用hdc进行截图。
- 每轮评分加载能力 `hmos-d2a-ui-reconstruction-score`（注册表 → references/capabilities/hmos-d2a-ui-reconstruction-score/INSTRUCTIONS.md），并完整执行；仅在文本中提及、读取文件或声称已加载均不算执行。评分前必须获得本地参考图和本地实现截图。
- 每轮在运行评分脚本或调用 `compare_images` 之前，先记录 `{ "capability": "hmos-d2a-ui-reconstruction-score", "round": N, "status": "invoked" }`。只有该轮独立生成且成功解析 `score.json` 和 `metrics.json`，且子能力已完成本轮 `compare_images` 对比与主模型双图复核（或记录附件不可用原因）并返回评分和问题后，才能将记录更新为 `status=completed`。
- `hmos-d2a-ui-reconstruction-score` 不存在、其 `INSTRUCTIONS.md` 不可读或加载失败、评分脚本失败或任一必需 JSON 缺失/不可解析时，立即返回 `status=blocked`；不得用 `compare_images`、人工目测或自然语言评分降级替代。
- 单次评分采样期间不得修改页面实现代码。未达阈值且还有轮次时，必须先完成至少一处针对上一轮问题的有效视觉修复，再允许开始下一轮评分。每轮处理的问题数量按来源取：`figma` 不设上限（至少完成 1 项），其他来源最多三个。仅列出建议、修改注释、格式化或改评分配置不算修复。不得为了提高评分而关闭全屏、移除沉浸式配置、伪造系统栏或掩盖安全区问题。
- **单机评分不得撤销响应式策略**：不得为了提高当前设备分数，把页面根宽度收缩为设计稿宽度，或使用 `.width(<设计稿宽度>)`、`constraintSize({ maxWidth: <设计稿宽度> })`、`Math.min(windowWidth, <设计稿宽度>)` 形成整页手机窄栏。不得把弹性布局改成固定宽布局，也不得随意撤销已确认的 `breakpointOverrides`。
- 修改页面级宽度、分栏、区段重排或窗口变化机制前，必须读取 `responsive_strategy_path`（存在时），确认修改与既定策略一致并记录对连续窗口的预期影响。若只能以损害其他宽度的可用性换取单机分数，应选择其他问题修复或保留真实低分，不得做此修改。
- 每轮汇报只能声明当前实际验证的设备/窗口与视觉结果；未验证的其他断点只能声明有静态策略覆盖，不得宣称多设备效果已验证，也不要求为此增加多设备评分或证据框架。
- `compare_images` 由本轮已按注册表加载其 `INSTRUCTIONS.md` 的 `hmos-d2a-ui-reconstruction-score` 执行，是每轮必做的视觉分析步骤。父能力管理轮次，不另行重复调用，也不绕过子能力直接对比。同轮的主模型双图复核同样由子能力按 `references/runtime-contract.md` 的「双路视觉复核」完成（每轮每对一次），父能力不重复读图。工具用于辅助定位差异，不替代任一级能力或评分脚本；仅调用该工具不能代表能力已完整执行或本轮已完成。
- 顶部状态栏图标/文字和底部系统手势/小横条区域不参与像素评分；但这些区域必须用于诊断应用前景组件是否侵入真实系统区。

## 工作流

按顺序执行。

1. 检查输入：
   - 确认参考图存在且可打开。
2. 进入目标页面：
   - 第 1 轮先构建当前工程并安装/推送到目标模拟器或预览环境，再启动应用；仅当可核验的现有构建与部署证据明确对应当前源码时才可复用部署。
   - 根据目标路由或页面说明，进入目标页面
3. 截图并保存：
   - 当 hdc 指令无法使用时，如果配置了 `DEVECO_HOME` 环境变量，则优先在以下目录下查找 hdc。Windows 端：`${env:DEVECO_HOME}\sdk\default\openharmony\toolchains`，macOS 端：`$DEVECO_HOME/sdk/default/openharmony/toolchains`。

   - 将当前实现截图保存为本地图片文件。
   - 使用轮次独立路径，例如 `visual-calibration/round-01/candidate.png`，不得覆盖已用于评分的截图。
   - 记录参考图路径和实现截图路径。
4. 建立系统区排除和重叠诊断配置：
   - 读取系统 UI 策略、设计文档或调用方参数，确定顶部状态栏忽略高度和底部系统手势/小横条忽略高度；未提供时移动端默认 `ignoreTopPx=44`、`ignoreBottomPx=36`。
   - 顶部状态栏图标/文字、运营商、电量、Wi-Fi、信号以及底部系统手势/小横条只作为环境系统 UI 处理，不参与像素评分。
   - 图标本身不计分，但**必须诊断**：A=1 页面的状态栏图标色与本带背景对比低于 60（浅底浅图标、深底深图标）时，在 `system_area_diagnostics` 输出 `status_bar_icon_contrast: low`，并指出源码中 `statusBarContentColor` 的设置位置（是否在页面可见时按本页背景设置）；该项不占本轮三个问题的名额。
   - 不得因为参考图存在 mock 状态栏或 mock 小横条就要求实现图绘制对应内容。
   - 忽略区域不等于跳过安全区检查：如果页面标题、返回按钮、搜索框、卡片、头像、列表首项等应用前景组件进入真实状态栏区域，必须作为 `top_system_area_overlap_risk` 或 safe-area 问题报告。
   - 评分流程不得修改 `EntryAbility.ets`、不得切换 `setWindowLayoutFullScreen`、不得通过关闭沉浸来消除重叠。
5. 检查页面是否可比：
   - 直接查看参考图和实现截图。
   - 如果两个页面明显完全不同，先确认是否进入了明确的目标路由或页面状态。
   - 路由或页面状态不明确时，使用 MCP 工具操作页面进入明确目标路由后重新截图。
   - 如果仍未发现与参考图相似的页面，输出明确结论：当前运行页面与参考页面不匹配，评分不可作为还原质量依据。
6. 使用 `hmos-d2a-ui-reconstruction-score` 评分：
   - 必须先完成本能力的输入检查、真实页面获取、系统区配置和可比性检查。
   - 向内部调用记录追加本轮 `hmos-d2a-ui-reconstruction-score status=invoked`，然后加载该能力并完整执行；不得直接跳到其脚本或 `compare_images` 步骤。
   - 明确以“评分 + 可操作问题”调用子能力，并传入本次 run 的 `designSource`；输出总评分、可比性、分项评分和经核实、去重、可定位的 UI 问题。`figma` 不设条数上限，其他来源最多三个；不能因为调用名含“评分”就只返回数字。
   - 每轮使用独立目录，例如 `visual-calibration/round-01/score/`，对参考图和本轮实现截图运行评分流程，并传入系统区忽略参数，例如 `--ignore-top-px 44 --ignore-bottom-px 36`；如果调用方提供了真实安全区高度，使用调用方数值。
   - 打开并成功解析本轮输出根目录的 `score.json` 和 `pairs/<pairId>/metrics.json`，记录实际文件路径、摘要和校验结果。`aggregate.final_baseline_score` 必须是 0—100 的有限数值；缺失、类型错误或越界时，按现有产物无效流程处理，不默认成 0，不用分析 overall、工具分数或上一轮分数兜底，也不向脚本文件补写 overall。将 `ignored_top_status_px`、`ignored_bottom_system_px`、`system_area_diagnostics`、`top_system_area_overlap_risk` 相关 hints 展示给用户。
   - 子能力对本轮评分输入图片执行 `compare_images`，并在同轮把同一对原图带入当前会话做一次主模型双图复核（附件不可用或模型不支持时简记原因），读取结果后综合返回评分、可比性、分项评分和可操作问题。问题条数按来源取：`figma` 不限，其他来源 0—3 个。按子能力的“本轮未完成时”处理遗漏或失败；父能力不用直接调用工具来代替子能力的剩余步骤。
   - 本轮评分产物有效且上述完整结果返回后，才将本轮内部调用更新为 `status=completed`，随后进入第 7 步。脚本分数已经达标或问题列表为空，也不能提前跳过对比和分析。

7. 根据本次评分决定结束还是修复：
   - Round 1 是基线评分，Round 2—`maxRounds` 验证上一轮评分之后的实际修改。每轮评分对应**该轮截图时实际运行的页面**：第 N 轮评分衡量的是该轮截图那一刻实际部署运行的实现（包含第 N−1 轮之后落地的修复）；第 N 轮评分之后才应用的修复属于第 N+1 轮候选页面，不得回填进第 N 轮。最多 `maxRounds` 次有效评分，即基线之后最多 `maxRounds − 1` 次修复验证，不要求凑满轮数上限。
   - 读取本轮脚本输出 `score.json` 的 `aggregate.final_baseline_score`，作为本轮阈值判定分数。达到阈值时以 `score-threshold-reached` 结束，不再修改代码。子能力返回的分析 `overall` 用于解释还原质量，不能替换该脚本分数。
   - 未达到阈值且还有评分次数时，下一步是修复：阅读本轮问题，检查相关源码，按优先级选择可有效修复的问题并实际修改。`figma` 至少完成 1 项且不设上限，其他来源仍为 1—3 个；随后构建、部署、进入相同目标页面和状态、重新截图，再进行下一次评分。同一批修复只消耗下一轮的一次评分。完整动作按下方“下一轮准入”执行，不能省略中间步骤。
   - 只有第 6 步的完整评估完成后才计入一轮。仅提出建议、修改注释或格式、重复截图和重复运行评分都不算完成一次修复验证。
   - 修改后分数持平或下降，也要保留真实结果并重新分析原因；不要求分数逐轮上涨，不重复评分碰运气，不删除低分记录。
   - 第 `maxRounds` 次有效评分仍未达标时，以 `max-rounds-reached` 结束并说明残留问题，不追加下一轮评分，不在最后一次评分之后留下新的未验证修改。
   - 无法确定有效修复或无法继续构建、部署、截图时，定位具体原因；仍无法继续则返回 blocked，只保留实际完成的轮数。不询问是否继续，也不为了避免阻塞而凑满轮数上限。

## 下一轮准入（第 2 至 `maxRounds` 轮评分前执行）

以下是工作流第 7 步在未达标时的具体修复顺序，按顺序完成后才进行下一次评分。它不是额外的评分循环，也不是先评分再补做的检查清单。任何一项未完成都不得调用下一轮评分能力：

1. **定位问题**：读取上一轮分数、区域诊断及视觉对比，选择本轮要修复的可操作问题（`figma` 不设条数上限，其他来源 1 至 3 个），建立 `issueId → 页面组件/源码位置 → 根因假设 → 预期可见变化`。`bottom region_mismatch` 只是区域提示，须进一步区分底部面板锚点、父容器高度、safe-area、内容裁切或错误页面状态；不能把应用底部面板整体当作系统手势区忽略。
2. **实际修复**：修改与问题直接相关的 `.ets`、页面样式/布局配置或资源。保存相对项目根目录的文件路径、修改前后 SHA-256 和可审阅 diff。至少一处修改会影响当前目标页面的可见结果；不以 Git HEAD 是否变化作为依据，未提交修改同样有效。不得修改参考图、扩大忽略区或调整阈值来代替修复。页面级宽度、分栏、区段重排与窗口变化机制必须先对照 `responsive_strategy_path`（存在时），保持既定 `responsive` / `breakpointOverrides`，不得通过设计稿宽度封顶或撤销弹性布局来换取单机分数。
3. **构建并部署**：从修复后的源码成功构建，将新产物实际安装/推送到同一目标设备或刷新预览，重新进入目标路由与可比状态。记录源码摘要、构建命令/成功结果、产物路径及 SHA-256、部署命令/结果、设备与页面信息。仅有“构建成功”不能证明设备运行了新代码。失败时先修复具体错误，不得截取旧应用继续评分。
4. **重新截图并核验**：页面稳定后通过新的 hdc 截图命令写入下一轮独立目录，记录时间、命令日志、路径、字节数、宽高和 SHA-256；确认截图发生在本次部署之后。不得复制/重命名旧截图、只改时间戳或把旧图再次上传作为新轮次。
5. **判断修复是否进入画面**：对照上一轮截图检查预期变化。文件大小相同不能证明图相同；SHA-256 不同也可能只是系统时钟、压缩或动态内容变化。应结合解码后的像素或已有归一化图像、目标应用区域和构建部署证据判断。若截图完全相同或目标区域没有预期变化，先检查改错页面/资源、旧包、错误路由、修改被覆盖或布局约束未生效；查明后在同一次修复尝试中重新部署/截图，不能消耗新评分轮次。无法查明时阻塞，不得重复评分等待分数上涨。
6. **执行评分**：只有以上证据齐全且可比性有效时才执行下一轮 `hmos-d2a-ui-reconstruction-score`。按工作流第 6 步完成脚本评分、`compare_images` 对比、同轮主模型双图复核和综合结果返回后，才将该轮计入 `roundsCompleted`；分数持平或下降也要如实保留，不要求分数单调上升，不删除低分记录。

没有可信的可操作问题时，先复核现有截图、指标和相关实现，不要为凑轮数制造无意义修改。仍无法提出有效修复时，记录 `blockingIssue.code=no_actionable_fix` 并返回 blocked。相同问题在已验证修改后持续存在时，应修正根因假设；不能重复同一修改或重评同一画面。构建、部署和截图故障均不计为新评分轮次，也不得无限重试。

## 轮次证据与恢复

- 每个有效评分保留在 `visual-calibration/round-NN/`；失败的构建或截图尝试保留在对应轮次的 `attempts/` 下，不覆盖已完成证据，也不追加有效轮号。
- 每轮记录 `candidate`（path、sha256、capturedAt、captureLog）、`build`（sourceSnapshot、artifactPath、artifactSha256、log）、`deployment`（target、route、log）以及原有评分路径；另记 `candidate.captureLog.logicalWindow`（或 `{source:'unread',note}`）与同轮的 `windowComparison`（`aligned` / `mismatch` / `unread`，`mismatch` 必须带 note）。日志须支持“修复 → 构建 → 部署 → 截图 → 评分”的先后顺序，记录来源必须是实际工具结果。
- 第 1 轮的 `repair` 为 null；第 N≥2 轮记录 `repair.fromRound=N-1`、`issueIds`、`hypothesis`、`expectedVisualChange`、`changedFiles`（path、beforeSha256、afterSha256）、`diffPath`、`evidenceCheck`。`diffPath` 等证据路径相对调用方 runDir；源码路径相对工程根目录。
- 把“本轮验证了什么”与“下一轮准备修什么”分开。每轮简短汇报：`Round N / score / 验证的 issueId 与修改文件 / 观察到的变化 / 下一步或阻塞原因`，避免将计划当成已经完成的动作。
- 恢复时先核验最后一个有效评分及其证据，继续尚未完成的修复、构建或截图步骤。不能为了补齐轮次重新评分同一截图，也不能重置已有分数和计数；发现旧记录缺少证据时说明不可信轮次，不能补造日志后宣称 completed。

## 总结阶段单次交付复评

Full 总结阶段（Figma/MasterGo/蓝湖阶段 6、Pixso 阶段 10）在交付前需要确认最终采用的页面。当总结阶段修改了影响渲染的实现，或无法依据现有恢复与构建部署记录核实某个历史候选页面就是当时评分的完整实现时，按本节对**当前交付页面**做一次单轮评分。本节复用第 6 步的单轮评分能力，不重新进入多轮修复循环：

1. 按第 1—6 步的输入检查、真实页面获取、系统区配置和可比性检查要求，对当前交付页面重新构建、部署，进入与校准相同的目标路由和状态，并获取新截图。
2. 复用单轮评分能力：按注册表加载 `hmos-d2a-ui-reconstruction-score` 并完整执行一次单轮评分。评分产物保存在独立目录，例如 `visual-calibration/final-delivery/score/`；实现截图保存在 `visual-calibration/final-delivery/candidate.png`；同时保留本轮构建日志与部署日志证据（例如 `visual-calibration/final-delivery/build-log.md`、`visual-calibration/final-delivery/deployment-log.md`）。
3. 成功解析本轮 `score.json` 与 `metrics.json` 并确认 `aggregate.final_baseline_score` 为 0—100 的有限数值后，向 run 根目录写入 `final-visual-score.json`：

```json
{
  "status": "recorded",
  "source": "delivery_check",
  "scoreJson": "visual-calibration/final-delivery/score/score.json",
  "metricsJson": "visual-calibration/final-delivery/score/pairs/<pairId>/metrics.json",
  "candidate": "visual-calibration/final-delivery/candidate.png",
  "buildLog": "visual-calibration/final-delivery/build-log.md",
  "deploymentLog": "visual-calibration/final-delivery/deployment-log.md"
}
```

4. 所有路径一律相对 run 目录，不得写入 run 外的绝对路径；Controller 会核验这些文件位于 run 内，并从 `scoreJson` 读取最终分数。
5. 交付复评只为当前页面取一次分：不启动新的修复循环，不增加 `roundsCompleted` 或修正次数，也不影响校准报告的既有结论。复评失败、评分文件越界或无法解析时，写 `{ "status": "unavailable" }`，保留缺失状态并按原有业务验收规则处理；交付产物写入后如再次修改页面，须按相同规则重新取得有效评分并覆盖该文件，再提交完成。

## 输出要求

输出包含：

- 参考图路径
- 实现截图路径
- 系统区忽略配置：顶部状态栏忽略高度、底部系统手势/小横条忽略高度
- 系统区诊断：顶部是否存在应用前景组件侵入状态栏的风险、底部系统手势区是否仅作为环境差异排除
- 页面可比性判断
- 脚本阈值判定分数（`score.json` 的 `aggregate.final_baseline_score`）和视觉分析 `overall`，两者分别标清来源，不混称为唯一总分；`overall` 另附可比性和分项评分
- 经核实的问题清单，包含区域、问题、可能代码位置、严重度；条数按来源取（`figma` 不限，其他来源最多三个）
- 页面完全不匹配时的明确结论和已尝试进入的目标路由或页面状态
- 供调用方门禁读取的结构化结果：`status`、`capabilityInvocations`、`roundsCompleted`、`completionReason`、每轮评分与修复摘要，以及 `hmos-d2a-ui-reconstruction-score-invoked`、`score-artifacts-present`、`no-direct-compare-images-bypass`、`calibration-completed` checks
- 成功完成时 `roundsCompleted` 为 1 至 `maxRounds`；blocked 时允许为 0，且只计入此前真实完成的有效评分。本轮对比或分析尚未完成时，不将该轮计入 `roundsCompleted`，也不将子能力或父能力标为 completed；无法继续时沿用下述 blocked 输出。`capabilityInvocations` 必须包含 round 1 至 `roundsCompleted` 各一条 `{ "capability": "hmos-d2a-ui-reconstruction-score", "round": N, "status": "completed", "scoreJson": "...", "metricsJson": "..." }`，其中 `scoreJson`、`metricsJson` 一律使用相对 runDir 的路径，不得写入含 runDir 前缀的完整路径（Controller 以 runDir 为基准二次拼接，完整路径会被拼成双重嵌套而判产物缺失）。任一已完成轮次缺少调用记录、独立评分产物或第 2 轮起的修复/构建部署/截图证据时，整体 `status` 不能为 `completed`
- `completionReason=score-threshold-reached` 时，最后一轮的脚本阈值判定分数（即阶段报告 `rounds[].score`）必须达到 `scoreThreshold`；`completionReason=max-rounds-reached` 时，必须已经完成 `maxRounds` 轮且第 `maxRounds` 轮的脚本阈值判定分数仍低于 `scoreThreshold`
- blocked 结果包含 `blockingIssue`、实际已完成轮次、最后有效评分和已尝试动作，不设置上述成功结束的 `completionReason`，不得将父能力标为 completed。由外层工作流按其合法 reason code 记录 blocked，不直接修改 Controller 状态。

顶部手机状态栏中的时间、信号、Wi-Fi、运营商、电量或系统指示差异，以及底部系统手势/小横条差异，仅用于判断对齐和安全区，不作为像素评分问题输出。应用前景组件与状态栏重叠必须作为布局问题输出。

## 停止条件

- 缺少参考图、ArkUI 工程路径或目标页面信息。
- 无法获得本地实现截图。
- 已确认当前运行页面与参考页面完全不匹配。
- 未达阈值但无法完成有效修复，或无法证明新代码已经部署并进入当前截图。
- 本轮 `compare_images` 对比无法完成，经子能力按其失败处理仍无法恢复。

主模型双图复核缺任一张图片附件、模型不支持图片或观察不可用时，只记为本轮主模型复核不可用并继续工具路径，不构成停止条件；工具与评分产物有效即可完成该轮。
